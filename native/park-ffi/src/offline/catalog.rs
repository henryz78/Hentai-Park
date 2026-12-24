//! Read projections share ordering, validation and download ownership rules.
use super::*;
use std::collections::{HashMap, HashSet};
use std::hash::{Hash, Hasher};

#[derive(Debug, PartialEq, Eq, uniffi::Record)]
pub struct DownloadSummary {
    pub source: String,
    pub work_id: String,
    pub status: Option<i32>,
    pub deleting: bool,
    pub transfer_active: bool,
    pub bytes: u64,
    pub done: u64,
    pub total: u64,
    /// Ephemeral structural version. Compare only within one running client.
    pub revision: u64,
}

#[uniffi::export]
impl ProgressStore {
    pub fn library_works(&self) -> Result<Vec<LibraryWork>, StorageError> {
        self.catalog(Collection::All).map(|(works, _)| works)
    }

    pub fn library_selection(
        &self,
        keys: Vec<DownloadTarget>,
    ) -> Result<Vec<LibraryWork>, StorageError> {
        if keys.is_empty() {
            return Ok(Vec::new());
        }
        let keys: Vec<_> = keys.into_iter().map(|k| (k.source, k.work)).collect();
        let keys = serde_json::to_string(&keys).map_err(|_| StorageError::InvalidProgress)?;
        self.catalog(Collection::Keys(keys)).map(|(works, _)| works)
    }

    /// No history, favorites or chapter arrays cross the bridge during polling.
    pub fn download_summaries(&self) -> Result<Vec<DownloadSummary>, StorageError> {
        self.summaries(None)
    }

    /// The running service only needs the jobs that actually own a slot.
    pub fn transfer_summaries(
        &self,
        keys: Vec<DownloadTarget>,
    ) -> Result<Vec<DownloadSummary>, StorageError> {
        if keys.is_empty() {
            return Ok(Vec::new());
        }
        let ids: Vec<_> = keys
            .into_iter()
            .map(|k| format!("{}:{}", k.source, k.work))
            .collect();
        let ids = serde_json::to_string(&ids).map_err(|_| StorageError::InvalidProgress)?;
        self.summaries(Some(&ids))
    }
}

impl ProgressStore {
    fn summaries(&self, selection: Option<&str>) -> Result<Vec<DownloadSummary>, StorageError> {
        let restriction = if selection.is_some() {
            "AND uid IN (SELECT value FROM json_each(?1))"
        } else {
            ""
        };
        let db = self.lock()?;
        let mut statement = db.prepare(&format!(
            "SELECT source,substr(uid,length(source)+2),json FROM download_tasks
             WHERE substr(uid,1,length(source)+1)=source||':' {restriction} ORDER BY uid",
        ))?;
        let mut rows = statement.query(rusqlite::params_from_iter(selection))?;
        let mut active = None;
        let mut result = Vec::new();
        while let Some(row) = rows.next()? {
            let source: String = row.get(0)?;
            let work_id: String = row.get(1)?;
            let raw: String = row.get(2)?;
            let mut summary = DownloadSummary {
                source,
                work_id,
                status: None,
                deleting: false,
                transfer_active: false,
                bytes: 0,
                done: 0,
                total: 0,
                revision: 0,
            };
            if let Some(task) = Download::from_record(&raw, &summary.source, &summary.work_id) {
                summary.status = Some(self.effective_status(
                    task.status,
                    &summary.source,
                    &summary.work_id,
                    &mut active,
                )?);
                summary.deleting = task.deleting_chapters.is_some();
                let partial = task.active_transfer();
                summary.transfer_active = partial;
                let counters = if partial {
                    &task.transfer
                } else {
                    &serde_json::Value::Null
                };
                summary.bytes = task
                    .bytes
                    .as_u64()
                    .unwrap_or(0)
                    .saturating_add(counters["bytes"].as_u64().unwrap_or(0));
                summary.done = if partial {
                    counters["done"].as_u64()
                } else {
                    task.done.as_u64()
                }
                .unwrap_or(0);
                summary.total = if partial {
                    counters["total"].as_u64()
                } else {
                    task.total.as_u64()
                }
                .unwrap_or(0);
                let mut shape = std::collections::hash_map::DefaultHasher::new();
                task.item.title.hash(&mut shape);
                task.media.hash(&mut shape);
                task.completed.hash(&mut shape);
                task.deleting_chapters.hash(&mut shape);
                for chapter in task.chapters {
                    (chapter.id, chapter.title).hash(&mut shape);
                }
                summary.revision = shape.finish();
            }
            result.push(summary);
        }
        Ok(result)
    }
}

