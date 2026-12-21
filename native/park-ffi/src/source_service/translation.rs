use super::*;
use http::header::{HeaderValue, ACCEPT, ACCEPT_LANGUAGE, USER_AGENT};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::sync::Weak;
use std::time::Instant;
use tokio::sync::Mutex;

type TranslationKey = (String, String, String);

#[derive(Clone, PartialEq, Eq)]
struct CustomTranslation {
    base: String,
    model: String,
    key: String,
}

#[derive(Default)]
pub(super) struct TranslationState {
    custom: Option<CustomTranslation>,
    ready: VecDeque<(TranslationKey, String)>,
    pending: HashMap<TranslationKey, Weak<Mutex<()>>>,
    limited_until: Option<Instant>,
}

impl TranslationState {
    fn lookup(&mut self, key: &TranslationKey) -> Result<Option<String>> {
        if let Some(index) = self.ready.iter().position(|(cached, _)| cached == key) {
            let entry = self.ready.remove(index).unwrap();
            let text = entry.1.clone();
            self.ready.push_back(entry);
            return Ok(Some(text));
        }
        if self
            .limited_until
            .is_some_and(|deadline| deadline > Instant::now())
        {
            return Err(SourceFailure::Limit);
        }
        Ok(None)
    }

    fn gate(&mut self, key: &TranslationKey) -> Arc<Mutex<()>> {
        self.pending.retain(|_, gate| gate.strong_count() > 0);
        if let Some(gate) = self.pending.get(key).and_then(Weak::upgrade) {
            return gate;
        }
        let gate = Arc::new(Mutex::new(()));
        self.pending.insert(key.clone(), Arc::downgrade(&gate));
        gate
    }
}

// Preserve the original 12-second budget across both Google hosts.  The
// lightweight /translate_a/t endpoint is the public endpoint currently used
// by the web translator.
// Never replay a denied, rate-limited, cancelled or TLS-failed request.
fn translation_response(
    mut send: impl FnMut(&str, Duration) -> std::result::Result<park_net::Response, park_net::Error>,
) -> Result<park_net::Response> {
    let deadline = Instant::now() + Duration::from_secs(12);
    for host in ["translate.googleapis.com", "translate.google.com"] {
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
            return Err(SourceFailure::Timeout);
        };
        match send(host, remaining) {
            Ok(reply) if matches!(reply.status.as_u16(), 500 | 502 | 503 | 504) => continue,
            Ok(reply) => return Ok(reply),
            Err(park_net::Error::Dns | park_net::Error::Connection | park_net::Error::Timeout) => {
                continue
            }
            Err(park_net::Error::Cancelled) => return Err(SourceFailure::Cancelled),
            Err(_) => return Err(SourceFailure::Unavailable),
        }
    }
    Err(SourceFailure::Unavailable)
}

fn translation_text(bytes: &[u8]) -> Result<(String, Option<String>)> {
    let bytes = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(bytes);
    let bytes = bytes.strip_prefix(b")]}'").unwrap_or(bytes);
    let body: Value = serde_json::from_slice(bytes).map_err(|_| SourceFailure::Unavailable)?;
    let mut text = String::new();
    let mut detected = None;
    if let Some(rows) = body[0].as_array() {
        // /translate_a/t returns [text, detectedLanguage]. The older
        // /single response wraps each sentence in another array.
        if let Some(part) = rows.first().and_then(Value::as_str) {
            text.push_str(part);
            detected = rows.get(1).and_then(Value::as_str).map(str::to_owned);
        } else {
            for row in rows {
                if let Some(part) = row[0].as_str() {
                    text.push_str(part);
                }
            }
            detected = body.get(2).and_then(Value::as_str).map(str::to_owned);
        }
    } else if let Some(rows) = body["sentences"].as_array() {
        for row in rows {
            if let Some(part) = row["trans"].as_str() {
                text.push_str(part);
            }
        }
        detected = body.get("src").and_then(Value::as_str).map(str::to_owned);
    }
    let text = text.trim();
    if text.is_empty() {
        return Err(SourceFailure::Unavailable);
    }
    Ok((text.to_owned(), detected))
}

fn finalize_translation(target: &str, translated: String) -> String {
    if target.eq_ignore_ascii_case("zh-CN") || target.eq_ignore_ascii_case("zh-Hans") {
        park_domain::traditional_to_simplified(&translated)
    } else {
        translated
    }
}

