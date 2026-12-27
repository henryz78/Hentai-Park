use super::{child, notice, player, settings, App};
use gtk::{gio, glib, prelude::*};
use park_ffi::{
    ChapterKey, DownloadBook, LibraryWork, OfflineChapter, ProgressStore, Request, VideoLines,
};
use std::{
    cell::{Cell, RefCell},
    collections::{HashMap, HashSet},
    path::PathBuf,
    rc::Rc,
    sync::Arc,
    time::Duration,
};

mod actions;
pub(crate) use actions::limits as download_limits;
use park_ffi::GameLinks;
use serde_json::Value;
type Game = [String; 4];
type Work = (String, String);
#[derive(Default)]
struct Queue {
    running: HashMap<Work, Arc<Request>>,
    games: HashMap<Game, Arc<Request>>,
    resolved: HashMap<Game, Arc<GameLinks>>,
    scanning: bool,
    rescan: bool,
    stopped: bool,
}
thread_local! { static QUEUE: RefCell<Queue> = RefCell::default(); }

impl Queue {
    fn available(&self, site: &str, sites: u32, tasks: u32) -> bool {
        let sources = self
            .running
            .keys()
            .map(|k| k.0.as_str())
            .chain(self.games.keys().map(|k| k[0].as_str()));
        let active: HashSet<_> = sources.clone().collect();
        !self.stopped
            && (active.contains(site) || active.len() < sites as usize)
            && sources.filter(|s| *s == site).count() < tasks as usize
    }
}

fn games(store: &ProgressStore) -> Result<Vec<Value>, park_ffi::StorageError> {
    serde_json::from_str(&store.game_downloads()?)
        .map_err(|_| park_ffi::StorageError::InvalidDownload)
}

fn game_key(row: &Value) -> Option<Game> {
    serde_json::from_value(row["key"].clone()).ok()
}

pub fn enqueue_game(
    window: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: Game,
    title: String,
    links: Arc<GameLinks>,
) {
    let (store, data, weak) = (app.store.clone(), app.data.clone(), window.downgrade());
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            let cfg = settings(&data);
            let dir = cfg["downloadDirectory"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(PathBuf::from)
                .unwrap_or_else(|| data.join("downloads"));
            links.enqueue_download(store, dir.to_string_lossy().into_owned(), title)
        })
        .await;
        let message = if let Ok(Ok(links)) = result {
            QUEUE.with_borrow_mut(|q| q.resolved.insert(key, links));
            start_queue(&app);
            "已加入下载队列"
        } else {
            "下载失败"
        };
        if let Some(window) = weak.upgrade() {
            notice(&window, &app, message);
        }
    });
}

pub fn stop_queue() {
    QUEUE.with_borrow_mut(|queue| {
        queue.stopped = true;
        for request in queue.running.values().chain(queue.games.values()) {
            request.cancel();
        }
    });
}

pub fn start_queue(app: &Rc<App>) {
    downloads_changed();
    if QUEUE.with_borrow_mut(|q| {
        if q.scanning {
            q.rescan = true;
        }
        q.stopped || std::mem::replace(&mut q.scanning, true)
    }) {
        return;
    }
    let app = app.clone();
    let data = app.data.clone();
    let store = app.store.clone();
    glib::spawn_future_local(async move {
        let snapshot = gio::spawn_blocking(move || {
            let cfg = settings(&data);
            let limit =
                |key: &str, default| cfg[key].as_u64().unwrap_or(default).clamp(1, 8) as u32;
            let limits = (
                limit("downloadSiteConcurrency", 3),
                limit("downloadTaskConcurrency", 1),
                limit("downloadConcurrency", 3),
            );
            (
                store.download_summaries(),
                games(&store).unwrap_or_default(),
                limits,
            )
        })
        .await;
        QUEUE.with_borrow_mut(|queue| queue.scanning = false);
        let Ok((Ok(works), games, (sites, tasks, pages))) = snapshot else {
            return;
        };
        for work in works
            .into_iter()
            .filter(|w| matches!(w.status, Some(0 | 1)) && !w.deleting)
        {
            let key = (work.source, work.work_id);
            let request = QUEUE.with_borrow_mut(|queue| {
                if !queue.available(&key.0, sites, tasks) || queue.running.contains_key(&key) {
                    return None;
                }
                let request = Request::new();
                queue.running.insert(key.clone(), request.clone());
                Some(request)
            });
            let Some(request) = request else { continue };
            let service = app.service.clone();
            let store = app.store.clone();
            let app = app.clone();
            let hold = gio::Application::default().map(|application| application.hold());
            glib::spawn_future_local(async move {
                let _hold = hold;
                let (source, work) = key.clone();
                let result = gio::spawn_blocking(move || {
                    service.run_download(store, source, work, sites, tasks, pages, request)
                })
                .await;
                QUEUE.with_borrow_mut(|queue| {
                    queue.running.remove(&key);
                });
                // Another owner may still hold a shared slot.
                if !matches!(result, Ok(Ok(true))) {
                    glib::timeout_future(Duration::from_millis(750)).await;
                }
                start_queue(&app);
            });
        }
        for game in games {
            let Some(key) = game_key(&game) else {
                continue;
            };
            if game["status"] != "queued" {
                QUEUE.with_borrow_mut(|q| q.resolved.remove(&key));
                continue;
            }
            let Some((request, links)) = QUEUE.with_borrow_mut(|q| {
                if q.games.contains_key(&key) || !q.available(&key[0], sites, tasks) {
                    return None;
                }
                let request = Request::new();
                q.games.insert(key.clone(), request.clone());
                Some((request, q.resolved.remove(&key)))
            }) else {
                continue;
            };
            let app = app.clone();
            let (store, service, ids) = (app.store.clone(), app.service.clone(), key.to_vec());
            let hold = gio::Application::default().map(|application| application.hold());
            glib::spawn_future_local(async move {
                let _hold = hold;
                let result = gio::spawn_blocking(move || {
                    service.run_game_download(store, ids, links, request)
                })
                .await;
                QUEUE.with_borrow_mut(|q| q.games.remove(&key));
                if !matches!(result, Ok(Ok(()))) {
                    glib::timeout_future(Duration::from_millis(750)).await;
                }
                start_queue(&app);
            });
        }
        if QUEUE.with_borrow_mut(|queue| std::mem::take(&mut queue.rescan)) {
            start_queue(&app);
        }
    });
}

