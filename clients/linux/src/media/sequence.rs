use super::{
    child, notice,
    player::{self, Origin},
    voice, App,
};
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{BrowseMethod, ChapterKey, OfflineChapter, Request, SourceFailure, VideoLines};
use serde_json::Value;
use std::{
    cell::{Cell, RefCell},
    collections::HashSet,
    rc::Rc,
    sync::Arc,
    time::{Duration, Instant},
};

pub(super) struct Frame {
    pub key: ChapterKey,
    pub title: String,
    pub origin: Origin,
    pub image: bool,
}

pub(crate) struct Sequence {
    pub app: Rc<App>,
    pub(super) frames: RefCell<Vec<Frame>>,
    pub next: RefCell<Option<Value>>,
    pub automatic: bool,
    pub vertical: bool,
    pub changed: Option<Box<dyn Fn(&str)>>,
}

pub fn paged_short_videos(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    source: String,
    items: Rc<Vec<Value>>,
    next: Option<Value>,
    start: Option<&str>,
) {
    let frames = clips(&app, &source, &items);
    if frames.is_empty() && next.is_none() {
        notice(parent, &app, "暂时没有更多短视频");
        return;
    }
    let index = match start {
        Some(id) => match frames.iter().position(|f| f.key.work_id == id) {
            Some(index) => index,
            None => return notice(parent, &app, "暂时没有更多短视频"),
        },
        None => 0,
    };
    Rc::new(Sequence {
        changed: None,
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(next),
        automatic: true,
        vertical: true,
    })
    .start(parent, index, source, true);
}

fn clips(app: &App, source: &str, items: &[Value]) -> Vec<Frame> {
    let mut frames = Vec::new();
    for item in items.iter() {
        let Some(work) = item["id"].as_str().filter(|id| !id.is_empty()) else {
            continue;
        };
        let title = item["title"]
            .as_str()
            .filter(|t| !t.is_empty())
            .unwrap_or(work);
        if let Some(media) = item["media"].as_array() {
            for (i, attachment) in media.iter().enumerate() {
                if attachment["type"] != "video"
                    || !(attachment["url"].is_string()
                        || attachment["episodeId"].is_string()
                        || attachment["resource"].is_object())
                {
                    continue;
                }
                let Some(mut frame) =
                    voice::frame(app, source, work, attachment, i, item["locked"] == true)
                else {
                    continue;
                };
                frame.title = format!("{title} · {}", frame.title);
                frames.push(frame);
            }
        } else {
            let chapter = item["singleChapterId"]
                .as_str()
                .filter(|id| !id.is_empty())
                .unwrap_or("_");
            frames.push(Frame {
                key: ChapterKey {
                    source: source.to_owned(),
                    work_id: work.to_owned(),
                    chapter_id: chapter.to_owned(),
                },
                title: title.to_owned(),
                origin: Origin::Online,
                image: false,
            });
        }
    }
    frames
}

impl Sequence {
    pub fn show_episode(self: &Rc<Self>, parent: &gtk::ApplicationWindow, id: &str) {
        let index = self
            .frames
            .borrow()
            .iter()
            .position(|frame| frame.key.chapter_id == id);
        if let Some(i) = index {
            self.show(parent, i);
        }
    }

    pub fn show(self: &Rc<Self>, parent: &gtk::ApplicationWindow, index: usize) {
        let source = match self.frames.borrow().get(index) {
            Some(f) => f.key.source.clone(),
            None => return,
        };
        self.start(parent, index, source, false);
    }

