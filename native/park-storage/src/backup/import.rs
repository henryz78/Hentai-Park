use super::{
    library::{self, required},
    object, portable_settings, read_json, sources, Error, Object, Result,
};
use crate::{
    cookies::{self, Files},
    recovery::{valid_key, Partition},
};
use rusqlite::{params, Transaction};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet},
    io::Read,
    path::Path,
};
use url::Url;

pub struct DecodedBackup(Value);

// Early Web archives wrote milliseconds to the native section and kept
// novel offsets only in the accompanying Web section. Native archives never
// need this conversion. Never infer a unit from the magnitude of a position.
fn upgrade_web_library(data: &mut Value) {
    if data.get("webLibraryVersion").is_some()
        || data
            .pointer("/webBackup/manifest/format")
            .and_then(Value::as_str)
            != Some("hentai-park-web-backup")
    {
        return;
    }
    let mut library = data["library"].take();
    let offsets: BTreeMap<_, _> = data["webBackup"]["chapters"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|c| {
            Some((
                (
                    c["source"].as_str()?,
                    c["work_id"].as_str()?,
                    c["chapter_id"].as_str()?,
                ),
                c["text_offset"].as_u64()?,
            ))
        })
        .collect();
    for section in ["chapters", "history"] {
        for row in library
            .get_mut(section)
            .and_then(Value::as_array_mut)
            .into_iter()
            .flatten()
        {
            for key in ["position", "duration"] {
                if let Some(ms) = row[key].as_u64() {
                    row[key] = Value::from(ms.saturating_add(500) / 1000);
                }
            }
            if section == "chapters" && row["lastPage"].is_null() {
                if let (Some(src), Some(work), Some(chapter)) = (
                    row["source"].as_str(),
                    row["workId"].as_str(),
                    row["chapterId"].as_str(),
                ) {
                    if let Some(&offset) = offsets.get(&(src, work, chapter)) {
                        row["lastPage"] = Value::from(offset);
                    }
                }
            }
        }
    }
    data["library"] = library;
}

impl DecodedBackup {
    /// 在取得恢复锁之前完成身份认证，错误密码不会触碰书库或会话。
    pub fn open(path: &Path, password: Option<&str>, cancelled: impl Fn() -> bool) -> Result<Self> {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let stream = super::envelope::open(path, password, &cancelled)?;
        Self::read(stream, cancelled)
    }

    /// Archive decoding uses no library state. Open the recovery gate only for planning and apply.
    pub fn read(stream: impl Read, cancelled: impl Fn() -> bool) -> Result<Self> {
        use super::cancel_read::CancelRead;
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let compressed = CancelRead::new(stream, &cancelled);
        let decoded = CancelRead::new(super::envelope::decode(compressed), &cancelled);
        let parsed = serde_json::from_reader(std::io::BufReader::new(decoded));
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let mut data: Value = parsed?;
        if data["format"] != "parkbak" || data["version"].as_i64() != Some(1) {
            return Err(Error::Invalid);
        }
        // Local script imports can be recorded as URL sources with an empty
        // address. Preserve their settings and ordering in the archive
        // without advertising an install/update URL to any consumer.
        if let Some(rows) = data
            .pointer_mut("/sources/sources")
            .and_then(Value::as_array_mut)
        {
            for row in rows.iter_mut().filter_map(Value::as_object_mut) {
                if row.get("origin").and_then(Value::as_str) == Some("url")
                    && row.get("url").and_then(Value::as_str) == Some("")
                {
                    row.remove("origin");
                    row.remove("url");
                }
            }
        }
        upgrade_web_library(&mut data);
        Ok(Self(data))
    }

