use crate::contract::*;
use park_storage::progress::{Ledger, CHAPTERS};
use rusqlite::{Connection, OpenFlags};
use std::path::Path;
use std::sync::{Arc, MutexGuard};
use tokio_util::sync::CancellationToken;

type Result<T> = std::result::Result<T, StorageError>;

/// 由平台系统密钥库调用，永远不向插件暴露密钥。
#[uniffi::export]
pub fn set_private_storage_key(key: Vec<u8>) -> Result<()> {
    park_storage::privacy::install(key).map_err(|_| StorageError::IoFailure)
}

/// Windows 宿主直接操作站点文件，与 Rust 备份和恢复使用同一格式。
#[uniffi::export]
pub fn protect_site_data(path: String, data: Vec<u8>) -> Result<Vec<u8>> {
    park_storage::privacy::encode(Path::new(&path), &data).map_err(|_| StorageError::IoFailure)
}

#[uniffi::export]
pub fn unprotect_site_data(path: String, data: Vec<u8>) -> Result<Vec<u8>> {
    park_storage::privacy::decode(Path::new(&path), data).map_err(|_| StorageError::IoFailure)
}

/// A committed turn must never be reported as a failed progress write just
/// because the subsequent, independently retryable file cleanup failed.
#[derive(uniffi::Record)]
pub struct ReaderPageResult {
    pub progress: ChapterProgress,
    pub cleanup_pending: bool,
}

#[derive(Clone, Copy, uniffi::Record)]
pub struct SiteBatchProgress {
    pub completed: u32,
    pub total: u32,
}

#[derive(uniffi::Object, Default)]
pub struct Request {
    site_batch: std::sync::Mutex<Option<SiteBatchProgress>>,
    worker: bool,
    pub(crate) cancelled: CancellationToken,
    pub(crate) playback_page: std::sync::Mutex<Option<crate::source_service::PlaybackConfirmation>>,
}

#[uniffi::export]
impl Request {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }
    pub fn cancel(&self) {
        self.cancelled.cancel();
    }
    /// Only counts are shared with the UI. Skipped and failed entries also count as processed.
    pub fn site_batch_progress(&self) -> Option<SiteBatchProgress> {
        *self.site_batch.lock().ok()?
    }
    pub fn take_playback_confirmation(
        &self,
    ) -> Option<crate::source_service::PlaybackConfirmation> {
        self.playback_page.lock().ok()?.take()
    }
}

impl Request {
    pub(crate) fn begin_site_batch(&self, total: usize) {
        if let Ok(mut slot) = self.site_batch.lock() {
            *slot = Some(SiteBatchProgress {
                completed: 0,
                total: total as u32,
            });
        }
    }

    pub(crate) fn finish_site_item(&self) {
        if let Ok(mut slot) = self.site_batch.lock() {
            if let Some(progress) = slot.as_mut() {
                progress.completed += 1;
            }
        }
    }

    pub(crate) fn worker_child(&self) -> Arc<Self> {
        Arc::new(Self {
            worker: true,
            cancelled: self.cancelled.child_token(),
            ..Self::default()
        })
    }

    pub(crate) fn invocation(&self, seconds: u64) -> park_runtime::Invocation {
        let call = park_runtime::Invocation::child(
            std::time::Duration::from_secs(seconds),
            &self.cancelled,
        );
        if self.worker {
            call
        } else {
            call.foreground()
        }
    }

    pub(crate) fn check(&self) -> Result<()> {
        if self.cancelled.is_cancelled() {
            return Err(StorageError::Cancelled);
        }
        Ok(())
    }
}

#[derive(uniffi::Object)]
pub struct ProgressStore {
    ledger: Ledger,
    pub(crate) block_undos: std::sync::Mutex<Vec<std::sync::Weak<crate::LibraryBlockUndo>>>,
    pub(crate) chats:
        std::sync::Mutex<std::collections::HashMap<String, std::sync::Weak<crate::TavernChat>>>,
    pub(crate) images: Arc<park_media::ImagePool>,
    pub(crate) image_cache_limit: u64,
    pub(crate) root: std::path::PathBuf,
}

impl ProgressStore {
    pub(crate) fn saved_settings(&self) -> Result<serde_json::Value> {
        match std::fs::read(self.root.join("settings.json")) {
            Ok(bytes) => serde_json::from_slice(&bytes).map_err(|_| StorageError::IoFailure),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(serde_json::json!({})),
            Err(_) => Err(StorageError::IoFailure),
        }
    }

    pub(crate) fn lock(&self) -> Result<MutexGuard<'_, Connection>> {
        Ok(self.ledger.lock()?)
    }
}