    fn start(
        self: &Rc<Self>,
        parent: &gtk::ApplicationWindow,
        index: usize,
        source: String,
        clips: bool,
    ) {
        let title = self
            .frames
            .borrow()
            .get(index)
            .map(|f| f.title.clone())
            .unwrap_or_else(|| self.app.tr("短视频"));
        let window = child(
            &self.app,
            parent,
            &title,
            if self.vertical { 480 } else { 860 },
            if self.vertical { 720 } else { 540 },
        );
        let cursor = Rc::new(Cursor {
            sequence: self.clone(),
            source,
            visited: RefCell::default(),
            window: window.downgrade(),
            index: Cell::new(index),
            clean: Cell::new(false),
            clips,
            playback: Rc::new(player::SequenceState::default()),
            autoplay: self.automatic.then(|| Cell::new(!clips)),
            last_wheel: Cell::new(None),
            prepared: RefCell::default(),
        });
        cursor.display(index);
        window.present();
    }
}

struct Cursor {
    sequence: Rc<Sequence>,
    source: String,
    visited: RefCell<HashSet<String>>,
    window: glib::WeakRef<gtk::ApplicationWindow>,
    index: Cell<usize>,
    clean: Cell<bool>,
    clips: bool,
    playback: Rc<player::SequenceState>,
    autoplay: Option<Cell<bool>>,
    last_wheel: Cell<Option<Instant>>,
    prepared: RefCell<std::collections::HashMap<usize, (Instant, Arc<VideoLines>)>>,
}

impl Cursor {
    fn prepare(self: &Rc<Self>, body: &gtk::Box, current: usize, items: Vec<(usize, ChapterKey)>) {
        let app = &self.sequence.app;
        if items.is_empty() || app.incognito() || app.data_saver() {
            return;
        }
        let request = Request::new();
        let cancel = request.clone();
        body.connect_unrealize(move |_| cancel.cancel());
        let cursor = Rc::downgrade(self);
        let service = app.service.clone();
        glib::spawn_future_local(async move {
            for (index, key) in items {
                let (api, token) = (service.clone(), request.clone());
                let result = gio::spawn_blocking(move || {
                    api.video_lines(key.source, key.work_id, key.chapter_id, token)
                })
                .await;
                let Some(owner) = cursor.upgrade() else {
                    return;
                };
                if owner.index.get() != current
                    || owner.sequence.app.incognito()
                    || owner.sequence.app.data_saver()
                {
                    return;
                }
                if let Ok(Ok(lines)) = result {
                    if lines.web_playback().is_none() && !lines.options().is_empty() {
                        owner
                            .prepared
                            .borrow_mut()
                            .insert(index, (Instant::now(), lines));
                    }
                }
            }
        });
    }

