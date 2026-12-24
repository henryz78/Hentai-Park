use super::*;
use serde_json::Value;

fn size(path: impl AsRef<Path>) -> Result<u64, StorageError> {
    path.as_ref()
        .metadata()
        .map(|m| m.len())
        .map_err(|_| StorageError::UnavailableDownload)
}

fn media_bytes(file: BundleFile) -> Result<u64, StorageError> {
    std::iter::once(file.path)
        .chain(file.resources)
        .try_fold(0u64, |sum, path| Ok(sum.saturating_add(size(path)?)))
}

// Reproduce the original completion counter (payload, not directory size).
// Never follow unlisted files, partial pages or a path outside its owner.
fn measure(root: &Path, task: &Value, id: &str) -> Result<u64, StorageError> {
    let media = task["media"]
        .as_str()
        .ok_or(StorageError::InvalidDownload)?;
    if media == "video" {
        let name = task["videoFiles"][id]
            .as_str()
            .ok_or(StorageError::InvalidDownload)?;
        return media_bytes(media_file(root, name)?);
    }
    let dir = ProgressStore::owned_chapter_directory(root.to_owned(), id)?;
    match media {
        "novel" => size(asset(&dir, "text.json")?),
        "comic" => {
            let file = File::open(asset(&dir, "pages.json")?)
                .map_err(|_| StorageError::UnavailableDownload)?;
            let manifest: Manifest =
                serde_json::from_reader(file).map_err(|_| StorageError::InvalidDownload)?;
            manifest.pages.into_iter().try_fold(0u64, |sum, page| {
                Ok(sum.saturating_add(size(asset(&dir, &page.file)?)?))
            })
        }
        "bundle" => bundle::payload_files(&dir)?
            .into_iter()
            .try_fold(0u64, |sum, file| Ok(sum.saturating_add(media_bytes(file)?))),
        _ => Err(StorageError::InvalidDownload),
    }
}

impl ProgressStore {
    // Called by the deletion/storage workers. Read only affected legacy rows
    // and release the ledger before opening any chapter manifests.
    pub(crate) fn recount_downloads(
        &self,
        target: Option<(&str, &str)>,
    ) -> Result<(), StorageError> {
        let rows = {
            let db = self.lock()?;
            let select = "SELECT source,uid,dir,json,created_at FROM download_tasks WHERE instr(json, '\"recountBytes\"')>0";
            let sql = if target.is_some() {
                format!("{select} AND uid=?1")
            } else {
                select.to_owned()
            };
            let mut query = db.prepare(&sql)?;
            let ids = target.map(|(source, work)| format!("{source}:{work}"));
            let rows = query
                .query_map(rusqlite::params_from_iter(ids), |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, i64>(4)?,
                    ))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            rows
        };
        for (source, uid, dir, raw, created_at) in rows {
            let Some(work) = uid.strip_prefix(&format!("{source}:")) else {
                continue;
            };
            let Ok(mut task) = serde_json::from_str::<Value>(&raw) else {
                continue;
            };
            if task["recountBytes"] != true
                || !task["deletingChapters"].is_null()
                || task["item"]["source"] != source
                || task["item"]["id"] != work
            {
                continue;
            }
            let Ok(root) = park_storage::downloads::owned_directory(
                &*self.lock()?,
                &source,
                work,
                Path::new(&dir),
            ) else {
                continue;
            };
            let mut bytes = 0u64;
            let mut counts = serde_json::Map::new();
            let mut missing = false;
            for id in task["completed"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
            {
                if counts.contains_key(id) {
                    continue;
                }
                let value = task["chapterBytes"][id]
                    .as_u64()
                    .or_else(|| measure(&root, &task, id).ok());
                if let Some(n) = value {
                    bytes = bytes.saturating_add(n);
                    counts.insert(id.to_owned(), n.into());
                } else {
                    missing = true;
                }
            }
            if !missing {
                task.as_object_mut()
                    .ok_or(StorageError::InvalidDownload)?
                    .remove("recountBytes");
            }
            task["bytes"] = bytes.into();
            task["chapterBytes"] = Value::Object(counts);
            // A newer queue/selection or removal always wins.
            self.lock()?.execute(
                "UPDATE download_tasks SET json=? WHERE uid=? AND source=? AND dir=? AND json=? AND created_at=?",
                params![task.to_string(),uid,source,dir,raw,created_at],
            )?;
        }
        Ok(())
    }
}
