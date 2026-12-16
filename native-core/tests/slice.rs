use hosts_core::{protocol::{handle, MAX_REQUEST}, rules::{normalize_domain, parse_hosts, RuleSet}};
use serde_json::{json, Value};
use std::io::Write;
use std::process::{Command, Stdio};

fn strings(values: &[&str]) -> Vec<String> {
    values.iter().map(|s| s.to_string()).collect()
}

fn request(op: &str) -> Value {
    json!({"protocolVersion":1,"requestId":"12345678-1234-1234-1234-123456789abc",
           "op":op,"args":{}})
}

#[test]
fn normalization_and_rejection() {
    assert_eq!(normalize_domain("ADS.Example.TEST.").unwrap(), "ads.example.test");
    for value in ["localhost", "127.0.0.1", "::1", "广告.test", "*.ads.test",
                  "https://ads.test", "ads.test:80", "ads.test..", "a..test", "-a.test", "a\n.test"] {
        assert!(normalize_domain(value).is_err(), "{value}");
    }
    assert!(normalize_domain(&format!("{}.test", "a".repeat(64))).is_err());
}

#[test]
fn hosts_parser_tokens_comments_and_reserved() {
    let parsed = parse_hosts("127.0.0.1 localhost ADS.test ads.test # ignored.test\r\n\
                              0.0.0.0 child.ads.test\r\n192.0.2.1 not-blocked.test").unwrap();
    assert_eq!(parsed.into_iter().collect::<Vec<_>>(), strings(&["ads.test", "child.ads.test"]));
    for input in ["", "<html>error</html>", "0.0.0.0 *.test", "127.0.0.1 localhost"] {
        assert!(parse_hosts(input).is_err());
    }
}

#[test]
fn formula_exact_domain_reward_and_baseline() {
    for reward_allowed in [None, Some(false), Some(true)] {
        let rules = RuleSet::from_inputs(&strings(&["ads.test", "child.ads.test", "reward.test"]),
            &strings(&["custom.test", "reward.test"]), &strings(&["ads.test"]),
            &strings(&["reward.test"]), reward_allowed).unwrap();
        let effective = rules.effective();
        assert!(!effective.contains("ads.test"));
        assert!(effective.contains("child.ads.test"));
        assert!(effective.contains("custom.test"));
        assert_eq!(effective.contains("reward.test"), reward_allowed != Some(true));
        assert!(rules.hosts().starts_with("127.0.0.1 localhost\n::1 localhost\n"));
    }
    let rules = RuleSet::from_inputs(&strings(&["ads.test"]), &[], &[], &[], Some(true)).unwrap();
    assert!(rules.effective().contains("ads.test"));
    assert!(RuleSet::default().effective().is_empty());
    assert_eq!(RuleSet::default().hosts(), "127.0.0.1 localhost\n::1 localhost\n");
}

#[test]
fn policy_limits_and_invalid_domains() {
    assert!(RuleSet::from_inputs(&[], &vec!["a.test".to_string(); 5001], &[], &[], None).is_err());
    assert!(RuleSet::from_inputs(&[], &[], &strings(&["https://bad.test"]), &[], None).is_err());
}

#[test]
fn capabilities_and_status_do_not_claim_production() {
    for op in ["capabilities", "status"] {
        let (response, code) = handle(request(op).to_string().as_bytes());
        assert_eq!(code, 0);
        assert_eq!(response["referenceOnly"], false);
        assert_eq!(response["productionReady"], false);
        assert_eq!(response["implementationStage"], "native-slice");
        assert_eq!(response["appliedGeneration"], Value::Null);
        assert_eq!(response["applyState"], "disabled");
    }
    let (response, _) = handle(request("capabilities").to_string().as_bytes());
    assert_eq!(response["data"]["mount"], false);
    assert_eq!(response["data"]["network"], false);
}

#[test]
fn protocol_validation_and_unsupported() {
    for raw in [b"{".as_slice(), b"[]", b"{}", &[255]] {
        let (r, code) = handle(raw);
        assert_eq!(code, 11);
        assert_eq!(r["error"]["code"], "INVALID_REQUEST");
    }
    assert_eq!(handle(&vec![b' '; MAX_REQUEST + 1]).0["error"]["code"], "LIMIT_EXCEEDED");
    for (field, value, error) in [("protocolVersion", json!(2), "PROTOCOL_UNSUPPORTED"),
        ("requestId", json!("not-uuid"), "INVALID_REQUEST"),
        ("args", json!([]), "INVALID_REQUEST"), ("args", json!({"unknown":true}), "INVALID_REQUEST"),
        ("unknown", json!(1), "INVALID_REQUEST")] {
        let mut q = request("status");
        q[field] = value;
        assert_eq!(handle(q.to_string().as_bytes()).0["error"]["code"], error);
    }
    for op in ["update.run", "core.enable", "mount", "rules.replace", "config.set", "shell"] {
        let (r, code) = handle(request(op).to_string().as_bytes());
        assert_eq!(code, 10);
        assert_eq!(r["error"]["code"], "BACKEND_UNSUPPORTED");
    }
}

