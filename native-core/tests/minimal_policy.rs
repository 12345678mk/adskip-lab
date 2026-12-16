use hosts_core::minimal_policy::{Candidate,MinimalPolicy,SMALL_LIMIT};
fn values(v:&[&str])->Vec<String>{v.iter().map(|s|s.to_string()).collect()}
#[test]
fn empty_candidates_confirmation_and_stale_revisions(){
 let mut p=MinimalPolicy::default();assert!(p.compiled().unwrap().effective().is_empty());
 let c=Candidate{id:"one".into(),revision:1,domain:"ads.test".into(),source_revision:"synthetic1".into(),reason:"fixture".into()};
 p.offer(c.clone(),0).unwrap();assert!(p.compiled().unwrap().effective().is_empty());
 assert_eq!(p.confirm("one",1,0),Err("GENERATION_CONFLICT"));
 assert_eq!(p.confirm("one",2,1),Err("CANDIDATE_STALE"));
 p.confirm("one",1,1).unwrap();assert!(p.compiled().unwrap().effective().contains("ads.test"));
 assert_eq!(p.offer(c,2),Err("CANDIDATE_STALE"));
 p.replace("confirmed",&[],2).unwrap();assert!(p.compiled().unwrap().effective().is_empty());
}
#[test]
fn source_intersection_allow_reward_and_failed_refresh_preserve_policy(){
 let mut p=MinimalPolicy::default();p.replace("confirmed",&values(&["hard.test"]),0).unwrap();
 p.refresh_source("0.0.0.0 a.test b.test reward.test",1).unwrap();
 assert_eq!(p.compiled().unwrap().effective().into_iter().collect::<Vec<_>>(),values(&["hard.test"]));
 p.replace("eligibility",&values(&["a.test","reward.test"]),2).unwrap();
 p.replace("allow",&values(&["a.test"]),3).unwrap();p.replace("reward",&values(&["reward.test"]),4).unwrap();
 p.set_reward_allowed(true,5).unwrap();assert_eq!(p.compiled().unwrap().effective().into_iter().collect::<Vec<_>>(),values(&["hard.test"]));
 let old=p.clone();assert!(p.refresh_source("<html>empty</html>",6).is_err());assert_eq!(p,old);
 p.replace("eligibility",&[],6).unwrap();assert!(p.compiled().unwrap().effective().contains("hard.test"));
}
#[test]
fn engineering_limits_and_empty_hosts(){
 let mut p=MinimalPolicy::default();assert!(p.replace("confirmed",&vec!["a.test".into();SMALL_LIMIT+1],0).is_err());
 assert_eq!(p.generation(),0);assert_eq!(p.compiled().unwrap().hosts(),"127.0.0.1 localhost\n::1 localhost\n");
}