fn map_desktop_error(error: park_storage::desktop::Error) -> StorageError {
    match error {
        park_storage::desktop::Error::Version => StorageError::UnsupportedSchema,
        park_storage::desktop::Error::Database(e) => e.into(),
        park_storage::desktop::Error::Missing => StorageError::MissingDatabase,
        park_storage::desktop::Error::Invalid => StorageError::CorruptDatabase,
        park_storage::desktop::Error::Io => StorageError::IoFailure,
    }
}

#[uniffi::export]
impl ProgressStore {
    #[uniffi::constructor]
    pub fn open_windows_database(file: String) -> Result<Arc<Self>> {
        let path = Path::new(&file);
        let root = path
            .parent()
            .filter(|p| p.is_absolute())
            .ok_or(StorageError::MissingDatabase)?
            .to_owned();
        std::fs::create_dir_all(&root).map_err(|_| StorageError::IoFailure)?;
        let _gate = park_storage::recovery::gate(&root, true)?;
        let db = park_storage::desktop::open(path).map_err(map_desktop_error)?;
        Self::from_root(root, db, None, false)
    }

    pub fn reader_mode(&self, key: ChapterKey) -> Result<Option<i32>> {
        use rusqlite::OptionalExtension;
        Ok(self
            .lock()?
            .query_row(
                "SELECT reader_mode FROM works WHERE source=? AND id=?",
                [&key.source, &key.work_id],
                |row| row.get(0),
            )
            .optional()?
            .flatten())
    }

    pub fn set_reader_mode(&self, key: ChapterKey, mode: Option<i32>) -> Result<()> {
        Ok(self.ledger.set_reader_mode(&key, mode)?)
    }

    /// 新装先在同卷准备完整库；旧目录中缺失的库不能用空库覆盖。
    #[uniffi::constructor]
    pub fn open_library(support_directory: String) -> Result<Arc<Self>> {
        Self::open_library_inner(support_directory, None)
    }

    #[uniffi::constructor]
    pub fn open_library_with_browser(
        support_directory: String,
        browser: Box<dyn crate::RecoveryBrowser>,
    ) -> Result<Arc<Self>> {
        Self::open_library_inner(support_directory, Some(browser.as_ref()))
    }

    #[uniffi::constructor]
    pub fn open(support_directory: String) -> Result<Arc<Self>> {
        park_domain::install_crash_diagnostics();
        Self::open_existing(support_directory, None)
    }
}

impl ProgressStore {
    fn open_library_inner(
        support_directory: String,
        browser: Option<&dyn crate::RecoveryBrowser>,
    ) -> Result<Arc<Self>> {
        park_domain::install_crash_diagnostics();
        let support = Path::new(&support_directory);
        let root = support.join("park");
        let path = root.join("park.db");
        if !path.try_exists().map_err(|_| StorageError::IoFailure)? {
            for legacy in ["downloads", "backups"] {
                if support
                    .join(legacy)
                    .try_exists()
                    .map_err(|_| StorageError::IoFailure)?
                {
                    return Err(StorageError::MissingDatabase);
                }
            }
            std::fs::create_dir_all(&root).map_err(|_| StorageError::IoFailure)?;
            let mut entries = root.read_dir().map_err(|_| StorageError::IoFailure)?;
            if entries.next().is_some() {
                return Self::open_existing(support_directory, browser);
            }
            let temp =
                tempfile::NamedTempFile::new_in(support).map_err(|_| StorageError::IoFailure)?;
            {
                let mut db = Connection::open(temp.path())?;
                let tx = db.transaction()?;
                tx.execute_batch(park_storage::SCHEMA)?;
                tx.commit()?;
            }
            if let Err(error) = temp.persist_noclobber(path) {
                if error.error.kind() != std::io::ErrorKind::AlreadyExists {
                    return Err(StorageError::IoFailure);
                }
            }
        }
        Self::open_existing(support_directory, browser)
    }

