//! Read-only discovery projections. No persisted value in this module is a
//! runtime manifest, an authority for network access or an input to setup().
use super::*;
use serde_json::json;
use std::{io::Write, thread};

const MAX_CACHE_BYTES: u64 = 8 * 1024 * 1024;
const SCHEMA: &str = "discovery-v3";
const RUNTIME: &[u8] = include_bytes!("../../../../assets/runtime/park_runtime.js");

fn project(entry: &Installed, manifest: &Value) -> Value {
    let mut site = json!({
        "key":entry.key, "name":manifest["name"], "category":entry.category_override.as_deref().or(manifest["category"].as_str()), "type":manifest["type"], "color":manifest["color"],
        "language":manifest["language"].as_str().unwrap_or_default(),
        "browseLayout":manifest["browseLayout"],
        "previewContent":manifest["capabilities"]["previewContent"]==true,
        "lorebooks":manifest["feeds"].as_array().is_some_and(|feeds| feeds.iter().any(|f| f["key"]=="lorebooks")),
        "feed":manifest["feeds"].as_array().is_some_and(|rows| !rows.is_empty()),
        "latestFeed":manifest["feeds"].as_array().and_then(|feeds|
            ["latest","recent","new"].iter().find_map(|key| feeds.iter().find(|feed| feed["key"] == *key))),
        "entryFeed":manifest["feeds"].as_array().and_then(|feeds|
            feeds.iter().find(|feed| feed["key"] == manifest["defaultFeed"]).or_else(|| feeds.first())),
        "description":manifest["description"], "linkPatterns":manifest["linkPatterns"], "idPattern":manifest["idPattern"], "enabled":entry.enabled!=Some(false),
        "rankFeed":manifest["feeds"].as_array().and_then(|feeds|
            ["rank","toplist","popular"].iter().find_map(|needle| feeds.iter()
                .filter_map(|feed| feed["key"].as_str())
                .find(|key| key.to_ascii_lowercase().contains(needle)))),
        "accountRequired":manifest["account"]["required"] == true || manifest["account"]["managedAccount"] == true,
        "accountStatus":manifest["capabilities"]["status"],
        "reverseOnly":manifest["reverseSearchOnly"],
        "gameResources":manifest["category"]=="game" && manifest["capabilities"]["gameResources"]==true && manifest["capabilities"]["resolveGameResource"]==true,
        "album":manifest["capabilities"]["album"]==true,
        "nativeVideo":manifest["capabilities"]["videos"],
        "rankingOnly":manifest["rankingOnly"],
        "rankingCategories":manifest["rankings"].as_array().into_iter().flatten()
            .filter_map(|board| board["category"].as_str()).collect::<Vec<_>>(),
        "metadata":manifest["metadataOnly"], "reverse":manifest["capabilities"]["reverseSearch"],
        "reverseCategory":manifest["reverseSearchCategory"], "vpnHint":manifest["network"]["vpnHint"]
    });
    for key in [
        "random",
        "resolveLink",
        "search",
        "searchAuthors",
        "detail",
        "comments",
        "related",
        "interaction",
        "thumbnails",
        "subscription",
        "subscriptionUpdates",
        "metadataSearch",
        "metadataDetail",
        "metadataMagnets",
        "searchSuggestions",
        "rankings",
        "favorites",
        "favoriteFolders",
        "favoriteTarget",
    ] {
        site[key] = manifest["capabilities"][key].clone();
    }
    site
}

fn cache_path(cache: &Path) -> Option<PathBuf> {
    let mut dir = cache.to_owned();
    for name in ["park_cache", "home_metadata"] {
        dir.push(name);
        if !dir.exists() {
            let _ = fs::create_dir(&dir);
        }
        if !fs::symlink_metadata(&dir).ok()?.is_dir() {
            return None;
        }
    }
    Some(dir.join("discovery.json"))
}

type Projections = HashMap<String, Value>;

