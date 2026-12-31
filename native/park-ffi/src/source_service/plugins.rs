use super::*;
use crate::recovery::{Browser, RecoveryBrowser};
use park_runtime::{release, PluginPreview};
use park_storage::plugins::same_installation;
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    sync::{LazyLock, Mutex},
};

#[uniffi::export(callback_interface)]
pub trait BundledScripts: Send + Sync {
    fn asset(&self, name: String) -> Option<Vec<u8>>;
}
pub(super) static CONTRACT: LazyLock<Value> =
    LazyLock::new(|| serde_json::from_str(park_domain::PUBLIC_CONTRACT).expect("public contract"));
pub(super) fn api() -> u64 {
    CONTRACT["sourceProtocol"]["apiVersion"].as_u64().unwrap()
}
pub(super) fn base() -> &'static str {
    CONTRACT["officialRepositories"]["base"].as_str().unwrap()
}
/// 账号改名前已发布的官方索引仍带旧地址；识别时兼容旧前缀，下载一律改用当前地址。
pub(super) fn official_rest(raw: &str) -> Option<&str> {
    raw.strip_prefix(base())
        .or_else(|| raw.strip_prefix(CONTRACT["officialRepositories"]["legacyBase"].as_str()?))
        .and_then(|s| s.strip_prefix('/'))
}
fn value<'a>(row: &'a Value, field: &str) -> Result<&'a str> {
    row[field].as_str().ok_or(SourceFailure::Unsupported)
}
// Metadata searches can aggregate several full catalogues in one invocation.
pub(super) fn browse_budget(method: &str, request: &Request) -> Invocation {
    if method == "metadataSearch" {
        request.invocation(75)
    } else {
        budget(request)
    }
}

pub(super) fn budget(request: &Request) -> Invocation {
    request.invocation(45)
}

fn reviewed_installation<'a>(registry: &'a Value, expected: &Value) -> Option<&'a Value> {
    registry["sources"]
        .as_array()?
        .iter()
        .find(|row| row["key"] == expected["key"])
        .filter(|row| same_installation(Some(row), Some(expected)))
}

#[derive(Object)]
pub struct PluginChange {
    old: Value,
    entry: Option<Value>,
}
#[derive(Object)]
pub struct PluginUpdates {
    items: Vec<Arc<PluginChange>>,
    incomplete: bool,
}
#[uniffi::export]
impl PluginUpdates {
    pub fn items(&self) -> Vec<Arc<PluginChange>> {
        self.items.clone()
    }
    pub fn incomplete(&self) -> bool {
        self.incomplete
    }
}
#[uniffi::export]
impl PluginChange {
    pub fn description(&self) -> String {
        json!({"existing":self.old,"entry":self.entry}).to_string()
    }
}
#[derive(Object)]
pub struct PluginOffer {
    preview: Option<PluginPreview>,
    removed: Option<Value>,
    origin: String,
}
#[uniffi::export]
impl PluginOffer {
    pub fn description(&self) -> String {
        match &self.preview {
            Some(p)=>json!({"manifest":p.manifest,"existing":p.existing,"url":p.url,"sha256":p.sha256,"origin":self.origin,
                "scriptBytes":p.script_len(),"resetPrivateState":p.resets_private_state(&self.origin)}).to_string(),
            None=>json!({"existing":self.removed,"withdrawn":true,"personal":self.origin=="url"}).to_string()
        }
    }
}