pub fn enqueue(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    book: DownloadBook,
    chapter: OfflineChapter,
) {
    if book.media == "video" {
        player::choose_download(parent, app, book, chapter);
    } else {
        submit(parent, app, book, chapter, None);
    }
}

pub(super) fn submit(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    book: DownloadBook,
    chapter: OfflineChapter,
    selection: Option<(Arc<VideoLines>, u32)>,
) {
    let parent = parent.downgrade();
    let store = app.store.clone();
    let data = app.data.clone();
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            let cfg = settings(&data);
            let directory = cfg["downloadDirectory"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(PathBuf::from)
                .unwrap_or_else(|| data.join("downloads"));
            let (lines, index) = selection
                .map(|(l, i)| (Some(l), Some(i)))
                .unwrap_or_default();
            store.enqueue_download(
                book,
                vec![chapter],
                directory.to_string_lossy().into_owned(),
                lines,
                index,
            )
        })
        .await;
        let ok = matches!(result, Ok(Ok(())));
        if ok {
            start_queue(&app);
        }
        if let Some(parent) = parent.upgrade() {
            notice(
                &parent,
                &app,
                if ok {
                    "已加入下载队列"
                } else {
                    "下载失败"
                },
            );
        }
    });
}

fn status(work: &LibraryWork) -> &'static str {
    match work.download_status {
        Some(0) => "等待中",
        Some(1) => "下载中",
        Some(2) => "已暂停",
        Some(3) => "下载完成",
        Some(4) => "下载失败",
        _ => "下载记录恢复失败",
    }
}

fn change_queue(parent: &gtk::ApplicationWindow, app: Rc<App>, key: Work, resume: bool) {
    let store = app.store.clone();
    let parent = parent.downgrade();
    glib::spawn_future_local(async move {
        let (source, work) = key.clone();
        let result =
            gio::spawn_blocking(move || store.set_download_queued(source, work, resume)).await;
        if matches!(result, Ok(Ok(()))) {
            downloads_changed();
            if resume {
                start_queue(&app);
            } else {
                QUEUE.with_borrow(|q| {
                    if let Some(r) = q.running.get(&key) {
                        r.cancel();
                    }
                });
            }
        } else if let Some(parent) = parent.upgrade() {
            notice(&parent, &app, "下载失败");
        }
    });
}

fn confirm_delete(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: Work,
    title: String,
    invalid: bool,
    retry: bool,
) {
    let parent = parent.downgrade();
    let store = app.store.clone();
    glib::spawn_future_local(async move {
        let snapshot = if invalid {
            None
        } else {
            let (source, work) = key.clone();
            match gio::spawn_blocking(move || store.detail_download_task(source, work)).await {
                Ok(Ok(Some(task))) => Some(task.created_at),
                _ => {
                    if let Some(w) = parent.upgrade() {
                        notice(&w, &app, "加载失败");
                    }
                    return;
                }
            }
        };
        let Some(window) = parent.upgrade() else {
            return;
        };
        if retry {
            let Some(created) = snapshot else { return };
            let store = app.store.clone();
            let result =
                gio::spawn_blocking(move || store.retry_download_deletion(key.0, key.1, created))
                    .await;
            if !matches!(result, Ok(Ok(_))) {
                notice(&window, &app, "删除失败，请重试");
            }
            downloads_changed();
            start_queue(&app);
            return;
        }
        let label = if invalid {
            "移除损坏的下载记录？"
        } else {
            "删除下载"
        };
        let dialog = gtk::AlertDialog::builder()
            .message(app.tr(label))
            .detail(&title)
            .buttons([app.tr("取消"), app.tr("删除")])
            .cancel_button(0)
            .default_button(0)
            .build();
        if dialog.choose_future(Some(&window)).await != Ok(1) {
            return;
        }
        let store = app.store.clone();
        let target = key.clone();
        let result = gio::spawn_blocking(move || match snapshot {
            Some(identity) => store
                .delete_confirmed_download(target.0, target.1, identity)
                .map(|_| ()),
            None => store.remove_invalid_download(target.0, target.1),
        })
        .await;
        if matches!(result, Ok(Ok(()))) {
            downloads_changed();
            QUEUE.with_borrow(|q| {
                if let Some(request) = q.running.get(&key) {
                    request.cancel();
                }
            });
        } else {
            downloads_changed();
            notice(&window, &app, "删除失败，请重试");
        }
    });
}

mod view;
pub(crate) use view::downloads_changed;
pub use view::mount_downloads;
