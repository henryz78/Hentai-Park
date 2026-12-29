use regex::Regex;
use rusqlite::{params, Connection, Result, TransactionBehavior};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

static SEPARATORS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\s\p{P}\p{S}]+").unwrap());

type Chapter = (String, String);

fn unique_indices(
    chapters: &[Chapter],
    key: fn(&str) -> Option<String>,
) -> HashMap<String, Option<usize>> {
    let mut result = HashMap::new();
    for (index, (_, title)) in chapters.iter().enumerate() {
        if let Some(k) = key(title).filter(|v| !v.is_empty()) {
            result
                .entry(k)
                .and_modify(|v| *v = None)
                .or_insert(Some(index));
        }
    }
    result
}

fn chapter_matches(old: &[Chapter], fresh: &[Chapter]) -> HashMap<usize, usize> {
    let mut matches = HashMap::new();
    let exact = |s: &str| {
        // Preserve numeric boundaries (1.5, 15 and 1-5 are distinct titles).
        let title = s.to_lowercase();
        let mut key = String::new();
        let mut end = 0;
        for separator in SEPARATORS.find_iter(&title) {
            let prefix = &title[end..separator.start()];
            key.push_str(prefix);
            end = separator.end();
            if prefix.ends_with(char::is_numeric) && title[end..].starts_with(char::is_numeric) {
                key.push_str(separator.as_str());
            }
        }
        key.push_str(&title[end..]);
        Some(key)
    };
    let new = unique_indices(fresh, exact);
    // A numeric suffix alone cannot distinguish parts, trailers or special editions.
    for (name, index) in unique_indices(old, exact) {
        if let (Some(from), Some(Some(to))) = (index, new.get(&name)) {
            matches.insert(from, *to);
        }
    }
    matches
}

pub struct Migration<'a> {
    pub from_source: &'a str,
    pub from_id: &'a str,
    pub to_source: &'a str,
    pub detail: &'a Value,
    pub categories: bool,
    pub progress: bool,
    pub remove: bool,
}