fn valid_entry(row: &Value, channel: &str) -> bool {
    let Some(key) = row["key"]
        .as_str()
        .filter(|s| park_storage::recovery::valid_key(s))
    else {
        return false;
    };
    let Some(raw) = row["url"].as_str() else {
        return false;
    };
    let Some(rest) = official_rest(raw) else {
        return false;
    };
    let Some((commit, path)) = rest.split_once('/') else {
        return false;
    };
    if commit.len() != 40
        || !commit.bytes().all(|b| b.is_ascii_hexdigit())
        || path != format!("assets/sources/{key}.js")
    {
        return false;
    }
    let versions_valid = row["name"].as_str().is_some_and(|s| !s.trim().is_empty())
        && ["version", "minAppVersion"]
            .iter()
            .all(|k| row[k].as_str().is_some_and(|s| release(s).is_ok()))
        && row.get("maxAppVersion").is_none_or(|value| {
            value.is_null() || {
                value.as_str().is_some_and(|max| {
                    release(max).is_ok()
                        && release(max).unwrap()
                            > release(row["minAppVersion"].as_str().unwrap()).unwrap()
                })
            }
        });
    versions_valid
        && row["apiVersion"].as_u64().is_some_and(|v| v > 0)
        && row["sha256"]
            .as_str()
            .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
        && ["rankingOnly", "reverseSearchOnly", "metadataOnly"]
            .iter()
            .all(|k| row.get(k).is_none_or(Value::is_boolean))
        && row["rankingOnly"] != true
        && (row["reverseSearchOnly"] == true) == (channel == "reverse-search")
        && (row["metadataOnly"] == true) == (channel == "metadata")
}
impl SourceService {
    fn repository_bytes(
        &self,
        address: &str,
        official: bool,
        request: &Request,
    ) -> Result<Vec<u8>> {
        self.repository_resource(address, official, request, 4 * 1024 * 1024)
    }

