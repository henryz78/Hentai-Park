use super::*;
use park_ffi::{DownloadSummary, DownloadTarget, StorageError};
use std::rc::Weak;

type Version = (u64, Option<i32>, bool);
fn shape(task: &DownloadSummary) -> Version {
    (task.revision, task.status, task.deleting)
}

thread_local! {
    static VIEWS:RefCell<Vec<Weak<DownloadView>>> = const { RefCell::new(Vec::new()) };
}
pub(crate) fn downloads_changed() {
    VIEWS.with_borrow_mut(|views| {
        views.retain(|weak| {
            let Some(view) = weak.upgrade() else {
                return false;
            };
            view.refresh();
            true
        })
    });
}

struct Card {
    shape: Version,
    widget: gtk::Box,
    info: gtk::Label,
    status: String,
}
impl Card {
    fn progress(&self, bytes: u64) {
        let text = if bytes == 0 {
            self.status.clone()
        } else {
            format!("{} · {}", self.status, glib::format_size(bytes))
        };
        if self.info.text().as_str() != text {
            self.info.set_text(&text);
        }
    }
}
struct Snapshot {
    items: Vec<DownloadSummary>,
    changed: HashMap<Work, LibraryWork>,
    games: Result<Vec<Value>, StorageError>,
}
fn snapshot(
    store: &ProgressStore,
    known: HashMap<Work, Version>,
) -> Result<Snapshot, StorageError> {
    let items = store.download_summaries()?;
    let mut keys = Vec::new();
    for task in &items {
        let key = (task.source.clone(), task.work_id.clone());
        if known.get(&key) != Some(&shape(task)) {
            keys.push(DownloadTarget {
                source: key.0,
                work: key.1,
            });
        }
    }
    let changed = store
        .library_selection(keys)?
        .into_iter()
        .filter(|w| w.downloaded)
        .map(|w| ((w.source.clone(), w.work_id.clone()), w))
        .collect();
    Ok(Snapshot {
        items,
        changed,
        games: games(store),
    })
}

struct DownloadView {
    batch: gtk::Box,
    app: Rc<App>,
    window: glib::WeakRef<gtk::ApplicationWindow>,
    list: gtk::Box,
    loading: Cell<bool>,
    dirty: Cell<bool>,
    scheduled: Cell<bool>,
    cards: RefCell<HashMap<Work, Card>>,
    games: RefCell<HashMap<Game, (Value, gtk::Box)>>,
    status: gtk::Label,
    placeholder: gtk::Box,
    symbol: gtk::Image,
}