    /// Section presence only. Never expose values, paths, cookies, or account identifiers.
    pub fn contents(&self) -> Result<BackupContents> {
        let data = &self.0;
        let sites = &data["sources"];
        // Check both maps even if the first one already contains sessions.
        // Reject malformed section containers before offering a restore.
        for section in [sites, &data["settings"], &data["library"], &data["subscriptions"], &data["tavern"]] {
            if !section.is_null() && !section.is_object() {
                return Err(Error::Invalid);
            }
        }
        if !data["readingNotes"].is_null() && !data["readingNotes"].is_array() {
            return Err(Error::Invalid);
        }
        let present = |field: &Value| -> Result<bool> {
            if field.is_null() {
                return Ok(false);
            }
            Ok(!field.as_object().ok_or(Error::Invalid)?.is_empty())
        };
        let cookies = present(&sites["cookies"])?;
        let accounts = present(&sites["data"])?;
        let credentials = cookies || accounts;
        let library = !data["library"].is_null();
        let settings = !data["settings"].is_null();
        let sources = !sites.is_null();
        let notes = !data["readingNotes"].is_null();
        let subscriptions = !data["subscriptions"].is_null();
        let tavern = !data["tavern"].is_null();
        if !(library || settings || sources || notes || subscriptions || tavern) {
            return Err(Error::Invalid);
        }
        Ok(BackupContents { library, settings, sources, notes, subscriptions, tavern, credentials })
    }

    pub fn portable(
        self,
        root: &Path,
        domains: impl FnMut(&str, &str) -> Result<Vec<String>>,
    ) -> Result<Import> {
        Import::portable(root, self.0, domains)
    }

    pub fn desktop(self, root: &Path, installed: &Object) -> Result<Import> {
        super::desktop::plan_desktop(root, self.0, installed)
    }
}

pub struct BackupContents {
    pub library: bool,
    pub settings: bool,
    pub sources: bool,
    pub notes: bool,
    pub subscriptions: bool,
    pub tavern: bool,
    pub credentials: bool,
}