enum Collection<'a> {
    All,
    Keys(String),
    Shelf(bool, &'a crate::Request),
}

impl ProgressStore {
    /// GTK binds the stored metadata directly, without a second read per item.
    pub fn library_shelf(
        &self,
        favorites: bool,
        request: &crate::Request,
    ) -> Result<Vec<(LibraryWork, serde_json::Value)>, StorageError> {
        let (works, metadata) = self.catalog(Collection::Shelf(favorites, request))?;
        Ok(works.into_iter().zip(metadata).collect())
    }

    fn effective_status(
        &self,
        status: i32,
        source: &str,
        work: &str,
        owners: &mut Option<park_storage::downloads::ActiveDownloads>,
    ) -> Result<i32, StorageError> {
        if !matches!(status, 0 | 1) {
            return Ok(status);
        }
        if owners.is_none() {
            *owners = Some(park_storage::downloads::ActiveDownloads::read(&self.root)?);
        }
        Ok(i32::from(
            owners
                .as_ref()
                .is_some_and(|active| active.contains(source, work)),
        ))
    }

    fn catalog(
        &self,
        collection: Collection<'_>,
    ) -> Result<(Vec<LibraryWork>, Vec<serde_json::Value>), StorageError> {
        let mut db = self.lock()?;
        let tx = db.transaction()?;
        let mut metadata: Vec<serde_json::Value> = Vec::new();
        let (ids, filter, selection) = match &collection {
            Collection::All => ("SELECT source,id FROM works UNION SELECT source,substr(uid,length(source)+2) FROM download_tasks WHERE substr(uid,1,length(source)+1)=source||':'",
                "d.uid IS NOT NULL OR h.time IS NOT NULL OR w.favorite=1", None),
            Collection::Keys(keys) => ("SELECT DISTINCT json_extract(value,'$[0]'),json_extract(value,'$[1]') FROM json_each(?1)",
                "d.uid IS NOT NULL OR h.time IS NOT NULL OR w.favorite=1", Some(keys)),
            Collection::Shelf(favorites, request) => {
                request.check()?;
                ("SELECT source,id FROM works", if *favorites { "w.favorite=1" } else { "h.time IS NOT NULL" }, None)
            }
        };
        // The key restriction must also cover the category lookup for a single changed row.
        let mut categories: HashMap<(String, String), Vec<String>> = HashMap::new();
        let restriction = if selection.is_some() {
            "JOIN ids ON ids.source=wc.source AND ids.id=wc.work_id"
        } else {
            ""
        };
        {
            let mut statement = tx.prepare(&format!(
                "WITH ids(source,id) AS ({ids})
                SELECT wc.source,wc.work_id,c.name FROM work_categories wc {restriction}
                JOIN categories c ON c.id=wc.category_id ORDER BY c.sort,c.id"
            ))?;
            let mut rows = statement.query(rusqlite::params_from_iter(selection))?;
            while let Some(row) = rows.next()? {
                if let Collection::Shelf(_, request) = &collection {
                    request.check()?;
                }
                categories
                    .entry((row.get(0)?, row.get(1)?))
                    .or_default()
                    .push(row.get(2)?);
            }
        }
        // The shelf only uses download presence. Avoid copying an entire
        // chapter manifest into SQLite's sorter and back across the row boundary.
        let download = if matches!(collection, Collection::Shelf(..)) {
            "d.uid"
        } else {
            "d.json"
        };
        let sql = format!("WITH ids(source,id) AS ({ids})
            SELECT {download},ids.source,ids.id,w.title,COALESCE(w.favorite,0),h.time,h.chapter_id,h.page,w.json,w.reader_mode,
            COALESCE(json_extract(CASE WHEN json_valid(w.json) THEN w.json END,'$.contentDomain'),
                     json_extract(CASE WHEN json_valid(d.json) THEN d.json END,'$.item.contentDomain')),
            CASE WHEN d.uid IS NOT NULL THEN
                CASE WHEN json_type(CASE WHEN json_valid(d.json) THEN d.json END,'$.item.mediaKind')='text' THEN json_extract(d.json,'$.item.mediaKind') END
            WHEN json_type(CASE WHEN json_valid(w.json) THEN w.json END,'$.mediaKind')='text' THEN json_extract(w.json,'$.mediaKind') END
            FROM ids LEFT JOIN works w ON ids.source=w.source AND ids.id=w.id
            LEFT JOIN download_tasks d ON d.uid=ids.source||':'||ids.id AND d.source=ids.source
            LEFT JOIN history h ON h.source=ids.source AND h.work_id=ids.id
             WHERE {filter}
             ORDER BY h.time DESC,w.favorited_at DESC,w.title,ids.source,ids.id");
        let mut query = tx.prepare(&sql)?;
        let mut rows = query.query(rusqlite::params_from_iter(selection))?;
        let mut works = Vec::new();
        let mut active = None;
        while let Some(row) = rows.next()? {
            let shelf = if let Collection::Shelf(_, request) = &collection {
                request.check()?;
                metadata.push(
                    row.get::<_, Option<String>>(8)?
                        .and_then(|raw| serde_json::from_str(&raw).ok())
                        .unwrap_or_default(),
                );
                true
            } else {
                false
            };
            let source: String = row.get(1)?;
            let work_id: String = row.get(2)?;
            let raw: Option<String> = row.get(0)?;
            let mut title: Option<String> = row.get(3)?;
            let mut invalid_download = false;
            let mut pending_deletion = None;
            let mut download_status = None;
            let (media, downloaded, chapters) = if shelf {
                let item = metadata.last().expect("shelf row");
                (
                    if source == "tavern-session" {
                        "tavern"
                    } else {
                        item["mediaKind"].as_str().unwrap_or("unknown")
                    }
                    .to_owned(),
                    raw.is_some(),
                    Vec::new(),
                )
            } else if let Some(raw) = raw {
                if let Some(mut d) = Download::from_record(&raw, &source, &work_id) {
                    let completed: HashSet<_> = d.completed.iter().map(String::as_str).collect();
                    let deleted: Option<HashSet<_>> = d
                        .deleting_chapters
                        .as_ref()
                        .map(|ids| ids.iter().map(String::as_str).collect());
                    let chapters = std::mem::take(&mut d.chapters)
                        .into_iter()
                        .filter(|c| {
                            (d.media == "bundle" || completed.contains(c.id.as_str()))
                                && deleted.as_ref().is_none_or(|set| {
                                    !set.is_empty() && !set.contains(c.id.as_str())
                                })
                        })
                        .collect();
                    if title.is_none() && !d.item.title.is_empty() {
                        title = Some(d.item.title);
                    }
                    pending_deletion = d.deleting_chapters;
                    download_status =
                        Some(self.effective_status(d.status, &source, &work_id, &mut active)?);
                    (d.media, true, chapters)
                } else {
                    invalid_download = true;
                    (String::new(), true, Vec::new())
                }
            } else {
                let item: serde_json::Value = serde_json::from_str(&row.get::<_, String>(8)?)
                    .map_err(|_| StorageError::CorruptDatabase)?;
                let mut list=tx.prepare("SELECT chapter_id,title FROM chapters WHERE source=?1 AND work_id=?2 ORDER BY sort,chapter_id")?;
                let mut chapters = list
                    .query_map(params![source, work_id], |r| {
                        Ok(OfflineChapter {
                            id: r.get(0)?,
                            title: r.get(1)?,
                        })
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                if chapters.is_empty() {
                    chapters.push(OfflineChapter {
                        id: row
                            .get::<_, Option<String>>(6)?
                            .unwrap_or_else(|| "_".into()),
                        title: row.get(3)?,
                    });
                }
                (
                    if source == "tavern-session" {
                        "tavern"
                    } else {
                        item["mediaKind"].as_str().unwrap_or("unknown")
                    }
                    .into(),
                    false,
                    chapters,
                )
            };
            let category_names = categories
                .remove(&(source.clone(), work_id.clone()))
                .unwrap_or_default();
            works.push(LibraryWork {
                downloaded,
                invalid_download,
                pending_deletion,
                download_status,
                reader_mode: row.get(9)?,
                media,
                source,
                title: title.unwrap_or_else(|| work_id.clone()),
                work_id,
                favorite: row.get(4)?,
                history_ms: row.get(5)?,
                history_chapter: row.get(6)?,
                history_page: row.get::<_, Option<i64>>(7)?.unwrap_or(0),
                chapters,
                category_names,
                content_domain: row.get(10)?,
                item_kind: row.get::<_, Option<String>>(11)?.filter(|kind| {
                    matches!(
                        kind.as_str(),
                        "comic"
                            | "video"
                            | "voice"
                            | "novel"
                            | "tavern"
                            | "game"
                            | "article"
                            | "mixed"
                            | "unknown"
                    )
                }),
            });
        }
        Ok((works, metadata))
    }
}
