use crate::{ProgressStore, Request, StorageError};
use park_storage::backup::{self, Scope};
use std::{path::Path, sync::Arc};

/// Session-only receipt. Keep the previous rule and its linked work IDs out of
/// client-side logs, navigation state and settings.
#[derive(uniffi::Object)]
pub struct LibraryBlockUndo {
    change: backup::LibraryBlockChange,
}

impl LibraryBlockUndo {
    fn field(&self) -> &'static str {
        if self.change.author { "blockedAuthors" } else { "blockedWorks" }
    }
}

#[uniffi::export]
impl LibraryBlockUndo {
    pub fn rule_id(&self) -> String {
        self.change.id.clone()
    }
    pub fn is_author(&self) -> bool {
        self.change.author
    }
    pub fn had_rule(&self) -> bool {
        self.change.before.is_some()
    }
}

#[derive(uniffi::Enum)]
pub enum KeywordHistoryEdit {
    Read,
    Remember { term: String },
    Remove { term: String },
    Clear,
}

#[derive(uniffi::Enum)]
pub enum BackupScope {
    Manual,
    WithCredentials,
    Automatic,
}

// Hold the decoded archive in memory until confirmation. A later change to
// the selected file must not change the data that the user agreed to restore.
#[derive(uniffi::Object)]
pub struct BackupPreview {
    decoded: std::sync::Mutex<Option<backup::DecodedBackup>>,
    contents: backup::BackupContents,
}

#[derive(uniffi::Record)]
pub struct BackupSections {
    pub library: bool,
    pub settings: bool,
    pub sources: bool,
    pub notes: bool,
    pub subscriptions: bool,
    pub tavern: bool,
    pub credentials: bool,
}

#[uniffi::export]
impl BackupPreview {
    pub fn sections(&self) -> BackupSections {
        let c = &self.contents;
        BackupSections {
            library: c.library, settings: c.settings, sources: c.sources,
            notes: c.notes, subscriptions: c.subscriptions, tavern: c.tavern,
            credentials: c.credentials,
        }
    }
}

#[derive(uniffi::Record)]
pub struct RestoredSource {
    pub key: String,
    pub url: String,
}
impl From<backup::Error> for StorageError {
    fn from(value: backup::Error) -> Self {
        match value {
            backup::Error::Cancelled => Self::Cancelled,
            backup::Error::Database(err) => err.into(),
            backup::Error::Io(_) => Self::IoFailure,
            backup::Error::Json(err)
                if err.io_error_kind().is_some_and(|kind| {
                    !matches!(
                        kind,
                        std::io::ErrorKind::InvalidData | std::io::ErrorKind::UnexpectedEof
                    )
                }) =>
            {
                Self::IoFailure
            }
            _ => Self::InvalidBackup,
        }
    }
}
impl ProgressStore {
    // The caller owns the recovery gate for the entire export. SQLite pins
    // the rows with the read transaction in backup::encode; compression,
    // atomic publication and rotation never need the shared ledger mutex.
    fn backup_reader(&self, request: &Request) -> Result<rusqlite::Connection, StorageError> {
        request.check()?;
        let path = self
            .lock()?
            .path()
            .filter(|path| !path.is_empty())
            .ok_or(StorageError::MissingDatabase)?
            .to_owned();
        let db = rusqlite::Connection::open_with_flags(
            path,
            rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
        )?;
        request.check()?;
        Ok(db)
    }
}

#[uniffi::export]
impl ProgressStore {
    pub fn preview_backup(
        &self,
        file: String,
        password: Option<String>,
        request: Arc<Request>,
    ) -> Result<Arc<BackupPreview>, StorageError> {
        request.check()?;
        let decoded = backup::DecodedBackup::open(Path::new(&file), password.as_deref(), || {
            request.cancelled.is_cancelled()
        })?;
        let contents = decoded.contents()?;
        Ok(Arc::new(BackupPreview {
            decoded: std::sync::Mutex::new(Some(decoded)),
            contents,
        }))
    }

