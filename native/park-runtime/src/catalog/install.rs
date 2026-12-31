use super::*;
use park_net::Purpose;
use park_storage::{
    plugins::{registry, same_installation, InstallJournal},
    recovery::RecoveryBrowser,
};
use serde_json::json;

pub fn release(input: &str) -> Result<[u64; 3], Error> {
    let mut parts = input.split('.');
    let mut numbers = [0; 3];
    for n in &mut numbers {
        let text = parts.next().ok_or(Error::Config)?;
        if text.is_empty()
            || !text.bytes().all(|b| b.is_ascii_digit())
            || text.len() > 1 && text.starts_with('0')
        {
            return Err(Error::Config);
        }
        *n = text.parse().map_err(|_| Error::Config)?;
    }
    if parts.next().is_some() {
        return Err(Error::Config);
    }
    Ok(numbers)
}

/// Validate the protocol and the app-version range declared by a plugin.
/// `maxAppVersion` is an exclusive upper bound so a plugin can target a
/// release line with `maxAppVersion: "0.19.0"`.
pub fn compatible_manifest(manifest: &Value, app: &str, api: u64) -> Result<(), Error> {
    if manifest["apiVersion"].as_u64() != Some(api) {
        return Err(Error::Incompatible);
    }
    let current = release(app)?;
    let minimum = release(manifest["minAppVersion"].as_str().ok_or(Error::Config)?)?;
    let maximum = manifest
        .get("maxAppVersion")
        .filter(|value| !value.is_null())
        .map(|value| value.as_str().ok_or(Error::Config))
        .transpose()?
        .map(release)
        .transpose()?;
    if maximum.is_some_and(|maximum| maximum <= minimum) {
        return Err(Error::Config);
    }
    if current < minimum || maximum.is_some_and(|maximum| current >= maximum) {
        return Err(Error::Incompatible);
    }
    Ok(())
}

#[cfg(test)]
mod compatibility_tests {
    use super::*;
    use serde_json::json;

    fn manifest(min: &str, max: Option<&str>) -> Value {
        let mut value = json!({"apiVersion": 2, "minAppVersion": min});
        if let Some(max) = max {
            value["maxAppVersion"] = json!(max);
        }
        value
    }

    #[test]
    fn accepts_versions_inside_an_exclusive_upper_bound() {
        assert!(compatible_manifest(&manifest("0.17.0", Some("0.19.0")), "0.17.3", 2).is_ok());
        assert!(compatible_manifest(&manifest("0.17.3", Some("0.19.0")), "0.17.3", 2).is_ok());
        assert!(compatible_manifest(&manifest("0.17.0", None), "1.0.0", 2).is_ok());
    }

    #[test]
    fn rejects_the_upper_bound_and_invalid_ranges() {
        assert_eq!(
            compatible_manifest(&manifest("0.17.0", Some("0.17.3")), "0.17.3", 2),
            Err(Error::Incompatible)
        );
        assert_eq!(
            compatible_manifest(&manifest("0.18.0", Some("0.17.0")), "0.17.3", 2),
            Err(Error::Config)
        );
        assert_eq!(
            compatible_manifest(&manifest("0.17.0", Some("0.19.0")), "0.17.3", 3),
            Err(Error::Incompatible)
        );
    }
}
pub struct PluginPreview {
    pub manifest: Value,
    pub sha256: String,
    pub url: String,
    pub repository_url: Option<String>,
    pub existing: Option<Value>,
    code: String,
}

impl PluginPreview {
    pub fn script_len(&self) -> usize {
        self.code.len()
    }

    // Local imports use an empty URL in the personal source registry. Built-in
    // restores also have an empty URL, but retain their trusted origin.
    pub fn resets_private_state(&self, origin: &str) -> bool {
        origin == "url"
            && self.url.is_empty()
            && self.repository_url.is_none()
            && self.existing.is_some()
    }