impl DownloadView {
    fn refresh(self: &Rc<Self>) {
        if self.loading.replace(true) {
            self.dirty.set(true);
            return;
        }
        let known = self
            .cards
            .borrow()
            .iter()
            .map(|(k, c)| (k.clone(), c.shape))
            .collect();
        let store = self.app.store.clone();
        let view = self.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || snapshot(&store, known)).await;
            view.loading.set(false);
            let Some(window) = view.window.upgrade().filter(|w| w.is_visible()) else {
                return;
            };
            let poll = match result {
                Ok(Ok(snapshot)) => view.apply(&window, snapshot),
                _ => {
                    view.status.set_text(&view.app.tr("加载失败"));
                    view.symbol.set_icon_name(Some("dialog-warning-symbolic"));
                    view.placeholder.set_visible(true);
                    QUEUE.with_borrow(|q| !q.running.is_empty() || !q.games.is_empty())
                }
            };
            if view.dirty.take() {
                view.refresh();
            } else if poll && !view.scheduled.replace(true) {
                let weak = Rc::downgrade(&view);
                glib::timeout_add_local_once(Duration::from_secs(1), move || {
                    if let Some(view) = weak.upgrade() {
                        view.scheduled.set(false);
                        if view.list.is_mapped() {
                            view.refresh();
                        }
                    }
                });
            }
        });
    }

    fn apply(&self, window: &gtk::ApplicationWindow, mut snapshot: Snapshot) -> bool {
        let mut active = false;
        let mut games = self.games.borrow_mut();
        let mut cards = self.cards.borrow_mut();
        let current: HashSet<_> = snapshot
            .items
            .iter()
            .map(|item| (item.source.clone(), item.work_id.clone()))
            .collect();
        cards.retain(|key, card| {
            if current.contains(key) {
                true
            } else {
                self.list.remove(&card.widget);
                false
            }
        });
        for item in snapshot.items {
            active |= matches!(item.status, Some(0 | 1)) && !item.deleting;
            let key = (item.source.clone(), item.work_id.clone());
            if let Some(work) = snapshot.changed.remove(&key) {
                let next = self.card(window, work, shape(&item));
                if let Some(previous) = cards.remove(&key) {
                    self.list
                        .insert_child_after(&next.widget, Some(&previous.widget));
                    self.list.remove(&previous.widget);
                } else {
                    self.list.append(&next.widget);
                }
                cards.insert(key.clone(), next);
            }
            if let Some(card) = cards.get(&key) {
                card.progress(item.bytes);
            }
        }
        let failed = snapshot.games.is_err();
        if let Ok(entries) = snapshot.games {
            let mut known = HashSet::new();
            for row in entries {
                let Some(key) = game_key(&row) else { continue };
                active |= matches!(row["status"].as_str(), Some("running" | "queued"));
                known.insert(key.clone());
                if games.get(&key).is_some_and(|(data, _)| *data == row) {
                    continue;
                }
                let widget = gtk::Box::new(gtk::Orientation::Vertical, 4);
                actions::game_row(&widget, window, &self.app, &row);
                if let Some((_, prev)) = games.remove(&key) {
                    self.list.insert_child_after(&widget, Some(&prev));
                    self.list.remove(&prev);
                } else {
                    self.list.prepend(&widget);
                }
                games.insert(key, (row, widget));
            }
            games.retain(|key, (_, widget)| {
                if known.contains(key) {
                    true
                } else {
                    self.list.remove(widget);
                    false
                }
            });
        }
        let empty = cards.is_empty() && games.is_empty();
        self.batch.set_visible(!empty);
        self.placeholder.set_visible(failed || empty);
        self.placeholder.set_vexpand(empty);
        if failed || empty {
            self.symbol.set_icon_name(Some(if failed {
                "dialog-warning-symbolic"
            } else {
                "folder-download-symbolic"
            }));
            self.status.set_text(&self.app.tr(if failed {
                "下载记录恢复失败"
            } else {
                "没有下载任务"
            }));
        }
        active
    }

    fn card(&self, window: &gtk::ApplicationWindow, row: LibraryWork, shape: Version) -> Card {
        let group = gtk::Box::new(gtk::Orientation::Vertical, 4);
        let name = gtk::Label::new(Some(&row.title));
        name.set_xalign(0.0);
        name.set_wrap(true);
        name.add_css_class("heading");
        group.append(&name);
        let pending = row.pending_deletion.is_some();
        let state = self.app.tr(if pending {
            "删除失败，请重试"
        } else {
            status(&row)
        });
        let label = gtk::Label::new(None);
        label.set_xalign(0.0);
        group.append(&label);
        if !pending && matches!(row.download_status, Some(0 | 1 | 2 | 4)) {
            let resume = matches!(row.download_status, Some(2 | 4));
            let key = (row.source.clone(), row.work_id.clone());
            let button = gtk::Button::with_label(&self.app.tr(if resume {
                "继续下载"
            } else {
                "暂停下载"
            }));
            button.set_halign(gtk::Align::Start);
            let parent = window.downgrade();
            let app = self.app.clone();
            button.connect_clicked(move |_| {
                if let Some(window) = parent.upgrade() {
                    change_queue(&window, app.clone(), key.clone(), resume);
                }
            });
            group.append(&button);
        }
        let secondary = gtk::Box::new(gtk::Orientation::Vertical, 6);
        let remove =
            gtk::Button::with_label(&self.app.tr(if pending { "重试" } else { "删除下载" }));
        remove.set_halign(gtk::Align::Start);
        let key = (row.source.clone(), row.work_id.clone());
        if row.media == "comic" && !row.chapters.is_empty() {
            for pdf in [false, true] {
                let kind = actions::Export::Comic(row.source.clone(), row.work_id.clone(), pdf);
                secondary.append(&actions::export_button(window, &self.app, kind));
            }
        }
        let title = row.title;
        let invalid = row.invalid_download;
        let app = self.app.clone();
        let parent = window.downgrade();
        remove.connect_clicked(move |_| {
            if let Some(w) = parent.upgrade() {
                confirm_delete(
                    &w,
                    app.clone(),
                    key.clone(),
                    title.clone(),
                    invalid,
                    pending,
                );
            }
        });
        if pending {
            group.append(&remove);
        } else {
            remove.add_css_class("destructive-action");
            secondary.append(&remove);
        }
        for chapter in row.chapters {
            let key = ChapterKey {
                source: row.source.clone(),
                work_id: row.work_id.clone(),
                chapter_id: chapter.id,
            };
            let app = self.app.clone();
            let media = row.media.clone();
            if !matches!(media.as_str(), "comic" | "novel" | "video" | "bundle") {
                continue;
            }
            let actions = gtk::Box::new(gtk::Orientation::Horizontal, 6);
            if media == "video" {
                actions.append(&actions::export_button(
                    window,
                    &app,
                    actions::Export::Video(key.clone()),
                ));
            }
            let title = chapter.title;
            let button = gtk::Button::with_label(&format!("{} · {title}", app.tr("打开")));
            let parent = window.downgrade();
            button.connect_clicked(move |_| {
                let Some(w) = parent.upgrade() else { return };
                match media.as_str() {
                    "bundle" => crate::media::voice::open_bundle(
                        &w,
                        app.clone(),
                        key.clone(),
                        title.clone(),
                    ),
                    "video" => player::open_offline(&w, app.clone(), key.clone(), title.clone()),
                    "novel" => {
                        crate::ui::offline_novel(&w, app.clone(), key.clone(), title.clone())
                    }
                    _ => crate::ui::offline_reader(&w, app.clone(), key.clone(), title.clone()),
                }
            });
            button.set_hexpand(true);
            actions.prepend(&button);
            group.append(&actions);
        }
        if secondary.first_child().is_some() {
            let popover = gtk::Popover::new();
            popover.set_child(Some(&secondary));
            let more = gtk::MenuButton::builder()
                .label(self.app.tr("更多"))
                .halign(gtk::Align::Start)
                .popover(&popover)
                .build();
            group.append(&more);
        }
        group.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
        Card {
            shape,
            widget: group,
            info: label,
            status: state,
        }
    }
}