    pub fn restore_preview(
        &self,
        preview: Arc<BackupPreview>,
        polyfills: String,
        browser: Box<dyn crate::RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<Vec<RestoredSource>, StorageError> {
        request.check()?;
        let decoded = preview.decoded.lock().map_err(|_| StorageError::IoFailure)?
            .take().ok_or(StorageError::InvalidBackup)?;
        self.restore_decoded(decoded, polyfills, browser, request)
    }

    pub fn restore_backup(
        &self,
        file: String,
        polyfills: String,
        browser: Box<dyn crate::RecoveryBrowser>,
        password: Option<String>,
        request: Arc<Request>,
    ) -> Result<Vec<RestoredSource>, StorageError> {
        request.check()?;
        let decoded = backup::DecodedBackup::open(Path::new(&file), password.as_deref(), || {
            request.cancelled.is_cancelled()
        })?;
        self.restore_decoded(decoded, polyfills, browser, request)
    }

    pub fn restore_desktop_backup(
        &self,
        file: String,
        registry: String,
        password: Option<String>,
        request: Arc<Request>,
    ) -> Result<(), StorageError> {
        request.check()?;
        let decoded = backup::DecodedBackup::open(Path::new(&file), password.as_deref(), || {
            request.cancelled.is_cancelled()
        })?;
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let mut db = self.lock()?;
        park_storage::recovery::recover(&self.root, &db, None)?;
        request.check()?;
        let installed = serde_json::from_str(&registry).map_err(|_| StorageError::InvalidBackup)?;
        let plan = decoded.desktop(&self.root, &installed)?;
        self.apply_backup(&mut db, plan, None, &request)
    }
    pub fn create_desktop_backup(
        &self,
        directory: String,
        timestamp: String,
        scope: BackupScope,
        library: bool,
        settings: bool,
        sources: bool,
        registry: String,
        password: Option<String>,
        request: Arc<Request>,
    ) -> Result<String, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let db = self.backup_reader(&request)?;
        let installed = serde_json::from_str(&registry).map_err(|_| StorageError::InvalidBackup)?;
        Ok(backup::save_desktop(
            &db,
            &self.root,
            Path::new(&directory),
            &timestamp,
            scope.into(),
            library,
            settings,
            sources,
            &installed,
            password.as_deref(),
            || request.cancelled.is_cancelled(),
        )?)
    }
    pub fn create_backup(
        &self,
        directory: String,
        timestamp: String,
        scope: BackupScope,
        library: bool,
        settings: bool,
        sources: bool,
        password: Option<String>,
        request: Arc<Request>,
    ) -> Result<String, StorageError> {
        let scope = scope.into();
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let db = self.backup_reader(&request)?;
        Ok(backup::save(
            &db,
            &self.root,
            Path::new(&directory),
            &timestamp,
            scope,
            library,
            settings,
            sources,
            password.as_deref(),
            || request.cancelled.is_cancelled(),
        )?)
    }