    pub fn validate_origin(&self, origin: &str) -> Result<(), Error> {
        let Some(old) = self.existing.as_ref() else {
            return match origin {
                "url" | "builtin" => Ok(()),
                _ => Err(Error::Config),
            };
        };
        let official = park_storage::plugins::is_official(old);
        if origin == "builtin" && official {
            // The explicit restore operation may return to an older bundled version.
            return Ok(());
        }
        let current = release(old["version"].as_str().ok_or(Error::Config)?)?;
        let next = release(self.manifest["version"].as_str().ok_or(Error::Config)?)?;
        match origin {
            "official" if official && next > current => Ok(()),
            "url" if old["origin"] == "url" && next >= current => {
                if self.resets_private_state(origin) {
                    return Ok(());
                }
                let same_owner = match self.repository_url.as_deref() {
                    Some(repo) => !repo.is_empty() && old["repositoryUrl"] == repo,
                    None => {
                        old["repositoryUrl"].is_null()
                            && !self.url.is_empty()
                            && old["url"] == self.url
                    }
                };
                if same_owner {
                    return Ok(());
                }
                Err(Error::Config)
            }
            _ => Err(Error::Config),
        }
    }
}

fn domains(manifest: &Value) -> Vec<String> {
    park_storage::cookies::declared_domains(manifest)
}
impl SourceCatalog {
    pub fn site_window(
        &self,
        key: &str,
        address: &url::Url,
        login: bool,
        call: Invocation,
    ) -> Result<(park_net::SiteWindow, Value, String), Error> {
        let _lock = self.lock(false, &call)?;
        let list = registry(&self.root).map_err(|_| Error::Storage)?;
        let entry = list["sources"]
            .as_array()
            .and_then(|rows| {
                rows.iter()
                    .find(|r| r["key"] == key && r["enabled"] != false)
            })
            .ok_or(Error::Config)?;
        let manifest = installed_manifest(
            &self.root,
            key,
            entry["sha256"].as_str().ok_or(Error::Config)?,
            &self.polyfills,
            call,
        )?;
        self.ensure_compatible(&manifest)?;
        if login
            && manifest["account"]["loginUrl"]
                .as_str()
                .and_then(|raw| url::Url::parse(raw).ok())
                .as_ref()
                != Some(address)
        {
            return Err(Error::Config);
        }
        let state = crate::SourceState::open(&self.root, key)?;
        let headers = crate::native_host::site_headers(&state.snapshot()["settings"])?;
        let session = self
            .sessions
            .partition(key, Purpose::Source)?
            .with_request_headers(headers);
        let window = session.site_window(domains(&manifest), login)?;
        if !window.allowed(address) {
            return Err(Error::Config);
        }
        // Keep the login declaration and script identity from the same locked registry read.
        let digest = entry["sha256"].as_str().ok_or(Error::Config)?;
        Ok((window, manifest["account"].clone(), digest.to_owned()))
    }

    pub fn manual_read_window(
        &self,
        key: &str,
        digest: &str,
        address: &url::Url,
        call: &Invocation,
    ) -> Result<park_net::SiteWindow, Error> {
        let _lock = self.lock(false, call)?;
        let list = registry(&self.root).map_err(|_| Error::Storage)?;
        let current = list["sources"].as_array().is_some_and(|rows| {
            rows.iter()
                .any(|row| row["key"] == key && row["enabled"] != false && row["sha256"] == digest)
        });
        let host = address.host_str().ok_or(Error::Config)?;
        if !current || !park_net::public_https(address) {
            return Err(Error::Config);
        }
        let state = crate::SourceState::open(&self.root, key)?;
        let headers = crate::native_host::site_headers(&state.snapshot()["settings"])?;
        self.warm.invalidate(key);
        Ok(self
            .sessions
            .partition(key, Purpose::Source)?
            .with_request_headers(headers)
            .site_window(vec![host.into()], true)?)
    }

    pub fn clear_site_cookies(
        &self,
        key: &str,
        browser: &dyn RecoveryBrowser,
        call: Invocation,
    ) -> Result<(), Error> {
        let _lock = self.lock(true, &call)?;
        let list = registry(&self.root).map_err(|_| Error::Storage)?;
        let row = list["sources"]
            .as_array()
            .and_then(|rows| rows.iter().find(|row| row["key"] == key))
            .ok_or(Error::Config)?;
        let manifest = installed_manifest(
            &self.root,
            key,
            row["sha256"].as_str().unwrap_or(""),
            &self.polyfills,
            call.clone(),
        )?;
        call.check()?;
        self.sessions
            .partition(key, Purpose::Source)?
            .invalidate()?;
        self.warm.invalidate(key);
        park_storage::backup::clear_site_cookies(&self.root, key, domains(&manifest), browser)
            .map_err(|_| Error::Storage)
    }
    pub fn move_site(
        &self,
        key: &str,
        anchor: &str,
        after: bool,
        call: &Invocation,
    ) -> Result<(), Error> {
        let _lock = self.lock(true, call)?;
        park_storage::plugins::order_sources(&self.root, |rows| {
            let locate = |key: &str| {
                rows.iter()
                    .position(|r| r["key"] == key)
                    .ok_or(park_storage::recovery::Error::InvalidJournal)
            };
            let from = locate(key)?;
            let to = locate(anchor)?;
            if from == to {
                return Ok(());
            }
            let row = rows.remove(from);
            rows.insert(to - usize::from(from < to) + usize::from(after), row);
            Ok(())
        })
        .map_err(|_| Error::Storage)
    }

