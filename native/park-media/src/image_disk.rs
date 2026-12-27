use crate::{prepare, Error, ImageAsset, PageFile};
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, LazyLock, Mutex},
    time::{Duration, Instant, SystemTime},
};
use tokio_util::sync::CancellationToken;

// Writers share a budget only within their cache root. The registry never
// holds a lock across filesystem I/O. Active roots cannot be evicted.
type Account = Arc<Mutex<Option<Usage>>>;
static ROOTS: LazyLock<Mutex<std::collections::HashMap<PathBuf, Account>>> =
    LazyLock::new(Default::default);

fn account(root: &Path) -> Account {
    let mut roots = ROOTS.lock().unwrap_or_else(|e| e.into_inner());
    if roots.len() >= 8 && !roots.contains_key(root) {
        roots.retain(|_, account| Arc::strong_count(account) > 1);
    }
    roots.entry(root.to_owned()).or_default().clone()
}

struct Usage {
    bytes: u64,
    media: u64,
    media_stamp: Option<SystemTime>,
    scanned: Instant,
}

fn media_stamp(root: &Path) -> Option<SystemTime> {
    fs::symlink_metadata(root.join("subscription_media"))
        .ok()?
        .modified()
        .ok()
}

static GENERATION: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
const MAX_IMAGE: u64 = 20 * 1024 * 1024;