    fn step(self: &Rc<Self>, delta: isize) {
        if let Some(next) = self.index.get().checked_add_signed(delta) {
            self.display(next);
        }
    }
    fn display(self: &Rc<Self>, index: usize) {
        let seq = &self.sequence;
        let entries = seq.frames.borrow();
        let Some(frame) = entries.get(index) else {
            if index == entries.len() && seq.automatic && seq.next.borrow().is_some() {
                self.load(index, 0);
            }

            return;
        };
        let Some(window) = self.window.upgrade() else {
            return;
        };
        self.index.set(index);
        if let Some(changed) = &seq.changed {
            changed(&frame.key.work_id)
        }
        let more = index + 1 < entries.len() || seq.next.borrow().is_some();
        // Removing the previous page releases its pipeline and cancels pending decoding.
        let root = gtk::Box::new(gtk::Orientation::Vertical, 4);
        window.set_child(Some(&root));
        let title = if self.clean.get() {
            seq.app.tr("短视频")
        } else {
            frame.title.clone()
        };
        window.set_title(Some(&title));
        let body = gtk::Box::new(gtk::Orientation::Vertical, 4);
        body.set_vexpand(true);
        let stage = gtk::Overlay::new();
        stage.set_child(Some(&body));
        stage.set_vexpand(true);
        root.append(&stage);
        if frame.image {
            voice::mount_preview(
                &body,
                seq.app.clone(),
                frame.key.clone(),
                "image".into(),
                frame.origin.clone(),
            );
        } else {
            let next = if seq.automatic {
                let cursor = self.clone();
                let warm = seq.vertical
                    && !seq.app.incognito()
                    && !seq.app.data_saver()
                    && seq.changed.is_none();
                let ahead = if warm {
                    seq.app
                        .pref_u64("shortVideoPreloadCount")
                        .unwrap_or(2)
                        .min(2) as usize
                } else {
                    0
                };
                let behind = usize::from(
                    ahead > 0 && seq.app.pref_u64("shortVideoRetainedCount") != Some(0),
                );
                let mut cache = self.prepared.borrow_mut();
                cache.retain(|&i, (at, _)| {
                    ahead > 0
                        && i >= index.saturating_sub(behind)
                        && i <= index + ahead
                        && at.elapsed() < Duration::from_secs(60)
                });
                let prepared = cache.remove(&index).map(|(_, lines)| lines);
                let upcoming = (index + 1..=index + ahead)
                    .chain(index.saturating_sub(behind)..index)
                    .filter(|i| !cache.contains_key(i))
                    .filter_map(|i| {
                        entries
                            .get(i)
                            .filter(|row| matches!(row.origin, Origin::Online) && !row.image)
                            .map(|row| (i, row.key.clone()))
                    })
                    .collect();
                drop(cache);
                let owner = Rc::downgrade(self);
                let host = body.downgrade();
                Some(player::SequencePlayback {
                    playback: self.playback.clone(),
                    prepared: RefCell::new(prepared),
                    ready: RefCell::new(Some(Box::new(move || {
                        if let (Some(owner), Some(body)) = (owner.upgrade(), host.upgrade()) {
                            owner.prepare(&body, index, upcoming);
                        }
                    }))),
                    ended: Box::new(move || {
                        if cursor.index.get() != index
                            || !cursor.window.upgrade().is_some_and(|w| w.is_active())
                        {
                            return player::EndAction::Stop;
                        }
                        if cursor.autoplay.as_ref().is_some_and(|value| !value.get()) {
                            return if cursor.clips {
                                player::EndAction::Repeat
                            } else {
                                player::EndAction::Stop
                            };
                        }
                        if !more {
                            return player::EndAction::Stop;
                        }
                        cursor.playback.from_start.set(true);
                        cursor.step(1);
                        player::EndAction::Advanced
                    }),
                })
            } else {
                None
            };
            player::mount(
                &window,
                &body,
                seq.app.clone(),
                frame.key.clone(),
                frame.title.clone(),
                frame.origin.clone(),
                Vec::new(),
                next,
                None,
            );
        }
        if seq.automatic || entries.len() > 1 || more {
            let nav = gtk::Box::new(gtk::Orientation::Horizontal, 8);
            nav.set_halign(gtk::Align::Center);
            let prev = gtk::Button::with_label(&seq.app.tr(if self.clips {
                "上一条"
            } else if seq.automatic {
                "上一集"
            } else {
                "上一页"
            }));
            let next = gtk::Button::with_label(&seq.app.tr(if self.clips {
                "下一条"
            } else if seq.automatic {
                "下一集"
            } else {
                "下一页"
            }));
            prev.set_sensitive(index > 0);
            next.set_sensitive(more);
            let cursor = self.clone();
            prev.connect_clicked(move |_| cursor.step(-1));
            let cursor = self.clone();
            next.connect_clicked(move |_| cursor.step(1));
            nav.append(&prev);
            nav.append(&gtk::Label::new(Some(&format!(
                "{} / {}",
                index + 1,
                entries.len()
            ))));
            nav.append(&next);
            if let Some(value) = &self.autoplay {
                let toggle = gtk::CheckButton::with_label(&seq.app.tr("自动连播"));
                toggle.set_active(value.get());
                let cursor = self.clone();
                toggle.connect_toggled(move |button| {
                    if let Some(value) = &cursor.autoplay {
                        value.set(button.is_active());
                    }
                });
                toggle.set_halign(gtk::Align::Center);
                root.append(&toggle);
            }
            if seq.vertical {
                let clean = gtk::ToggleButton::with_label(&seq.app.tr(if self.clean.get() {
                    "带信息"
                } else {
                    "仅视频"
                }));
                clean.set_active(self.clean.get());
                let cursor = self.clone();
                let title = frame.title.clone();
                let controls = [prev.clone(), next.clone()];
                for button in &controls {
                    button.set_visible(!self.clean.get());
                }
                clean.connect_toggled(move |button| {
                    let hidden = button.is_active();
                    cursor.clean.set(hidden);
                    let app = &cursor.sequence.app;
                    button.set_label(&app.tr(if hidden { "带信息" } else { "仅视频" }));
                    for button in &controls {
                        button.set_visible(!hidden);
                    }
                    if let Some(w) = cursor.window.upgrade() {
                        let label = if hidden {
                            app.tr("短视频")
                        } else {
                            title.clone()
                        };
                        w.set_title(Some(&label));
                    }
                });
                nav.append(&clean);
            }
            root.append(&nav);
            if seq.vertical {
                let hint = gtk::Image::new();
                hint.set_halign(gtk::Align::Center);
                hint.set_pixel_size(32);
                hint.set_can_target(false);
                hint.set_visible(false);
                hint.add_css_class("osd");
                stage.add_overlay(&hint);
                let drag = gtk::GestureDrag::new();
                drag.set_propagation_phase(gtk::PropagationPhase::Capture);
                let cursor = self.clone();
                let started = Rc::new(Cell::new(Instant::now()));
                let start = started.clone();
                drag.connect_drag_begin(move |drag, x, y| {
                    start.set(Instant::now());
                    let mut target = drag
                        .widget()
                        .and_then(|w| w.pick(x, y, gtk::PickFlags::DEFAULT));
                    while let Some(widget) = target {
                        if widget.is::<gtk::Range>()
                            || widget.is::<gtk::Button>()
                            || widget.is::<gtk::MenuButton>()
                            || widget.is::<gtk::DropDown>()
                            || widget.is::<gtk::Entry>()
                        {
                            drag.set_state(gtk::EventSequenceState::Denied);
                            break;
                        }
                        target = widget.parent();
                    }
                });
                let arrow = hint.clone();
                drag.connect_drag_update(move |drag, dx, dy| {
                    if !arrow.is_visible() {
                        if dx.hypot(dy) < 12. {
                            return;
                        }
                        if dy.abs() <= dx.abs() * 1.5
                            || started.get().elapsed() > Duration::from_millis(450)
                        {
                            drag.set_state(gtk::EventSequenceState::Denied);
                            return;
                        }
                        if !drag.set_state(gtk::EventSequenceState::Claimed) {
                            return;
                        }
                        arrow.set_visible(true);
                    }
                    arrow.set_icon_name(Some(if dy < 0. {
                        "go-down-symbolic"
                    } else {
                        "go-up-symbolic"
                    }));
                    arrow.set_valign(if dy < 0. {
                        gtk::Align::End
                    } else {
                        gtk::Align::Start
                    });
                    arrow.set_opacity((dy.abs() / 56.).min(1.));
                });
                let arrow = hint.clone();
                drag.connect_cancel(move |_, _| arrow.set_visible(false));
                drag.connect_drag_end(move |_, dx, dy| {
                    let vertical = hint.is_visible();
                    hint.set_visible(false);
                    if vertical
                        && dy.abs() >= 56.
                        && dy.abs() > dx.abs() * 1.5
                        && cursor.index.get() == index
                    {
                        cursor.step(if dy < 0. { 1 } else { -1 });
                    }
                });
                body.add_controller(drag);
            }
            let cursor = self.clone();
            let wheel = gtk::EventControllerScroll::new(
                gtk::EventControllerScrollFlags::BOTH_AXES
                    | gtk::EventControllerScrollFlags::DISCRETE,
            );
            wheel.connect_scroll(move |_, dx, dy| {
                if cursor.sequence.automatic && dx.abs() >= dy.abs() {
                    return glib::Propagation::Proceed;
                }
                let delta = if dy.abs() > dx.abs() { dy } else { dx };
                if delta == 0. {
                    return glib::Propagation::Proceed;
                }
                if cursor.sequence.automatic
                    && cursor
                        .last_wheel
                        .replace(Some(Instant::now()))
                        .is_some_and(|last| last.elapsed() < Duration::from_millis(190))
                {
                    return glib::Propagation::Stop;
                }
                cursor.step(if delta > 0. { 1 } else { -1 });
                glib::Propagation::Stop
            });
            root.add_controller(wheel);
        }
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let cursor = self.clone();
        let image = frame.image;
        keys.connect_key_pressed(move |_, key, _, flags| {
            if !flags.is_empty() {
                return glib::Propagation::Proceed;
            }
            if matches!(key, gdk::Key::Up | gdk::Key::Down)
                && cursor
                    .window
                    .upgrade()
                    .and_then(|window| gtk::prelude::GtkWindowExt::focus(&window))
                    .is_some_and(|w| {
                        w.is::<gtk::Range>() || w.is::<gtk::DropDown>() || w.is::<gtk::Entry>()
                    })
            {
                return glib::Propagation::Proceed;
            }
            match key {
                gdk::Key::Page_Up | gdk::Key::Up => cursor.step(-1),
                gdk::Key::Page_Down | gdk::Key::Down => cursor.step(1),
                gdk::Key::Left if image => cursor.step(-1),
                gdk::Key::Right if image => cursor.step(1),
                gdk::Key::Escape => {
                    if let Some(w) = cursor.window.upgrade() {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.close()
                        }
                    }
                }
                _ => return glib::Propagation::Proceed,
            }
            glib::Propagation::Stop
        });
        root.add_controller(keys);
        body.set_focusable(true);
        body.grab_focus();
    }
}

