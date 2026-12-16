//! Library-only confirmation boundary. No implicit source import or product defaults.
use std::collections::{BTreeMap, BTreeSet};
use serde::{Deserialize, Serialize};
use crate::rules::{normalize_domain, parse_hosts, RuleSet};

pub const SMALL_LIMIT: usize = 256;
pub const CANDIDATE_LIMIT: usize = 2048;
type Result<T> = std::result::Result<T, &'static str>;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Candidate {
    pub id: String, pub revision: u64, pub domain: String,
    pub source_revision: String, pub reason: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct MinimalPolicy {
    generation: u64,
    confirmed: BTreeSet<String>, allow: BTreeSet<String>, eligibility: BTreeSet<String>,
    source: BTreeSet<String>, reward: BTreeSet<String>, reward_allowed: Option<bool>,
    candidates: BTreeMap<String, Candidate>,
}

fn checked_domains(values: &[String], limit: usize) -> Result<BTreeSet<String>> {
    if values.len() > limit { return Err("LIMIT_EXCEEDED"); }
    values.iter().map(|v| normalize_domain(v).map_err(|_| "SOURCE_INVALID")).collect()
}
fn text(value: &str) -> bool { !value.is_empty() && value.len() <= 256 && !value.chars().any(char::is_control) }

impl MinimalPolicy {
    pub fn generation(&self) -> u64 { self.generation }
    fn next(&self, expected: u64) -> Result<u64> {
        if expected != self.generation { return Err("GENERATION_CONFLICT"); }
        self.generation.checked_add(1).ok_or("LIMIT_EXCEEDED")
    }
    pub fn validate(&self) -> Result<()> {
        for (values, limit) in [(&self.confirmed, SMALL_LIMIT), (&self.allow, SMALL_LIMIT),
            (&self.eligibility, SMALL_LIMIT), (&self.reward, SMALL_LIMIT), (&self.source, CANDIDATE_LIMIT)] {
            if values.len() > limit {return Err("LIMIT_EXCEEDED");}
            for v in values { if normalize_domain(v).ok().as_ref() != Some(v) {return Err("SOURCE_INVALID");} }
        }
        if self.candidates.len() > CANDIDATE_LIMIT {return Err("LIMIT_EXCEEDED");}
        for (id, c) in &self.candidates {
            if id != &c.id || !text(id) || c.revision == 0 || !text(&c.source_revision) || !text(&c.reason)
                || normalize_domain(&c.domain).ok().as_ref() != Some(&c.domain) {return Err("INVALID_REQUEST");}
        }
        Ok(())
    }
    pub fn offer(&mut self, candidate: Candidate, expected: u64) -> Result<()> {
        let next = self.next(expected)?;
        if self.candidates.get(&candidate.id).is_some_and(|old| candidate.revision <= old.revision) {
            return Err("CANDIDATE_STALE");
        }
        let mut new = self.clone(); new.candidates.insert(candidate.id.clone(), candidate);
        new.validate()?; new.generation = next; *self = new; Ok(())
    }
    /// Caller must invoke only after an explicit UI confirmation of this exact revision.
    /// This library has no user-authentication primitive and never calls confirm automatically.
    pub fn confirm(&mut self, id: &str, revision: u64, expected: u64) -> Result<()> {
        let next = self.next(expected)?;
        let c = self.candidates.get(id).ok_or("CANDIDATE_NOT_FOUND")?;
        if c.revision != revision {return Err("CANDIDATE_STALE");}
        let mut new = self.clone(); new.confirmed.insert(c.domain.clone()); new.validate()?;
        new.generation = next; *self = new; Ok(())
    }
    /// Explicit caller-confirmed replacements; empty sets are valid.
    pub fn replace(&mut self, kind: &str, domains: &[String], expected: u64) -> Result<()> {
        let next = self.next(expected)?; let set = checked_domains(domains, SMALL_LIMIT)?;
        match kind {"confirmed" => self.confirmed = set, "allow" => self.allow = set,
            "eligibility" => self.eligibility = set, "reward" => self.reward = set,
            _ => return Err("INVALID_REQUEST")}
        self.generation = next; Ok(())
    }
    pub fn set_reward_allowed(&mut self, value: bool, expected: u64) -> Result<()> {
        self.generation = self.next(expected)?; self.reward_allowed = Some(value); Ok(())
    }
    /// Fetcher failure never calls this method; invalid/empty input leaves every field intact.
    pub fn refresh_source(&mut self, hosts: &str, expected: u64) -> Result<()> {
        let next = self.next(expected)?;
        let source = parse_hosts(hosts).map_err(|_| "SOURCE_INVALID")?;
        if source.len() > CANDIDATE_LIMIT {return Err("LIMIT_EXCEEDED");}
        self.source = source; self.generation = next; Ok(())
    }
    pub fn compiled(&self) -> Result<RuleSet> {
        self.validate()?;
        let values = |s: &BTreeSet<String>| s.iter().cloned().collect::<Vec<_>>();
        let source = self.source.intersection(&self.eligibility).cloned().collect::<Vec<_>>();
        RuleSet::from_inputs(&source, &values(&self.confirmed), &values(&self.allow),
                            &values(&self.reward), self.reward_allowed).map_err(|_| "SOURCE_INVALID")
    }
}
