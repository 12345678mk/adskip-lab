use hosts_core::{apply::{ApplyStore,MountBackend,MountView,Result},minimal_policy::MinimalPolicy};
use std::{collections::BTreeMap,fs,path::{Path,PathBuf},sync::atomic::{AtomicU64,Ordering}};
#[cfg(unix)]use std::os::unix::fs::MetadataExt;
static NEXT:AtomicU64=AtomicU64::new(0);
struct Temp(PathBuf);impl Temp{fn new()->Self{let p=std::env::temp_dir().join(format!("apply-{}-{}",std::process::id(),NEXT.fetch_add(1,Ordering::SeqCst)));fs::create_dir(&p).unwrap();Self(p)}fn store(&self)->ApplyStore{ApplyStore::new(&self.0,"test-owner").unwrap()}}
impl Drop for Temp{fn drop(&mut self){fs::remove_dir_all(&self.0).unwrap();}}
#[derive(Clone)]struct FakeMount{views:BTreeMap<String,MountView>,fail:Option<String>}
impl FakeMount{fn new()->Self{Self{views:["global","probe"].iter().map(|n|(n.to_string(),MountView{owner:None,generation:None,inode:1,mount_id:1,parent_mount_id:0})).collect(),fail:None}}}
impl MountBackend for FakeMount{
 fn namespaces(&self)->Result<Vec<String>>{Ok(self.views.keys().cloned().collect())}
 fn inspect(&self,n:&str)->Result<MountView>{self.views.get(n).cloned().ok_or("BACKEND_UNSUPPORTED")}
 fn apply(&mut self,n:&str,p:&Path,g:u64,o:&str)->Result<()>{
  if self.fail.as_deref()==Some(n){return Err("APPLY_FAILED");}
  let old=self.inspect(n)?;if old.owner.as_deref().is_some_and(|x|x!=o){return Err("MOUNT_CONFLICT");}
  let inode=fs::metadata(p).map_err(|_|"IO_FAILED")?.ino();
  self.views.insert(n.into(),MountView{owner:Some(o.into()),generation:Some(g),inode,mount_id:g+10,parent_mount_id:1});Ok(())
 }
 fn verify(&self,n:&str,p:&Path,g:u64,o:&str)->Result<bool>{let v=self.inspect(n)?;Ok(v.owner.as_deref()==Some(o)&&v.generation==Some(g)&&v.inode==fs::metadata(p).map_err(|_|"IO_FAILED")?.ino())}
 fn restore(&mut self,n:&str,old:&MountView,o:&str)->Result<()>{if self.inspect(n)?.owner.as_deref().is_some_and(|x|x!=o){return Err("MOUNT_CONFLICT");}self.views.insert(n.into(),old.clone());Ok(())}
}
fn policy()->MinimalPolicy{let mut p=MinimalPolicy::default();p.replace("confirmed",&["ads.test".into()],0).unwrap();p}
#[test]fn immutable_inode_status_operation_and_disable(){
 let t=Temp::new();let mut b=FakeMount::new();let baseline=b.views.clone();
 let store=t.store();store.apply("one",None,&policy(),&mut b,|_|Ok(())).unwrap();
 let s=store.status().unwrap();assert_eq!(s.saved_generation,Some(1));assert_eq!(s.applied_generation,Some(1));assert!(!s.production_ready);
 assert_eq!(store.operation("one").unwrap().unwrap().state,"succeeded");
 let old=b.views["global"].inode;fs::write(t.0.join("pointer.next"),"2").unwrap();fs::rename(t.0.join("pointer.next"),t.0.join("pointer")).unwrap();assert_eq!(b.views["global"].inode,old);
 t.store().apply("two",Some(1),&MinimalPolicy::default(),&mut b,|_|Ok(())).unwrap();assert_ne!(b.views["global"].inode,old);
 t.store().disable("off",Some(2),&mut b,|_|Ok(())).unwrap();assert_eq!(b.views,baseline);assert_eq!(t.store().status().unwrap().applied_generation,None);
}
#[test]fn external_conflict_and_multi_namespace_rollback(){
 let t=Temp::new();let mut b=FakeMount::new();let old=b.views.clone();b.fail=Some("probe".into());
 assert_eq!(t.store().apply("failed",None,&policy(),&mut b,|_|Ok(())),Err("APPLY_FAILED"));assert_eq!(b.views,old);
 assert_eq!(t.store().operation("failed").unwrap().unwrap().state,"rolled_back");
 b.fail=None;b.views.get_mut("global").unwrap().owner=Some("other".into());let snapshot=b.views.clone();
 assert_eq!(t.store().apply("conflict",None,&policy(),&mut b,|_|Ok(())),Err("MOUNT_CONFLICT"));assert_eq!(b.views,snapshot);
}
#[test]fn durable_journal_fault_matrix_reopens_and_restores(){
 for stage in ["intent:file_sync","intent:rename","intent:dir_sync","generation:file_sync","generation:dir_sync","prepared:file_sync","prepared:rename","prepared:dir_sync","namespace:switched","namespace:verified","committed:file_sync","committed:rename","committed:dir_sync"]{
  let t=Temp::new();let mut b=FakeMount::new();let baseline=b.views.clone();
  assert!(t.store().apply("fault",None,&policy(),&mut b,|s|if s==stage{Err("INJECTED_CRASH")}else{Ok(())}).is_err());
  let reopened=t.store();reopened.recover(&mut b,|_|Ok(())).unwrap();
  if reopened.operation("fault").unwrap().is_some_and(|o|o.state=="succeeded"){
   assert_eq!(reopened.status().unwrap().applied_generation,Some(1));
  }else{assert_eq!(b.views,baseline);assert!(reopened.status().unwrap().applied_generation.is_none());}
 }
}
#[test]fn terminal_rename_requires_recovery_verify_and_directory_sync(){
 let t=Temp::new();let mut b=FakeMount::new();
 t.store().apply("fault",None,&policy(),&mut b,|s|if s=="committed:rename"{Err("INJECTED_CRASH")}else{Ok(())}).unwrap_err();
 let reopened=t.store();assert_eq!(reopened.status().unwrap().apply_state,"recovery_required");
 assert_eq!(reopened.operation("fault").unwrap().unwrap().state,"recovery_required");
 let correct=b.views.clone();b.views.get_mut("global").unwrap().inode+=1;
 assert_eq!(reopened.recover(&mut b,|_|Ok(())),Err("RECOVERY_REQUIRED"));assert_eq!(reopened.status().unwrap().applied_generation,None);
 b.views=correct;
 assert_eq!(reopened.recover(&mut b,|s|if s=="recovery:dir_sync"{Err("INJECTED_CRASH")}else{Ok(())}),Err("INJECTED_CRASH"));
 assert_eq!(reopened.status().unwrap().applied_generation,None);
 reopened.recover(&mut b,|_|Ok(())).unwrap();assert_eq!(reopened.status().unwrap().applied_generation,Some(1));
 assert_eq!(t.store().status().unwrap().applied_generation,None); // new handle has not verified
}
#[test]fn namespace_addition_and_removal_rejected_without_mutation(){
 for addition in [true,false]{let t=Temp::new();let mut b=FakeMount::new();
  t.store().apply("one",None,&policy(),&mut b,|_|Ok(())).unwrap();
  if addition{b.views.insert("extra".into(),MountView{owner:None,generation:None,inode:1,mount_id:1,parent_mount_id:0});}else{b.views.remove("probe");}
  let before=b.views.clone();let disk=fs::read(t.0.join("apply.json")).unwrap();
  assert_eq!(t.store().apply("two",Some(1),&policy(),&mut b,|_|Ok(())),Err("MOUNT_CONFLICT"));
  assert_eq!(t.store().disable("off",Some(1),&mut b,|_|Ok(())),Err("MOUNT_CONFLICT"));
  assert_eq!(b.views,before);assert_eq!(fs::read(t.0.join("apply.json")).unwrap(),disk);
 }
}
#[test]fn recovery_never_removes_foreign_cover(){
 let t=Temp::new();let mut b=FakeMount::new();
 t.store().apply("fault",None,&policy(),&mut b,|s|if s=="namespace:switched"{Err("INJECTED_CRASH")}else{Ok(())}).unwrap_err();
 b.views.get_mut("global").unwrap().owner=Some("other".into());let old=b.views.clone();
 assert_eq!(t.store().recover(&mut b,|_|Ok(())),Err("RECOVERY_REQUIRED"));assert_eq!(b.views,old);assert_eq!(t.store().status().unwrap().apply_state,"recovery_required");
}