    pub(super) fn repository_resource(
        &self,
        address: &str,
        official: bool,
        request: &Request,
        limit: usize,
    ) -> Result<Vec<u8>> {
        let url = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
        if !park_net::public_https(&url) {
            return Err(SourceFailure::Unsupported);
        }
        let domain = url.host_str().unwrap().to_owned();
        let session = self
            .routes
            .sessions
            .partition("_repository", Purpose::Repository)
            .map_err(|_| SourceFailure::Storage)?;
        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                &session,
                &[domain],
                park_net::Request {
                    url: url.clone(),
                    method: "GET".parse().unwrap(),
                    headers: Default::default(),
                    body: None,
                    connect_address: None,
                    follow_redirects: !official,
                },
                limit,
                Duration::from_secs(30),
                &request.cancelled,
            ))
            .map_err(|e| {
                if e == park_net::Error::Cancelled {
                    SourceFailure::Cancelled
                } else {
                    SourceFailure::Unavailable
                }
            })?;
        if !response.status.is_success() || official && response.url != url {
            return Err(SourceFailure::Unavailable);
        }
        Ok(response.body.to_vec())
    }
}
#[uniffi::export]
impl SourceService {
    pub fn plugin_registry(&self, request: Arc<Request>) -> Result<String> {
        Ok(self.catalog.management(&budget(&request))?.to_string())
    }
    pub fn library_source_kinds(
        &self,
        keys: Vec<String>,
        request: Arc<Request>,
    ) -> Result<std::collections::HashMap<String, String>> {
        Ok(self.catalog.library_source_kinds(&keys, budget(&request))?)
    }
    pub fn plugin_manifest(&self, key: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .management_manifest(&key, budget(&request))?
            .to_string())
    }
    pub fn plugin_description(&self, key: String, request: Arc<Request>) -> Result<String> {
        let manifest = self.catalog.management_manifest(&key, budget(&request))?;
        Ok(serde_json::json!({
            "name": manifest["name"],
            "category": manifest["category"],
            "description": manifest["description"]
        })
        .to_string())
    }
    pub fn plugin_descriptions(&self, keys: Vec<String>, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .management_descriptions(&keys, || budget(&request))?
            .to_string())
    }
    pub fn clear_site_cookies(
        &self,
        key: String,
        browser: Box<dyn RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self
            .catalog
            .clear_site_cookies(&key, &Browser(browser.as_ref()), budget(&request))?)
    }
    pub fn move_plugin(
        &self,
        key: String,
        anchor: String,
        after: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self
            .catalog
            .move_site(&key, &anchor, after, &budget(&request))?)
    }
    pub fn reset_plugin_order(&self, bundled: Vec<String>, request: Arc<Request>) -> Result<()> {
        Ok(self.catalog.reset_order(&bundled, &budget(&request))?)
    }
    pub fn set_plugin_enabled(
        &self,
        key: String,
        enabled: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self.catalog.set_enabled(&key, enabled, &budget(&request))?)
    }
    pub fn edit_plugins(
        &self,
        keys: Vec<String>,
        action: String,
        category: Option<String>,
        request: Arc<Request>,
    ) -> Result<()> {
        if category.as_ref().is_some_and(|key| {
            !park_domain::settings::discovery_domains(&[], "all", "all").contains(key)
        }) {
            return Err(SourceFailure::Unsupported);
        }
        Ok(self
            .catalog
            .edit_sites(&keys, &action, category.as_deref(), &budget(&request))?)
    }
    pub fn plugin_repository(&self, address: String, request: Arc<Request>) -> Result<String> {
        let mut entries = self.repository_entries(&address, &request)?;
        let registry = self.catalog.management(&budget(&request))?;
        for entry in &mut entries {
            if let Some(old) = registry["sources"]
                .as_array()
                .unwrap()
                .iter()
                .find(|row| row["key"] == entry["key"] && can_link_repository(row, entry))
            {
                entry["linkVersion"] = old["version"].clone();
            }
        }
        Ok(Value::Array(entries).to_string())
    }

    pub fn link_plugin_repository(
        &self,
        address: String,
        keys: Vec<String>,
        request: Arc<Request>,
    ) -> Result<()> {
        let rows = self.repository_entries(&address, &request)?;
        let registry = self.catalog.management(&budget(&request))?;
        let mut expected = Vec::new();
        for key in keys {
            let old = registry["sources"]
                .as_array()
                .unwrap()
                .iter()
                .find(|row| row["key"] == key)
                .ok_or(SourceFailure::Unsupported)?;
            let mut candidates = rows.iter().filter(|row| row["key"] == key);
            let entry = candidates.next().ok_or(SourceFailure::Unsupported)?;
            if candidates.next().is_some() || !can_link_repository(old, entry) {
                return Err(SourceFailure::Unsupported);
            }
            expected.push(old.clone());
        }
        Ok(self
            .catalog
            .link_repository(&expected, &address, &budget(&request))?)
    }
}
impl SourceService {
    fn repository_entries(&self, address: &str, request: &Request) -> Result<Vec<Value>> {
        let base = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
        let doc: Value = serde_json::from_slice(&self.repository_bytes(address, false, request)?)
            .map_err(|_| SourceFailure::Unsupported)?;
        let rows = doc
            .get("sources")
            .unwrap_or(&doc)
            .as_array()
            .filter(|rows| rows.len() <= 4096)
            .ok_or(SourceFailure::Unsupported)?;
        let mut result = Vec::with_capacity(rows.len());
        for row in rows {
            let path = row["url"]
                .as_str()
                .or_else(|| row["file"].as_str())
                .ok_or(SourceFailure::Unsupported)?;
            let url = base.join(path).map_err(|_| SourceFailure::Unsupported)?;
            if !park_net::public_https(&url) {
                return Err(SourceFailure::Unsupported);
            }
            if row.get("sha256").is_some()
                && !row["sha256"]
                    .as_str()
                    .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            {
                return Err(SourceFailure::Unsupported);
            }
            result.push(json!({
                "name":row["name"].as_str().or(row["key"].as_str()).unwrap_or(path),
                "repositoryUrl":address, "url":url.as_str(), "sha256":row["sha256"],
                "key":row["key"], "version":row["version"], "apiVersion":row["apiVersion"],
                "minAppVersion":row["minAppVersion"], "maxAppVersion":row["maxAppVersion"],
                "category":row["category"].as_str(), "type":row["type"].as_str(),
                "description":row["description"].as_str()
            }));
        }
        Ok(result)
    }
}
#[uniffi::export]
impl SourceService {
    pub fn load_bundled_plugins(
        &self,
        index: String,
        assets: Box<dyn BundledScripts>,
        request: Arc<Request>,
    ) -> Result<()> {
        let list: Value = serde_json::from_str(&index).map_err(|_| SourceFailure::Unsupported)?;
        if list["apiVersion"] != api() {
            return Err(SourceFailure::Unsupported);
        }
        self.catalog
            .seed(&list, |name| assets.asset(name.into()), &budget(&request))?;
        Ok(())
    }
    pub fn preview_plugin_file(
        &self,
        bytes: Vec<u8>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let p = self
            .catalog
            .preview(bytes, String::new(), None, api(), &app, budget(&request))?;
        p.validate_origin("url")?;
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: "url".into(),
        }))
    }
    pub fn preview_plugin_url(
        &self,
        url: String,
        expected_sha256: Option<String>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        self.preview_repository_plugin(url, expected_sha256, None, None, app, request)
    }
    pub fn preview_repository_plugin(
        &self,
        url: String,
        expected_sha256: Option<String>,
        repository_url: Option<String>,
        expected_key: Option<String>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        if let Some(address) = &repository_url {
            let base = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
            if !park_net::public_https(&base) {
                return Err(SourceFailure::Unsupported);
            }
        }
        let bytes = self.repository_bytes(&url, false, &request)?;
        let mut p = self.catalog.preview(
            bytes,
            url,
            expected_sha256.as_deref(),
            api(),
            &app,
            budget(&request),
        )?;
        if expected_key.is_some_and(|key| p.manifest["key"] != key) {
            return Err(SourceFailure::Unsupported);
        }
        p.repository_url = repository_url;
        p.validate_origin("url")?;
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: "url".into(),
        }))
    }
    pub fn check_plugin_updates(&self, request: Arc<Request>) -> Result<Arc<PluginUpdates>> {
        let mut entries = HashMap::new();
        let mut seen = HashSet::new();
        let mut incomplete = false;
        for channel in CONTRACT["officialRepositories"]["channels"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(Value::as_str)
        {
            let bytes = match self.repository_bytes(
                &format!("{}/{channel}/index.json", base()),
                true,
                &request,
            ) {
                Ok(v) => v,
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => {
                    incomplete = true;
                    continue;
                }
            };
            let index: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
            let Some(rows) = index["sources"]
                .as_array()
                .filter(|_| index["apiVersion"] == api())
            else {
                incomplete = true;
                continue;
            };
            for row in rows {
                let key = row["key"].as_str().unwrap_or("");
                if !seen.insert(key.to_owned()) {
                    entries.remove(key);
                    incomplete = true;
                    continue;
                }
                if !valid_entry(row, channel) {
                    incomplete = true;
                    continue;
                }
                if !self.catalog.is_compatible(row) {
                    continue;
                }
                let mut row = row.clone();
                if let Some(rest) = row["url"].as_str().and_then(official_rest) {
                    row["url"] = json!(format!("{}/{rest}", base()));
                }
                entries.insert(key.to_owned(), row);
            }
        }
        let list = self.catalog.management(&budget(&request))?;
        let mut items = Vec::new();
        for old in list["sources"].as_array().unwrap() {
            if !park_storage::plugins::is_official(old) {
                continue;
            }
            let key = value(old, "key")?;
            let entry = entries.get(key);
            match entry {
                Some(e)
                    if release(value(e, "version")?)?
                        > release(old["version"].as_str().unwrap_or("0.0.0"))? =>
                {
                    ()
                }
                // An incompatible release is still published. It must never trigger removal.
                None if !incomplete && !seen.contains(key) => (),
                _ => continue,
            }
            items.push(Arc::new(PluginChange {
                old: old.clone(),
                entry: entry.cloned(),
            }));
        }
        Ok(Arc::new(PluginUpdates { items, incomplete }))
    }
    pub fn check_all_plugin_updates(
        &self,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginUpdates>> {
        let official = self.check_plugin_updates(request.clone())?;
        let mut items = official.items();
        let mut incomplete = official.incomplete();
        let registry = self.catalog.management(&budget(&request))?;
        let mut repositories = HashMap::new();
        for old in registry["sources"].as_array().unwrap() {
            if park_storage::plugins::is_official(old)
                || old["url"].as_str().is_none_or(str::is_empty)
            {
                continue;
            }
            if request.cancelled.is_cancelled() {
                return Err(SourceFailure::Cancelled);
            }
            let result = if let Some(address) = old["repositoryUrl"].as_str() {
                let entries = repositories
                    .entry(address)
                    .or_insert_with(|| self.repository_entries(address, &request).ok());
                entries
                    .as_ref()
                    .ok_or(SourceFailure::Unavailable)
                    .and_then(|rows| repository_update(old, rows))
            } else {
                self.direct_update(old, &app, &request)
            };
            match result {
                Ok(Some(entry)) if self.catalog.is_compatible(&entry) => {
                    items.push(Arc::new(PluginChange {
                        old: old.clone(),
                        entry: Some(entry),
                    }))
                }
                Ok(Some(_)) => (),
                Ok(None) => (),
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => incomplete = true,
            }
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        Ok(Arc::new(PluginUpdates { items, incomplete }))
    }
    pub fn preview_plugin_change(
        &self,
        change: Arc<PluginChange>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let registry = self.catalog.management(&budget(&request))?;
        let current =
            reviewed_installation(&registry, &change.old).ok_or(SourceFailure::Unavailable)?;
        let Some(entry) = &change.entry else {
            return Ok(Arc::new(PluginOffer {
                preview: None,
                removed: Some(current.clone()),
                origin: "official".into(),
            }));
        };
        let url = value(entry, "url")?;
        let official = park_storage::plugins::is_official(&change.old);
        let mut p = self.catalog.preview(
            self.repository_bytes(url, official, &request)?,
            url.into(),
            entry["sha256"].as_str(),
            api(),
            &app,
            budget(&request),
        )?;
        if !same_installation(p.existing.as_ref(), Some(current))
            || [
                "key",
                "version",
                "apiVersion",
                "minAppVersion",
                "maxAppVersion",
            ]
            .iter()
            .any(|k| !entry[k].is_null() && p.manifest[k] != entry[k])
        {
            return Err(SourceFailure::Unsupported);
        }
        p.repository_url = change.old["repositoryUrl"].as_str().map(str::to_owned);
        p.validate_origin(if official { "official" } else { "url" })?;
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: if official { "official" } else { "url" }.into(),
        }))
    }
    pub fn preview_installed_plugin(
        &self,
        expected: String,
        action: String,
        bundled: Option<Vec<u8>>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let old: Value = serde_json::from_str(&expected).map_err(|_| SourceFailure::Unsupported)?;
        let key = value(&old, "key")?;
        let registry = self.catalog.management(&budget(&request))?;
        let current = reviewed_installation(&registry, &old).ok_or(SourceFailure::Unsupported)?;
        let official = park_storage::plugins::is_official(&old);
        let (bytes, url, origin) = match action.as_str() {
            "uninstall" if !official => {
                return Ok(Arc::new(PluginOffer {
                    preview: None,
                    removed: Some(current.clone()),
                    origin: "url".into(),
                }))
            }
            "update" if !official => {
                let address = value(&old, "url")?;
                (
                    self.repository_bytes(address, false, &request)?,
                    address.to_owned(),
                    "url",
                )
            }
            "restore" if official => (
                bundled.ok_or(SourceFailure::Unsupported)?,
                String::new(),
                "builtin",
            ),
            _ => return Err(SourceFailure::Unsupported),
        };
        let mut preview = self
            .catalog
            .preview(bytes, url, None, api(), &app, budget(&request))?;
        if preview.manifest["key"] != key
            || !same_installation(preview.existing.as_ref(), Some(current))
        {
            return Err(SourceFailure::Unsupported);
        }
        if !official {
            preview.repository_url = old["repositoryUrl"].as_str().map(str::to_owned);
        }
        preview.validate_origin(origin)?;
        Ok(Arc::new(PluginOffer {
            preview: Some(preview),
            removed: None,
            origin: origin.into(),
        }))
    }
    pub fn confirm_plugin(
        &self,
        offer: Arc<PluginOffer>,
        browser: Box<dyn RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<()> {
        let bridge = Browser(browser.as_ref());
        if let Some(p) = &offer.preview {
            self.catalog
                .install(p, &offer.origin, Some(&bridge), budget(&request))?;
        } else if offer.origin == "url" {
            self.catalog.uninstall_personal(
                offer.removed.as_ref().ok_or(SourceFailure::Unsupported)?,
                Some(&bridge),
                budget(&request),
            )?;
        } else {
            self.catalog.withdraw(
                offer.removed.as_ref().ok_or(SourceFailure::Unsupported)?,
                Some(&bridge),
                budget(&request),
            )?;
        }
        Ok(())
    }
}

