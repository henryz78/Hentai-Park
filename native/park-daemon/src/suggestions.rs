//! Keep dictionary payloads local to the daemon. Only matching terms cross the API boundary.
use super::{ApiError, App, CancelOnDrop};
use axum::{extract::State, http::StatusCode, Json};
use park_domain::TagDictionary;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::Value;
use std::{
    collections::{HashSet, VecDeque},
    sync::{Arc, Mutex, OnceLock},
};
use tokio::sync::Semaphore;
use tokio_util::sync::CancellationToken;

#[derive(Deserialize)]
pub struct Query {
    keyword: String,
    sources: Vec<String>,
    single: bool,
}

#[derive(PartialEq)]
struct Revision {
    source: String,
    locale: String,
    version: String,
    updated: String,
}

struct Slot {
    revision: Revision,
    entries: OnceLock<Result<Option<TagDictionary>, ()>>,
}

#[derive(Default)]
pub struct Dictionaries {
    slots: Mutex<VecDeque<Arc<Slot>>>,
}

fn storage() -> ApiError {
    ApiError(StatusCode::SERVICE_UNAVAILABLE, "STORAGE")
}

impl Dictionaries {
    fn slot(&self, revision: Revision) -> Arc<Slot> {
        let mut slots = self.slots.lock().unwrap_or_else(|err| err.into_inner());
        let cached = slots.iter().position(|s| s.revision == revision);
        let slot = cached.and_then(|i| slots.remove(i)).unwrap_or_else(|| {
            slots.retain(|s| {
                s.revision.source != revision.source || s.revision.locale != revision.locale
            });
            Arc::new(Slot {
                revision,
                entries: OnceLock::new(),
            })
        });
        slots.push_front(slot.clone());
        slots.truncate(8);
        slot
    }
}

// Do not hold the database lock while parsing, normalizing, ranking or waiting for another lookup.
fn revisions(app: &App, query: &Query) -> Result<Vec<Revision>, ApiError> {
    let db = app.db.lock().map_err(|_| storage())?;
    let locale: String = db.query_row(
        "SELECT coalesce(nullif(json_extract(value_json,'$'),''),'zh-Hans') FROM app_settings WHERE key='language'",
        [], |r| r.get(0),
    ).optional().map_err(|_| storage())?.unwrap_or_else(|| "zh-Hans".into());
    let allowed: HashSet<_> = query.sources.iter().collect();
    let mut stmt = db
        .prepare(
            "SELECT source,locale,version,updated_at FROM tag_translation_packs
         WHERE locale=?1 OR (source=?2 AND ?3)
         ORDER BY (locale=?1) DESC, updated_at DESC, source, locale",
        )
        .map_err(|_| storage())?;
    let mut rows = stmt
        .query(params![locale, query.sources.first(), query.single])
        .map_err(|_| storage())?;
    let mut revisions = Vec::new();
    while let Some(row) = rows.next().map_err(|_| storage())? {
        let source: String = row.get(0).map_err(|_| storage())?;
        if allowed.contains(&source) {
            revisions.push(Revision {
                source,
                locale: row.get(1).map_err(|_| storage())?,
                version: row.get(2).map_err(|_| storage())?,
                updated: row.get(3).map_err(|_| storage())?,
            });
            if query.single || revisions.len() == 8 {
                break;
            }
        }
    }
    Ok(revisions)
}

fn load(app: &App, row: &Revision) -> Result<Option<TagDictionary>, ApiError> {
    let payload: Option<String> = {
        let db = app.db.lock().map_err(|_| storage())?;
        db.query_row(
            "SELECT payload_json FROM tag_translation_packs
             WHERE source=?1 AND locale=?2 AND version=?3 AND updated_at=?4",
            params![row.source, row.locale, row.version, row.updated],
            |r| r.get(0),
        )
        .optional()
        .map_err(|_| storage())?
    };
    Ok(payload.and_then(|s| TagDictionary::parse(s.as_bytes(), &row.source, &row.locale)))
}

fn ranked(app: App, query: Query, cancel: CancellationToken) -> Result<Vec<Value>, ApiError> {
    let mut terms = Vec::new();
    let mut seen = HashSet::new();
    for revision in revisions(&app, &query)? {
        if cancel.is_cancelled() {
            break;
        }
        let slot = app.dictionaries.slot(revision);
        let dictionary = slot
            .entries
            .get_or_init(|| load(&app, &slot.revision).map_err(|_| ()))
            .as_ref()
            .map_err(|_| {
                // Retry transient failures, including when two requests waited for the same read.
                app.dictionaries
                    .slots
                    .lock()
                    .unwrap_or_else(|err| err.into_inner())
                    .retain(|s| !Arc::ptr_eq(s, &slot));
                storage()
            })?;
        if cancel.is_cancelled() {
            break;
        }
        let Some(dict) = dictionary else { continue };
        let Value::Array(matches) = dict.suggestions(&query.keyword) else {
            continue;
        };
        for item in matches {
            if seen.insert((item["namespace"].clone(), item["name"].clone())) {
                terms.push(item);
                if terms.len() == 20 {
                    return Ok(terms);
                }
            }
        }
    }
    Ok(terms)
}

pub async fn lookup(
    State(app): State<App>,
    Json(query): Json<Query>,
) -> Result<Json<Vec<Value>>, ApiError> {
    static GATE: Semaphore = Semaphore::const_new(4);
    if query.keyword.trim().is_empty() || query.sources.is_empty() {
        return Ok(Json(Vec::new()));
    }
    if query.keyword.encode_utf16().count() > 512 || query.single && query.sources.len() != 1 {
        return Err(ApiError(StatusCode::BAD_REQUEST, "BAD_REQUEST"));
    }
    let permit = GATE.acquire().await.map_err(|_| storage())?;
    let cancel = CancelOnDrop(CancellationToken::new());
    let token = cancel.0.clone();
    let items = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        ranked(app, query, token)
    })
    .await
    .map_err(|_| storage())??;
    Ok(Json(items))
}