pub fn mount_downloads(parent: &gtk::ApplicationWindow, app: Rc<App>, body: &gtk::Box) {
    let list = gtk::Box::new(gtk::Orientation::Vertical, 12);
    list.set_margin_start(4);
    list.set_margin_end(4);
    list.set_margin_top(8);
    list.set_margin_bottom(8);
    let scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Never)
        .child(&list)
        .build();
    let tools = crate::ui::download_imports(parent, &app, body);
    crate::media::live::library(parent, &app, body);
    let batch = actions::toolbar(body, &tools, parent, &app);
    scroll.set_vexpand(true);
    body.append(&scroll);
    let status = gtk::Label::new(Some(&app.tr("加载中…")));
    status.set_wrap(true);
    status.add_css_class("park-section-title");
    let placeholder = gtk::Box::new(gtk::Orientation::Vertical, 12);
    placeholder.set_valign(gtk::Align::Center);
    let symbol = gtk::Image::from_icon_name("folder-download-symbolic");
    symbol.add_css_class("park-message-icon");
    symbol.set_pixel_size(40);
    placeholder.append(&symbol);
    placeholder.append(&status);
    list.append(&placeholder);
    let view = Rc::new(DownloadView {
        batch,
        window: parent.downgrade(),
        app,
        list: list.clone(),
        loading: Cell::new(false),
        status,
        placeholder,
        symbol,
        scheduled: Cell::new(false),
        dirty: Cell::new(false),
        cards: RefCell::default(),
        games: RefCell::default(),
    });
    VIEWS.with_borrow_mut(|views| views.push(Rc::downgrade(&view)));
    let refresh_view = view.clone();
    list.connect_map(move |_| refresh_view.refresh());
    view.refresh();
}

#[allow(dead_code)]
pub fn open_downloads(parent: &gtk::ApplicationWindow, app: Rc<App>) {
    let window = child(&app, parent, &app.tr("下载任务"), 640, 560);
    let body = gtk::Box::new(gtk::Orientation::Vertical, 6);
    body.set_margin_start(14);
    body.set_margin_end(14);
    body.set_margin_top(12);
    body.set_margin_bottom(12);
    mount_downloads(&window, app, &body);
    window.set_child(Some(&body));
    window.present();
}