fn can_link_repository(old: &Value, entry: &Value) -> bool {
    fn github_repository(raw: &Value) -> Option<(String, String)> {
        let url = Url::parse(raw.as_str()?).ok()?;
        if !park_net::public_https(&url) || url.host_str()? != "raw.githubusercontent.com" {
            return None;
        }
        let mut segments = url.path_segments()?;
        let owner = segments.next()?.to_ascii_lowercase();
        let repo = segments.next()?.to_ascii_lowercase();
        if owner.is_empty() || repo.is_empty() || segments.count() < 2 {
            return None;
        }
        Some((owner, repo))
    }
    if park_storage::plugins::is_official(old)
        || !old["repositoryUrl"].is_null()
        || old["key"] != entry["key"]
    {
        return false;
    }
    let Some(repo) = github_repository(&old["url"]) else {
        return false;
    };
    let version = |row: &Value| row["version"].as_str().and_then(|s| release(s).ok());
    github_repository(&entry["repositoryUrl"]).as_ref() == Some(&repo)
        && github_repository(&entry["url"]).as_ref() == Some(&repo)
        && version(old)
            .zip(version(entry))
            .is_some_and(|(from, to)| to >= from)
}

fn repository_update(old: &Value, rows: &[Value]) -> Result<Option<Value>> {
    let mut candidates = rows.iter().filter(|row| row["key"] == old["key"]);
    let row = candidates.next().ok_or(SourceFailure::Unavailable)?;
    if candidates.next().is_some() {
        return Err(SourceFailure::Unsupported);
    }
    let newer = release(value(row, "version")?)? > release(value(old, "version")?)?;
    Ok(newer.then(|| row.clone()))
}