#[test]
fn real_cli_single_json_and_exit_code() {
    for (input, expected) in [(request("status").to_string(), 0),
                              (request("update.run").to_string(), 10), ("{".to_string(), 11)] {
        let mut child = Command::new(env!("CARGO_BIN_EXE_corectl")).arg("rpc")
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().unwrap();
        child.stdin.take().unwrap().write_all(input.as_bytes()).unwrap();
        let output = child.wait_with_output().unwrap();
        assert_eq!(output.status.code(), Some(expected));
        assert!(output.stderr.is_empty());
        assert_eq!(output.stdout.iter().filter(|c| **c == b'\n').count(), 1);
        let value: Value = serde_json::from_slice(&output.stdout).unwrap();
        assert_eq!(value["ok"], expected == 0);
    }
}

#[test]
fn domain_exact_length_boundaries() {
    let d253 = format!("{}.{}.{}.{}", "a".repeat(63), "b".repeat(63),
                       "c".repeat(63), "d".repeat(61));
    assert_eq!(d253.len(), 253);
    assert_eq!(normalize_domain(&d253).unwrap(), d253);
    let d254 = format!("{d253}d");
    assert_eq!(d254.len(), 254);
    assert!(normalize_domain(&d254).is_err());
    // A terminal root dot is removed before the 253-byte normalized limit.
    assert_eq!(normalize_domain(&format!("{d253}.")).unwrap(), d253);
    let label63 = format!("{}.test", "a".repeat(63));
    assert!(normalize_domain(&label63).is_ok());
    assert!(normalize_domain(&format!("{}.test", "a".repeat(64))).is_err());
}

#[test]
fn request_exact_byte_boundaries() {
    let base = request("status").to_string().into_bytes();
    for size in [MAX_REQUEST - 1, MAX_REQUEST, MAX_REQUEST + 1] {
        let mut bytes = base.clone();
        bytes.resize(size, b' ');
        assert_eq!(bytes.len(), size);
        let (response, code) = handle(&bytes);
        assert_eq!(code, if size <= MAX_REQUEST { 0 } else { 11 });
        if size > MAX_REQUEST {
            assert_eq!(response["error"]["code"], "LIMIT_EXCEEDED");
        }
    }
}

fn malformed_requests() -> Vec<String> {
    let base = request("status").to_string();
    let mut cases = Vec::new();
    // Raw JSON is essential: building a Value would collapse duplicate keys.
    for (key, value) in [("protocolVersion", "1"),
                         ("requestId", "\"12345678-1234-1234-1234-123456789abc\""),
                         ("op", "\"capabilities\""), ("args", "{}") ] {
        cases.push(format!("{{\"{key}\":{value},{}", &base[1..]));
    }
    for (field, value) in [("protocolVersion", json!(true)), ("protocolVersion", json!(1.0)),
        ("protocolVersion", json!(-1)), ("protocolVersion", json!(4294967296u64)),
        ("requestId", json!(false)), ("op", json!(1)), ("args", json!(true)),
        ("args", json!(1)), ("unexpected", json!(false)),
        ("expectedGeneration", json!(0)),
        ("requestId", json!("12345678-1234-1234-1234-123456789ABC"))] {
        let mut q = request("status");
        q[field] = value;
        cases.push(q.to_string());
    }
    cases.push(format!("{base}{base}"));
    cases
}

#[test]
fn duplicate_keys_types_unknown_fields_rejected() {
    for raw in malformed_requests() {
        let (response, code) = handle(raw.as_bytes());
        assert_eq!(code, 11, "{raw}");
        assert_eq!(response["error"]["code"], "INVALID_REQUEST", "{raw}");
    }
}

#[test]
fn real_cli_malformed_and_argument_errors() {
    for raw in malformed_requests() {
        let mut child = Command::new(env!("CARGO_BIN_EXE_corectl")).arg("rpc")
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().unwrap();
        child.stdin.take().unwrap().write_all(raw.as_bytes()).unwrap();
        assert_cli_error(child.wait_with_output().unwrap(), 11, "INVALID_REQUEST");
    }
    for args in [vec![], vec!["unknown"], vec!["rpc", "extra"]] {
        let output = Command::new(env!("CARGO_BIN_EXE_corectl")).args(args)
            .stdin(Stdio::null()).output().unwrap();
        assert_cli_error(output, 11, "INVALID_REQUEST");
    }
}

fn assert_cli_error(output: std::process::Output, code: i32, error: &str) {
    assert_eq!(output.status.code(), Some(code));
    assert!(output.stderr.is_empty());
    assert_eq!(output.stdout.iter().filter(|c| **c == b'\n').count(), 1);
    let value: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(value["ok"], false);
    assert_eq!(value["error"]["code"], error);
    assert_eq!(value["productionReady"], false);
}

#[cfg(target_os = "linux")]
#[test]
fn real_cli_stdin_read_failure_exit12() {
    // Linux read(2) on a directory fails with EISDIR; no file is modified.
    let directory = std::fs::File::open(std::env::temp_dir()).unwrap();
    let output = Command::new(env!("CARGO_BIN_EXE_corectl")).arg("rpc")
        .stdin(Stdio::from(directory)).output().unwrap();
    assert_cli_error(output, 12, "IO_FAILED");
}