    pub fn automatic_desktop_backup_if_due(
        &self,
        directory: String,
        timestamp: String,
        registry: String,
        request: Arc<Request>,
    ) -> Result<Option<String>, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let db = self.backup_reader(&request)?;
        let installed = serde_json::from_str(&registry).map_err(|_| StorageError::InvalidBackup)?;
        Ok(backup::automatic_desktop_if_due(
            &db,
            &self.root,
            Path::new(&directory),
            &timestamp,
            &installed,
            || request.cancelled.is_cancelled(),
        )?)
    }

    pub fn automatic_backup_if_due(
        &self,
        directory: String,
        timestamp: String,
        request: Arc<Request>,
    ) -> Result<Option<String>, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let db = self.backup_reader(&request)?;
        Ok(backup::automatic_if_due(
            &db,
            &self.root,
            Path::new(&directory),
            &timestamp,
            || request.cancelled.is_cancelled(),
        )?)
    }

    pub fn save_preference(&self, name: String, json: String) -> Result<(), StorageError> {
        let value = serde_json::from_str(&json).map_err(|_| StorageError::InvalidBackup)?;
        if !park_domain::settings::valid(&name, &value) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let image_limit = (name == "imageConcurrency")
            .then(|| value.as_u64())
            .flatten();
        if name == "tagDownloadReminders" && value == true {
            backup::set_preferences(
                &self.root,
                [
                    (name, value),
                    ("tagDownloadIgnoredSources".into(), serde_json::json!([])),
                ],
            )?;
        } else {
            backup::set_preferences(&self.root, [(name, value)])?;
        }
        if let Some(limit) = image_limit {
            self.images.set_per_host(limit as usize);
        }
        Ok(())
    }

    pub fn complete_onboarding(
        &self,
        categories: Vec<String>,
        secure_screen: bool,
        blur_covers: bool,
    ) -> Result<(), StorageError> {
        let interests = serde_json::json!(categories);
        if !park_domain::settings::valid("homeCategories", &interests) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        backup::set_preferences(
            &self.root,
            [
                ("homeCategories".into(), interests),
                ("secureScreen".into(), secure_screen.into()),
                ("blurCovers".into(), blur_covers.into()),
                ("onboarded".into(), true.into()),
            ],
        )?;
        Ok(())
    }

    pub fn save_reader_preferences(&self, json: String) -> Result<(), StorageError> {
        let values: serde_json::Map<String, serde_json::Value> =
            serde_json::from_str(&json).map_err(|_| StorageError::InvalidBackup)?;
        if !values.iter().all(|(name, value)| {
            matches!(
                name.as_str(),
                "readerDim"
                    | "readerWarm"
                    | "readerGrayscale"
                    | "readerInvert"
                    | "readerBackground"
                    | "readerShowPageNumber"
                    | "keepScreenOn"
                    | "readerGap"
                    | "readerAnimate"
                    | "readerDual"
                    | "readerCoverSingle"
                    | "readerSplitWide"
                    | "readerCrop"
                    | "tapToPage"
                    | "readerTapLayout"
                    | "readerTapInvertH"
                    | "readerTapInvertV"
                    | "readerOrientation"
            ) && park_domain::settings::valid(name, value)
        }) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        backup::set_preferences(&self.root, values)?;
        Ok(())
    }

    pub fn save_shelf_preferences(&self, json: String) -> Result<(), StorageError> {
        let values: serde_json::Map<String, serde_json::Value> =
            serde_json::from_str(&json).map_err(|_| StorageError::InvalidBackup)?;
        if !values.iter().all(|(name, value)| {
            matches!(
                name.as_str(),
                "librarySort"
                    | "librarySortAsc"
                    | "libraryFilterUnread"
                    | "libraryFilterDownloaded"
                    | "libraryFilterKind"
                    | "libraryFilterSources"
                    | "gridColumns"
                    | "badgeSource"
                    | "badgeUnread"
                    | "badgeDownloaded"
                    | "badgeFavorite"
            ) && park_domain::settings::valid(name, value)
        }) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        backup::set_preferences(&self.root, values)?;
        Ok(())
    }

    pub fn save_library_sort(&self, sort: String, ascending: bool) -> Result<(), StorageError> {
        let value = serde_json::Value::String(sort);
        if !park_domain::settings::valid("librarySort", &value) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        backup::set_preferences(
            &self.root,
            [
                ("librarySort".into(), value),
                ("librarySortAsc".into(), ascending.into()),
            ],
        )?;
        Ok(())
    }

    pub fn save_discovery_scope(
        &self,
        dimension: String,
        media: String,
    ) -> Result<(), StorageError> {
        let values = [
            ("homeDimension".to_owned(), dimension.into()),
            ("homeMedia".to_owned(), media.into()),
        ];
        if !values
            .iter()
            .all(|(name, value)| park_domain::settings::valid(name, value))
        {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        backup::set_preferences(&self.root, values)?;
        Ok(())
    }

    pub fn save_block_rules(&self, patch: String) -> Result<(), StorageError> {
        let values: serde_json::Map<String, serde_json::Value> =
            serde_json::from_str(&patch).map_err(|_| StorageError::InvalidBackup)?;
        if !values.iter().all(|(k, v)| {
            matches!(
                k.as_str(),
                "blockedTags"
                    | "blockedTagAliases"
                    | "blockPresets"
                    | "blockedWorks"
                    | "blockedAuthors"
            ) && park_domain::settings::valid(k, v)
        }) {
            return Err(StorageError::InvalidBackup);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        // Forget an old receipt even if the same entry is re-created later.
        // Keep unrelated receipts and never consume one on a failed save.
        let mut receipts = self.block_undos.lock().unwrap_or_else(|e| e.into_inner());
        let retained = receipts.iter().filter_map(|weak| {
            let undo = weak.upgrade()?;
            if let Some(entries) = values.get(undo.field()) {
                if entries.get(&undo.change.id) != Some(&undo.change.after) {
                    return None;
                }
            }
            Some(weak.clone())
        }).collect();
        backup::set_preferences(&self.root, values)?;
        *receipts = retained;
        Ok(())
    }

    pub fn keyword_history(
        &self,
        scope: Vec<String>,
        edit: KeywordHistoryEdit,
    ) -> Result<Vec<String>, StorageError> {
        let _gate =
            park_storage::recovery::gate(&self.root, !matches!(edit, KeywordHistoryEdit::Read))?;
        let change = match &edit {
            KeywordHistoryEdit::Read => backup::HistoryEdit::Read,
            KeywordHistoryEdit::Remember { term } => backup::HistoryEdit::Remember(term),
            KeywordHistoryEdit::Remove { term } => backup::HistoryEdit::Remove(term),
            KeywordHistoryEdit::Clear => backup::HistoryEdit::Clear,
        };
        Ok(backup::search_history(&self.root, &scope, change)?)
    }

    pub fn remember_game_reply(&self, source: String) -> Result<(), StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::remember_game_reply(&self.root, source)?)
    }

    pub fn set_home_membership(
        &self,
        name: String,
        entry: String,
        enabled: bool,
    ) -> Result<Vec<String>, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::set_home_membership(
            &self.root, &name, entry, enabled,
        )?)
    }

    pub fn ignore_dictionary_reminder(&self, source: String) -> Result<(), StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::ignore_dictionary_reminder(&self.root, source)?)
    }

    pub fn block_library_item(
        &self,
        source: String,
        work: String,
        title: String,
        author: Option<String>,
    ) -> Result<(), StorageError> {
        self.block_library_item_with_undo(source, work, title, author).map(|_| ())
    }

    pub fn block_library_item_with_undo(
        &self,
        source: String,
        work: String,
        title: String,
        author: Option<String>,
    ) -> Result<Option<Arc<LibraryBlockUndo>>, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let change = backup::block_library_item_with_undo(
            &self.root, &source, &work, &title, author.as_deref(),
        )?;
        let Some(change) = change else { return Ok(None) };
        let mut receipts = self.block_undos.lock().unwrap_or_else(|e| e.into_inner());
        receipts.retain(|weak| weak.upgrade().is_some_and(|old| {
            old.change.id != change.id || old.change.author != change.author
        }));
        let undo = Arc::new(LibraryBlockUndo { change });
        receipts.push(Arc::downgrade(&undo));
        Ok(Some(undo))
    }

    pub fn undo_library_block(&self, undo: Arc<LibraryBlockUndo>) -> Result<bool, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let mut receipts = self.block_undos.lock().unwrap_or_else(|e| e.into_inner());
        let Some(index) = receipts.iter().position(|weak| weak.as_ptr() == Arc::as_ptr(&undo)) else {
            return Ok(false);
        };
        let row = &undo.change;
        let restored = backup::update_block_rule(
            &self.root, undo.field(), &row.id, Some(&row.after), row.before.as_ref(),
        )?;
        receipts.swap_remove(index);
        Ok(restored)
    }

    pub fn add_blocked_tag(&self, tag: String) -> Result<Vec<String>, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::add_blocked_tag(&self.root, tag)?)
    }
}