impl SourceService {
    // Existing direct URL installations have no index. Inspect the script before offering an update.
    fn direct_update(&self, old: &Value, app: &str, request: &Request) -> Result<Option<Value>> {
        let url = value(old, "url")?;
        let bytes = self.repository_bytes(url, false, request)?;
        let script = self
            .catalog
            .preview(bytes, url.into(), None, api(), app, budget(request))?;
        if !same_installation(script.existing.as_ref(), Some(old)) {
            return Err(SourceFailure::Unsupported);
        }
        let mut entry = script.manifest;
        entry["url"] = json!(url);
        entry["sha256"] = json!(script.sha256);
        repository_update(old, &[entry])
    }
}

// 安装有多个跳过分支，离开当前条目时统一更新计数。
struct BatchItem<'a>(&'a Request);
impl Drop for BatchItem<'_> {
    fn drop(&mut self) {
        self.0.finish_site_item();
    }
}

// 仓库只提供候选项。信任确认针对实际脚本、实际权限和当时的安装记录。
struct ReviewedPlugin {
    index: usize,
    key: String,
    url: String,
    digest: String,
    summary: Value,
    existing: Option<Value>,
    offer: Option<Arc<PluginOffer>>,
}

// 只在批量预览期间保存缓存预算，确认安装时无须再使用它。
struct ReviewBuffer {
    sites: HashMap<String, (ReviewedPlugin, usize)>,
    remaining: usize,
}