pub struct Import {
    pub files: BTreeMap<String, Value>,
    pub cookies: BTreeMap<String, Partition>,
    pub missing_urls: BTreeMap<String, String>,
    pub(super) data: Value,
}
fn notes(root: &Path, incoming: &Value) -> Result<Value> {
    let old = read_json(&root.join("reading_notes.json"))?.unwrap_or_else(|| json!([]));
    let mut result = Object::new();
    for rows in [&old, incoming] {
        for row in rows.as_array().ok_or(Error::Invalid)? {
            if !["uid", "id", "chapterId", "quote", "note"]
                .iter()
                .all(|n| row[*n].is_string())
                || !row["offset"].as_i64().is_some_and(|s| s >= 0)
                || !row["time"]
                    .as_i64()
                    .is_some_and(|t| (-8640000000000000..=8640000000000000).contains(&t))
            {
                return Err(Error::Invalid);
            }
            let id = row["id"].as_str().ok_or(Error::Invalid)?;
            if result
                .get(id)
                .is_none_or(|v| v["time"].as_i64() < row["time"].as_i64())
            {
                result.insert(id.to_owned(), row.clone());
            }
        }
    }
    Ok(result.into_values().collect::<Vec<_>>().into())
}
fn metadata_fields(row: &Value) -> Result<&str> {
    let key = required(row, "key")?;
    if !valid_key(key)
        || !row["enabled"].is_null() && !row["enabled"].is_boolean()
        || !row["order"].is_null() && !row["order"].is_u64()
        || !row["url"].is_null() && !row["url"].is_string()
    {
        return Err(Error::Invalid);
    }
    Ok(key)
}
pub(super) fn metadata(row: &Value) -> Result<&str> {
    let key = metadata_fields(row)?;
    if row["origin"] == "url" {
        let u = Url::parse(required(row, "url")?).map_err(|_| Error::Invalid)?;
        if !matches!(u.scheme(), "http" | "https")
            || !u.has_host()
            || !u.username().is_empty()
            || u.password().is_some()
        {
            return Err(Error::Invalid);
        }
    }
    Ok(key)
}
pub(crate) fn subscriptions(tx: &Transaction<'_>, v: &Value) -> Result<()> {
    let items = v
        .get("items")
        .unwrap_or(&v["targets"])
        .as_array()
        .filter(|a| a.len() <= 10000)
        .ok_or(Error::Invalid)?;
    for item in items {
        let source = required(item, "source")?;
        let target = required(item, "target")?.trim();
        let field = |k: &str, default: bool| -> Result<bool> {
            if item[k].is_null() {
                Ok(default)
            } else {
                item[k].as_bool().ok_or(Error::Invalid)
            }
        };
        let dim = item
            .get("dimension")
            .filter(|v| !v.is_null())
            .map_or(Some("posts"), Value::as_str)
            .ok_or(Error::Invalid)?;
        let label = item
            .get("label")
            .filter(|v| !v.is_null())
            .map_or(Some(target), Value::as_str)
            .ok_or(Error::Invalid)?;
        let identity = crate::subscriptions::target_identity(source, dim, target, label)?;
        tx.execute("INSERT OR IGNORE INTO subscriptions(identity,source,dimension,target,label,enabled,notify,created_at) VALUES(?,?,?,?,?,?,?,unixepoch('subsec')*1000)",
            params![identity,source,dim,target,label,field("enabled",true)?,field("notify",true)?])?;
        tx.execute(
            "INSERT OR IGNORE INTO subscription_checks(identity) VALUES(?)",
            [identity],
        )?;
    }
    Ok(())
}
impl Import {
    pub fn read(
        root: &Path,
        stream: impl Read,
        domains: impl FnMut(&str, &str) -> Result<Vec<String>>,
    ) -> Result<Self> {
        DecodedBackup::read(stream, || false)?.portable(root, domains)
    }
    pub(super) fn portable(
        root: &Path,
        mut data: Value,
        mut domains: impl FnMut(&str, &str) -> Result<Vec<String>>,
    ) -> Result<Self> {
        let mut out = Self {
            files: BTreeMap::new(),
            cookies: BTreeMap::new(),
            missing_urls: BTreeMap::new(),
            data: Value::Null,
        };
        if !data["settings"].is_null() {
            let mut incoming = object(Some(data["settings"].take()))?;
            super::desktop::normalize_imported_settings(&mut incoming)?;
            if !incoming
                .iter()
                .all(|(k, v)| park_domain::settings::valid(k, v))
            {
                return Err(Error::Invalid);
            }
            let mut settings = object(read_json(&root.join("settings.json"))?)?;
            settings.extend(portable_settings(incoming));
            park_domain::settings::normalize(&mut settings);
            out.files.insert("settings.json".into(), settings.into());
        }
        if !data["readingNotes"].is_null() {
            out.files.insert(
                "reading_notes.json".into(),
                notes(root, &data["readingNotes"].take())?,
            );
        }
        if !data["sources"].is_null() {
            out.sources(root, &data["sources"].take(), &mut domains)?;
        }
        out.data = data;
        Ok(out)
    }
    fn sources(
        &mut self,
        root: &Path,
        data: &Value,
        domains: &mut impl FnMut(&str, &str) -> Result<Vec<String>>,
    ) -> Result<()> {
        if !data.is_object() {
            return Err(Error::Invalid);
        }
        let mut registry = object(read_json(&root.join("sources.json"))?)?;
        let mut installed = Object::new();
        for row in registry
            .remove("sources")
            .unwrap_or_else(|| json!([]))
            .as_array()
            .ok_or(Error::Invalid)?
        {
            // File imports have no update URL. Keep the installed origin intact:
            // removing it would make the registry treat a local script as official.
            let local_file =
                row["origin"] == "url" && row["url"] == "" && row["repositoryUrl"].is_null();
            let key = if local_file {
                metadata_fields(row)?
            } else {
                metadata(row)?
            };
            installed.insert(key.to_owned(), row.clone());
        }
        let mut removed = BTreeSet::new();
        for list in [registry.get("removedOfficial"), data.get("removedOfficial")]
            .into_iter()
            .flatten()
        {
            for k in list.as_array().ok_or(Error::Invalid)? {
                removed.insert(
                    k.as_str()
                        .filter(|s| valid_key(s))
                        .ok_or(Error::Invalid)?
                        .to_owned(),
                );
            }
        }
        let mut incoming = Object::new();
        for row in library::rows(data, "sources")? {
            let key = metadata(row)?;
            incoming.insert(key.to_owned(), row.clone());
            if let Some(current) = installed.get_mut(key) {
                current["enabled"] = json!(row["enabled"] != false);
                // 恢复的配置与会话可能不同，本机检测结果不能代表恢复后的状态。
                if let Some(site) = current.as_object_mut() {
                    site.remove("availability");
                    site.remove("disabledByCheck");
                }
                if !row["order"].is_null() {
                    current["order"] = row["order"].clone();
                }
            }
        }
        let opts = object(data.get("settings").cloned())?;
        let private = object(data.get("data").cloned())?;
        let jars = object(data.get("cookies").cloned())?;
        let keys: BTreeSet<_> = opts
            .keys()
            .chain(private.keys())
            .chain(jars.keys())
            .chain(incoming.keys())
            .collect();
        for key in keys {
            if !valid_key(key) {
                return Err(Error::Invalid);
            }
            let file = format!("source_state_{key}.json");
            let mut state = object(read_json(&root.join(&file))?)?;
            if let Some(v) = opts.get(key) {
                let mut local = object(state.remove("settings"))?;
                // 老版本的普通备份可能混有请求头，不能凭它覆盖本机的敏感设置。
                local.extend(sources::scoped_options(
                    v.as_object().ok_or(Error::Invalid)?.clone(),
                    private.contains_key(key) || jars.contains_key(key),
                ));
                state.insert("settings".into(), local.into());
            }
            if let Some(v) = private.get(key) {
                let mut local = if jars.contains_key(key) {
                    Object::new()
                } else {
                    object(state.remove("data"))?
                };
                local.extend(v.as_object().ok_or(Error::Invalid)?.clone());
                state.insert("data".into(), local.into());
            }
            if let Some(v) = jars.get(key) {
                let after: Files = super::desktop::cookie_files(v)?;
                if let Some(record) = installed.get(key) {
                    let before = sources::cookies_on_disk(root, key)?;
                    if !before.is_empty() || !after.is_empty() {
                        let allowed = domains(key, record["sha256"].as_str().unwrap_or(""))?;
                        let after =
                            cookies::restore_scope(after, &allowed).map_err(|_| Error::Invalid)?;
                        self.cookies.insert(
                            key.clone(),
                            Partition {
                                before,
                                after,
                                domains: allowed,
                            },
                        );
                    }
                    state.remove("restoreCookies");
                } else {
                    state.insert("restoreCookies".into(), serde_json::to_value(after)?);
                }
            }
            if !installed.contains_key(key) {
                if let Some(meta) = incoming.get(key) {
                    if meta["origin"] == "url" {
                        if let Some(url) = meta["url"].as_str() {
                            self.missing_urls.insert(key.to_owned(), url.to_owned());
                        }
                    }
                    state.insert("restoreMetadata".into(), meta.clone());
                }
            }
            self.files.insert(file, state.into());
        }
        registry.insert("removedOfficial".into(), json!(removed));
        registry.insert(
            "sources".into(),
            installed.into_values().collect::<Vec<_>>().into(),
        );
        self.files.insert("sources.json".into(), registry.into());
        Ok(())
    }
    pub fn merge(&self, tx: &Transaction<'_>, cancelled: impl Fn() -> bool) -> Result<bool> {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        if !self.data["tavern"].is_null() {
            super::merge_tavern(tx, &self.data["tavern"], &cancelled)?;
        }
        if !self.data["subscriptions"].is_null() {
            subscriptions(tx, &self.data["subscriptions"])?;
        }
        let changed = if self.data["library"].is_null() {
            false
        } else {
            super::merge_library(tx, &self.data["library"], &cancelled)?
        };
        if cancelled() {
            return Err(Error::Cancelled);
        }
        Ok(changed)
    }
}
