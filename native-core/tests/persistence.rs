use hosts_core::store::HostStore;
use serde_json::{json, Value};
use std::{fs, io::{self, Write}, path::PathBuf, process::{Command, Stdio}, sync::atomic::{AtomicU64, Ordering}};
static NEXT: AtomicU64 = AtomicU64::new(0);
struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!("hosts-core-{}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::SeqCst)));
        fs::create_dir(&path).unwrap(); Self(path)
    }
    fn store(&self) -> HostStore { HostStore::new(&self.0) }
}
impl Drop for Temp { fn drop(&mut self) { fs::remove_dir_all(&self.0).unwrap(); } }
fn q(id: u64, op: &str, args: Value, generation: Option<u64>) -> Vec<u8> {
    let mut v = json!({"protocolVersion":1,"requestId":format!("12345678-1234-1234-1234-{id:012x}"),"op":op,"args":args});
    if let Some(g) = generation {v["expectedGeneration"] = json!(g);}
    v.to_string().into_bytes()
}
fn replace(id: u64, kind: &str, values: Value, g: u64) -> Vec<u8> { q(id,"rules.replace",json!({"kind":kind,"domains":values}),Some(g)) }
fn expect_code(response: &(Value,i32), code:i32, label:&str) {
    assert_eq!(response.1,code,"{label}: full synthetic response={response:?}");
}
#[test]
fn reopen_idempotency_conflict_and_formula() {
    let t = Temp::new();
    let first = replace(1,"custom",json!(["ADS.test.","child.ads.test","reward.test"]),0);
    let first_response = t.store().handle(&first);expect_code(&first_response,0,"first custom");
    let (result, _) = first_response;
    assert_eq!(result["appliedGeneration"],Value::Null);
    assert_eq!(t.store().handle(&first).0,result);
    assert_eq!(t.store().handle(&replace(1,"custom",json!([]),0)).0["error"]["code"],"REQUEST_ID_REUSED");
    let conflict=t.store().handle(&replace(2,"allow",json!(["ads.test"]),0));
    assert_eq!(conflict.0["error"]["code"],"GENERATION_CONFLICT", "conflict response={:?}",conflict);
    let after_conflict=t.store().handle(&q(20,"status",json!({}),None));
    // Diagnostics contain only synthetic rules and this test's own status, never a user snapshot.
    let allow=t.store().handle(&replace(3,"allow",json!(["ads.test"]),1));
    assert_eq!(allow.1,0,"allow response={:?}; first={:?}; conflict={:?}; reopened_status={:?}; root={:?}; pid={}",
        allow,result,conflict,after_conflict,t.0,std::process::id());
    let reward=t.store().handle(&replace(4,"reward",json!(["reward.test"]),2));
    assert_eq!(reward.1,0,"reward response={:?}; preceding_allow={:?}",reward,allow);
    let config=t.store().handle(&q(5,"config.set",json!({"rewardAllowed":true}),Some(3)));
    assert_eq!(config.1,0,"config response={:?}; preceding_reward={:?}",config,reward);
    let (list, code) = t.store().handle(&q(6,"rules.list",json!({}),None));
    assert_eq!(code,0,"list response={list}"); assert_eq!(list["data"]["items"],json!(["child.ads.test"]));
    assert_eq!(t.store().handle(&q(7,"requests.get",json!({"requestId":"12345678-1234-1234-1234-000000000001"}),None)).0["data"],result);
    assert_eq!(t.store().handle(&q(8,"config.get",json!({}),None)).0["data"]["rewardAllowed"],true);
}
#[test]
fn writer_lock_and_before_rename_failure_preserve_snapshot() {
    let t = Temp::new();expect_code(&t.store().handle(&replace(1,"custom",json!(["a.test"]),0)),0,"writer fixture setup");
    let old = fs::read(t.0.join("state.json")).unwrap();
    let request = replace(2,"custom",json!(["b.test"]),1);
    let (result,code) = t.store().handle_with_commit_hook(&request, |stage| {
        assert_eq!(stage,"before_rename");
        // Re-entry opens another fd: nonblocking flock returns BUSY rather than deadlock.
        let nested=t.store().handle(&request);
        assert_eq!(nested.0["error"]["code"],"BUSY","nested lock response={nested:?}");
        Err(io::Error::other("injected"))
    });
    assert_eq!(code,12,"commit fault response={result}; root={:?}; pid={}",t.0,std::process::id());
    assert_eq!(result["error"]["code"],"IO_FAILED","commit fault response={result}");
    assert_eq!(fs::read(t.0.join("state.json")).unwrap(),old);
    assert!(!t.0.join("state.next").exists());
}
#[test]
fn post_rename_uncertainty_is_recoverable_by_original_id() {
    let t = Temp::new(); let request = replace(1,"custom",json!(["a.test"]),0);
    let (r,code) = t.store().handle_with_commit_hook(&request, |stage| {
        if stage == "after_rename" {Err(io::Error::other("injected directory fsync failure"))} else {Ok(())}
    });
    assert_ne!(code,0,"post-rename fault response={r}"); assert_eq!(r["error"]["code"],"RECOVERY_REQUIRED","post-rename response={r}");
    let (replayed,code) = t.store().handle(&request);
    assert_eq!(code,0,"replay response={replayed}"); assert_eq!(replayed["savedGeneration"],1);
}
#[test]
fn simultaneous_writers_do_not_lose_updates() {
    let t = Temp::new(); let barrier = std::sync::Arc::new(std::sync::Barrier::new(3));
    let mut threads = Vec::new();
    for id in [1,2] {let b = barrier.clone(); let root = t.0.clone(); threads.push(std::thread::spawn(move || {
        b.wait(); HostStore::new(&root).handle(&replace(id,"custom",json!(["a.test"]),0))
    }));}
    barrier.wait(); let results:Vec<_> = threads.into_iter().map(|x| x.join().unwrap()).collect();
    assert_eq!(results.iter().filter(|(_,c)| *c==0).count(),1,"writer responses={results:?}");
    assert!(results.iter().filter(|(_,c)| *c!=0).all(|(v,_)| ["BUSY","GENERATION_CONFLICT"].contains(&v["error"]["code"].as_str().unwrap())));
    assert_eq!(t.store().handle(&q(3,"status",json!({}),None)).0["savedGeneration"],1);
}
#[test]
fn bad_states_cli_and_bad_types_never_panic_or_overwrite() {
    let t = Temp::new();expect_code(&t.store().handle(&replace(1,"custom",json!(["a.test"]),0)),0,"bad-state fixture setup");
    let valid:Value=serde_json::from_slice(&fs::read(t.0.join("state.json")).unwrap()).unwrap();
    let mut cases=vec![b"[]".to_vec(),b"{}".to_vec(),b"{".to_vec(),vec![255]];
    for (field,value) in [("generation",json!(true)),("generation",json!(-1)),("source",json!({})),("policy",json!([])),("config",json!({})),("requests",json!([]))] {
        let mut v=valid.clone(); v[field]=value; cases.push(v.to_string().into_bytes());
    }
    for bytes in cases {
        fs::write(t.0.join("state.json"),&bytes).unwrap();
        let mut child=Command::new(env!("CARGO_BIN_EXE_corectl")).args(["host-rpc","--state-dir"]).arg(&t.0)
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().unwrap();
        child.stdin.take().unwrap().write_all(&q(2,"status",json!({}),None)).unwrap();
        let out=child.wait_with_output().unwrap(); assert_eq!(out.status.code(),Some(12),"CLI response={}; stderr={}",String::from_utf8_lossy(&out.stdout),String::from_utf8_lossy(&out.stderr)); assert!(out.stderr.is_empty());
        assert_eq!(out.stdout.iter().filter(|x| **x==b'\n').count(),1);
        assert_eq!(serde_json::from_slice::<Value>(&out.stdout).unwrap()["error"]["code"],"IO_FAILED");
        assert_eq!(fs::read(t.0.join("state.json")).unwrap(),bytes);
    }
    fs::write(t.0.join("state.json"),valid.to_string()).unwrap();
    for args in [json!({"kind":[],"domains":[]}),json!({"kind":"custom","domains":true}),json!({"kind":"custom","domains":[{}]})] {
        assert_ne!(t.store().handle(&q(2,"rules.replace",args,Some(1))).1,0);
    }
}
#[test]
fn pagination_and_cursor_generation() {
    let t=Temp::new();expect_code(&t.store().handle(&replace(1,"custom",json!(["a.test","b.test"]),0)),0,"pagination setup");
    let page_response=t.store().handle(&q(2,"rules.list",json!({"limit":1}),None));expect_code(&page_response,0,"pagination read");let (page,_)=page_response;
    let cursor=page["data"]["cursor"].clone(); assert_eq!(page["data"]["items"],json!(["a.test"]));
    assert_eq!(t.store().handle(&q(3,"rules.list",json!({"cursor":cursor}),None)).0["data"]["items"],json!(["b.test"]));
    expect_code(&t.store().handle(&q(4,"config.set",json!({"rewardAllowed":false}),Some(1))),0,"pagination config");
    assert_eq!(t.store().handle(&q(5,"rules.list",json!({"cursor":cursor}),None)).0["error"]["code"],"CURSOR_STALE");
}
