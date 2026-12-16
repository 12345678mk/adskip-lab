use std::collections::BTreeSet;
use std::net::IpAddr;

const RESERVED: [&str; 4] = ["localhost", "localhost.localdomain", "ip6-localhost", "ip6-loopback"];

#[derive(Debug, PartialEq, Eq)]
pub enum RuleError {
    InvalidDomain,
    EmptySource,
    LimitExceeded,
}

pub fn normalize_domain(raw: &str) -> Result<String, RuleError> {
    let value = raw.strip_suffix('.').unwrap_or(raw).to_ascii_lowercase();
    if !value.is_ascii() || value.len() > 253 || RESERVED.contains(&value.as_str())
        || value.parse::<IpAddr>().is_ok()
    {
        return Err(RuleError::InvalidDomain);
    }
    let labels: Vec<_> = value.split('.').collect();
    if labels.len() < 2 || labels.iter().any(|label| {
        label.is_empty() || label.len() > 63
            || !label.as_bytes()[0].is_ascii_alphanumeric()
            || !label.as_bytes()[label.len() - 1].is_ascii_alphanumeric()
            || !label.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
    }) {
        return Err(RuleError::InvalidDomain);
    }
    Ok(value)
}

fn domains(values: &[String]) -> Result<BTreeSet<String>, RuleError> {
    values.iter().map(|s| normalize_domain(s)).collect()
}

pub fn parse_hosts(text: &str) -> Result<BTreeSet<String>, RuleError> {
    if text.len() > 8 * 1024 * 1024 {
        return Err(RuleError::LimitExceeded);
    }
    let mut result = BTreeSet::new();
    for line in text.lines() {
        let mut tokens = line.split('#').next().unwrap_or("").split_whitespace();
        if !matches!(tokens.next(), Some("0.0.0.0" | "127.0.0.1")) {
            continue;
        }
        for token in tokens {
            let lower = token.strip_suffix('.').unwrap_or(token).to_ascii_lowercase();
            if RESERVED.contains(&lower.as_str()) {
                continue;
            }
            result.insert(normalize_domain(token)?);
            if result.len() > 200_000 {
                return Err(RuleError::LimitExceeded);
            }
        }
    }
    if result.is_empty() {
        return Err(RuleError::EmptySource);
    }
    Ok(result)
}

/// A typed normalized collection: callers never insert unchecked domain strings.
#[derive(Debug, Default)]
pub struct RuleSet {
    source: BTreeSet<String>,
    custom: BTreeSet<String>,
    allow: BTreeSet<String>,
    reward: BTreeSet<String>,
    reward_allowed: Option<bool>,
}

impl RuleSet {
    pub fn from_inputs(source: &[String], custom: &[String], allow: &[String],
                       reward: &[String], reward_allowed: Option<bool>) -> Result<Self, RuleError> {
        if source.len() > 200_000 || [custom.len(), allow.len(), reward.len()].iter().any(|n| *n > 5000) {
            return Err(RuleError::LimitExceeded);
        }
        Ok(Self { source: domains(source)?, custom: domains(custom)?, allow: domains(allow)?,
                  reward: domains(reward)?, reward_allowed })
    }

    pub fn effective(&self) -> BTreeSet<String> {
        self.source.union(&self.custom)
            .filter(|d| !self.allow.contains(*d)
                && !(self.reward_allowed == Some(true) && self.reward.contains(*d)))
            .cloned().collect()
    }

    pub fn hosts(&self) -> String {
        let mut output = String::from("127.0.0.1 localhost\n::1 localhost\n");
        for value in self.effective() {
            output.push_str(&format!("0.0.0.0 {value}\n"));
        }
        output
    }
}
