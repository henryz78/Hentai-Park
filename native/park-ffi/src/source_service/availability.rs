use super::*;
use park_net::ReadScope;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

#[derive(Clone, Copy, PartialEq)]
enum Outcome {
    Available,
    Attention,
    Unsupported,
    Failed,
    Transient,
    Uncertain,
}

// 保留插件错误码，区分需要用户处理、临时网络故障和列表本身不可用。
fn feed_error(error: &Value) -> Outcome {
    let code = error["code"].as_str().unwrap_or_default();
    match code {
        "UNSUPPORTED" | "INCOMPATIBLE" => return Outcome::Unsupported,
        "HTTP" | "NETWORK" | "TIMEOUT" | "PARSE" | "NOT_FOUND" => {}
        // 登录、验证、限流、本地存储和未知插件错误都需要用户处理。
        _ => return Outcome::Attention,
    }
    if matches!(
        error["diagnostics"]["reason"].as_str(),
        Some("PROXY" | "PRIVATE_ADDRESS" | "FIREWALL_BLOCKED" | "TLS_CERTIFICATE")
    ) {
        return Outcome::Attention;
    }
    // 部分插件仅通过消息参数传递状态码，运行时将参数统一转为字符串。
    let status = [&error["status"], &error["params"]["status"]]
        .into_iter()
        .find_map(|v| v.as_u64().or_else(|| v.as_str()?.parse().ok()));
    match status {
        Some(401 | 402 | 403 | 407 | 423 | 429 | 451 | 511) => Outcome::Attention,
        Some(408 | 500 | 502 | 503 | 504) => Outcome::Transient,
        Some(425 | 500..=599) => Outcome::Uncertain,
        Some(404 | 410) => Outcome::Failed,
        Some(_) => Outcome::Attention,
        None => match code {
            "NETWORK" | "TIMEOUT" => Outcome::Transient,
            "PARSE" | "NOT_FOUND" => Outcome::Failed,
            _ => Outcome::Attention,
        },
    }
}

impl SourceService {
    fn probe_feed(&self, row: &Value, request: &Request) -> Result<Outcome> {
        let key = row["key"].as_str().ok_or(SourceFailure::Storage)?;
        let call = request.invocation(10);
        let (manifest, digest) = self.catalog.manifest_with_digest(key, call.clone())?;
        if row["sha256"]
            .as_str()
            .is_some_and(|sha| !sha.is_empty() && !sha.eq_ignore_ascii_case(&digest))
        {
            return Ok(Outcome::Attention);
        }
        let Some(feeds) = manifest["feeds"].as_array() else {
            return Ok(Outcome::Unsupported);
        };
        // 检测不依赖用户已登录，也不替用户选择分类目录。
        let Some(feed) = feeds
            .iter()
            .filter(|v| v["directory"]["mode"] != "page")
            .min_by_key(|v| {
                if v["key"] == manifest["anonymousDefaultFeed"] {
                    0
                } else if v["key"] == manifest["defaultFeed"] {
                    1
                } else {
                    2
                }
            })
        else {
            return Ok(Outcome::Unsupported);
        };
        let mut options = json!({});
        for option in feed["options"].as_array().into_iter().flatten() {
            if let (Some(name), Some(value)) = (option["key"].as_str(), option.get("default")) {
                options[name] = value.clone();
            }
        }
        let args = [
            feed["key"].clone(),
            json!({"page":1,"offset":0,"options":options,"common":{}}),
        ];
        let attempt = |scope: Arc<ReadScope>, budget: Invocation| -> Result<Outcome> {
            let response = self.catalog.invoke_installed(
                key,
                "feed",
                &args,
                budget.with_read_scope(scope),
                Some(&digest),
            );
            let (_, response) = match response {
                Ok(result) => result,
                Err(error) => return classify_failure(error.into(), request),
            };
            if response["ok"] != true {
                return Ok(feed_error(&response["error"]));
            }
            let page = &response["value"];
            if page["items"].is_array() || page["sections"].is_array() {
                Ok(Outcome::Available)
            } else {
                Ok(Outcome::Failed)
            }
        };
        // 同首页读取一样，只有首次调用的实际只读请求可以授权一次同源、同会话重试。
        let trace = Arc::new(ReadScope::observe_home_feed());
        let first = attempt(trace.clone(), call)?;
        if first == Outcome::Transient && !request.cancelled.is_cancelled() {
            if let Some(retry) = trace.feed_retry() {
                return attempt(Arc::new(retry), request.invocation(10));
            }
        }
        Ok(first)
    }
}

fn classify_failure(error: SourceFailure, request: &Request) -> Result<Outcome> {
    use SourceFailure::*;
    if request.cancelled.is_cancelled() {
        return Err(Cancelled);
    }
    Ok(match error {
        Unsupported => Outcome::Unsupported,
        Network | Connection | Dns | Timeout | ReceiveTimeout => Outcome::Transient,
        Parse | NotFound => Outcome::Failed,
        _ => Outcome::Attention,
    })
}

#[uniffi::export]
impl SourceService {
    /// 仅检测用户本次指定的站点，最多四个并发任务。取消时不提交部分检测结果。
    pub fn check_site_availability(
        &self,
        keys: Vec<String>,
        request: Arc<Request>,
    ) -> Result<Vec<String>> {
        let selected: HashSet<_> = keys.into_iter().collect();
        let registry = self.catalog.management(&plugins::budget(&request))?;
        let rows: Vec<_> = registry["sources"]
            .as_array()
            .ok_or(SourceFailure::Storage)?
            .iter()
            .filter(|row| {
                row["key"]
                    .as_str()
                    .is_some_and(|key| selected.contains(key))
                    && row["enabled"] != false
            })
            .collect();
        let results = site_batch::run(&request, rows.len(), 4, |index| {
            let row = rows[index];
            let outcome = self
                .probe_feed(row, &request)
                .or_else(|error| classify_failure(error, &request))?;
            Ok((row, outcome))
        })?;
        let mut checks = HashMap::new();
        for (row, result) in results {
            let status = match result {
                Outcome::Available => "available",
                Outcome::Attention => "attention",
                Outcome::Unsupported => "unsupported",
                Outcome::Uncertain | Outcome::Transient => "uncertain",
                Outcome::Failed => "unavailable",
            };
            let key = row["key"].as_str().ok_or(SourceFailure::Storage)?;
            checks.insert(key.to_owned(), (row.clone(), status));
        }
        Ok(self
            .catalog
            .save_site_checks(&checks, &plugins::budget(&request))?)
    }
}