impl ReviewBuffer {
    fn has_earlier(&self, key: &str, index: usize) -> bool {
        self.sites
            .get(key)
            .is_some_and(|(site, _)| site.index < index)
    }

    fn accept(&mut self, mut site: ReviewedPlugin, size: usize) {
        // 同一站点以清单中最先通过校验的镜像为准，不受响应速度影响。
        if self.has_earlier(&site.key, site.index) {
            return;
        }
        if let Some((_, bytes)) = self.sites.remove(&site.key) {
            self.remaining += bytes;
        }
        let bytes = if size <= self.remaining {
            self.remaining -= size;
            size
        } else {
            site.offer = None;
            0
        };
        self.sites.insert(site.key.clone(), (site, bytes));
    }
}

#[derive(Object)]
pub struct RepositoryReview {
    catalog: Arc<SourceCatalog>,
    address: String,
    app: String,
    sites: Vec<ReviewedPlugin>,
}

fn review_summary(p: &PluginPreview, index: usize) -> Value {
    json!({
        "index":index,"key":p.manifest["key"],"name":p.manifest["name"],
        "version":p.manifest["version"],"domains":SourceService::declared_domains(&p.manifest),
        "host":Url::parse(&p.url).ok().and_then(|url| url.host_str().map(str::to_owned)),
        "previous":p.existing.as_ref().and_then(|r| r["version"].as_str()),
        "sha256":p.sha256
    })
}

