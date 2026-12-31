use super::*;
use http::header::{HeaderValue, ACCEPT, ACCEPT_LANGUAGE, CONTENT_TYPE, USER_AGENT};
use rusqlite::{Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::Weak;
use std::time::Instant;
use tokio::sync::Mutex;

type TranslationKey = [u8; 32];

#[derive(Clone, PartialEq, Eq)]
struct CustomTranslation {
    base: String,
    model: String,
    key: String,
}

pub(super) struct TranslationState {
    custom: Option<CustomTranslation>,
    root: PathBuf,
    database: Option<Connection>,
    pending: HashMap<TranslationKey, Weak<Mutex<()>>>,
    built_in: Arc<BuiltIn>,
}

impl TranslationState {
    pub(super) fn new(root: PathBuf) -> Self {
        Self {
            root,
            database: None,
            custom: None,
            pending: HashMap::new(),
            built_in: Arc::default(),
        }
    }

    // Do not store source text, endpoint URLs, prompts or credentials alongside the translation.
    fn key(&self, text: &str, target: &str) -> TranslationKey {
        let engine = self.custom.as_ref().map(|c| (&c.base, &c.model));
        Sha256::digest(json!([engine, target, text]).to_string()).into()
    }

    fn can_save(&self) -> bool {
        // Windows keeps preferences one level above the shared service directory.
        let dir = if cfg!(windows) {
            self.root.parent().unwrap_or(&self.root)
        } else {
            &self.root
        };
        match std::fs::read(dir.join("settings.json")) {
            Ok(raw) => serde_json::from_slice::<Value>(&raw)
                .is_ok_and(|v| v.is_object() && v["incognito"] != true),
            Err(e) => e.kind() == std::io::ErrorKind::NotFound,
        }
    }

    fn db(&mut self) -> Result<&Connection> {
        if self.database.is_none() {
            std::fs::create_dir_all(&self.root).map_err(|_| SourceFailure::Storage)?;
            let db = Connection::open(self.root.join("translations.sqlite3"))
                .map_err(|_| SourceFailure::Storage)?;
            db.execute_batch(
                "CREATE TABLE IF NOT EXISTS translations (
                id BLOB PRIMARY KEY, translation TEXT NOT NULL
            ) WITHOUT ROWID",
            )
            .map_err(|_| SourceFailure::Storage)?;
            self.database = Some(db);
        }
        self.database.as_ref().ok_or(SourceFailure::Storage)
    }

    fn lookup(&mut self, key: &TranslationKey) -> Result<Option<String>> {
        if self.database.is_none() && !self.root.join("translations.sqlite3").is_file() {
            return Ok(None);
        }
        self.db()?
            .query_row(
                "SELECT translation FROM translations WHERE id=?1",
                [key],
                |row| row.get(0),
            )
            .optional()
            .map_err(|_| SourceFailure::Storage)
    }

    fn save(&mut self, key: TranslationKey, text: &str) -> Result<()> {
        self.db()?
            .execute(
                "INSERT OR REPLACE INTO translations(id,translation) VALUES (?1,?2)",
                rusqlite::params![key, text],
            )
            .map_err(|_| SourceFailure::Storage)?;
        Ok(())
    }

    fn gate(&mut self, key: &TranslationKey) -> Arc<Mutex<()>> {
        self.pending.retain(|_, gate| gate.strong_count() > 0);
        if let Some(gate) = self.pending.get(key).and_then(Weak::upgrade) {
            return gate;
        }
        let gate = Arc::new(Mutex::new(()));
        self.pending.insert(*key, Arc::downgrade(&gate));
        gate
    }
}

const GOOGLE_WEB: &str = "translate.google.com";
const TRANSLATE_RPC: &str = "MkEWBc";
const BING: &str = "www.bing.com";
const BING_PAGE: &str = "https://www.bing.com/translator";
const MAX_REPLY: usize = 512_000;