#[uniffi::export]
impl SourceService {
    pub fn configure_custom_translation(
        &self,
        enabled: bool,
        base: String,
        model: String,
        key: String,
    ) -> Result<()> {
        let mut cache = self
            .translations
            .lock()
            .map_err(|_| SourceFailure::Unavailable)?;
        let next = if enabled {
            let base = base.trim().trim_end_matches('/').to_owned();
            let model = model.trim().to_owned();
            let key = key.trim().to_owned();
            let url = Url::parse(&base).map_err(|_| SourceFailure::Configuration)?;
            let loopback = matches!(url.host_str(), Some("localhost" | "127.0.0.1" | "[::1]"));
            if base.len() > 2048
                || model.is_empty()
                || model.len() > 200
                || key.len() > 4096
                || key.chars().any(|c| c.is_control())
                || !url.username().is_empty()
                || url.password().is_some()
                || url.query().is_some()
                || url.fragment().is_some()
                || (url.scheme() != "https" && !(url.scheme() == "http" && loopback && key.is_empty()))
            {
                return Err(SourceFailure::Configuration);
            }
            Some(CustomTranslation { base, model, key })
        } else {
            None
        };
        if cache.custom != next {
            cache.custom = next;
            cache.ready.clear();
            cache.limited_until = None;
        }
        Ok(())
    }