impl Cursor {
    fn load(self: &Rc<Self>, index: usize, empty: u8) {
        let Some(window) = self.window.upgrade() else {
            return;
        };
        let Some(mut page) = self.sequence.next.borrow().clone() else {
            return;
        };
        let app = &self.sequence.app;
        let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
        body.set_valign(gtk::Align::Center);
        body.set_halign(gtk::Align::Center);
        let status = gtk::Label::new(Some(&app.tr("加载中…")));
        body.append(&status);
        let retry = gtk::Button::with_label(&app.tr("重试"));
        let cursor = self.clone();
        retry.connect_clicked(move |_| cursor.load(index, 0));
        retry.set_visible(false);
        body.append(&retry);
        if index > 0 {
            let cursor = self.clone();
            let back = gtk::Button::with_label(&app.tr("上一条"));
            back.connect_clicked(move |_| cursor.display(index - 1));
            body.append(&back);
        }
        let cancel = Request::new();
        let token = cancel.clone();
        body.connect_unrealize(move |_| cancel.cancel());
        window.set_child(Some(&body));
        let target = body.downgrade();
        let service = app.service.clone();
        let site = self.source.clone();
        let cursor = self.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                let method = match page["method"].as_str() {
                    Some("feed") => BrowseMethod::Feed,
                    Some("search") => BrowseMethod::Search,
                    Some("album") => BrowseMethod::SubscriptionMedia,
                    Some("posts") => BrowseMethod::SubscriptionPosts,
                    _ => return Err(SourceFailure::Unsupported),
                };
                let next = page["cursor"].clone();
                let args = &mut page["args"];
                let options = args
                    .as_array_mut()
                    .and_then(|a| a.last_mut())
                    .filter(|v| v.is_object())
                    .ok_or(SourceFailure::Parse)?;
                options["page"] =
                    Value::from(options["page"].as_u64().unwrap_or(1).saturating_add(1));
                options["cursor"] = next;
                let result = service.browse(site, method, args.to_string(), token)?;
                let data: Value = serde_json::from_str(
                    &result.content.ok_or(SourceFailure::ConfirmationRequired)?,
                )
                .map_err(|_| SourceFailure::Parse)?;
                Ok((data, page))
            })
            .await;
            if !target.upgrade().is_some_and(|b| b.is_realized()) {
                return;
            }
            let seq = &cursor.sequence;
            let fail = |key: &str| {
                status.set_label(&seq.app.tr(key));
                retry.set_visible(true);
            };
            let (data, mut page) = match result {
                Ok(Ok(v)) => v,
                Ok(Err(SourceFailure::LoginRequired)) => return fail("需要登录"),
                Ok(Err(SourceFailure::ConfirmationRequired)) => return fail("站点验证暂未完成"),
                _ => return fail("加载失败"),
            };
            let next = &data["cursor"];
            if !page["cursor"].is_null() {
                cursor
                    .visited
                    .borrow_mut()
                    .insert(page["cursor"].to_string());
            }
            let more = data["hasNext"] == true
                && (next.is_null() || !cursor.visited.borrow().contains(&next.to_string()));
            page["cursor"] = next.clone();
            seq.next.replace(more.then_some(page));
            let items: Vec<_> = data["items"]
                .as_array()
                .into_iter()
                .flatten()
                .chain(
                    data["sections"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .flat_map(|v| v["items"].as_array().into_iter().flatten()),
                )
                .filter(|v| !super::is_blocked(&seq.app, &cursor.source, v))
                .cloned()
                .collect();
            let mut entries = seq.frames.borrow_mut();
            let mut seen: HashSet<_> = entries
                .iter()
                .map(|e| (e.key.work_id.clone(), e.key.chapter_id.clone()))
                .collect();
            for frame in clips(&seq.app, &cursor.source, &items) {
                if seen.insert((frame.key.work_id.clone(), frame.key.chapter_id.clone())) {
                    entries.push(frame);
                }
            }
            let loaded = entries.len() > index;
            drop(entries);
            if loaded {
                cursor.display(index);
            } else if !more {
                status.set_label(&seq.app.tr("暂时没有更多短视频"));
            } else if empty < 3 {
                cursor.load(index, empty + 1);
            } else {
                fail("当前页没有可显示的短视频，可继续加载");
            }
        });
    }
}