fn translation_request(url: Url, body: Option<String>) -> park_net::Request {
    let mut headers = http::HeaderMap::new();
    headers.insert(USER_AGENT, HeaderValue::from_static("HentaiPark"));
    let method = if body.is_some() {
        headers.insert(
            CONTENT_TYPE,
            HeaderValue::from_static("application/x-www-form-urlencoded"),
        );
        headers.insert(
            ACCEPT,
            HeaderValue::from_static("application/json,text/plain,*/*"),
        );
        http::Method::POST
    } else {
        http::Method::GET
    };
    park_net::Request {
        url,
        method,
        headers,
        body: body.map(Into::into),
        connect_address: None,
        follow_redirects: false,
    }
}

fn google_request(text: &str, target: &str) -> park_net::Request {
    let args = json!([[text, "auto", target, true], [null]]).to_string();
    let batch = json!([[[TRANSLATE_RPC, args, null, "generic"]]]).to_string();
    let form = url::form_urlencoded::Serializer::new(String::new())
        .append_pair("f.req", &batch)
        .finish();
    let url = Url::parse(&format!(
        "https://{GOOGLE_WEB}/_/TranslateWebserverUi/data/batchexecute?rpcids={TRANSLATE_RPC}"
    ))
    .unwrap();
    let mut request = translation_request(url, Some(form));
    if let Ok(language) = HeaderValue::from_str(target) {
        request.headers.insert(ACCEPT_LANGUAGE, language);
    }
    request
}

// A translation form belongs to this service only. Never persist its fields or
// attach a source cookie jar. Only the POST contains any user text.
struct BingForm {
    ig: String,
    iid: String,
    key: String,
    token: String,
    expires: Instant,
    sequence: u64,
}

