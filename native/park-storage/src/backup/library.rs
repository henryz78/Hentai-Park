use super::{Error, Result};
use rusqlite::{params, OptionalExtension, Transaction};
use serde_json::{json, Value};

pub(super) fn rows<'a>(value: &'a Value, field: &str) -> Result<&'a [Value]> {
    if !value.is_object() {
        return Err(Error::Invalid);
    }
    match value.get(field) {
        None => Ok(&[]),
        Some(Value::Array(a)) => Ok(a),
        _ => Err(Error::Invalid),
    }
}
pub(super) fn required<'a>(row: &'a Value, name: &str) -> Result<&'a str> {
    row[name]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or(Error::Invalid)
}
fn text<'a>(row: &'a Value, name: &str) -> Result<Option<&'a str>> {
    match &row[name] {
        Value::Null => Ok(None),
        Value::String(s) => Ok(Some(s)),
        _ => Err(Error::Invalid),
    }
}
fn int(row: &Value, name: &str) -> Result<Option<i64>> {
    let v = &row[name];
    if v.is_null() {
        return Ok(None);
    }
    v.as_i64()
        .filter(|i| (0..=8640000000000000).contains(i))
        .map(Some)
        .ok_or(Error::Invalid)
}
fn flag(row: &Value, name: &str) -> Result<bool> {
    if row[name].is_null() {
        return Ok(false);
    }
    row[name].as_bool().ok_or(Error::Invalid)
}
fn work(tx: &Transaction<'_>, row: &Value, source: &str, id: &str) -> Result<()> {
    let mut item = match &row["item"] {
        Value::Null => json!({}),
        v if v.is_object() => v.clone(),
        _ => return Err(Error::Invalid),
    };
    item["source"] = source.into();
    item["id"] = id.into();
    tx.prepare_cached(
        "INSERT INTO works(source,id,title,cover,json) VALUES(?,?,?,?,?) ON CONFLICT(source,id) DO NOTHING",
    )?
    .execute(params![source,id,item["title"].as_str().unwrap_or(""),item["cover"].as_str().unwrap_or(""),item.to_string()])?;
    Ok(())
}
fn merge_chapter(tx: &Transaction<'_>, row: &Value) -> Result<bool> {
    let keys = [
        required(row, "source")?,
        required(row, "workId")?,
        required(row, "chapterId")?,
    ];
    let title = text(row, "title")?.unwrap_or("");
    let sort = int(row, "sort")?.unwrap_or(0);
    let read = flag(row, "read")?;
    let started = match row["readState"].as_str() {
        Some("reading" | "read") => Some(true),
        Some("unread") => Some(false),
        _ => None,
    };
    let page = int(row, "lastPage")?.unwrap_or(0);
    let count = int(row, "pageCount")?.unwrap_or(0);
    let pt = int(row, "progressUpdatedAt")?;
    let pos = int(row, "position")?.unwrap_or(0);
    let duration = int(row, "duration")?.unwrap_or(0);
    let vt = int(row, "positionUpdatedAt")?;
    let date = int(row, "dateRead")?;
    let current: Option<(Option<i64>, Option<i64>)> = tx
        .prepare_cached(
            "SELECT progress_updated_at,position_updated_at FROM chapters
             WHERE source=? AND work_id=? AND chapter_id=?",
        )?
        .query_row(keys, |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    if let Some((old_page, old_video)) = current {
        let newer_page = pt > old_page;
        let newer_position = vt > old_video;
        if !newer_page && !newer_position {
            return Ok(false);
        }
        let newer_read = pt.max(vt) > old_page.max(old_video);
        tx.prepare_cached(
            "UPDATE chapters SET last_page=iif(?4,?5,last_page),page_count=iif(?4,?6,page_count),
            progress_updated_at=iif(?4,?7,progress_updated_at),position=iif(?8,?9,position),
            duration=iif(?8 AND ?10>0,?10,duration),position_updated_at=iif(?8,?11,position_updated_at),
            read=iif(?12,?13,read),date_read=iif(?12,?14,date_read),reading_started=iif(?12,?15,reading_started)
            WHERE source=?1 AND work_id=?2 AND chapter_id=?3",
        )?
        .execute(params![keys[0],keys[1],keys[2],newer_page,page,count,pt,newer_position,pos,duration,vt,newer_read,read,if read {date}else{None},started])?;
    } else {
        tx.prepare_cached(
            "INSERT INTO chapters(source,work_id,chapter_id,title,sort,read,last_page,page_count,progress_updated_at,
            date_read,position,duration,position_updated_at,reading_started) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        )?
        .execute(params![keys[0],keys[1],keys[2],title,sort,read,page,count,pt,if vt.is_some() && !read {None}else{date},pos,duration,vt,started])?;
    }
    Ok(true)
}
pub fn merge_library(
    tx: &Transaction<'_>,
    library: &Value,
    cancelled: &impl Fn() -> bool,
) -> Result<bool> {
    let mut sort: i64 = tx.query_row(
        "SELECT COALESCE(MAX(sort) + 1, 0) FROM categories",
        [],
        |r| r.get(0),
    )?;
    let mut categories = rows(library, "categories")?
        .iter()
        .map(|row| Ok((int(row, "sort")?, required(row, "name")?)))
        .collect::<Result<Vec<_>>>()?;
    categories.sort_by_key(|(sort, _)| sort.unwrap_or(i64::MAX));
    for (_, name) in categories {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        sort += tx
            .prepare_cached(
                "INSERT INTO categories(name,sort) VALUES(?,?) ON CONFLICT(name) DO NOTHING",
            )?
            .execute(params![name, sort])? as i64;
    }
    for row in rows(library, "works")? {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let source = required(row, "source")?;
        let id = required(row, "id")?;
        let fav = flag(row, "favorite")?;
        let date = int(row, "favoritedAt")?;
        let mode = int(row, "readerMode")?;
        if mode.is_some_and(|v| v > 2) {
            return Err(Error::Invalid);
        }
        work(tx, row, source, id)?;
        tx.prepare_cached(
            "UPDATE works SET favorite=(favorite OR ?3), favorited_at=iif(favorite,favorited_at,coalesce(?4,favorited_at)),
            reader_mode=coalesce(reader_mode,?5) WHERE source=?1 AND id=?2",
        )?
        .execute(params![source,id,fav,date,mode])?;
        for category in rows(row, "categories")? {
            tx.prepare_cached(
                "INSERT OR IGNORE INTO work_categories(source,work_id,category_id) SELECT ?,?,id FROM categories WHERE name=?",
            )?
            .execute(params![source,id,category.as_str().ok_or(Error::Invalid)?])?;
        }
    }
    let mut changed = false;
    for row in rows(library, "chapters")? {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        changed |= merge_chapter(tx, row)?;
    }
    for row in rows(library, "history")? {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let source = required(row, "source")?;
        let id = required(row, "workId")?;
        work(tx, row, source, id)?;
        tx.prepare_cached(
            "INSERT INTO history(source,work_id,time,chapter_id,chapter_title,page,page_count,position) VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(source,work_id) DO UPDATE SET time=excluded.time,chapter_id=excluded.chapter_id,chapter_title=excluded.chapter_title,
            page=excluded.page,page_count=excluded.page_count,position=excluded.position WHERE excluded.time>history.time",
        )?
        .execute(params![source,id,int(row,"time")?.unwrap_or(0),text(row,"chapterId")?,text(row,"chapterTitle")?,
            int(row,"page")?.unwrap_or(0),int(row,"pageCount")?.unwrap_or(0),int(row,"position")?])?;
    }
    // The chapter may outlive its favorite and history. Prefer a full work record.
    // 同一作品的首个有效类型已补齐空值，连续章节无需再解析作品 JSON。
    let mut last_media_work = None;
    for row in rows(library, "chapters")? {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        if let Some(kind) = row["mediaKind"]
            .as_str()
            .filter(|v| !v.is_empty() && v.len() <= 64)
        {
            let source = required(row, "source")?;
            let id = required(row, "workId")?;
            if last_media_work == Some((source, id)) {
                continue;
            }
            tx.prepare_cached(
                "INSERT INTO works(source,id,title,json) VALUES(?1,?2,?2,json_object('source',?1,'id',?2,'title',?2,'mediaKind',?3))
                ON CONFLICT(source,id) DO UPDATE SET json=json_set(works.json,'$.mediaKind',?3)
                WHERE json_valid(works.json) AND coalesce(json_extract(works.json,'$.mediaKind'),'')=''",
            )?
            .execute(params![source, id, kind])?;
            last_media_work = Some((source, id));
        }
    }
    Ok(changed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::backup::{self, Scope};
    use rusqlite::Connection;
    use std::fs;

    fn export(db: &Connection) -> Value {
        let mut data = Vec::new();
        let root = tempfile::tempdir().unwrap();
        backup::write(
            db,
            root.path(),
            &mut data,
            Scope::Manual,
            true,
            false,
            false,
            || false,
        )
        .unwrap();
        serde_json::from_reader(flate2::read::GzDecoder::new(&data[..])).unwrap()
    }

    #[test]
    fn isolated_progress_survives_two_exports_and_replay() {
        let source = Connection::open_in_memory().unwrap();
        source.execute_batch(crate::SCHEMA).unwrap();
        source.execute_batch(r#"INSERT INTO works(source,id,title,json) VALUES('demo','book','Sample','{"mediaKind":"novel"}');
          INSERT INTO chapters(source,work_id,chapter_id,title,last_page,page_count,progress_updated_at)
          VALUES('demo','book','a','Sample',2468,5555,1700000000000);"#).unwrap();
        let first = export(&source);
        assert_eq!(first["library"]["works"], json!([]));
        let mut target = Connection::open_in_memory().unwrap();
        target.execute_batch(crate::SCHEMA).unwrap();
        for changed in [true, false] {
            let tx = target.transaction().unwrap();
            assert_eq!(
                merge_library(&tx, &first["library"], &|| false).unwrap(),
                changed
            );
            tx.commit().unwrap();
        }
        let second = export(&target);
        let chapter = &second["library"]["chapters"][0];
        assert_eq!(chapter["mediaKind"], "novel");
        assert_eq!(chapter["lastPage"], 2468);
        assert_eq!(chapter["pageCount"], 5555);
        assert_eq!(chapter["readState"], "reading");
        assert!(chapter["positionUpdatedAt"].is_null());
    }

    #[test]
    fn a_zero_page_round_trip_retains_explicit_state_after_history_removal() {
        let mut db = Connection::open_in_memory().unwrap();
        db.execute_batch(crate::SCHEMA).unwrap();
        db.execute_batch("ALTER TABLE chapters DROP COLUMN reading_started")
            .unwrap();
        crate::desktop::upgrade(&mut db).unwrap();
        crate::desktop::upgrade(&mut db).unwrap();
        for (counter, state) in ["reading", "unread", "reading"].into_iter().enumerate() {
            let library = json!({"chapters":[{"source":"demo","workId":"book","chapterId":"a",
                "mediaKind":"comic","lastPage":0,"pageCount":90,"readState":state,
                "progressUpdatedAt":1700000000000_i64 + counter as i64}]});
            let tx = db.transaction().unwrap();
            merge_library(&tx, &library, &|| false).unwrap();
            tx.commit().unwrap();
            let value = export(&db);
            let chapter = &value["library"]["chapters"][0];
            assert_eq!(chapter["readState"], state);
            assert_eq!(chapter["pageCount"], 90);
            assert!(chapter["positionUpdatedAt"].is_null());
        }
    }

    #[test]
    fn recovery_keeps_latest_lock_and_quarantines_once() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let primary = root.join("settings.json");
        for locked in [false, true] {
            backup::set_preferences(root, [("appLock".into(), json!(locked))]).unwrap();
        }
        for invalid in ["{", "[]", ""] {
            fs::write(&primary, invalid).unwrap();
            backup::remove_legacy_proxy(root).unwrap();
            let restored: Value = serde_json::from_slice(&fs::read(&primary).unwrap()).unwrap();
            assert_eq!(restored["appLock"], true);
            assert_eq!(fs::read(root.join("settings.json.corrupt")).unwrap(), b"{");
        }
        fs::remove_file(root.join("settings.json.recovery")).unwrap();
        fs::write(&primary, "[").unwrap();
        assert!(backup::remove_legacy_proxy(root).is_err());
        assert_eq!(fs::read(primary).unwrap(), b"[");
    }
}
