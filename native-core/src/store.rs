//! Trusted, caller-owned host directories only; not the Android production backend.
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::BTreeMap, fs::{self, File, OpenOptions}, io::{self, Read, Write}, path::{Path, PathBuf}};
use crate::{protocol::{error, uuid, MAX_REQUEST}, rules::{normalize_domain, RuleSet}};

const MAX_STATE: u64 = 64 * 1024 * 1024;
fn invalid() -> io::Error { io::Error::new(io::ErrorKind::InvalidData, "invalid state") }

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Policy { custom: Vec<String>, allow: Vec<String>, reward: Vec<String> }
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Config { reward_allowed: Option<bool> }
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Record { request: String, response: Value }
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct State { generation: u64, source: Vec<String>, policy: Policy, config: Config,
               requests: BTreeMap<String, Record> }

impl State {
    fn rules(&self) -> io::Result<RuleSet> {
        RuleSet::from_inputs(&self.source, &self.policy.custom, &self.policy.allow,
                            &self.policy.reward, self.config.reward_allowed).map_err(|_| invalid())
    }
    fn validate(&self) -> io::Result<()> {
        self.rules()?;
        for values in [&self.source, &self.policy.custom, &self.policy.allow, &self.policy.reward] {
            for (index, value) in values.iter().enumerate() {
                if normalize_domain(value).ok().as_ref() != Some(value)
                    || (index > 0 && values[index - 1] >= *value) { return Err(invalid()); }
            }
        }
        if self.requests.len() > 1000 { return Err(invalid()); }
        for (id, record) in &self.requests {
            let q: PersistentRequest = serde_json::from_str(&record.request).map_err(|_| invalid())?;
            if !uuid(id) || q.request_id != *id || q.protocol_version != 1
                || !matches!(q.op.as_str(), "rules.replace" | "config.set")
                || !q.args.is_object() || q.expected_generation.is_none()
                || record.request.len() > MAX_REQUEST { return Err(invalid()); }
            let expected = q.expected_generation.ok_or_else(invalid)?;
            let saved = expected.checked_add(1).ok_or_else(invalid)?;
            if saved > self.generation || record.response != success(id, saved, json!({"operationState":"succeeded"})) {
                return Err(invalid());
            }
        }
        Ok(())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct PersistentRequest {
    protocol_version: u32, request_id: String, op: String, args: Value,
    expected_generation: Option<u64>,
}

fn success(id: &str, generation: u64, data: Value) -> Value {
    json!({"protocolVersion":1,"requestId":id,"ok":true,"referenceOnly":true,
        "implementationStage":"native-persistence-reference","productionReady":false,
        "savedGeneration":generation,"appliedGeneration":null,"applyState":"persisted",
        "namespaceCoverage":{"required":0,"verified":0,"unknown":0,"scope":"none"},
        "restartRequired":false,"data":data})
}

fn failure(id: Option<&str>, code: &str, generation: Option<u64>) -> (Value, i32) {
    let mut value = error(id, code);
    value["referenceOnly"] = json!(true);
    value["implementationStage"] = json!("native-persistence-reference");
    value["savedGeneration"] = json!(generation);
    value["applyState"] = json!(if code == "RECOVERY_REQUIRED" { "recovery_required" }
        else if generation.is_some() { "persisted" } else { "failed" });
    (value, if code == "IO_FAILED" {12} else if matches!(code, "INVALID_REQUEST" | "PROTOCOL_UNSUPPORTED" | "LIMIT_EXCEEDED") {11} else {10})
}

// Own the descriptor and the acquiring process identity. A fork child shares the
// open-file-description lock, but must not unlock its parent's live transaction.
pub(crate) struct OwnedLock { file: File, creator_pid: i32 }
#[cfg(any(target_os = "linux", target_os = "android"))]
#[allow(unsafe_code)]
fn lock_operation(file: &File, operation: i32) -> io::Result<()> {
    use std::os::fd::AsRawFd;
    unsafe extern "C" { fn flock(fd: std::os::raw::c_int, operation: std::os::raw::c_int) -> std::os::raw::c_int; }
    // Bound EINTR handling, especially during Drop; never spin indefinitely.
    for attempt in 0..16 {
        // SAFETY: File owns a live fd; callers supply only EX|NB (2|4) or UN (8).
        if unsafe { flock(file.as_raw_fd(), operation) } == 0 { return Ok(()); }
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted || attempt == 15 { return Err(error); }
    }
    unreachable!()
}
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn lock_operation(_: &File, _: i32) -> io::Result<()> { Err(io::Error::new(io::ErrorKind::Unsupported, "backend")) }
#[cfg(any(target_os = "linux", target_os = "android"))]
#[allow(unsafe_code)]
fn process_id() -> i32 {
    unsafe extern "C" { fn getpid() -> std::os::raw::c_int; }
    // SAFETY: getpid takes no pointers, allocates nothing, and is fork-safe.
    unsafe { getpid() }
}
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn process_id() -> i32 { 0 }
impl OwnedLock {
    pub(crate) fn acquire(file: File) -> io::Result<Self> {
        lock_operation(&file, 2 | 4)?;
        Ok(Self { file, creator_pid: process_id() })
    }
    // Also exercised in a fork child without running Rust's general drop glue.
    pub(crate) fn release_owner_lock(&self) {
        if process_id() == self.creator_pid {
            // Best effort, bounded and non-panicking. Drop has no error channel;
            // File still closes if UN fails, but inherited fds may retain a lock.
            let _ = lock_operation(&self.file, 8);
        }
    }
}
impl Drop for OwnedLock {
    fn drop(&mut self) { self.release_owner_lock(); }
}

pub struct HostStore { root: PathBuf }
impl HostStore {
    pub fn new(root: &Path) -> Self { Self { root: root.to_owned() } }
    fn load(&self) -> io::Result<State> {
        let file = match File::open(self.root.join("state.json")) {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(State::default()),
            Err(e) => return Err(e),
        };
        let mut bytes = Vec::new();
        file.take(MAX_STATE + 1).read_to_end(&mut bytes)?;
        if bytes.len() as u64 > MAX_STATE { return Err(invalid()); }
        let value: Value = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
        if value.get("config").and_then(|c| c.get("rewardAllowed")).is_none() { return Err(invalid()); }
        let state: State = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
        state.validate()?;
        Ok(state)
    }
    fn save(&self, state: &State, hook: impl Fn(&str) -> io::Result<()>) -> Result<(), &'static str> {
        state.validate().map_err(|_| "IO_FAILED")?;
        let bytes = serde_json::to_vec(state).map_err(|_| "IO_FAILED")?;
        if bytes.len() as u64 > MAX_STATE { return Err("IO_FAILED"); }
        let temp = self.root.join("state.next");
        // Single writer lock makes a stale reference-owned temporary file safe to replace.
        let result = (|| {
            let mut file = OpenOptions::new().write(true).create(true).truncate(true).open(&temp)?;
            file.write_all(&bytes)?;
            file.sync_all()?;
            hook("before_rename")?;
            fs::rename(&temp, self.root.join("state.json"))?;
            Ok::<_, io::Error>(())
        })();
        if result.is_err() { let _ = fs::remove_file(temp); }
        result.map_err(|_| "IO_FAILED")?;
        // Rename has committed the visible state. A directory durability error is uncertain,
        // never advertise the old generation or invite a fresh-id retry.
        hook("after_rename").and_then(|_| File::open(&self.root)?.sync_all())
            .map_err(|_| "RECOVERY_REQUIRED")
    }
    pub fn handle(&self, raw: &[u8]) -> (Value, i32) { self.handle_with_commit_hook(raw, |_| Ok(())) }
    /// Host-library failure injection, never exposed through CLI or Android args.
    pub fn handle_with_commit_hook(&self, raw: &[u8], hook: impl Fn(&str) -> io::Result<()>) -> (Value, i32) {
        if raw.len() > MAX_REQUEST { return failure(None, "LIMIT_EXCEEDED", None); }
        let q: PersistentRequest = match serde_json::from_slice(raw) {
            Ok(q) => q, Err(_) => return failure(None, "INVALID_REQUEST", None),
        };
        if !uuid(&q.request_id) || !q.args.is_object() { return failure(None, "INVALID_REQUEST", None); }
        if q.protocol_version != 1 { return failure(Some(&q.request_id), "PROTOCOL_UNSUPPORTED", None); }
        let lock = match (|| { fs::create_dir_all(&self.root)?;
            let lock = OpenOptions::new().read(true).write(true).create(true).truncate(false).open(self.root.join("writer.lock"))?;
            OwnedLock::acquire(lock) })() {
            Ok(lock) => lock,
            Err(e) => return failure(Some(&q.request_id), if e.kind() == io::ErrorKind::WouldBlock {"BUSY"} else {"IO_FAILED"}, None),
        };
        let _guard = lock;
        let state = match self.load() { Ok(s) => s, Err(_) => return failure(Some(&q.request_id), "IO_FAILED", None) };
        // Canonical typed request spelling: key order/whitespace do not affect idempotency.
        let canonical = json!({"protocolVersion":q.protocol_version,"requestId":q.request_id,
            "op":q.op,"args":q.args,"expectedGeneration":q.expected_generation}).to_string();
        if let Some(record) = state.requests.get(&q.request_id) {
            return if record.request == canonical { (record.response.clone(), 0) }
                else { failure(Some(&q.request_id), "REQUEST_ID_REUSED", Some(state.generation)) };
        }
        let mut new = state.clone();
        let write = matches!(q.op.as_str(), "rules.replace" | "config.set");
        if write {
            if q.expected_generation.is_none() { return failure(Some(&q.request_id), "INVALID_REQUEST", Some(state.generation)); }
            if q.expected_generation != Some(state.generation) { return failure(Some(&q.request_id), "GENERATION_CONFLICT", Some(state.generation)); }
            if state.requests.len() >= 1000 { return failure(Some(&q.request_id), "BUSY", Some(state.generation)); }
        }
        let data = match dispatch(&q, &mut new) {
            Ok(data) => data,
            Err(code) => return failure(Some(&q.request_id), code, Some(state.generation)),
        };
        if write {
            new.generation = match state.generation.checked_add(1) { Some(g) => g, None => return failure(Some(&q.request_id), "IO_FAILED", Some(state.generation)) };
        }
        let response = success(&q.request_id, new.generation, data);
        if write {
            new.requests.insert(q.request_id.clone(), Record { request: canonical, response: response.clone() });
            if let Err(code) = self.save(&new, hook) {
                return failure(Some(&q.request_id), code, None);
            }
        }
        (response, 0)
    }
}

fn dispatch(q: &PersistentRequest, state: &mut State) -> Result<Value, &'static str> {
    let args = q.args.as_object().ok_or("INVALID_REQUEST")?;
    match q.op.as_str() {
        "capabilities" | "status" | "config.get" if !args.is_empty() => Err("INVALID_REQUEST"),
        "capabilities" => Ok(json!({"operations":["capabilities","status","rules.replace","rules.list","config.get","config.set","requests.get"],
            "mount":false,"network":false,"scheduler":false,"persistence":true,"writerLock":"flock",
            "requestRetention":"successful writes only; no eviction; capacity1000","pagination":true})),
        "status" => Ok(json!({"enabled":false,"effectiveCount":state.rules().map_err(|_| "IO_FAILED")?.effective().len()})),
        "config.get" => Ok(json!({"rewardAllowed":state.config.reward_allowed,"enabled":false})),
        "config.set" => {
            if args.len() != 1 || !args.contains_key("rewardAllowed") { return Err("BACKEND_UNSUPPORTED"); }
            state.config.reward_allowed = Some(args["rewardAllowed"].as_bool().ok_or("INVALID_REQUEST")?);
            Ok(json!({"operationState":"succeeded"}))
        },
        "rules.replace" => {
            if args.len() != 2 || !args.contains_key("kind") || !args.contains_key("domains") { return Err("INVALID_REQUEST"); }
            let kind = args["kind"].as_str().ok_or("INVALID_REQUEST")?;
            let values = args["domains"].as_array().ok_or("INVALID_REQUEST")?;
            if values.len() > 5000 { return Err("LIMIT_EXCEEDED"); }
            let mut domains = values.iter().map(|v| normalize_domain(v.as_str().ok_or("INVALID_REQUEST")?).map_err(|_| "SOURCE_INVALID"))
                .collect::<Result<Vec<_>, _>>()?;
            domains.sort(); domains.dedup();
            *match kind { "custom" => &mut state.policy.custom, "allow" => &mut state.policy.allow,
                "reward" => &mut state.policy.reward, _ => return Err("INVALID_REQUEST") } = domains;
            Ok(json!({"operationState":"succeeded"}))
        },
        "rules.list" => {
            if args.keys().any(|k| !matches!(k.as_str(), "kind" | "limit" | "cursor")) { return Err("INVALID_REQUEST"); }
            let kind = match args.get("kind") {None => "effective", Some(v) => v.as_str().ok_or("INVALID_REQUEST")?};
            let values = match kind {"custom" => state.policy.custom.clone(), "allow" => state.policy.allow.clone(),
                "reward" => state.policy.reward.clone(), "source" => state.source.clone(),
                "effective" => state.rules().map_err(|_| "IO_FAILED")?.effective().into_iter().collect(), _ => return Err("INVALID_REQUEST")};
            let limit = match args.get("limit") {None => 200, Some(v) => v.as_u64().ok_or("INVALID_REQUEST")?};
            if !(1..=200).contains(&limit) { return Err("LIMIT_EXCEEDED"); }
            let mut offset = 0usize;
            if let Some(cursor) = args.get("cursor") {
                let parts: Vec<_> = cursor.as_str().ok_or("INVALID_REQUEST")?.split(':').collect();
                if parts.len() != 3 || parts[1] != kind { return Err("INVALID_REQUEST"); }
                if parts[0].parse::<u64>().map_err(|_| "INVALID_REQUEST")? != state.generation { return Err("CURSOR_STALE"); }
                offset = parts[2].parse().map_err(|_| "INVALID_REQUEST")?;
            }
            if offset > values.len() { return Err("INVALID_REQUEST"); }
            let end = offset.saturating_add(limit as usize).min(values.len());
            Ok(json!({"items":&values[offset..end],"cursor":if end < values.len() {Some(format!("{}:{kind}:{end}",state.generation))} else {None}}))
        },
        "requests.get" => {
            if args.len() != 1 { return Err("INVALID_REQUEST"); }
            let id = args.get("requestId").and_then(Value::as_str).ok_or("INVALID_REQUEST")?;
            state.requests.get(id).map(|r| r.response.clone()).ok_or("REQUEST_EXPIRED")
        },
        _ => Err("BACKEND_UNSUPPORTED"),
    }
}