impl ProgressStore {
    fn restore_decoded(
        &self,
        decoded: backup::DecodedBackup,
        polyfills: String,
        browser: Box<dyn crate::RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<Vec<RestoredSource>, StorageError> {
        use park_storage::recovery;
        request.check()?;
        let _gate = recovery::gate(&self.root, true)?;
        let mut db = self.lock()?;
        let bridge = crate::recovery::Browser(browser.as_ref());
        recovery::recover(&self.root, &db, Some(&bridge))?;
        park_storage::plugins::recover(&self.root, Some(&bridge))?;
        request.check()?;
        let mut plan = decoded.portable(&self.root, |source, digest| {
            let call = park_runtime::Invocation::child(
                std::time::Duration::from_secs(10),
                &request.cancelled,
            );
            let manifest =
                park_runtime::installed_manifest(&self.root, source, digest, &polyfills, call)
                    .map_err(|_| backup::Error::Invalid)?;
            Ok(park_storage::cookies::declared_domains(&manifest))
        })?;
        let missing = std::mem::take(&mut plan.missing_urls);
        self.apply_backup(&mut db, plan, Some(&bridge), &request)?;
        Ok(missing
            .into_iter()
            .map(|(key, url)| RestoredSource { key, url })
            .collect())
    }

    fn apply_backup(
        &self,
        db: &mut rusqlite::Connection,
        mut plan: backup::Import,
        browser: Option<&dyn park_storage::recovery::RecoveryBrowser>,
        request: &Request,
    ) -> Result<(), StorageError> {
        let files = std::mem::take(&mut plan.files);
        let cookies = std::mem::take(&mut plan.cookies);
        park_storage::recovery::apply(&self.root, db, files, cookies, browser, |tx| {
            if plan.merge(tx, || request.cancelled.is_cancelled())? {
                tx.execute(
                    "INSERT INTO park_progress_events(payload) VALUES('null')",
                    [],
                )?;
                tx.execute(
                    "DELETE FROM park_progress_events WHERE revision<?",
                    [tx.last_insert_rowid()],
                )?;
            }
            Ok(())
        })?;
        self.block_undos.lock().unwrap_or_else(|e| e.into_inner()).clear();
        Ok(())
    }
}
impl From<BackupScope> for Scope {
    fn from(value: BackupScope) -> Self {
        match value {
            BackupScope::Manual => Self::Manual,
            BackupScope::WithCredentials => Self::WithCredentials,
            BackupScope::Automatic => Self::Automatic,
        }
    }
}

#[cfg(target_os = "linux")]
impl ProgressStore {
    pub fn update_block_rule(
        &self,
        field: &str,
        uid: &str,
        expected: Option<&serde_json::Value>,
        value: Option<&serde_json::Value>,
    ) -> Result<bool, StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::update_block_rule(&self.root, field, uid, expected, value)?)
    }

    pub fn update_work_block(
        &self,
        uid: &str,
        expected: Option<&str>,
        value: Option<&str>,
    ) -> Result<(), StorageError> {
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        Ok(backup::update_work_block(&self.root, uid, expected, value)?)
    }
}