impl BingForm {
    fn parse(bytes: &[u8]) -> Result<Self> {
        let html = std::str::from_utf8(bytes).map_err(|_| SourceFailure::Parse)?;
        let capture = |pattern: &str| {
            regex::Regex::new(pattern)
                .unwrap()
                .captures(html)
                .and_then(|c| c.get(1))
                .map(|m| m.as_str())
                .ok_or(SourceFailure::Parse)
        };
        let fields: Value =
            serde_json::from_str(capture(r"params_AbusePreventionHelper\s*=\s*(\[[^\]]+\])")?)
                .map_err(|_| SourceFailure::Parse)?;
        let ttl = fields[2].as_u64().unwrap_or(300_000).min(600_000);
        Ok(Self {
            ig: capture(r#"\bIG\s*:\s*"([A-Fa-f0-9]{1,128})""#)?.into(),
            iid: capture(r#"data-iid="(translator[\w.-]{1,100})""#)?.into(),
            key: fields[0].as_u64().ok_or(SourceFailure::Parse)?.to_string(),
            token: fields[1]
                .as_str()
                .filter(|s| !s.is_empty() && s.len() <= 4096)
                .ok_or(SourceFailure::Parse)?
                .into(),
            expires: Instant::now() + Duration::from_millis(ttl),
            sequence: 0,
        })
    }

    fn request(&mut self, text: &str, target: &str) -> park_net::Request {
        self.sequence += 1;
        let mut url = Url::parse("https://www.bing.com/ttranslatev3").unwrap();
        url.query_pairs_mut().extend_pairs([
            ("isVertical", "1"),
            ("IG", self.ig.as_str()),
            ("IID", &format!("{}.{}", self.iid, self.sequence)),
        ]);
        let body = url::form_urlencoded::Serializer::new(String::new())
            .extend_pairs([
                ("fromLang", "auto-detect"),
                ("to", target),
                ("text", text),
                ("key", &self.key),
                ("token", &self.token),
            ])
            .finish();
        let mut req = translation_request(url, Some(body));
        req.headers
            .insert(http::header::REFERER, HeaderValue::from_static(BING_PAGE));
        req.headers.insert(
            http::header::ORIGIN,
            HeaderValue::from_static("https://www.bing.com"),
        );
        req
    }
}

fn bing_target(target: &str) -> &str {
    match target {
        "zh-CN" => "zh-Hans",
        "zh-TW" => "zh-Hant",
        _ => target,
    }
}

// Bing can collapse blank lines. Only restore them if every nonblank line maps
// to one translated line, so no sentence is dropped or duplicated.
fn restore_lines(source: &str, translated: &str) -> String {
    if !source.contains('\n') {
        return translated.to_owned();
    }
    let mut lines = translated.lines().filter(|s| !s.trim().is_empty());
    let mut out = String::new();
    for line in source.split_inclusive('\n') {
        if line.trim().is_empty() {
            out.push_str(line);
            continue;
        }
        let Some(next) = lines.next() else {
            return translated.to_owned();
        };
        out.push_str(next.trim_end());
        if line.ends_with("\r\n") {
            out.push_str("\r\n");
        } else if line.ends_with('\n') {
            out.push('\n');
        }
    }
    if lines.next().is_some() {
        translated.to_owned()
    } else {
        out
    }
}

#[derive(Default)]
struct Cooldown(std::sync::Mutex<Option<Instant>>);

impl Cooldown {
    fn active(&self) -> Result<bool> {
        Ok(self
            .0
            .lock()
            .map_err(|_| SourceFailure::Unavailable)?
            .is_some_and(|t| t > Instant::now()))
    }
    fn limit(&self, seconds: u64) -> SourceFailure {
        let until = Instant::now() + Duration::from_secs(seconds.clamp(30, 86400));
        if let Ok(mut state) = self.0.lock() {
            *state = Some(state.map_or(until, |old| old.max(until)));
        }
        SourceFailure::Limit
    }

    fn check(
        &self,
        result: std::result::Result<park_net::Response, park_net::Error>,
    ) -> Result<park_net::Response> {
        use park_net::Error;
        let response = result.map_err(|error| match error {
            Error::Cancelled => SourceFailure::Cancelled,
            Error::Dns | Error::Connection | Error::Timeout => SourceFailure::Network,
            _ => SourceFailure::Unavailable,
        })?;
        match response.status.as_u16() {
            200..=299 => Ok(response),
            429 => Err(self.limit(
                response
                    .headers
                    .get("retry-after")
                    .and_then(|v| v.to_str().ok())
                    .and_then(|v| v.trim().parse().ok())
                    .unwrap_or(30),
            )),
            404 | 405 | 408 | 410 | 500 | 502 | 503 | 504 => Err(SourceFailure::Network),
            _ => Err(SourceFailure::Unavailable),
        }
    }
}

#[derive(Default)]
struct BuiltIn {
    google: Cooldown,
    microsoft: Cooldown,
    form: Mutex<Option<BingForm>>,
}

impl BuiltIn {
    async fn translate<F, Fut>(&self, text: &str, target: &str, send: F) -> Result<String>
    where
        F: Fn(&'static str, park_net::Request, usize, Duration) -> Fut,
        Fut: std::future::Future<Output = std::result::Result<park_net::Response, park_net::Error>>,
    {
        if !self.google.active()? {
            let primary = send(
                GOOGLE_WEB,
                google_request(text, target),
                MAX_REPLY,
                Duration::from_secs(8),
            )
            .await;
            match self.google.check(primary) {
                Ok(reply) => return web_translation(&reply.body),
                Err(SourceFailure::Network | SourceFailure::Limit) => {}
                Err(error) => return Err(error),
            }
        }
        if self.microsoft.active()? {
            return Err(SourceFailure::Limit);
        }
        let to = bing_target(target);
        // Bound form acquisition, including the wait behind another caller,
        // and translation together. Long passages can take ten seconds.
        tokio::time::timeout(Duration::from_secs(12), async {
            let (request, version) = {
                let mut guard = self.form.lock().await;
                if self.microsoft.active()? {
                    return Err(SourceFailure::Limit);
                }
                if guard.as_ref().is_none_or(|f| f.expires <= Instant::now()) {
                    let page = translation_request(Url::parse(BING_PAGE).unwrap(), None);
                    let reply = self
                        .microsoft
                        .check(send(BING, page, 1024 * 1024, Duration::from_secs(6)).await)?;
                    *guard = Some(BingForm::parse(&reply.body)?);
                }
                let form = guard.as_mut().ok_or(SourceFailure::Parse)?;
                (form.request(text, to), form.expires)
            };
            let response = self
                .microsoft
                .check(send(BING, request, MAX_REPLY, Duration::from_secs(12)).await);
            let result = response.and_then(|reply| {
                let data: Value =
                    serde_json::from_slice(&reply.body).map_err(|_| SourceFailure::Parse)?;
                if data["statusCode"] == 429 {
                    return Err(self.microsoft.limit(30));
                }
                let pair = &data[0]["translations"][0];
                if pair["to"] != to {
                    return Err(SourceFailure::Parse);
                }
                let out = pair["text"]
                    .as_str()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or(SourceFailure::Parse)?;
                Ok(restore_lines(text, out))
            });
            if matches!(
                result,
                Err(SourceFailure::Parse | SourceFailure::Unavailable)
            ) {
                let mut guard = self.form.lock().await;
                if guard.as_ref().is_some_and(|f| f.expires == version) {
                    *guard = None;
                }
            }
            result
        })
        .await
        .map_err(|_| SourceFailure::Timeout)?
    }
}

fn web_translation(bytes: &[u8]) -> Result<String> {
    let body = std::str::from_utf8(bytes).map_err(|_| SourceFailure::Unavailable)?;
    // batchexecute may prefix each JSON line with its byte count.
    for line in body
        .trim_start_matches('\u{feff}')
        .trim_start_matches(")]}'")
        .lines()
    {
        let line = line.trim();
        if line.is_empty() || line.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let rows: Vec<Value> =
            serde_json::from_str(line).map_err(|_| SourceFailure::Unavailable)?;
        for row in rows {
            if row[0] != "wrb.fr" || row[1] != TRANSLATE_RPC {
                continue;
            }
            let data: Value =
                serde_json::from_str(row[2].as_str().ok_or(SourceFailure::Unavailable)?)
                    .map_err(|_| SourceFailure::Unavailable)?;
            let parts = data[1][0][0][5]
                .as_array()
                .ok_or(SourceFailure::Unavailable)?;
            let mut text = String::new();
            for part in parts {
                let sentence = part[0].as_str().ok_or(SourceFailure::Unavailable)?;
                // The flag adds a space before this sentence. Newlines are literal.
                if part[2] == true && !text.is_empty() {
                    text.push(' ');
                }
                text.push_str(sentence);
            }
            if !text.trim().is_empty() {
                return Ok(text.trim().to_owned());
            }
        }
    }
    Err(SourceFailure::Unavailable)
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
            if !park_net::valid_model_endpoint(&base)
                || model.is_empty()
                || model.len() > 200
                || key.len() > 4096
                || key.chars().any(|c| c.is_control())
                || (!base.starts_with("https://") && !key.is_empty())
            {
                return Err(SourceFailure::Configuration);
            }
            Some(CustomTranslation { base, model, key })
        } else {
            None
        };
        cache.custom = next;
        Ok(())
    }

    /// Called only for opt-in aggregate queries. The regular translator coalesces
    /// simultaneous requests for the same term and language across sites.
    pub fn search_terms(
        &self,
        text: String,
        language: String,
        request: Arc<Request>,
    ) -> Vec<String> {
        let mut terms = vec![text.clone()];
        let Some(script) = park_domain::search_keyword_script(&text) else {
            return terms;
        };
        for target in park_domain::site_search_targets(&language, script) {
            if request.cancelled.is_cancelled() {
                break;
            }
            let word = park_domain::curated_search_translation(&text, target)
                .map(str::to_owned)
                .or_else(|| {
                    self.translate_text(text.clone(), target.into(), request.clone())
                        .ok()
                });
            if let Some(word) = word {
                let term = park_domain::normalize_search_translation(&text, target, &word);
                if !term.is_empty()
                    && term.len() <= 512
                    && !term.chars().any(char::is_control)
                    && !terms.iter().any(|old| old.eq_ignore_ascii_case(&term))
                {
                    terms.push(term);
                }
            }
        }
        terms
    }

    pub fn translate_text(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
    ) -> Result<String> {
        self.translate(text, target, request, true)
    }

    /// Readers with a chapter store commit passages through save_novel_translation.
    /// Keep a single durable copy and retain the existing partial-chapter format.
    pub fn translate_novel_passage(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
    ) -> Result<String> {
        self.translate(text, target, request, false)
    }
}

// The Windows reader uses the content database for both automatic and bilingual
// translation. Restore all available passages before a missing segment can fail.
#[cfg(target_os = "windows")]
#[uniffi::export]
impl SourceService {
    pub fn cached_novel_passages(
        &self,
        text: String,
        target: String,
    ) -> Result<Vec<crate::TranslatedPassage>> {
        let mut saved = Vec::new();
        let mut start = 0;
        for part in park_domain::translation_segments(&text) {
            let piece = &text[part.source];
            let end = start + piece.encode_utf16().count() as i64;
            if part.translate {
                let mut cache = self
                    .translations
                    .lock()
                    .map_err(|_| SourceFailure::Unavailable)?;
                let key = cache.key(piece, &target);
                if let Some(translation) = cache.lookup(&key)? {
                    saved.push(crate::TranslatedPassage {
                        start,
                        end,
                        translation,
                    });
                }
            }
            start = end;
        }
        Ok(saved)
    }
}

impl SourceService {
    fn translate(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
        persist_result: bool,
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
        let (custom, key, built_in, persist, gate) = {
            let mut cache = state()?;
            let key = cache.key(&text, &target);
            (
                cache.custom.clone(),
                key,
                cache.built_in.clone(),
                persist_result && cache.can_save(),
                cache.gate(&key),
            )
        };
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
        let (target, text) = (target.as_str(), text.as_str());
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
            let mut truncated = false;
            self.routes
                .runtime
                .block_on(self.routes.transport.model_reply(
                    &cfg.base,
                    &cfg.key,
                    payload,
                    &request.cancelled,
                    |delta| {
                        if output.len() + delta.len() <= 16_384 {
                            output.push_str(&delta);
                        } else {
                            truncated = true;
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
            if truncated || output.is_empty() {
                return Err(SourceFailure::Unavailable);
            }
            finalize_translation(target, output)
        } else {
            let session = self
                .routes
                .sessions
                .partition("_translation", Purpose::Translation)
                .map_err(|_| SourceFailure::Storage)?;
            let transport = &self.routes.transport;
            let session = &session;
            let cancel = &request.cancelled;
            let raw = self.routes.runtime.block_on(async {
                tokio::select! {
                    biased;
                    _=cancel.cancelled()=>Err(SourceFailure::Cancelled),
                    result=built_in.translate(text,target,|host,req,limit,timeout| async move {
                        transport.execute(session,&[host.to_owned()],req,limit,timeout,cancel).await
                    })=>result,
                }
            })?;
            finalize_translation(target, raw)
        };
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        if translated.trim().is_empty() {
            return Err(SourceFailure::Parse);
        }
        if persist {
            let mut cache = state()?;
            if cache.can_save() {
                cache.save(key, &translated)?;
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
    fn translation_encodes_the_entire_web_query_in_the_form() {
        let source = "猫 & dog + 50%?\n\"🌞\"";
        let req = google_request(source, "zh-CN");
        assert_eq!(req.method, http::Method::POST);
        assert!(!req.follow_redirects);
        assert_eq!(req.url.query(), Some("rpcids=MkEWBc"));
        let form: HashMap<_, _> = url::form_urlencoded::parse(req.body.as_ref().unwrap()).collect();
        let batch: Value = serde_json::from_str(&form["f.req"]).unwrap();
        assert_eq!(batch[0][0][0], "MkEWBc");
        let args: Value = serde_json::from_str(batch[0][0][1].as_str().unwrap()).unwrap();
        assert_eq!(args, json!([[source, "auto", "zh-CN", true], [null]]));
    }

    #[test]
    fn translation_reads_only_the_requested_rpc_and_preserves_sentence_spacing() {
        let parts = json!([["Sunny."], ["Warm.", null, true], ["\nRain tomorrow."]]);
        let payload = json!([null, [[[null, null, null, null, null, parts]]]]).to_string();
        let rows = json!([["wrb.fr", "other", "ignore"], ["wrb.fr", "MkEWBc", payload]]);
        let framed = format!(")]}}'\n\n{}\n{rows}\n", rows.to_string().len());
        assert_eq!(
            web_translation(framed.as_bytes()).unwrap(),
            "Sunny. Warm.\nRain tomorrow."
        );
        for invalid in [
            "",
            "<html>error</html>",
            r#"[["wrb.fr","other","[]"]]"#,
            r#"[["wrb.fr","MkEWBc",null]]"#,
            r#"[["wrb.fr","MkEWBc","[]"]]"#,
        ] {
            assert!(web_translation(invalid.as_bytes()).is_err());
        }
    }

    fn bing_reply(req: &park_net::Request) -> park_net::Response {
        let mut response = reply(200);
        assert!(!req.follow_redirects);
        if req.method == http::Method::GET {
            assert_eq!(req.url.as_str(), BING_PAGE);
            response.body=br#"IG:"ABCDEF";data-iid="translator.1";params_AbusePreventionHelper = [42,"demo",60000];"#.as_slice().into();
        } else {
            let params: HashMap<_, _> =
                url::form_urlencoded::parse(req.body.as_ref().unwrap()).collect();
            assert_eq!(params["to"], "zh-Hans");
            assert_eq!(params["text"], "Hello\n\nworld");
            assert_eq!(params["token"], "demo");
            response.body = json!([{"translations":[{"to":"zh-Hans","text":"你好\n世界"}]}])
                .to_string()
                .into();
        }
        response
    }

    #[tokio::test]
    async fn translation_falls_back_on_limits_and_restores_google() {
        use std::cell::Cell;
        let providers = BuiltIn::default();
        let calls = Cell::new(0);
        let forms = Cell::new(0);
        let send = |host, req: park_net::Request, _, _| {
            let response = if host == GOOGLE_WEB {
                calls.set(calls.get() + 1);
                reply(429)
            } else {
                assert_eq!(host, BING);
                if req.method == http::Method::GET {
                    forms.set(forms.get() + 1);
                }
                bing_reply(&req)
            };
            std::future::ready(Ok(response))
        };
        for _ in 0..2 {
            assert_eq!(
                providers
                    .translate("Hello\n\nworld", "zh-CN", send)
                    .await
                    .unwrap(),
                "你好\n\n世界"
            );
        }
        assert_eq!((calls.get(), forms.get()), (1, 1));
        providers.microsoft.limit(30);
        assert!(matches!(
            providers.translate("Hello", "en", send).await,
            Err(SourceFailure::Limit)
        ));
        *providers.google.0.lock().unwrap() = Some(Instant::now());
        let result = providers
            .translate("Hello", "zh-TW", |host, _, _, _| {
                assert_eq!(host, GOOGLE_WEB);
                let mut res = reply(200);
                let data = json!([null, [[[null, null, null, null, null, [["歡迎"]]]]]]);
                res.body = json!([["wrb.fr", TRANSLATE_RPC, data.to_string()]])
                    .to_string()
                    .into();
                std::future::ready(Ok(res))
            })
            .await
            .unwrap();
        assert_eq!(result, "歡迎");
        assert_eq!(bing_target("zh-TW"), "zh-Hant");
        assert_eq!(finalize_translation("zh-CN", "繁體問候".into()), "繁体问候");
    }

    #[tokio::test]
    async fn translation_never_switches_on_denial_tls_or_cancellation() {
        for error in [
            Ok(reply(403)),
            Ok(reply(301)),
            Ok(reply(400)),
            Err(park_net::Error::Tls),
            Err(park_net::Error::Blocked),
            Err(park_net::Error::Cancelled),
        ] {
            let result = BuiltIn::default()
                .translate("Hello", "ja", |host, _, _, _| {
                    assert_eq!(host, GOOGLE_WEB);
                    std::future::ready(match &error {
                        Ok(r) => Ok(reply(r.status.as_u16())),
                        Err(e) => Err(*e),
                    })
                })
                .await;
            assert!(result.is_err());
        }
        for error in [
            park_net::Error::Connection,
            park_net::Error::Dns,
            park_net::Error::Timeout,
        ] {
            let text = BuiltIn::default()
                .translate("Hello\n\nworld", "zh-CN", |host, req, _, _| {
                    std::future::ready(if host == GOOGLE_WEB {
                        Err(error)
                    } else {
                        Ok(bing_reply(&req))
                    })
                })
                .await
                .unwrap();
            assert_eq!(text, "你好\n\n世界");
        }
    }
}
