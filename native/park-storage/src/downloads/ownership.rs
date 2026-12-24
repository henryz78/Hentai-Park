use super::*;

// Refresh this index for every validation. A volume can be remounted or a
// symlink replaced without a SQL write, so a database revision alone is unsafe.
// A directory enumeration resolves plain, hash-named siblings as a batch.
// All legacy paths, junctions, links and ambiguous entries still go through
// the complete path and ancestor checks.
fn plain_children(parent: &Path) -> HashSet<std::ffi::OsString> {
    let Ok(entries) = fs::read_dir(parent) else {
        return HashSet::new();
    };
    entries
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name();
            let bytes = name.as_encoded_bytes();
            if bytes.len() != 64
                || !bytes
                    .iter()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            {
                return None;
            }
            #[cfg(windows)]
            {
                use std::os::windows::fs::MetadataExt;
                if entry.metadata().ok()?.file_attributes() & 0x400 != 0 {
                    return None;
                }
            }
            entry.file_type().ok()?.is_dir().then_some(name)
        })
        .collect()
}

/// 基线在每条任务记录内保存所选卷。只在能够确认卷、站点和作品归属后操作文件。
pub fn owned_directory(db: &Connection, source: &str, work: &str, dir: &Path) -> Result<PathBuf> {
    let base = dir.parent().and_then(Path::parent).ok_or(Error::Invalid)?;
    let source_dir = hash(source);
    let work_dir = hash(work);
    if !dir.is_absolute()
        || dir.components().any(|c| c == Component::ParentDir)
        || base.join(&source_dir).join(&work_dir) != dir
    {
        return Err(Error::Invalid);
    }
    let base = base.canonicalize().map_err(|_| Error::Unavailable)?;
    if !base.is_dir() {
        return Err(Error::Unavailable);
    }
    let real = base.join(source_dir).join(work_dir);
    for path in [real.parent().ok_or(Error::Invalid)?, &real] {
        match fs::symlink_metadata(path) {
            Ok(meta) if meta.is_dir() && path.canonicalize().ok().as_deref() == Some(path) => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Ok(_) => return Err(Error::Invalid),
            Err(_) => return Err(Error::Unavailable),
        }
    }
    let parent = real.parent().ok_or(Error::Invalid)?;
    let mut siblings = None;
    let mut other = db.prepare("SELECT dir FROM download_tasks WHERE uid != ?1")?;
    for path in other.query_map([format!("{source}:{work}")], |r| r.get::<_, String>(0))? {
        let path = PathBuf::from(path?);
        if (path.parent() == dir.parent() || path.parent() == Some(parent))
            && path.file_name() != dir.file_name()
            && path.file_name().is_some_and(|name| {
                siblings
                    .get_or_insert_with(|| plain_children(parent))
                    .contains(name)
            })
        {
            continue;
        }
        if dir.starts_with(&path) || path.starts_with(dir) {
            return Err(Error::Invalid);
        }
        if let Ok(path) = path.canonicalize() {
            if real.starts_with(&path) || path.starts_with(&real) {
                return Err(Error::Invalid);
            }
        }
    }
    Ok(real)
}