fn load(path: &Path) -> Option<Projections> {
    let meta = fs::symlink_metadata(path).ok()?;
    if !meta.is_file() || meta.len() > MAX_CACHE_BYTES {
        return None;
    }
    serde_json::from_slice(&fs::read(path).ok()?).ok()
}

fn save(path: &Path, data: &Projections) -> std::io::Result<()> {
    let bytes = serde_json::to_vec(data)?;
    if bytes.len() as u64 > MAX_CACHE_BYTES {
        return Ok(());
    }
    let Some(dir) = path.parent() else {
        return Ok(());
    };
    let mut temp = tempfile::NamedTempFile::new_in(dir)?;
    temp.write_all(&bytes)?;
    temp.persist(path)?;
    Ok(())
}

impl SourceCatalog {
    fn projection(
        &self,
        entry: &Installed,
        runtime: &Sha256,
        previous: &Projections,
        call: &Invocation,
    ) -> Result<(String, Value), Error> {
        call.check()?;
        // Always verify actual bytes and the installation journal, even for a cache hit.
        let script = read_script(&self.root, &entry.key, &entry.sha256)?;
        let token = format!(
            "{:x}",
            runtime
                .clone()
                .chain_update(
                    json!([entry.key, entry.install_generation, entry.category_override])
                        .to_string()
                )
                .chain_update(script.as_bytes())
                .finalize()
        );
        if let Some(site) = previous
            .get(&token)
            .filter(|v| v["key"] == entry.key && v["enabled"] == true && v["feed"].is_boolean())
        {
            return Ok((token, site.clone()));
        }
        let (manifest, _) = self.inspect_script_cached(entry, &script, call.clone())?;
        self.ensure_compatible(&manifest)?;
        Ok((token, project(entry, &manifest)))
    }

    pub fn discovery_sites(&self, cache: &Path, call: Invocation) -> Result<Vec<Value>, Error> {
        let _gate = self.lock(false, &call)?;
        let entries = self.installed()?;
        let path = cache_path(cache);
        let previous = path.as_deref().and_then(load).unwrap_or_default();
        let compatibility = self
            .app_compatibility
            .lock()
            .map_err(|_| Error::Storage)?
            .clone();
        let runtime = Sha256::new()
            .chain_update(SCHEMA)
            .chain_update(RUNTIME)
            .chain_update(Sha256::digest(self.polyfills.as_bytes()))
            .chain_update(json!(compatibility).to_string());

        // Keep the installed order. At most two inspectors share the existing
        // process-wide engine budget, leaving capacity for actual navigation.
        let inspect = |part: &[Installed]| -> Result<Vec<_>, Error> {
            let mut output = Vec::with_capacity(part.len());
            for entry in part {
                call.check()?;
                match self.projection(entry, &runtime, &previous, &call) {
                    Ok((token, site)) => output.push((Some(token), site)),
                    Err(Error::Cancelled) => return Err(Error::Cancelled),
                    Err(_) => output.push((None, json!({"key":entry.key,"unavailable":true}))),
                }
            }
            Ok(output)
        };
        let rows = if entries.len() < 4 {
            inspect(&entries)?
        } else {
            let (head, tail) = entries.split_at(entries.len() / 2);
            thread::scope(|scope| -> Result<_, Error> {
                let worker = thread::Builder::new()
                    .stack_size(4 * 1024 * 1024)
                    .spawn_scoped(scope, || inspect(tail))
                    .ok();
                let mut output = inspect(head)?;
                output.extend(match worker {
                    Some(handle) => handle.join().map_err(|_| Error::Script)??,
                    None => inspect(tail)?,
                });
                Ok(output)
            })?
        };
        call.check()?;
        let mut next = Projections::new();
        let mut sites = Vec::with_capacity(rows.len());
        for (token, site) in rows {
            if let Some(token) = token {
                next.insert(token, site.clone());
            }
            sites.push(site);
        }
        if let Some(path) = path.filter(|_| next != previous) {
            let _ = save(&path, &next);
        }
        Ok(sites)
    }
}