    /// 只在识别已有格式并完成恢复后交付句柄。
    fn open_existing(
        support_directory: String,
        browser: Option<&dyn crate::RecoveryBrowser>,
    ) -> Result<Arc<Self>> {
        let root = Path::new(&support_directory).join("park");
        let path = root.join("park.db");
        if !path.try_exists().map_err(|_| StorageError::IoFailure)? {
            return Err(StorageError::MissingDatabase);
        }
        let _gate = park_storage::recovery::gate(&root, true)?;
        let mut db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_WRITE)?;
        park_storage::desktop::upgrade(&mut db).map_err(map_desktop_error)?;
        Self::from_root(root, db, browser, true)
    }
    fn from_root(
        root: std::path::PathBuf,
        mut db: Connection,
        browser: Option<&dyn crate::RecoveryBrowser>,
        resume_deletions: bool,
    ) -> Result<Arc<Self>> {
        db.pragma_update(None, "foreign_keys", true)?;
        let schema: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
        if schema != 10 {
            return Err(StorageError::UnsupportedSchema);
        }
        db.prepare(&format!("{CHAPTERS} LIMIT 0"))?;
        db.prepare("SELECT source,work_id,time,chapter_id,chapter_title,page,page_count,position FROM history LIMIT 0")?;
        crate::recovery::recover(&root, &db, browser)?;
        // Windows opens short-lived stores for individual jobs. Its queue retries
        // persisted deletions once during LoadFromDatabaseAsync instead.
        if resume_deletions {
            crate::offline::resume_deletions(&mut db)?;
        }
        // 先重放旧事务，在独占锁释放前完成明文迁移。
        park_storage::privacy::migrate(&root).map_err(|_| StorageError::IoFailure)?;
        park_storage::backup::remove_legacy_proxy(&root).map_err(|_| StorageError::IoFailure)?;
        let settings = std::fs::read(root.join("settings.json"))
            .ok()
            .and_then(|bytes| serde_json::from_slice::<serde_json::Value>(&bytes).ok())
            .unwrap_or_default();
        let image_concurrency = settings["imageConcurrency"]
            .as_u64()
            .unwrap_or(6)
            .clamp(2, 12);
        Ok(Arc::new(Self {
            ledger: Ledger::new(db)?,
            block_undos: Default::default(),
            chats: Default::default(),
            images: park_media::ImagePool::new(16, image_concurrency as usize),
            image_cache_limit: settings["cacheLimitMb"]
                .as_u64()
                .unwrap_or(1024)
                .min(1048576)
                * 1048576,
            root,
        }))
    }
}

#[uniffi::export]
impl ProgressStore {
    pub fn read(&self, key: ChapterKey) -> Result<Option<ChapterProgress>> {
        Ok(self.ledger.read(key)?)
    }
    pub fn snapshot(&self, request: Arc<Request>) -> Result<ProgressSnapshot> {
        Ok(self.ledger.snapshot(&|| request.cancelled.is_cancelled())?)
    }
    pub fn changes_since(&self, after: i64) -> Result<Changes> {
        Ok(self.ledger.changes_since(after)?)
    }
    pub fn turn_page(&self, turn: PageTurn, request: Arc<Request>) -> Result<ChapterProgress> {
        Ok(self
            .ledger
            .turn_page(turn, &|| request.cancelled.is_cancelled())?)
    }
    pub fn save_reading_progress(
        &self,
        turn: PageTurn,
        finished: bool,
        request: Arc<Request>,
    ) -> Result<ChapterProgress> {
        let (progress, _) = self
            .ledger
            .save_reading_progress(turn, finished, &|| request.cancelled.is_cancelled())?;
        Ok(progress)
    }
    pub fn turn_reader_page(
        &self,
        turn: PageTurn,
        delete_after_read: bool,
        request: Arc<Request>,
    ) -> Result<ReaderPageResult> {
        let finished = turn.page_index == turn.page_count.saturating_sub(1);
        self.commit_reader_page(turn, finished, delete_after_read, request)
    }
    pub fn commit_reader_page(
        &self,
        turn: PageTurn,
        finished: bool,
        delete_after_read: bool,
        request: Arc<Request>,
    ) -> Result<ReaderPageResult> {
        let (progress, became_read) = self
            .ledger
            .save_reading_progress(turn, finished, &|| request.cancelled.is_cancelled())?;
        let key = &progress.key;
        let cleanup_pending = delete_after_read
            && became_read
            && self
                .delete_finished_downloads(
                    key.source.clone(),
                    key.work_id.clone(),
                    vec![key.chapter_id.clone()],
                )
                .is_err();
        Ok(ReaderPageResult {
            progress,
            cleanup_pending,
        })
    }
    pub fn save_bundle_position(
        &self,
        parent: ChapterKey,
        position: MediaPosition,
        request: Arc<Request>,
    ) -> Result<ChapterProgress> {
        request.check()?;
        if parent.source != position.key.source || parent.work_id != position.key.work_id {
            return Err(StorageError::InvalidProgress);
        }
        self.checked_bundle_file(&parent, &position.key.chapter_id, true)?;
        Ok(self
            .ledger
            .save_position_with_origin(position, Some(&parent), &|| {
                request.cancelled.is_cancelled()
            })?)
    }
    pub fn save_position(
        &self,
        position: MediaPosition,
        request: Arc<Request>,
    ) -> Result<ChapterProgress> {
        Ok(self
            .ledger
            .save_position(position, &|| request.cancelled.is_cancelled())?)
    }
}