pub(super) fn offline_drama(
    source: &str,
    work: &str,
    chapters: &[OfflineChapter],
    vertical: bool,
    app: Rc<App>,
) -> Rc<Sequence> {
    let frames = chapters
        .iter()
        .map(|chapter| Frame {
            key: ChapterKey {
                source: source.into(),
                work_id: work.into(),
                chapter_id: chapter.id.clone(),
            },
            title: chapter.title.clone(),
            origin: Origin::Offline,
            image: false,
        })
        .collect();
    Rc::new(Sequence {
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(None),
        automatic: true,
        vertical,
        changed: None,
    })
}

pub fn episodes(
    source: &str,
    work: &str,
    chapters: &[Value],
    vertical: bool,
    app: Rc<App>,
) -> Rc<Sequence> {
    let frames = chapters
        .iter()
        .filter_map(|chapter| {
            let id = chapter["id"].as_str().filter(|id| !id.is_empty())?;
            Some(Frame {
                key: ChapterKey {
                    source: source.into(),
                    work_id: work.into(),
                    chapter_id: id.into(),
                },
                title: chapter["title"].as_str().unwrap_or(id).to_owned(),
                origin: Origin::Online,
                image: false,
            })
        })
        .collect();
    Rc::new(Sequence {
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(None),
        automatic: true,
        vertical,
        changed: None,
    })
}

pub fn author_list(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    source: &str,
    items: &[Value],
    current: &str,
    changed: impl Fn(&str) + 'static,
) {
    let frames = clips(&app, source, items);
    let index = frames
        .iter()
        .position(|f| f.key.work_id == current)
        .unwrap_or_default();
    if frames.is_empty() {
        notice(parent, &app, "没有播放列表");
        return;
    }
    Rc::new(Sequence {
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(None),
        automatic: true,
        vertical: true,
        changed: Some(Box::new(changed)),
    })
    .show(parent, index);
}