/// 只处理应用缓存内归属明确的三个目录，不跟随链接或触及下载、分区和持久数据。
pub fn cache_bytes(cache: &Path, home: bool, clear: bool) -> std::io::Result<u64> {
    use std::io::{Error, ErrorKind};
    use std::sync::atomic::Ordering;
    let root = cache.join("park_cache");
    let disk = account(&root);
    let mut usage = disk.lock().map_err(|_| Error::other("cache_lock"))?;
    if !home {
        // Explicit maintenance is also a reconciliation point for files
        // written or removed by a different process.
        *usage = None;
        if clear {
            GENERATION.fetch_add(1, Ordering::SeqCst);
        }
    }
    let mut pending = Vec::new();
    // The Linux shelf stores its own bounded previews beside the shared cache.
    #[cfg(target_os = "linux")]
    if home {
        pending.push(cache.join("home-snapshots"));
    }
    match fs::symlink_metadata(&root) {
        Ok(meta) if meta.is_dir() => {
            let names: &[&str] = if home {
                &["home_metadata"]
            } else {
                &["img", "subscription_media"]
            };
            pending.extend(names.iter().map(|name| root.join(name)));
        }
        Err(e) if e.kind() == ErrorKind::NotFound => (),
        Ok(_) => return Err(Error::new(ErrorKind::InvalidData, "cache_root")),
        Err(e) => return Err(e),
    }
    let mut bytes = 0u64;
    while let Some(path) = pending.pop() {
        let meta = match fs::symlink_metadata(&path) {
            Ok(meta) => meta,
            Err(e) if e.kind() == ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        if meta.is_dir() {
            for entry in fs::read_dir(&path)? {
                pending.push(entry?.path());
            }
        } else if meta.is_file() {
            bytes = bytes.saturating_add(meta.len());
            if clear {
                fs::remove_file(path)?;
            }
        }
    }
    Ok(bytes)
}

#[derive(Clone)]
pub struct ImageCacheEntry {
    disk: Account,
    root: PathBuf,
    key: String,
    limit: u64,
    generation: u64,
}
impl ImageCacheEntry {
    pub fn new(
        cache: &Path,
        source: &str,
        address: &str,
        cipher: &serde_json::Value,
        limit: u64,
    ) -> Self {
        let identity = match cipher["type"].as_str() {
            Some("aes-cbc") => {
                let key = serde_json::json!(["aes-cbc", cipher["key"], cipher["iv"]]);
                format!("{address}:decrypt:{:x}", Sha256::digest(key.to_string()))
            }
            Some("aes-cbc-file") => {
                let key = serde_json::json!(["aes-cbc-file", cipher["padding"]]);
                format!("{address}:decrypt:{:x}", Sha256::digest(key.to_string()))
            }
            Some("aes-ecb") => {
                let key = serde_json::json!(["aes-ecb", cipher["key"], cipher["padding"]]);
                format!("{address}:decrypt:{:x}", Sha256::digest(key.to_string()))
            }
            Some("xor") => {
                let key = match cipher.get("bytes") {
                    Some(bytes) => serde_json::json!(["xor", cipher["key"], bytes]),
                    _ => serde_json::json!(["xor", cipher["key"]]),
                };
                format!("{address}:decrypt:{:x}", Sha256::digest(key.to_string()))
            }
            Some("base-envelope") => {
                let key = serde_json::json!(["base-envelope"]);
                format!("{address}:decrypt:{:x}", Sha256::digest(key.to_string()))
            }
            _ => address.to_owned(),
        };
        let key = format!(
            "{:x}",
            Sha256::digest(serde_json::json!([source, identity]).to_string())
        );
        Self {
            root: cache.join("park_cache"),
            disk: account(&cache.join("park_cache")),
            generation: GENERATION.load(std::sync::atomic::Ordering::SeqCst),
            key,
            limit,
        }
    }
    fn path(&self, create: bool) -> Option<PathBuf> {
        let image = self.root.join("img");
        let bucket = image.join(&self.key[..2]);
        for dir in [&self.root, &image, &bucket] {
            if create && !dir.exists() {
                match fs::create_dir(dir) {
                    Ok(()) => (),
                    Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
                    Err(_) => return None,
                }
            }
            if !fs::symlink_metadata(dir).ok()?.is_dir() {
                return None;
            }
        }
        let path = bucket.join(&self.key);
        match fs::symlink_metadata(&path) {
            Ok(m) if !m.is_file() => None,
            Ok(_) => Some(path),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Some(path),
            _ => None,
        }
    }
    pub fn read(
        &self,
        cache: &Path,
        token: &CancellationToken,
    ) -> Result<Option<ImageAsset>, Error> {
        if token.is_cancelled() {
            return Err(Error::Cancelled);
        }
        if self.limit == 0 {
            return Ok(None);
        }
        // Writers always replace the file. The handle pins the old contents
        // even if a concurrent eviction unlinks this path during the copy.
        let Some(path) = self.path(false) else {
            return Ok(None);
        };
        // On Windows a read-only handle cannot update the last-write time.
        // Read-only files remain usable even when the touch is unavailable.
        #[cfg(windows)]
        let opened = fs::File::options()
            .read(true)
            .write(true)
            .open(&path)
            .or_else(|_| fs::File::open(&path));
        #[cfg(not(windows))]
        let opened = fs::File::open(&path);
        let Ok(file) = opened else {
            return Ok(None);
        };
        if !file
            .metadata()
            .is_ok_and(|m| (1..=MAX_IMAGE).contains(&m.len()))
        {
            drop(file);
            let mut usage = self.disk.lock().map_err(|_| Error::Storage)?;
            if let Some(current) = self.path(false) {
                if fs::symlink_metadata(&current)
                    .is_ok_and(|m| m.is_file() && !(1..=MAX_IMAGE).contains(&m.len()))
                {
                    let _ = fs::remove_file(current);
                    *usage = None;
                }
            }
            return Ok(None);
        }
        let mut snapshot = tempfile::NamedTempFile::new_in(cache).map_err(|_| Error::Storage)?;
        std::io::copy(&mut (&file).take(MAX_IMAGE + 1), &mut snapshot).map_err(|_| Error::Storage)?;
        if token.is_cancelled() {
            return Err(Error::Cancelled);
        }
        let fingerprint = checksum(snapshot.path())?;
        match prepare(PageFile::Temporary(snapshot), 0, false, cache, token) {
            Ok(asset) => {
                // Eviction uses mtime. Touch the pinned file, never a replacement
                // written during validation. Limit metadata writes on hot covers.
                if file.metadata().and_then(|m| m.modified()).is_ok_and(|stamp| {
                    stamp.elapsed().is_ok_and(|age| age >= Duration::from_secs(3600))
                }) {
                    let _ = file.set_modified(SystemTime::now());
                }
                Ok(Some(asset))
            }
            Err(Error::Cancelled) => Err(Error::Cancelled),
            Err(_) => {
                self.remove_if(&fingerprint);
                Ok(None)
            }
        }
    }
    pub fn remove_if(&self, digest: &[u8]) {
        let Ok(mut usage) = self.disk.lock() else {
            return;
        };
        if let Some(path) = self
            .path(false)
            .filter(|p| checksum(p).is_ok_and(|d| d == digest))
        {
            if fs::remove_file(path).is_ok() {
                *usage = None;
            }
        }
    }
    pub fn store(&self, bytes: &[u8], token: &CancellationToken) {
        let len = bytes.len() as u64;
        let cancelled = || {
            token.is_cancelled()
                || self.generation != GENERATION.load(std::sync::atomic::Ordering::SeqCst)
        };
        if len == 0 || len > MAX_IMAGE.min(self.limit) || cancelled() {
            return;
        }
        // Stage outside the managed buckets so a concurrent clear never sees a partial file.
        let Some(parent) = self.root.parent() else {
            return;
        };
        let Ok(mut temp) = tempfile::NamedTempFile::new_in(parent) else {
            return;
        };
        if temp.write_all(bytes).is_err() || cancelled() {
            return;
        }
        let Ok(mut usage) = self.disk.lock() else {
            return;
        };
        if cancelled() {
            return;
        }
        let Some(path) = self.path(true) else { return };
        let old = fs::symlink_metadata(&path).map_or(0, |m| m.len());
        if cancelled() || temp.persist(path).is_err() {
            return;
        }
        if let Some(known) = &mut *usage {
            if old <= known.bytes
                && known.scanned.elapsed() < Duration::from_secs(60)
                && known.media_stamp == media_stamp(&self.root)
            {
                known.bytes = (known.bytes - old).saturating_add(len);
                if known.bytes.saturating_add(known.media) <= self.limit {
                    return;
                }
            }
        }
        *usage = Some(self.trim());
    }
    fn trim(&self) -> Usage {
        let mut images = Vec::new();
        let mut bytes = 0u64;
        let mut media = 0u64;
        for (root, is_image) in [
            (self.root.join("img"), true),
            (self.root.join("subscription_media"), false),
        ] {
            let mut pending = vec![root];
            while let Some(dir) = pending.pop() {
                if !fs::symlink_metadata(&dir).is_ok_and(|m| m.is_dir()) {
                    continue;
                }
                let Ok(entries) = fs::read_dir(dir) else {
                    continue;
                };
                for entry in entries.flatten() {
                    let Ok(kind) = entry.file_type() else {
                        continue;
                    };
                    if kind.is_dir() {
                        pending.push(entry.path());
                        continue;
                    }
                    if !kind.is_file() {
                        continue;
                    }
                    let Ok(m) = entry.metadata() else { continue };
                    if !is_image {
                        media = media.saturating_add(m.len());
                        continue;
                    }
                    let name = entry.file_name();
                    if !name
                        .to_str()
                        .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
                    {
                        continue;
                    }
                    bytes = bytes.saturating_add(m.len());
                    images.push((
                        m.modified().unwrap_or(SystemTime::UNIX_EPOCH),
                        entry.path(),
                        m.len(),
                    ));
                }
            }
        }
        let budget = self.limit.saturating_sub(media);
        if bytes > budget {
            images.sort_unstable();
            for (_, file, len) in images {
                if bytes <= budget / 5 * 4 {
                    break;
                }
                if fs::remove_file(file).is_ok() {
                    bytes = bytes.saturating_sub(len)
                }
            }
        }
        Usage {
            bytes,
            media,
            media_stamp: media_stamp(&self.root),
            scanned: Instant::now(),
        }
    }
}
pub fn checksum(path: &Path) -> Result<Vec<u8>, Error> {
    let mut f = fs::File::open(path)
        .map_err(|_| Error::Storage)?
        .take(MAX_IMAGE + 1);
    let mut digest = Sha256::new();
    std::io::copy(&mut f, &mut digest).map_err(|_| Error::Storage)?;
    Ok(digest.finalize().to_vec())
}