#[uniffi::export]
impl RepositoryReview {
    pub fn description(&self) -> String {
        Value::Array(self.sites.iter().map(|site| site.summary.clone()).collect()).to_string()
    }
}

#[uniffi::export]
impl SourceService {
    pub fn preview_repository_batch(
        &self,
        address: String,
        entries: String,
        replacing: Vec<String>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<RepositoryReview>> {
        let entries: Vec<Value> =
            serde_json::from_str(&entries).map_err(|_| SourceFailure::Unsupported)?;
        if entries.is_empty() || entries.len() > 4096 {
            return Err(SourceFailure::Unsupported);
        }
        let replacing: HashSet<_> = replacing.into_iter().collect();
        // 仅在挑选候选项时锁定，下载和沙盒检查不会阻塞其他工作线程。
        let accepted = Mutex::new(ReviewBuffer {
            sites: HashMap::new(),
            remaining: 16 * 1024 * 1024,
        });
        site_batch::run(&request, entries.len(), 3, |index| {
            let entry = &entries[index];
            let Some(url) = entry["url"].as_str() else {
                return Ok(());
            };
            let expected = entry["key"].as_str();
            if let Some(key) = expected {
                let guard = accepted.lock().map_err(|_| SourceFailure::Storage)?;
                if guard.has_earlier(key, index) {
                    return Ok(());
                }
            }
            let offer = match self.preview_repository_plugin(
                url.into(),
                entry["sha256"].as_str().map(str::to_owned),
                Some(address.clone()),
                expected.map(str::to_owned),
                app.clone(),
                request.clone(),
            ) {
                Ok(offer) => offer,
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => return Ok(()),
            };
            let Some(p) = &offer.preview else {
                return Ok(());
            };
            let key = value(&p.manifest, "key")?.to_owned();
            if p.existing.is_some() != expected.is_some_and(|k| replacing.contains(k))
                || entry["version"]
                    .as_str()
                    .is_some_and(|v| p.manifest["version"] != v)
                || p.resets_private_state("url")
            {
                return Ok(());
            }
            let size = p.script_len() + p.manifest.to_string().len();
            let summary = review_summary(p, index);
            let site = ReviewedPlugin {
                index,
                key,
                url: url.into(),
                digest: p.sha256.clone(),
                existing: p.existing.clone(),
                summary,
                offer: Some(offer),
            };
            accepted
                .lock()
                .map_err(|_| SourceFailure::Storage)?
                .accept(site, size);
            Ok(())
        })?;
        let mut sites: Vec<_> = accepted
            .into_inner()
            .map_err(|_| SourceFailure::Storage)?
            .sites
            .into_values()
            .map(|(site, _)| site)
            .collect();
        sites.sort_unstable_by_key(|site| site.index);
        Ok(Arc::new(RepositoryReview {
            catalog: self.catalog.clone(),
            address,
            app,
            sites,
        }))
    }

    pub fn confirm_repository_batch(
        &self,
        review: Arc<RepositoryReview>,
        browser: Box<dyn RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<Vec<String>> {
        if !Arc::ptr_eq(&review.catalog, &self.catalog) {
            return Err(SourceFailure::Unsupported);
        }
        let bridge = Browser(browser.as_ref());
        let mut installed = Vec::new();
        request.begin_site_batch(review.sites.len());
        for site in &review.sites {
            if request.cancelled.is_cancelled() {
                return Err(SourceFailure::Cancelled);
            }
            let _item = BatchItem(&request);
            let offer = match &site.offer {
                Some(cached) => cached.clone(),
                None => match self.preview_repository_plugin(
                    site.url.clone(),
                    Some(site.digest.clone()),
                    Some(review.address.clone()),
                    Some(site.key.clone()),
                    review.app.clone(),
                    request.clone(),
                ) {
                    Ok(offer) => offer,
                    Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                    Err(_) => continue,
                },
            };
            let Some(p) = &offer.preview else { continue };
            if !same_installation(p.existing.as_ref(), site.existing.as_ref())
                || review_summary(p, site.index) != site.summary
            {
                continue;
            }
            if self
                .catalog
                .install(p, "url", Some(&bridge), budget(&request))
                .is_ok()
            {
                installed.push(site.key.clone());
            }
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        Ok(installed)
    }
}
