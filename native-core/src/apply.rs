//! Durable library transaction harness, not a production mount implementation.
//! Backend implementations are injected by host integration tests; no fake/backend CLI exists.
use std::{cell::RefCell, collections::{BTreeMap, BTreeSet}, fs::{self, File, OpenOptions}, io::{Read, Write}, path::{Path, PathBuf}};
use serde::{Deserialize, Serialize};
use crate::{minimal_policy::MinimalPolicy, store::try_lock};
pub type Result<T> = std::result::Result<T, &'static str>;
const LIMIT: u64 = 8 * 1024 * 1024;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct MountView {
    pub owner: Option<String>, pub generation: Option<u64>, pub inode: u64,
    pub mount_id: u64, pub parent_mount_id: u64,
}
/// A production implementation must fix paths/namespaces internally and verify baseline ownership.
pub trait MountBackend {
    fn namespaces(&self) -> Result<Vec<String>>;
    fn inspect(&self, namespace: &str) -> Result<MountView>;
    fn apply(&mut self, namespace: &str, file: &Path, generation: u64, owner: &str) -> Result<()>;
    fn verify(&self, namespace: &str, file: &Path, generation: u64, owner: &str) -> Result<bool>;
    /// Restore exactly the previous layer. Never remove an unrelated top layer.
    fn restore(&mut self, namespace: &str, previous: &MountView, owner: &str) -> Result<()>;
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Operation { pub id: String, pub generation: u64, pub state: String }
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct ApplyJournal {
    id: String, generation: u64, disable: bool, before: BTreeMap<String, MountView>,
    baseline: BTreeMap<String, MountView>, policy: MinimalPolicy, required: Vec<String>,
    previous_saved: Option<u64>,
}
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Disk {
    version: u32, next: u64, saved: Option<u64>, applied: Option<u64>,
    policy: MinimalPolicy, baseline: BTreeMap<String, MountView>,
    operations: BTreeMap<String, Operation>, journal: Option<ApplyJournal>,
    verified: Vec<String>,
}
#[derive(Debug, PartialEq, Eq)]
pub struct ApplyStatus {
    pub saved_generation: Option<u64>, pub applied_generation: Option<u64>,
    pub apply_state: &'static str, pub required: usize, pub verified: usize,
    pub scope: &'static str, pub production_ready: bool, pub cache_effect_unknown: bool,
}
pub struct ApplyStore { root: PathBuf, owner: String, recovered: RefCell<Option<Vec<u8>>> }
fn valid_id(id: &str) -> bool { !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') }
impl ApplyStore {
    /// Own a separate host-test directory, never the t38 state root or a system path.
    pub fn new(root: &Path, owner: &str) -> Result<Self> {
        if !valid_id(owner) {return Err("INVALID_REQUEST");}
        Ok(Self {root: root.to_owned(), owner: owner.to_owned(), recovered: RefCell::new(None)})
    }
    fn lock(&self) -> Result<File> {
        fs::create_dir_all(&self.root).map_err(|_| "IO_FAILED")?;
        let f = OpenOptions::new().read(true).write(true).create(true).truncate(false)
            .open(self.root.join("apply.lock")).map_err(|_| "IO_FAILED")?;
        try_lock(&f).map_err(|e| if e.kind() == std::io::ErrorKind::WouldBlock {"BUSY"} else {"IO_FAILED"})?;
        Ok(f)
    }
    fn load(&self) -> Result<Disk> {
        let f = match File::open(self.root.join("apply.json")) {
            Ok(f) => f, Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Disk {version:1,..Disk::default()}),
            Err(_) => return Err("IO_FAILED"),
        };
        let mut bytes=Vec::new(); f.take(LIMIT+1).read_to_end(&mut bytes).map_err(|_| "IO_FAILED")?;
        if bytes.len() as u64 > LIMIT {return Err("IO_FAILED");}
        let d:Disk=serde_json::from_slice(&bytes).map_err(|_| "IO_FAILED")?;
        if d.version != 1 || d.operations.len()>1000 || d.saved.is_some_and(|g| g>d.next)
            || d.applied.is_some_and(|g| g>d.next) {return Err("IO_FAILED");}
        d.policy.validate().map_err(|_| "IO_FAILED")?;
        if let Some(j)=&d.journal {
            if !valid_id(&j.id) || j.generation != d.next || j.before.len()!=j.required.len()
                || j.required.iter().any(|n| !j.before.contains_key(n)) {return Err("IO_FAILED");}
            j.policy.validate().map_err(|_| "IO_FAILED")?;
        }
        Ok(d)
    }
    fn save(&self, d:&Disk, stage:&str, hook:&impl Fn(&str)->Result<()>) -> Result<()> {
        let bytes=serde_json::to_vec(d).map_err(|_| "IO_FAILED")?;
        if bytes.len() as u64>LIMIT {return Err("LIMIT_EXCEEDED");}
        let temp=self.root.join("apply.next");
        let mut f=OpenOptions::new().create(true).truncate(true).write(true).open(&temp).map_err(|_| "IO_FAILED")?;
        f.write_all(&bytes).and_then(|_| f.sync_all()).map_err(|_| "IO_FAILED")?;
        hook(&format!("{stage}:file_sync"))?;
        fs::rename(&temp,self.root.join("apply.json")).map_err(|_| "IO_FAILED")?;
        hook(&format!("{stage}:rename"))?;
        File::open(&self.root).and_then(|f| f.sync_all()).map_err(|_| "RECOVERY_REQUIRED")?;
        hook(&format!("{stage}:dir_sync"))
    }
    pub fn status(&self)->Result<ApplyStatus> {
        let _lock=self.lock()?; let d=self.load()?;
        let pending=d.journal.is_some() || (!d.operations.is_empty() && !self.is_recovered(&d)?);
        Ok(ApplyStatus {saved_generation:d.saved,applied_generation:if pending{None}else{d.applied},
            apply_state:if pending{"recovery_required"}else if d.applied.is_some(){"applied"}else{"disabled"},
            required:d.baseline.len(),verified:if pending{0}else{d.verified.len()},
            scope:"injected-backend-only",production_ready:false,cache_effect_unknown:true})
    }
    pub fn operation(&self,id:&str)->Result<Option<Operation>> {
        let _l=self.lock()?;let d=self.load()?;let mut op=d.operations.get(id).cloned();
        if !self.is_recovered(&d)? {if let Some(o)=&mut op {if o.state=="succeeded"{o.state="recovery_required".into();}}}
        Ok(op)
    }
    fn is_recovered(&self,d:&Disk)->Result<bool>{Ok(self.recovered.borrow().as_ref()==Some(&serde_json::to_vec(d).map_err(|_|"IO_FAILED")?))}
    fn verify_terminal(&self,d:&Disk,backend:&impl MountBackend,hook:&impl Fn(&str)->Result<()>)->Result<()> {
        let actual=backend.namespaces()?.into_iter().collect::<BTreeSet<_>>();
        if !d.baseline.is_empty() && actual!=d.baseline.keys().cloned().collect(){return Err("MOUNT_CONFLICT");}
        for (ns,baseline) in &d.baseline {
            let valid=if let Some(g)=d.applied {backend.verify(ns,&self.hosts_path(g),g,&self.owner)?}
                else{backend.inspect(ns)?==*baseline};
            if !valid{return Err("RECOVERY_REQUIRED");} hook("recovery:verified")?;
        }
        File::open(&self.root).and_then(|f|f.sync_all()).map_err(|_|"RECOVERY_REQUIRED")?;
        hook("recovery:dir_sync")?;
        *self.recovered.borrow_mut()=Some(serde_json::to_vec(d).map_err(|_|"IO_FAILED")?);Ok(())
    }
    pub fn policy(&self)->Result<MinimalPolicy>{let _l=self.lock()?;Ok(self.load()?.policy)}
    pub fn hosts_path(&self,g:u64)->PathBuf {self.root.join("generations").join(g.to_string()).join("hosts")}
    pub fn apply(&self,id:&str,expected:Option<u64>,policy:&MinimalPolicy,backend:&mut impl MountBackend,
                 hook:impl Fn(&str)->Result<()>)->Result<Operation>{self.run(id,expected,policy,false,backend,hook)}
    pub fn disable(&self,id:&str,expected:Option<u64>,backend:&mut impl MountBackend,
                   hook:impl Fn(&str)->Result<()>)->Result<Operation>{
        self.run(id,expected,&MinimalPolicy::default(),true,backend,hook)
    }
    fn run(&self,id:&str,expected:Option<u64>,policy:&MinimalPolicy,disable:bool,backend:&mut impl MountBackend,
           hook:impl Fn(&str)->Result<()>)->Result<Operation> {
        if !valid_id(id){return Err("INVALID_REQUEST");} policy.validate()?;
        let _lock=self.lock()?; let mut d=self.load()?;
        // Operation lookup is read-only; caller never restarts an ambiguous request.
        if d.operations.contains_key(id){return Err("REQUEST_ID_REUSED");}
        if d.journal.is_some(){return Err("RECOVERY_REQUIRED");}
        *self.recovered.borrow_mut()=None;
        if expected!=d.saved{return Err("GENERATION_CONFLICT");}
        if d.operations.len()>=1000{return Err("LIMIT_EXCEEDED");}
        let required=backend.namespaces()?;
        if required.is_empty() || required.len()>32 || required.iter().collect::<BTreeSet<_>>().len()!=required.len(){return Err("BACKEND_UNSUPPORTED");}
        if !d.baseline.is_empty() && required.iter().cloned().collect::<BTreeSet<_>>()!=d.baseline.keys().cloned().collect(){return Err("MOUNT_CONFLICT");}
        let mut before=BTreeMap::new();
        for ns in &required {let view=backend.inspect(ns)?;
            if view.owner.as_deref().is_some_and(|owner| owner!=self.owner){return Err("MOUNT_CONFLICT");}
            before.insert(ns.clone(),view);
        }
        self.verify_terminal(&d,backend,&hook)?;
        *self.recovered.borrow_mut()=None;
        if d.baseline.is_empty(){d.baseline=before.clone();}
        if disable && required.iter().any(|n| !d.baseline.contains_key(n)){return Err("MOUNT_CONFLICT");}
        d.next=d.next.checked_add(1).ok_or("LIMIT_EXCEEDED")?;
        let j=ApplyJournal {id:id.into(),generation:d.next,disable,before,baseline:d.baseline.clone(),
            policy:if disable{d.policy.clone()}else{policy.clone()},required,previous_saved:d.saved};
        d.journal=Some(j.clone());
        d.operations.insert(id.into(),Operation{id:id.into(),generation:j.generation,state:"recovering".into()});
        // Durable intent reserves a never-reused generation before creating immutable files.
        self.save(&d,"intent",&hook)?;
        if !disable {
            let generations=self.root.join("generations");fs::create_dir_all(&generations).map_err(|_| "IO_FAILED")?;
            let dir=generations.join(j.generation.to_string());fs::create_dir(&dir).map_err(|_| "RECOVERY_REQUIRED")?;
            let mut file=OpenOptions::new().write(true).create_new(true).open(dir.join("hosts")).map_err(|_| "IO_FAILED")?;
            file.write_all(policy.compiled()?.hosts().as_bytes()).and_then(|_| file.sync_all()).map_err(|_| "IO_FAILED")?;
            hook("generation:file_sync")?;
            File::open(&dir).and_then(|f|f.sync_all()).and_then(|_|File::open(&generations)?.sync_all())
                .and_then(|_|File::open(&self.root)?.sync_all()).map_err(|_| "IO_FAILED")?;
            hook("generation:dir_sync")?;
        }
        d.saved=Some(j.generation);self.save(&d,"prepared",&hook)?;
        for ns in &j.required {
            let changed=if disable{backend.restore(ns,j.baseline.get(ns).ok_or("MOUNT_CONFLICT")?,&self.owner)}
                else{backend.apply(ns,&self.hosts_path(j.generation),j.generation,&self.owner)};
            if changed.is_err(){return self.rollback(&mut d,backend,&hook).and(Err("APPLY_FAILED"));}
            hook("namespace:switched")?;
            let valid=if disable{backend.inspect(ns)?==j.baseline[ns]}
                else{backend.verify(ns,&self.hosts_path(j.generation),j.generation,&self.owner)?};
            if !valid{return self.rollback(&mut d,backend,&hook).and(Err("APPLY_FAILED"));}
            hook("namespace:verified")?;
        }
        d.policy=j.policy.clone();d.applied=if disable{None}else{Some(j.generation)};
        d.verified=if disable{vec![]}else{j.required.clone()};d.journal=None;
        let op=Operation{id:id.into(),generation:j.generation,state:"succeeded".into()};
        d.operations.insert(id.into(),op.clone());self.save(&d,"committed",&hook)?;
        self.verify_terminal(&d,backend,&hook)?;Ok(op)
    }
    fn rollback(&self,d:&mut Disk,backend:&mut impl MountBackend,hook:&impl Fn(&str)->Result<()>)->Result<()> {
        let j=d.journal.clone().ok_or("RECOVERY_REQUIRED")?;
        for (ns,old) in &j.before {
            backend.restore(ns,old,&self.owner).map_err(|_| "RECOVERY_REQUIRED")?;
            if backend.inspect(ns)?!=*old{return Err("RECOVERY_REQUIRED");} hook("rollback:verified")?;
        }
        // Previous applied generation stays authoritative after restoring the previous views.
        d.saved=j.previous_saved;
        d.operations.insert(j.id.clone(),Operation{id:j.id,generation:j.generation,state:"rolled_back".into()});
        d.journal=None;self.save(d,"rolled_back",hook)
    }
    pub fn recover(&self,backend:&mut impl MountBackend,hook:impl Fn(&str)->Result<()>)->Result<()> {
        let _lock=self.lock()?;let mut d=self.load()?;
        *self.recovered.borrow_mut()=None;
        if d.journal.is_some(){self.rollback(&mut d,backend,&hook)?;}
        self.verify_terminal(&d,backend,&hook)
    }
}
