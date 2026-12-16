use serde::Deserialize;
use serde_json::{json, Value};

pub const MAX_REQUEST: usize = 256 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Request {
    protocol_version: u32,
    request_id: String,
    op: String,
    args: Value,
}

pub(crate) fn uuid(value: &str) -> bool {
    value.len() == 36 && value.bytes().enumerate().all(|(index, c)| {
        if [8, 13, 18, 23].contains(&index) { c == b'-' }
        else { c.is_ascii_digit() || (b'a'..=b'f').contains(&c) }
    })
}

pub fn error(request_id: Option<&str>, code: &str) -> Value {
    json!({"protocolVersion":1,"requestId":request_id,"ok":false,
        "referenceOnly":false,"implementationStage":"native-slice",
        "productionReady":false,"savedGeneration":null,"appliedGeneration":null,
        "applyState":"disabled",
        "error":{"code":code,"messageKey":format!("core.{code}"),"retryable":false,"details":{}}})
}

/// Stateless first slice. There is no persistent configuration, mount or updater.
pub fn handle(raw: &[u8]) -> (Value, i32) {
    if raw.len() > MAX_REQUEST {
        return (error(None, "LIMIT_EXCEEDED"), 11);
    }
    let req: Request = match serde_json::from_slice(raw) {
        Ok(value) => value,
        Err(_) => return (error(None, "INVALID_REQUEST"), 11),
    };
    if !uuid(&req.request_id) || !req.args.is_object() {
        return (error(None, "INVALID_REQUEST"), 11);
    }
    if req.protocol_version != 1 {
        return (error(Some(&req.request_id), "PROTOCOL_UNSUPPORTED"), 11);
    }
    if !matches!(req.op.as_str(), "capabilities" | "status") {
        return (error(Some(&req.request_id), "BACKEND_UNSUPPORTED"), 10);
    }
    if req.args.as_object().map(|a| !a.is_empty()).unwrap_or(true) {
        return (error(Some(&req.request_id), "INVALID_REQUEST"), 11);
    }
    let data = if req.op == "capabilities" {
        json!({"operations":["capabilities","status"],"mount":false,"network":false,
            "persistence":false,"scheduler":false,"ruleEngine":"library-only",
            "limits":{"requestBytes":MAX_REQUEST,"sourceDomains":200000,"policyItems":5000}})
    } else {
        json!({"enabled":false,"state":"unconfigured","effectiveCount":0,
            "namespaceCoverage":{"required":0,"verified":0,"unknown":0,"scope":"none"}})
    };
    (json!({"protocolVersion":1,"requestId":req.request_id,"ok":true,
        "referenceOnly":false,"implementationStage":"native-slice","productionReady":false,
        "savedGeneration":null,"appliedGeneration":null,"applyState":"disabled","data":data}), 0)
}