/// 在一次提交内合并目标收藏与可明确匹配的进度。保留原作品的历史、下载及章节。
pub fn apply(db: &mut Connection, plan: Migration<'_>, now: i64) -> Result<bool> {
    let Migration {
        from_source,
        from_id,
        to_source,
        detail,
        categories,
        progress,
        remove,
    } = plan;
    if from_source == to_source {
        return Err(rusqlite::Error::InvalidQuery);
    }
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.query_row(
        "SELECT 1 FROM works WHERE source=? AND id=? AND favorite=1",
        params![from_source, from_id],
        |_| Ok(()),
    )?;
    let to_id = super::upsert_summary(&tx, to_source, detail)?;
    tx.execute(
        "UPDATE works SET favorite=1,favorited_at=? WHERE source=? AND id=? AND favorite=0",
        params![now, to_source, to_id],
    )?;
    if categories {
        tx.execute(
            "INSERT OR IGNORE INTO work_categories(source,work_id,category_id)
            SELECT ?1,?2,category_id FROM work_categories WHERE source=?3 AND work_id=?4",
            params![to_source, to_id, from_source, from_id],
        )?;
    }
    let mut fresh = Vec::new();
    let game = detail["mediaKind"] == "game";
    if !game {
        if let Some(chapters) = detail["chapters"].as_array() {
            let mut seen = HashSet::new();
            for c in chapters {
                let id = c["id"]
                    .as_str()
                    .filter(|id| !id.is_empty())
                    .ok_or(rusqlite::Error::InvalidQuery)?;
                if !seen.insert(id) {
                    return Err(rusqlite::Error::InvalidQuery);
                }
                if c["nodeType"] == "other"
                    || c["nodeType"] == "directory"
                    || c["absentFromDirectory"] == true
                {
                    continue;
                }
                fresh.push((
                    id.to_owned(),
                    c["title"]
                        .as_str()
                        .ok_or(rusqlite::Error::InvalidQuery)?
                        .to_owned(),
                ));
            }
        } else if detail["chapters"].is_null() {
            fresh.push((
                detail["singleChapterId"]
                    .as_str()
                    .filter(|id| !id.is_empty())
                    .unwrap_or("_")
                    .to_owned(),
                detail["title"].as_str().unwrap_or_default().to_owned(),
            ));
        } else {
            return Err(rusqlite::Error::InvalidQuery);
        }
        for (sort, (id, title)) in fresh.iter().enumerate() {
            tx.execute("INSERT INTO chapters(source,work_id,chapter_id,title,sort) VALUES(?,?,?,?,?)
                ON CONFLICT(source,work_id,chapter_id) DO UPDATE SET title=excluded.title,sort=excluded.sort",
                params![to_source,to_id,id,title,sort])?;
        }
        if detail["chaptersComplete"] != false {
            tx.execute(
                "UPDATE works SET one_shot=? WHERE source=? AND id=?",
                params![detail["chapters"].is_null(), to_source, to_id],
            )?;
        }
    }
    let mut unmatched = false;
    let mut changed_progress = false;
    if progress && !game {
        let old = {
            let mut stmt = tx.prepare("SELECT chapter_id,title FROM chapters WHERE source=? AND work_id=? ORDER BY sort,chapter_id")?;
            let rows = stmt.query_map(params![from_source, from_id], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?;
            rows.collect::<Result<Vec<Chapter>>>()?
        };
        let matches = chapter_matches(&old, &fresh);
        for (i, (source_chapter, _)) in old.iter().enumerate() {
            let Some(&j) = matches.get(&i) else {
                unmatched |= tx.query_row("SELECT read OR last_page>0 OR position>0 OR progress_updated_at IS NOT NULL
                    OR position_updated_at IS NOT NULL FROM chapters WHERE source=? AND work_id=? AND chapter_id=?",
                    params![from_source,from_id,source_chapter], |r| r.get::<_,bool>(0))?;
                continue;
            };
            let (target_chapter, title) = &fresh[j];
            let keys = params![
                from_source,
                from_id,
                source_chapter,
                to_source,
                to_id,
                target_chapter
            ];
            let changed = tx.execute("WITH merged AS (
                SELECT o.*, (coalesce(o.progress_updated_at,-1)>coalesce(n.progress_updated_at,-1)
                    OR (o.progress_updated_at IS NULL AND n.progress_updated_at IS NULL AND n.last_page=0 AND o.last_page>0)) AS take_page,
                    (coalesce(o.position_updated_at,-1)>coalesce(n.position_updated_at,-1)
                    OR (o.position_updated_at IS NULL AND n.position_updated_at IS NULL AND n.position=0 AND o.position>0)) AS take_position,
                    (max(coalesce(o.progress_updated_at,-1),coalesce(o.position_updated_at,-1))>
                     max(coalesce(n.progress_updated_at,-1),coalesce(n.position_updated_at,-1))
                     OR (n.progress_updated_at IS NULL AND n.position_updated_at IS NULL AND n.read=0 AND o.read=1)) AS take_read
                FROM chapters o,chapters n WHERE o.source=?1 AND o.work_id=?2 AND o.chapter_id=?3
                    AND n.source=?4 AND n.work_id=?5 AND n.chapter_id=?6)
                UPDATE chapters AS d SET last_page=iif(m.take_page,m.last_page,d.last_page),page_count=iif(m.take_page,m.page_count,d.page_count),
                    progress_updated_at=iif(m.take_page,m.progress_updated_at,d.progress_updated_at),
                    position=iif(m.take_position,m.position,d.position),duration=iif(m.take_position,m.duration,d.duration),
                    position_updated_at=iif(m.take_position,m.position_updated_at,d.position_updated_at),
                    read=iif(m.take_read,m.read,d.read),date_read=iif(m.take_read,m.date_read,d.date_read),
                    reading_started=iif(m.take_read,m.reading_started,d.reading_started)
                FROM merged m WHERE d.source=?4 AND d.work_id=?5 AND d.chapter_id=?6
                    AND (m.take_page OR m.take_position OR m.take_read)",keys)?;
            changed_progress |= changed != 0;
            tx.execute("INSERT INTO history(source,work_id,time,chapter_id,chapter_title,page,page_count,position)
                SELECT ?4,?5,time,?6,?7,page,page_count,position FROM history WHERE source=?1 AND work_id=?2 AND coalesce(chapter_id,'_')=?3
                ON CONFLICT(source,work_id) DO UPDATE SET time=excluded.time,chapter_id=excluded.chapter_id,chapter_title=excluded.chapter_title,
                page=excluded.page,page_count=excluded.page_count,position=excluded.position WHERE excluded.time>history.time",
                params![from_source,from_id,source_chapter,to_source,to_id,target_chapter,title])?;
        }
    }
    let removed = remove && !unmatched && (game || detail["chaptersComplete"] != false);
    if removed {
        tx.execute(
            "UPDATE works SET favorite=0,favorited_at=NULL WHERE source=? AND id=?",
            params![from_source, from_id],
        )?;
    }
    if changed_progress {
        // The migration can update several chapters in one transaction.
        tx.execute(
            "INSERT INTO park_progress_events(payload) VALUES('null')",
            [],
        )?;
    }
    tx.commit()?;
    Ok(removed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn only_unique_titles_from_complete_catalogs_allow_removal() {
        for (title, complete, duplicate, page, removed) in [
            ("第1章 下", true, false, 0, false),
            ("第1章 上", false, false, 15, false),
            ("第1章 上", true, true, 0, false),
            ("第1章 上", true, false, 15, true),
        ] {
            let mut db = Connection::open_in_memory().unwrap();
            db.execute_batch(crate::SCHEMA).unwrap();
            db.execute_batch("CREATE TABLE park_progress_events(revision INTEGER PRIMARY KEY,payload TEXT NOT NULL);
                INSERT INTO works(source,id,title,favorite) VALUES('demo','src','Sample',1);
                INSERT INTO chapters(source,work_id,chapter_id,title,read,progress_updated_at,last_page)
                VALUES('demo','src','a','第1章 上',1,100,15);").unwrap();
            let mut chapters = vec![json!({"id":"new","title":title})];
            if duplicate {
                chapters.push(json!({"id":"duplicate","title":title}));
            }
            let detail = json!({"id":"dst","title":"Sample","mediaKind":"comic","chaptersComplete":complete,"chapters":chapters});
            let result = apply(
                &mut db,
                Migration {
                    from_source: "demo",
                    from_id: "src",
                    to_source: "peer",
                    detail: &detail,
                    categories: false,
                    progress: true,
                    remove: true,
                },
                200,
            )
            .unwrap();
            assert_eq!(result, removed);
            let actual: i64 = db
                .query_row(
                    "SELECT last_page FROM chapters WHERE source='peer' AND chapter_id='new'",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(actual, page);
        }
        let from = vec![("old".into(), "Episode 1.5".into())];
        assert!(chapter_matches(&from, &[("new".into(), "Episode 15".into())]).is_empty());
    }
}