    pub fn translate_text(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
    ) -> Result<String> {
        if text.trim().is_empty()
            || text.encode_utf16().count() > 1000
            || !park_domain::settings::valid("translateTargets", &json!([target]))
        {
            return Err(SourceFailure::Unsupported);
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        let state = || {
            self.translations
                .lock()
                .map_err(|_| SourceFailure::Unavailable)
        };
        let (custom, key) = {
            let mut cache = state()?;
            let custom = cache.custom.clone();
            let engine_id = match &custom {
                Some(cfg) => format!("custom:{}:{}", cfg.base, cfg.model),
                None => "google".to_owned(),
            };
            let key = (engine_id, target.clone(), text.clone());
            if let Some(hit) = cache.lookup(&key)? {
                return Ok(hit);
            }
            (custom, key)
        };
        let gate = state()?.gate(&key);
        // The next caller can take over immediately if the one doing the network read is cancelled.
        let _leader = self.routes.runtime.block_on(async {
            tokio::select! {
                biased;
                _ = request.cancelled.cancelled() => Err(SourceFailure::Cancelled),
                guard = gate.lock() => Ok(guard),
            }
        })?;
        if let Some(hit) = state()?.lookup(&key)? {
            return Ok(hit);
        }
        let (_, target, text) = &key;
        let translated = if let Some(cfg) = custom {
            let prompt = format!(
                "Translate the user text into {target}. Output only the translation with no quotes, commentary, or extra text."
            );
            let payload = serde_json::to_vec(&json!({
                "model": cfg.model,
                "messages": [
                    {"role": "system", "content": prompt},
                    {"role": "user", "content": text},
                ],
                "temperature": 0.0,
                "max_tokens": 2048,
                "stream": true,
            }))
            .map_err(|_| SourceFailure::Unsupported)?;
            let mut output = String::new();
            self.routes
                .runtime
                .block_on(self.routes.transport.model_reply(
                    &cfg.base,
                    &cfg.key,
                    payload,
                    &request.cancelled,
                    |delta| {
                        if output.len() < 16_384 {
                            output.push_str(&delta);
                        }
                    },
                ))
                .map_err(|e| match e {
                    park_net::Error::Cancelled => SourceFailure::Cancelled,
                    park_net::Error::Timeout => SourceFailure::Timeout,
                    park_net::Error::Dns => SourceFailure::Dns,
                    park_net::Error::Connection => SourceFailure::Connection,
                    park_net::Error::Blocked => SourceFailure::AccessDenied,
                    _ => SourceFailure::Unavailable,
                })?;
            let output = output.trim().to_owned();
            if output.is_empty() {
                return Err(SourceFailure::Unavailable);
            }
            finalize_translation(target, output)
        } else {
            let session = self
                .routes
                .sessions
                .partition("_translation", Purpose::Translation)
                .map_err(|_| SourceFailure::Storage)?;
            let response = translation_response(|host, remaining| {
                let mut url = Url::parse(&format!("https://{host}/translate_a/t")).unwrap();
                url.query_pairs_mut().extend_pairs([
                    ("client", "gtx"),
                    ("sl", "auto"),
                    ("tl", target),
                    ("dt", "t"),
                    ("q", text),
                ]);
                self.routes.runtime.block_on(self.routes.transport.execute(
                    &session,
                    &[host.to_owned()],
                    park_net::Request {
                        url,
                        method: "GET".parse().unwrap(),
                        headers: {
                            let mut headers = http::HeaderMap::new();
                            headers.insert(USER_AGENT, HeaderValue::from_static("HentaiPark"));
                            headers.insert(
                                ACCEPT,
                                HeaderValue::from_static("application/json,text/plain,*/*"),
                            );
                            if let Ok(language) = HeaderValue::from_str(target) {
                                headers.insert(ACCEPT_LANGUAGE, language);
                            }
                            headers
                        },
                        body: None,
                        connect_address: None,
                        follow_redirects: false,
                    },
                    512_000,
                    remaining,
                    &request.cancelled,
                ))
            })?;
            if response.status.as_u16() == 429 {
                let wait = response
                    .headers
                    .get("retry-after")
                    .and_then(|header| header.to_str().ok())
                    .and_then(|text| text.trim().parse::<u64>().ok())
                    .unwrap_or(30)
                    .clamp(30, 86_400);
                let mut cache = state()?;
                let deadline = Instant::now() + Duration::from_secs(wait);
                cache.limited_until = Some(
                    cache
                        .limited_until
                        .map_or(deadline, |old| old.max(deadline)),
                );
                return Err(SourceFailure::Limit);
            }
            if !response.status.is_success() {
                return Err(SourceFailure::Unavailable);
            }
            let (raw, _detected) = translation_text(&response.body)?;
            finalize_translation(target, raw)
        };
        if translated.len() <= 16_384 {
            let mut cache = state()?;
            cache.ready.push_back((key, translated.clone()));
            if cache.ready.len() > 512 {
                cache.ready.pop_front();
            }
        }
        Ok(translated)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(status: u16) -> park_net::Response {
        park_net::Response {
            status: http::StatusCode::from_u16(status).unwrap(),
            headers: Default::default(),
            body: Default::default(),
            url: Url::parse("https://example.com/").unwrap(),
        }
    }

    #[test]
    fn translation_parses_google_sentences_and_rejects_error_pages() {
        let array = br#"[[["Good ","a"],[null,null],["morning","b"]]]"#;
        assert_eq!(translation_text(array).unwrap().0, "Good morning");
        // The current public /translate_a/t endpoint returns a flat pair.
        let flat = "[[\"你好\",\"en\"]]".as_bytes();
        assert_eq!(
            translation_text(flat).unwrap(),
            ("你好".to_owned(), Some("en".to_owned()))
        );
        let object = b"\xef\xbb\xbf)]}'\n{\"sentences\":[{\"trans\":\"Hi\"},{\"trans\":\"!\"}]}";
        assert_eq!(translation_text(object).unwrap().0, "Hi!");
        for invalid in ["", "[]", "{}", "<html>error</html>", "[[[null]]]"] {
            assert!(translation_text(invalid.as_bytes()).is_err());
        }
        assert_eq!(
            finalize_translation("zh-CN", "繁體中文小說閱讀".into()),
            "繁体中文小说阅读"
        );
        assert_eq!(
            finalize_translation("zh-CN", "繁體問候".into()),
            "繁体问候"
        );
    }

    #[test]
    fn translation_retries_transient_errors_only() {
        for status in [403, 429, 400, 301] {
            let mut calls = 0;
            let result = translation_response(|_, _| {
                calls += 1;
                Ok(reply(status))
            })
            .unwrap();
            assert_eq!(result.status.as_u16(), status);
            assert_eq!(calls, 1);
        }
        for error in [
            park_net::Error::Tls,
            park_net::Error::Blocked,
            park_net::Error::Cancelled,
        ] {
            let mut calls = 0;
            let result = translation_response(|_, _| {
                calls += 1;
                Err(error)
            });
            assert!(result.is_err());
            assert_eq!(calls, 1);
        }
        let mut calls = Vec::new();
        let result = translation_response(|host, remaining| {
            calls.push((host.to_owned(), remaining));
            if calls.len() == 1 {
                Err(park_net::Error::Connection)
            } else {
                Ok(reply(200))
            }
        })
        .unwrap();
        assert!(result.status.is_success());
        assert_eq!(calls.len(), 2);
        assert_ne!(calls[0].0, calls[1].0);
        assert!(calls[1].1 <= calls[0].1);
    }
}