    pub fn reset_order(&self, bundled: &[String], call: &Invocation) -> Result<(), Error> {
        let _lock = self.lock(true, call)?;
        let positions: HashMap<_, _> = bundled
            .iter()
            .enumerate()
            .map(|(i, k)| (k.as_str(), i))
            .collect();
        park_storage::plugins::order_sources(&self.root, |rows| {
            rows.sort_by_key(|r| {
                positions
                    .get(r["key"].as_str().unwrap_or(""))
                    .copied()
                    .unwrap_or(usize::MAX)
            });
            Ok(())
        })
        .map_err(|_| Error::Storage)
    }

    pub fn set_enabled(&self, key: &str, enabled: bool, call: &Invocation) -> Result<(), Error> {
        let _lock = self.lock(true, call)?;
        self.warm.invalidate(key);
        park_storage::plugins::set_enabled(&self.root, key, enabled).map_err(|_| Error::Storage)
    }

    pub fn save_site_checks(
        &self,
        checks: &HashMap<String, (Value, &'static str)>,
        call: &Invocation,
    ) -> Result<Vec<String>, Error> {
        let _lock = self.lock(true, call)?;
        call.check()?;
        park_storage::plugins::save_checks(&self.root, checks).map_err(|_| Error::Storage)
    }

    pub fn edit_sites(
        &self,
        keys: &[String],
        action: &str,
        category: Option<&str>,
        call: &Invocation,
    ) -> Result<(), Error> {
        let selected: std::collections::HashSet<_> = keys.iter().map(String::as_str).collect();
        if selected.is_empty()
            || !matches!(action, "enable" | "disable" | "first" | "last" | "category")
        {
            return Err(Error::Config);
        }
        let _lock = self.lock(true, call)?;
        park_storage::plugins::order_sources(&self.root, |rows| {
            let chosen = |row: &Value| selected.contains(row["key"].as_str().unwrap_or_default());
            if rows.iter().filter(|row| chosen(row)).count() != selected.len() {
                return Err(park_storage::recovery::Error::InvalidJournal);
            }
            match action {
                "first" | "last" => rows.sort_by_key(|row| chosen(row) == (action == "last")),
                "category" => {
                    for row in rows.iter_mut().filter(|row| chosen(row)) {
                        if let Some(category) = category {
                            row["categoryOverride"] = json!(category);
                        } else if let Some(object) = row.as_object_mut() {
                            object.remove("categoryOverride");
                        }
                    }
                }
                _ => {
                    for row in rows.iter_mut().filter(|row| chosen(row)) {
                        row["enabled"] = json!(action == "enable");
                    }
                }
            }
            Ok(())
        })
        .map_err(|_| Error::Storage)?;
        for key in keys {
            self.warm.invalidate(key);
        }
        Ok(())
    }
    pub fn link_repository(
        &self,
        expected: &[Value],
        address: &str,
        call: &Invocation,
    ) -> Result<(), Error> {
        let _lock = self.lock(true, call)?;
        park_storage::plugins::order_sources(&self.root, |rows| {
            for old in expected {
                let row = rows
                    .iter_mut()
                    .find(|row| **row == *old)
                    .ok_or(park_storage::recovery::Error::InvalidJournal)?;
                row["repositoryUrl"] = json!(address);
            }
            Ok(())
        })
        .map_err(|_| Error::Storage)
    }
    pub fn seed(
        &self,
        index: &Value,
        mut asset: impl FnMut(&str) -> Option<Vec<u8>>,
        call: &Invocation,
    ) -> Result<(), Error> {
        let _lock = self.lock(true, call)?;
        self.warm.invalidate_all();
        let filtered = if let Some((app, api)) = self
            .app_compatibility
            .lock()
            .map_err(|_| Error::Storage)?
            .clone()
        {
            let mut copy = index.clone();
            if let Some(rows) = copy["sources"].as_array().cloned() {
                let rows = rows
                    .into_iter()
                    .filter(|row| {
                        let mut row = row.clone();
                        if row.get("apiVersion").is_none() {
                            row["apiVersion"] = copy["apiVersion"].clone();
                        }
                        crate::compatible_manifest(&row, &app, api).is_ok()
                    })
                    .collect();
                copy["sources"] = Value::Array(rows);
            }
            copy
        } else {
            index.clone()
        };
        park_storage::plugins::seed(&self.root, &filtered, &mut asset).map_err(|_| Error::Storage)
    }
    pub(super) fn lock(&self, exclusive: bool, call: &Invocation) -> Result<fs::File, Error> {
        let file = park_storage::recovery::gate_file(&self.root).map_err(|_| Error::Storage)?;
        loop {
            call.check()?;
            match park_storage::recovery::try_lock_file(&file, exclusive) {
                Ok(true) => {
                    if self
                        .root
                        .join("backup_restore.json")
                        .try_exists()
                        .map_err(|_| Error::Storage)?
                        || park_storage::plugins::pending(&self.root).map_err(|_| Error::Storage)?
                    {
                        return Err(Error::Storage);
                    }
                    return Ok(file);
                }
                Ok(false) => std::thread::sleep(Duration::from_millis(8)),
                Err(_) => return Err(Error::Storage),
            }
        }
    }
    pub fn management(&self, call: &Invocation) -> Result<Value, Error> {
        let _lock = self.lock(false, call)?;
        registry(&self.root).map_err(|_| Error::Storage)
    }
    pub fn preview(
        &self,
        bytes: Vec<u8>,
        url: String,
        expected: Option<&str>,
        api: u64,
        app: &str,
        call: Invocation,
    ) -> Result<PluginPreview, Error> {
        if bytes.is_empty() || bytes.len() > 4 * 1024 * 1024 {
            return Err(Error::Config);
        }
        let sha256 = format!("{:x}", Sha256::digest(&bytes));
        if expected.is_some_and(|v| !sha256.eq_ignore_ascii_case(v)) {
            return Err(Error::Config);
        }
        let code = String::from_utf8(bytes).map_err(|_| Error::Script)?;
        let manifest = SourceRuntime::inspect_script(
            None,
            code.trim_start_matches('\u{feff}'),
            &self.polyfills,
            call.clone(),
        )?;
        compatible_manifest(&manifest, app, api).map_err(|error| match error {
            Error::Incompatible => Error::Unsupported,
            other => other,
        })?;
        release(manifest["version"].as_str().ok_or(Error::Config)?)?;
        let list = self.management(&call)?;
        let existing = list["sources"]
            .as_array()
            .unwrap()
            .iter()
            .find(|s| s["key"] == manifest["key"])
            .cloned();
        Ok(PluginPreview {
            manifest,
            sha256,
            url,
            repository_url: None,
            existing,
            code,
        })
    }
    pub fn install(
        &self,
        preview: &PluginPreview,
        origin: &str,
        browser: Option<&dyn RecoveryBrowser>,
        call: Invocation,
    ) -> Result<(), Error> {
        let key = preview.manifest["key"].as_str().ok_or(Error::Config)?;
        let snapshot = {
            let _lock = self.lock(false, &call)?;
            InstallJournal::capture(&self.root, key).map_err(|_| Error::Storage)?
        };
        if !same_installation(snapshot.source.as_ref(), preview.existing.as_ref()) {
            return Err(Error::Config);
        }
        preview.validate_origin(origin)?;
        let tmp = loop {
            call.check()?;
            if let Some(stage) =
                park_storage::plugins::Stage::try_create(&self.root).map_err(|_| Error::Storage)?
            {
                break stage;
            }
            std::thread::sleep(Duration::from_millis(8));
        };
        let reset = preview.resets_private_state(origin);
        let mut scope = domains(&preview.manifest);
        // The candidate must never see the previous owner's files, even in init().
        // Keep the original journal untouched for optimistic commit and rollback.
        let mut state = if reset {
            json!({"data": {}, "settings": {}})
        } else {
            snapshot.stage(tmp.path()).map_err(|_| Error::Storage)?;
            snapshot.state.clone()
        };
        let restored = state
            .as_object_mut()
            .ok_or(Error::Storage)?
            .remove("restoreMetadata");
        if let Some(meta) = &restored {
            if meta["key"] != key {
                return Err(Error::Config);
            }
            let path = tmp.path().join(format!("source_state_{key}.json"));
            let bytes = serde_json::to_vec(&state).map_err(|_| Error::Storage)?;
            fs::write(
                &path,
                park_storage::privacy::encode(&path, &bytes).map_err(|_| Error::Storage)?,
            )
            .map_err(|_| Error::Storage)?;
        }
        let host = Rc::new(NativeHost::open(
            tmp.path(),
            key,
            scope.clone(),
            &Sessions::new(tmp.path()),
            self.transport.clone(),
        )?);
        let engine = SourceRuntime::open(
            key,
            preview.code.trim_start_matches('\u{feff}'),
            &self.polyfills,
            &state,
            host,
            call.clone(),
            true,
        )?;
        if engine.manifest() != &preview.manifest {
            return Err(Error::Config);
        }
        engine.close(call.clone())?;
        let _lock = self.lock(true, &call)?;
        if reset {
            // Include dropped domains only in browser cleanup, never in plugin permissions.
            let digest = snapshot
                .source
                .as_ref()
                .and_then(|s| s["sha256"].as_str())
                .ok_or(Error::Config)?;
            let old = installed_manifest(&self.root, key, digest, &self.polyfills, call.clone())?;
            scope.extend(domains(&old));
            scope.sort_unstable();
            scope.dedup();
        }
        let list = registry(&self.root).map_err(|_| Error::Storage)?;
        let mut row = snapshot.source.clone().unwrap_or_else(
            || json!({"key":key,"order":list["sources"].as_array().unwrap().len(),"enabled":true}),
        );
        if let Some(meta) = restored.filter(|_| snapshot.source.is_none()) {
            row["enabled"] = json!(meta["enabled"] != false);
            if meta["order"].is_i64() {
                row["order"] = meta["order"].clone();
            }
        }
        row.as_object_mut().unwrap().remove("availability");
        row["version"] = preview.manifest["version"].clone();
        row["origin"] = json!(origin);
        row["url"] = json!(preview.url);
        if let Some(repository) = &preview.repository_url {
            row["repositoryUrl"] = json!(repository);
        } else if let Some(object) = row.as_object_mut() {
            object.remove("repositoryUrl");
        }
        row["sha256"] = json!(preview.sha256);
        let mut generation = [0u8; 16];
        getrandom::fill(&mut generation).map_err(|_| Error::Storage)?;
        row["installGeneration"] = json!(u128::from_be_bytes(generation).to_string());
        call.check()?;
        self.sessions
            .partition(key, Purpose::Source)?
            .invalidate()?;
        self.warm.invalidate(key);
        snapshot
            .commit(
                &self.root,
                Some(tmp.path()),
                Some(&row),
                Some(preview.code.as_bytes()),
                scope,
                browser,
            )
            .map_err(|_| Error::Storage)
    }
    pub fn withdraw(
        &self,
        expected: &Value,
        browser: Option<&dyn RecoveryBrowser>,
        call: Invocation,
    ) -> Result<(), Error> {
        self.remove_installed(expected, true, browser, call)
    }

    pub fn uninstall_personal(
        &self,
        expected: &Value,
        browser: Option<&dyn RecoveryBrowser>,
        call: Invocation,
    ) -> Result<(), Error> {
        self.remove_installed(expected, false, browser, call)
    }

    fn remove_installed(
        &self,
        expected: &Value,
        official: bool,
        browser: Option<&dyn RecoveryBrowser>,
        call: Invocation,
    ) -> Result<(), Error> {
        let key = expected["key"].as_str().ok_or(Error::Config)?;
        let _lock = self.lock(true, &call)?;
        let snapshot = InstallJournal::capture(&self.root, key).map_err(|_| Error::Storage)?;
        if !same_installation(snapshot.source.as_ref(), Some(expected))
            || park_storage::plugins::is_official(expected) != official
        {
            return Err(Error::Config);
        }
        let manifest = installed_manifest(
            &self.root,
            key,
            expected["sha256"].as_str().unwrap_or(""),
            &self.polyfills,
            call.clone(),
        )?;
        call.check()?;
        self.sessions
            .partition(key, Purpose::Source)?
            .invalidate()?;
        self.warm.invalidate(key);
        snapshot
            .commit(&self.root, None, None, None, domains(&manifest), browser)
            .map_err(|_| Error::Storage)
    }
}
