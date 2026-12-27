use super::{child, downloads, live, voice, App};
use gst::prelude::*;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{
    ChapterKey, DownloadBook, MediaPosition, OfflineChapter, PlaybackSession, Request,
    SourceFailure, VideoLines,
};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
mod chrome;

fn message(error: &SourceFailure) -> &'static str {
    match error {
        SourceFailure::LoginRequired => "需要登录",
        SourceFailure::Unsupported => "该媒体暂不支持，请在原站打开",
        SourceFailure::Connection
        | SourceFailure::Network
        | SourceFailure::Dns
        | SourceFailure::ReceiveTimeout
        | SourceFailure::Timeout => "网络连接失败",
        _ => "加载失败",
    }
}

pub(super) fn choose_download(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    book: DownloadBook,
    chapter: OfflineChapter,
) {
    let window = child(parent, &app.tr("下载"), 360, 220);
    let list = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let status = gtk::Label::new(Some(&app.tr("加载中…")));
    list.append(&status);
    window.set_child(Some(&gtk::ScrolledWindow::builder().child(&list).build()));
    let request = Request::new();
    let cancel = request.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    let service = app.service.clone();
    let source = book.source.clone();
    let work = book.work.clone();
    let id = chapter.id.clone();
    let weak = window.downgrade();
    let parent = parent.downgrade();
    glib::spawn_future_local(async move {
        let result =
            gio::spawn_blocking(move || service.video_lines(source, work, id, request)).await;
        let Some(window) = weak.upgrade().filter(|w| w.is_visible()) else {
            return;
        };
        let lines = match result {
            Ok(Ok(lines)) if !lines.options().is_empty() => lines,
            Ok(Err(error)) => {
                status.set_text(&app.tr(message(&error)));
                return;
            }
            _ => {
                status.set_text(&app.tr("该媒体暂不支持，请在原站打开"));
                return;
            }
        };
        list.remove(&status);
        let pending = Rc::new(RefCell::new(Some((book, chapter))));
        for (index, option) in lines.options().into_iter().enumerate() {
            let button = gtk::Button::with_label(&option.label);
            let pending = pending.clone();
            let lines = lines.clone();
            let app = app.clone();
            let parent = parent.clone();
            let weak = window.downgrade();
            button.connect_clicked(move |_| {
                if let (Some((book, chapter)), Some(parent)) = (pending.take(), parent.upgrade()) {
                    downloads::submit(
                        &parent,
                        app.clone(),
                        book,
                        chapter,
                        Some((lines.clone(), index as u32)),
                    );
                }
                if let Some(window) = weak.upgrade() {
                    window.close();
                }
            });
            list.append(&button);
        }
    });
    window.present();
}

enum MediaRoute {
    Playback(Arc<PlaybackSession>),
    Post(Arc<park_ffi::PostVideo>),
}

impl MediaRoute {
    fn location(&self) -> Result<String, SourceFailure> {
        match self {
            Self::Playback(session) => Ok(session.local_url()),
            Self::Post(video) => video.location(),
        }
    }
}

struct Player {
    root: glib::WeakRef<gtk::Box>,
    web: Cell<bool>,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    album: Option<Rc<Album>>,
    captions: Option<Rc<voice::Captions>>,
    next: Option<Box<dyn Fn()>>,
    pipeline: gst::Element,
    speed: Cell<f64>,
    live: Cell<bool>,
    paused: Cell<bool>,
    boosted: Cell<bool>,
    boost_label: gtk::Label,
    status: gtk::Label,
    clock: gtk::Label,
    seek: gtk::Scale,
    toggle: gtk::Button,
    retry: gtk::Button,
    choice: gtk::DropDown,
    request: RefCell<Arc<Request>>,
    route: RefCell<Option<MediaRoute>>,
    lines: RefCell<Option<Arc<VideoLines>>>,
    generation: Cell<u64>,
    closed: Cell<bool>,
    selecting: Cell<bool>,
    playing: Cell<bool>,
    resume: Cell<u64>,
    private: Cell<bool>,
    last_saved: Cell<Option<u64>>,
}

impl Player {
    fn save(&self) {
        if self.live.get() || matches!(self.origin, Origin::Recording(..)) {
            return;
        }
        if self.private.get() || self.route.borrow().is_none() || self.resume.get() != 0 {
            return;
        }
        let Some(position) = self.pipeline.query_position::<gst::ClockTime>() else {
            return;
        };
        let seconds = position.seconds();
        if self.last_saved.replace(Some(seconds)) == Some(seconds) {
            return;
        }
        let Ok(now) = SystemTime::now().duration_since(UNIX_EPOCH) else {
            return;
        };
        let payload = MediaPosition {
            key: self.key.clone(),
            chapter_title: self.title.clone(),
            seconds: seconds as i64,
            duration_seconds: self
                .pipeline
                .query_duration::<gst::ClockTime>()
                .map(|v| v.seconds() as i64),
            updated_ms: now.as_millis() as i64,
        };
        let store = self.app.store.clone();
        let origin = self.origin.clone();
        let hold = gio::Application::default().map(|application| application.hold());
        glib::spawn_future_local(async move {
            let _hold = hold;
            let _ = gio::spawn_blocking(move || match origin {
                Origin::Bundle(parent) => {
                    store.save_bundle_position(parent, payload, Request::new())
                }
                _ => store.save_position(payload, Request::new()),
            })
            .await;
        });
    }

    fn release(&self) {
        self.boosted.set(false);
        self.boost_label.set_visible(false);
        self.save();
        if let (Some(a), Some(c)) = (&self.album, &self.captions) {
            a.cues.borrow_mut()[a.index.get()] = c.lines();
        }
        self.request.replace(Request::new()).cancel();
        self.generation.set(self.generation.get() + 1);
        if let Some(route) = self.route.take() {
            if let MediaRoute::Playback(session) = &route {
                session.revoke();
            }
            // An offline session owns a Tokio runtime. Its last reference can block on drop.
            gio::spawn_blocking(move || drop(route));
        }
        let _ = self.pipeline.set_state(gst::State::Null);
        self.playing.set(false);
        self.toggle.set_sensitive(false);
        self.seek.set_sensitive(false);
    }

    fn fail(&self, key: &str) {
        self.release();
        self.status.set_text(&self.app.tr(key));
        self.retry.set_visible(true);
    }

    fn refresh(self: &Rc<Self>) {
        self.release();
        self.retry.set_visible(false);
        self.status.set_text(&self.app.tr("加载中…"));
        self.choice.set_sensitive(false);
        self.lines.take();
        let id = self.generation.get();
        let weak = Rc::downgrade(self);
        let request = self.request.borrow().clone();
        let store = self.app.store.clone();
        let service = self.app.service.clone();
        let private = self.live.get() || self.app.incognito();
        let key = self.key.clone();
        let origin = self.origin.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                let resume = if private {
                    0
                } else {
                    store
                        .read(key.clone())
                        .ok()
                        .flatten()
                        .filter(|v| {
                            v.duration_seconds <= 0 || v.position_seconds + 2 < v.duration_seconds
                        })
                        .map_or(0, |v| v.position_seconds.max(0) as u64)
                };
                match origin {
                    Origin::Recording(id, volume) => Ok((
                        None,
                        Some(MediaRoute::Playback(
                            store.play_recording_volume(id, volume, request)?,
                        )),
                        true,
                        0,
                    )),
                    Origin::Offline => Ok((
                        None,
                        Some(MediaRoute::Playback(store.offline_video(key, request)?)),
                        private,
                        resume,
                    )),
                    Origin::Bundle(parent) => Ok((
                        None,
                        Some(MediaRoute::Playback(store.offline_bundle_media(
                            parent,
                            key.chapter_id,
                            request,
                        )?)),
                        private,
                        resume,
                    )),
                    Origin::Attachment(raw) => Ok((
                        None,
                        Some(MediaRoute::Post(service.open_post_video(
                            key.source,
                            key.work_id,
                            key.chapter_id,
                            raw,
                            request,
                        )?)),
                        private,
                        resume,
                    )),
                    Origin::Online => Ok((
                        Some(service.video_lines(
                            key.source,
                            key.work_id,
                            key.chapter_id,
                            request,
                        )?),
                        None,
                        private,
                        resume,
                    )),
                }
            })
            .await;
            let Some(p) = weak.upgrade().filter(|p| p.generation.get() == id) else {
                return;
            };
            match result {
                Ok(Ok((lines, route, private, resume))) => {
                    p.private.set(private);
                    p.resume.set(
                        p.album
                            .as_ref()
                            .and_then(|a| a.start.take())
                            .unwrap_or(resume),
                    );
                    if let Some(route) = route {
                        p.attach(route);
                    }
                    if let Some(lines) = lines {
                        let opts = lines.options();
                        if let Some(playback) = lines.web_playback() {
                            if let Some(target) = p.root.upgrade() {
                                p.release();
                                p.web.set(true);
                                crate::browser::play_web(&target, &p.app, playback);
                            }
                            return;
                        }
                        if opts.is_empty() {
                            p.fail("该媒体暂不支持，请在原站打开");
                            return;
                        }
                        let titles: Vec<_> = opts.iter().map(|v| v.label.as_str()).collect();
                        let selected = opts.iter().position(|v| v.preferred).unwrap_or(0) as u32;
                        p.selecting.set(true);
                        p.choice.set_model(Some(&gtk::StringList::new(&titles)));
                        p.choice.set_selected(selected);
                        p.choice.set_visible(opts.len() > 1);
                        p.choice.set_sensitive(true);
                        p.lines.replace(Some(lines));
                        p.selecting.set(false);
                        p.select(selected);
                    }
                }
                Ok(Err(err)) => p.fail(message(&err)),
                Err(_) => p.fail("加载失败"),
            }
        });
    }

    fn select(self: &Rc<Self>, index: u32) {
        let Some(lines) = self.lines.borrow().clone() else {
            return;
        };
        if self.route.borrow().is_some() {
            self.paused.set(!self.playing.get());
        }
        if let Some(pos) = self
            .pipeline
            .query_position::<gst::ClockTime>()
            .filter(|_| !self.live.get())
        {
            self.resume.set(pos.seconds());
        }
        self.release();
        self.retry.set_visible(false);
        self.status.set_text(&self.app.tr("加载中…"));
        let weak = Rc::downgrade(self);
        let request = self.request.borrow().clone();
        let id = self.generation.get();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || lines.play(index as i32, request)).await;
            let Some(p) = weak.upgrade().filter(|p| p.generation.get() == id) else {
                return;
            };
            match result {
                Ok(Ok(route)) => p.attach(MediaRoute::Playback(route)),
                Ok(Err(err)) => p.fail(message(&err)),
                Err(_) => p.fail("加载失败"),
            }
        });
    }

    fn attach(&self, route: MediaRoute) {
        let Ok(uri) = route.location() else {
            self.fail("加载失败");
            return;
        };
        self.pipeline.set_property("uri", uri);
        self.route.replace(Some(route));
        let paused = self.paused.get();
        if self
            .pipeline
            .set_state(if paused {
                gst::State::Paused
            } else {
                gst::State::Playing
            })
            .is_err()
        {
            self.fail("加载失败");
            return;
        }
        self.playing.set(!paused);
        self.toggle.set_sensitive(true);
        self.toggle
            .set_label(&self.app.tr(if paused { "播放" } else { "暂停" }));
    }

    fn toggle(&self) {
        if self.route.borrow().is_none() {
            return;
        }
        self.boost(false);
        let play = !self.playing.get();
        if self
            .pipeline
            .set_state(if play {
                gst::State::Playing
            } else {
                gst::State::Paused
            })
            .is_err()
        {
            self.fail("加载失败");
            return;
        }
        self.playing.set(play);
        self.toggle
            .set_label(&self.app.tr(if play { "暂停" } else { "播放" }));
        if !play {
            self.save();
        }
    }

    fn apply_rate(&self, value: f64) -> bool {
        if self.live.get() {
            return false;
        }
        self.pipeline
            .query_position::<gst::ClockTime>()
            .is_some_and(|start| {
                self.pipeline
                    .seek(
                        value,
                        gst::SeekFlags::FLUSH | gst::SeekFlags::ACCURATE,
                        gst::SeekType::Set,
                        start,
                        gst::SeekType::None,
                        gst::ClockTime::NONE,
                    )
                    .is_ok()
            })
    }

    fn boost(&self, held: bool) {
        if self.live.get() || self.boosted.get() == held {
            return;
        }
        if held {
            if !self.playing.get() || !self.apply_rate(2.) {
                return;
            }
        } else {
            self.apply_rate(self.speed.get());
        }
        self.boosted.set(held);
        self.boost_label.set_visible(held);
    }

    fn skip(&self, delta: i64) {
        if self.live.get() {
            return;
        }
        if let (Some(pos), Some(end)) = (
            self.pipeline.query_position::<gst::ClockTime>(),
            self.pipeline.query_duration::<gst::ClockTime>(),
        ) {
            self.seek_to(
                pos.seconds()
                    .saturating_add_signed(delta)
                    .min(end.seconds()),
            );
        }
    }

    fn seek_to(&self, seconds: u64) -> bool {
        if self.live.get() {
            return false;
        }
        self.pipeline
            .seek(
                self.speed.get(),
                gst::SeekFlags::FLUSH | gst::SeekFlags::KEY_UNIT,
                gst::SeekType::Set,
                gst::ClockTime::from_seconds(seconds),
                gst::SeekType::None,
                gst::ClockTime::NONE,
            )
            .is_ok()
    }

    fn tick(&self) {
        if self.route.borrow().is_none() {
            return;
        }
        let bus = self.pipeline.bus().expect("playbin bus");
        while let Some(msg) = bus.pop() {
            match msg.view() {
                gst::MessageView::Error(_) => {
                    self.fail("加载失败");
                    return;
                }
                gst::MessageView::Eos(_) => {
                    if let Some(a) = self
                        .album
                        .as_ref()
                        .filter(|a| a.joined.get() && a.index.get() + 1 < a.tracks.len())
                    {
                        a.select(a.index.get() + 1, Some(0));
                        return;
                    }
                    if let Some(next) = &self.next {
                        next();
                        return;
                    }
                    self.save();
                    let _ = self.pipeline.set_state(gst::State::Paused);
                    self.seek_to(0);
                    self.playing.set(false);
                    self.toggle.set_label(&self.app.tr("播放"));
                }
                gst::MessageView::AsyncDone(_) => {
                    let resume = self.resume.replace(0);
                    if resume > 0 {
                        self.seek_to(resume);
                    }
                    self.status.set_text("");
                }
                _ => {}
            }
        }
        let Some(position) = self.pipeline.query_position::<gst::ClockTime>() else {
            return;
        };
        let seconds = position.seconds();
        if let Some(captions) = &self.captions {
            captions.tick(position.mseconds() as i64);
        }
        if self.live.get() {
            return;
        }
        let duration = self
            .pipeline
            .query_duration::<gst::ClockTime>()
            .map(|t| t.seconds())
            .unwrap_or(0);
        let (elapsed, total) = if let Some(a) = &self.album {
            if duration > 0 {
                a.lengths.borrow_mut()[a.index.get()] = duration
            }
            if a.combined() {
                let times = a.lengths.borrow();
                (
                    seconds + times[..a.index.get()].iter().sum::<u64>(),
                    times.iter().sum(),
                )
            } else {
                (seconds, duration)
            }
        } else {
            (seconds, duration)
        };
        self.seek.set_sensitive(duration > 0);
        self.seek.set_range(0., total.max(1) as f64);
        self.seek.set_value(elapsed as f64);
        self.clock.set_text(&format!(
            "{}:{:02} / {}:{:02}",
            elapsed / 60,
            elapsed % 60,
            total / 60,
            total % 60
        ));
        if seconds > 0 && seconds % 5 == 0 {
            self.save();
        }
    }
}

pub fn open_video(parent: &gtk::ApplicationWindow, app: Rc<App>, key: ChapterKey, title: String) {
    open(parent, app, key, title, Origin::Online, Vec::new());
}

pub(super) fn open_offline(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    open(parent, app, key, title, Origin::Offline, Vec::new());
}

#[derive(Clone)]
pub(super) enum Origin {
    Online,
    Offline,
    Bundle(ChapterKey),
    Attachment(String),
    Recording(String, u32),
}

fn fullscreen(window: &gtk::ApplicationWindow) {
    if window.is_fullscreen() {
        window.unfullscreen();
    } else {
        window.fullscreen();
    }
}

pub(super) fn open(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    subtitles: Vec<(String, String)>,
) {
    let window = child(parent, &title, 860, 540);
    let outer = gtk::Box::new(gtk::Orientation::Vertical, 4);
    window.set_child(Some(&outer));
    mount(
        &window, &outer, app, key, title, origin, subtitles, None, None,
    );
    window.present();
}

fn without_sink(target: &gtk::Box, app: &Rc<App>, key: ChapterKey, origin: Origin) {
    let message = gtk::Label::new(Some(&app.tr("该媒体暂不支持，请在原站打开")));
    target.append(&message);
    if !matches!(origin, Origin::Online) {
        return;
    }
    let request = Request::new();
    let cancel = request.clone();
    target.connect_unrealize(move |_| cancel.cancel());
    let service = app.service.clone();
    let app = app.clone();
    let holder = target.downgrade();
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            service.video_lines(key.source, key.work_id, key.chapter_id, request)
        })
        .await;
        if let Some(target) = holder.upgrade().filter(|_| message.parent().is_some()) {
            if let Ok(Ok(lines)) = result {
                if let Some(web) = lines.web_playback() {
                    crate::browser::play_web(&target, &app, web);
                }
            }
        }
    });
}
#[allow(clippy::too_many_arguments)]
pub(super) fn mount(
    window: &gtk::ApplicationWindow,
    outer: &gtk::Box,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    subtitles: Vec<(String, String)>,
    next: Option<Box<dyn Fn()>>,
    album: Option<Rc<Album>>,
) {
    let ready = gst::init().is_ok();
    if !ready {
        return without_sink(outer, &app, key, origin);
    }
    let (Ok(pipeline), Ok(sink)) = (
        gst::ElementFactory::make("playbin3").build(),
        gst::ElementFactory::make("gtk4paintablesink").build(),
    ) else {
        return without_sink(outer, &app, key, origin);
    };
    let controls = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let picture = gtk::Picture::for_paintable(&sink.property::<gdk::Paintable>("paintable"));
    picture.set_vexpand(true);
    picture.set_hexpand(true);
    picture.set_can_shrink(true);
    pipeline.set_property("video-sink", &sink);
    let toggle = gtk::Button::with_label(&app.tr("播放"));
    let full = gtk::Button::with_label(&app.tr("全屏"));
    let retry = gtk::Button::with_label(&app.tr("重试"));
    retry.set_visible(false);
    toggle.set_sensitive(false);
    let seek = gtk::Scale::with_range(gtk::Orientation::Horizontal, 0.0, 1.0, 1.0);
    seek.set_draw_value(false);
    seek.set_hexpand(true);
    let choice = gtk::DropDown::from_strings(&[]);
    choice.set_visible(false);
    let status = gtk::Label::new(None);
    let clock = gtk::Label::new(None);
    let volume = gtk::VolumeButton::new();
    volume.set_value(1.0);
    volume.set_tooltip_text(Some(&app.tr("音量")));
    let stage = gtk::Overlay::new();
    stage.set_child(Some(&picture));
    stage.set_vexpand(true);
    let boost_label = gtk::Label::builder()
        .label("2×")
        .halign(gtk::Align::Center)
        .valign(gtk::Align::Start)
        .margin_top(12)
        .can_target(false)
        .visible(false)
        .build();
    boost_label.add_css_class("osd");
    stage.add_overlay(&boost_label);
    outer.append(&stage);
    let captions = (!subtitles.is_empty())
        .then(|| voice::Captions::install(window, outer, &app, &key, &origin, subtitles));
    let panel = gtk::Box::new(gtk::Orientation::Vertical, 4);
    outer.append(&panel);
    panel.append(&status);
    let timeline = gtk::MenuButton::builder()
        .label(app.tr("字幕时间轴"))
        .build();
    if let Some(a) = album.clone() {
        let merge = gtk::CheckButton::with_label(&app.tr("合并曲目时间轴与字幕"));
        merge.set_active(a.joined.get());
        merge
            .bind_property("active", &timeline, "visible")
            .sync_create()
            .build();
        let state = a.clone();
        merge.connect_toggled(move |b| state.joined.set(b.is_active()));
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 6);
        line.append(&merge);
        let titles = a.tracks.iter().map(|t| t.1.as_str()).collect::<Vec<_>>();
        let picker = gtk::DropDown::from_strings(&titles);
        picker.set_hexpand(true);
        picker.set_tooltip_text(Some(&app.tr("当前曲目")));
        picker.set_selected(a.index.get() as u32);
        picker.connect_selected_notify(move |b| a.select(b.selected() as usize, None));
        line.append(&picker);
        panel.append(&line);
    }
    panel.append(&seek);
    for button in [&toggle, &retry, &full] {
        controls.append(button);
    }
    controls.append(&volume);
    controls.append(&clock);
    let control_strip = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .child(&controls)
        .build();
    panel.append(&control_strip);
    panel.append(&choice);
    let player = Rc::new(Player {
        root: outer.downgrade(),
        web: Cell::new(false),
        app,
        key,
        title,
        origin,
        captions,
        album,
        next,
        pipeline,
        live: Cell::new(false),
        paused: Cell::new(false),
        boosted: Cell::new(false),
        boost_label,
        speed: Cell::new(1.),
        status,
        clock,
        seek: seek.clone(),
        toggle: toggle.clone(),
        retry: retry.clone(),
        choice: choice.clone(),
        request: RefCell::new(Request::new()),
        route: Default::default(),
        lines: Default::default(),
        generation: Cell::new(0),
        closed: Cell::new(false),
        selecting: Cell::new(false),
        playing: Cell::new(false),
        resume: Cell::new(0),
        private: Cell::new(true),
        last_saved: Cell::new(None),
    });
    let rate = gtk::DropDown::from_strings(&["0.5×", "0.75×", "1×", "1.25×", "1.5×", "2×"]);
    rate.set_tooltip_text(Some(&player.app.tr("倍速")));
    rate.set_selected(2);
    let weak = Rc::downgrade(&player);
    rate.connect_selected_notify(move |select| {
        if let Some(p) = weak.upgrade() {
            let rates = [0.5, 0.75, 1., 1.25, 1.5, 2.];
            let Some(&value) = rates.get(select.selected() as usize) else {
                return;
            };
            if p.speed.get() == value {
                return;
            }
            p.boost(false);
            if p.apply_rate(value) {
                p.speed.set(value);
            } else {
                select.set_selected(
                    rates.iter().position(|v| *v == p.speed.get()).unwrap_or(2) as u32
                );
            }
        }
    });
    controls.append(&rate);
    let weak = Rc::downgrade(&player);
    toggle.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.toggle();
        }
    });
    let weak = Rc::downgrade(&player);
    retry.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.refresh();
        }
    });
    let weak = Rc::downgrade(&player);
    choice.connect_selected_notify(move |select| {
        if let Some(p) = weak.upgrade().filter(|p| !p.selecting.get()) {
            p.select(select.selected());
        }
    });
    if let Some(album) = player.album.clone() {
        let pop = gtk::Popover::new();
        timeline.set_popover(Some(&pop));
        outer.append(&timeline);
        let weak = Rc::downgrade(&player);
        pop.connect_show(move |popup| {
            let Some(p) = weak.upgrade() else { return };
            let lines = gtk::Box::new(gtk::Orientation::Vertical, 4);
            if let Some(c) = &p.captions {
                album.cues.borrow_mut()[album.index.get()] = c.lines();
            }
            let mut elapsed = 0;
            for (idx, track) in album.tracks.iter().enumerate() {
                let append = |text: &str, pos: u64| {
                    let b = gtk::Button::with_label(text);
                    let (p, album, popup) = (weak.clone(), album.clone(), popup.downgrade());
                    b.connect_clicked(move |_| {
                        if let Some(pop) = popup.upgrade() {
                            pop.popdown()
                        }
                        if idx == album.index.get() {
                            if let Some(p) = p.upgrade() {
                                p.seek_to(pos);
                            }
                        } else {
                            album.select(idx, Some(pos))
                        }
                    });
                    lines.append(&b);
                };
                append(&track.1, 0);
                for (sec, text) in &album.cues.borrow()[idx] {
                    let at = elapsed + sec;
                    append(&format!("{}:{:02} · {}", at / 60, at % 60, text), *sec);
                }
                if album.combined() {
                    elapsed += album.lengths.borrow()[idx];
                }
            }
            popup.set_child(Some(
                &gtk::ScrolledWindow::builder()
                    .min_content_width(300)
                    .min_content_height(200)
                    .child(&lines)
                    .build(),
            ));
        });
    }
    let weak = Rc::downgrade(&player);
    seek.connect_change_value(move |_, _, value| {
        if let Some(p) = weak.upgrade() {
            let mut at = value.max(0.) as u64;
            if let Some(a) = p.album.as_ref().filter(|a| a.combined()) {
                let mut index = 0;
                {
                    let lengths = a.lengths.borrow();
                    while index + 1 < lengths.len() && at >= lengths[index] {
                        at -= lengths[index];
                        index += 1;
                    }
                }
                if index != a.index.get() {
                    a.select(index, Some(at));
                    return glib::Propagation::Stop;
                }
            }
            p.seek_to(at);
        }
        glib::Propagation::Proceed
    });
    let weak = Rc::downgrade(&player);
    volume.connect_value_changed(move |_, value| {
        if let Some(p) = weak.upgrade() {
            p.pipeline.set_property("volume", value);
        }
    });
    let win = window.downgrade();
    full.connect_clicked(move |_| {
        if let Some(w) = win.upgrade() {
            fullscreen(&w);
        }
    });
    picture.set_focusable(true);
    let tap = gtk::GestureClick::new();
    tap.set_button(1);
    let weak = Rc::downgrade(&player);
    let area = picture.downgrade();
    tap.connect_pressed(move |_, count, x, _| {
        let (Some(p), Some(area)) = (weak.upgrade(), area.upgrade()) else {
            return;
        };
        area.grab_focus();
        if count != 2 {
            return;
        }
        let fraction = x / f64::from(area.width().max(1));
        if fraction < 0.2 {
            p.skip(-5);
        } else if fraction > 0.8 {
            p.skip(5);
        } else {
            p.toggle();
        }
    });
    picture.add_controller(tap);
    let hold = gtk::GestureLongPress::new();
    hold.set_button(1);
    let weak = Rc::downgrade(&player);
    hold.connect_pressed(move |_, _, _| {
        if let Some(p) = weak.upgrade() {
            p.boost(true);
        }
    });
    let weak = Rc::downgrade(&player);
    hold.connect_end(move |_, _| {
        if let Some(p) = weak.upgrade() {
            p.boost(false);
        }
    });
    let weak = Rc::downgrade(&player);
    hold.connect_cancel(move |_, _| {
        if let Some(p) = weak.upgrade() {
            p.boost(false);
        }
    });
    picture.add_controller(hold);
    let keys = gtk::EventControllerKey::new();
    let win = window.downgrade();
    let weak = Rc::downgrade(&player);
    let last_volume = Cell::new(1.0);
    let pressed = Rc::new(RefCell::new(std::collections::HashSet::new()));
    let held = pressed.clone();
    keys.connect_key_released(move |_, key, _, _| {
        held.borrow_mut().remove(&key);
    });
    let held = pressed.clone();
    let active = weak.clone();
    let handler = window.connect_is_active_notify(move |w| {
        held.borrow_mut().clear();
        if let Some(p) = active.upgrade().filter(|_| !w.is_active()) {
            p.boost(false);
        }
    });
    let owner = window.downgrade();
    let handler = RefCell::new(Some(handler));
    keys.connect_key_pressed(move |_, key, _, flags| {
        if weak.upgrade().is_none_or(|p| p.web.get()) {
            return glib::Propagation::Proceed;
        }
        if flags.intersects(
            gdk::ModifierType::CONTROL_MASK
                | gdk::ModifierType::ALT_MASK
                | gdk::ModifierType::SUPER_MASK
                | gdk::ModifierType::SHIFT_MASK,
        ) {
            return glib::Propagation::Proceed;
        }
        if matches!(
            key,
            gdk::Key::k | gdk::Key::space | gdk::Key::f | gdk::Key::m | gdk::Key::Escape
        ) && !pressed.borrow_mut().insert(key)
        {
            return glib::Propagation::Stop;
        }
        let (Some(w), Some(p)) = (win.upgrade(), weak.upgrade()) else {
            return glib::Propagation::Proceed;
        };
        match key {
            gdk::Key::space | gdk::Key::k => p.toggle(),
            gdk::Key::f => fullscreen(&w),
            gdk::Key::Escape if w.is_fullscreen() => w.unfullscreen(),
            gdk::Key::Escape => w.close(),
            gdk::Key::Left => p.skip(-10),
            gdk::Key::Right => p.skip(10),
            gdk::Key::Up | gdk::Key::Down => {
                let delta = if key == gdk::Key::Up { 0.05 } else { -0.05 };
                volume.set_value((volume.value() + delta).clamp(0., 1.));
            }
            gdk::Key::m => {
                if volume.value() == 0. {
                    volume.set_value(last_volume.get());
                } else {
                    last_volume.set(volume.value());
                    volume.set_value(0.);
                }
            }
            _ => return glib::Propagation::Proceed,
        }
        glib::Propagation::Stop
    });
    outer.add_controller(keys);
    let overlay = chrome::Chrome::install(&stage, outer, &panel, &picture);
    let weak = Rc::downgrade(&player);
    glib::timeout_add_local(Duration::from_millis(200), move || {
        let Some(p) = weak.upgrade().filter(|p| !p.closed.get()) else {
            return glib::ControlFlow::Break;
        };
        if p.web.get() {
            return glib::ControlFlow::Break;
        }
        p.tick();
        overlay.update(p.playing.get() && !p.retry.is_visible());
        glib::ControlFlow::Continue
    });
    if matches!(player.origin, Origin::Online) {
        let weak = Rc::downgrade(&player);
        seek.set_visible(false);
        rate.set_visible(false);
        let timed_stage = stage.clone();
        let timed_controls = controls.clone();
        live::install(
            window,
            &panel,
            &player.app,
            &player.key,
            &player.title,
            move |live, timed| {
                let Some(p) = weak.upgrade().filter(|p| !p.closed.get()) else {
                    return;
                };
                if timed {
                    install_messages(&p, &timed_stage, &timed_controls);
                }
                p.live.set(live);
                p.seek.set_visible(!live);
                rate.set_visible(!live);
                if live {
                    p.clock.set_text(&p.app.tr("直播"));
                }
                p.refresh();
            },
        );
    } else {
        player.refresh();
    }
    outer.connect_unrealize(move |_| {
        if let (Some(window), Some(id)) = (owner.upgrade(), handler.take()) {
            window.disconnect(id);
        }
        player.closed.set(true);
        player.release();
    });
}

pub(super) type Track = (ChapterKey, String, Vec<(String, String)>);
pub(super) struct Album {
    window: glib::WeakRef<gtk::ApplicationWindow>,
    app: Rc<App>,
    origin: Origin,
    tracks: Rc<Vec<Track>>,
    lengths: RefCell<Vec<u64>>,
    cues: RefCell<Vec<Vec<(u64, String)>>>,
    joined: Cell<bool>,
    index: Cell<usize>,
    start: Cell<Option<u64>>,
}
impl Album {
    fn combined(&self) -> bool {
        self.joined.get() && self.lengths.borrow().iter().all(|t| *t > 0)
    }
    fn select(self: &Rc<Self>, index: usize, offset: Option<u64>) {
        let Some(w) = self.window.upgrade() else {
            return;
        };
        let Some((key, title, subs)) = self.tracks.get(index) else {
            return;
        };
        let outer = gtk::Box::new(gtk::Orientation::Vertical, 4);
        w.set_title(Some(title));
        w.set_child(Some(&outer));
        self.index.set(index);
        self.start.set(offset);
        mount(
            &w,
            &outer,
            self.app.clone(),
            key.clone(),
            title.clone(),
            self.origin.clone(),
            subs.clone(),
            None,
            Some(self.clone()),
        );
    }
}
pub(super) fn open_album(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    origin: Origin,
    tracks: Rc<Vec<Track>>,
    index: usize,
) {
    let w = child(parent, &tracks[index].1, 860, 540);
    let lengths = RefCell::new(vec![0; tracks.len()]);
    Rc::new(Album {
        window: w.downgrade(),
        app,
        origin,
        cues: RefCell::new(vec![vec![]; tracks.len()]),
        tracks,
        lengths,
        joined: Cell::new(false),
        index: Cell::new(index),
        start: Cell::new(None),
    })
    .select(index, None);
    w.present();
}

fn install_messages(player: &Rc<Player>, stage: &gtk::Overlay, controls: &gtk::Box) {
    let toggle = gtk::ToggleButton::with_label(&player.app.tr("弹幕"));
    controls.append(&toggle);
    let layer = gtk::Fixed::builder().can_target(false).build();
    layer.set_overflow(gtk::Overflow::Hidden);
    stage.add_overlay(&layer);
    let labels: Vec<_> = (0..4).map(|lane| {
        let label = gtk::Label::builder().visible(false).can_target(false).build();
        label.add_css_class("osd");
        layer.put(&label,0.0,10.0 + 32.0 * lane as f64);
        label
    }).collect();
    let request = Rc::new(RefCell::new(None::<Arc<Request>>));
    let active = request.clone();
    toggle.connect_unrealize(move |_| {
        if let Some(old) = active.borrow_mut().take() { old.cancel(); }
    });
    let owner = Rc::downgrade(player);
    toggle.connect_toggled(move |button| {
        if let Some(old) = request.borrow_mut().take() { old.cancel(); }
        layer.set_visible(button.is_active());
        let Some(player) = owner.upgrade().filter(|_|button.is_active()) else { return };
        button.set_label(&player.app.tr("弹幕"));
        for label in &labels { label.set_visible(false); }
        let service = player.app.service.clone();
        let key = player.key.clone();
        let current = Request::new();
        *request.borrow_mut() = Some(current.clone());
        let (active, owner, button) = (request.clone(),owner.clone(), button.downgrade());
        let (labels,layer) = (labels.clone(),layer.clone());
        glib::spawn_future_local(async move {
            let cancel = current.clone();
            let rows = gio::spawn_blocking(move || {
                let args = serde_json::json!([key.work_id,{"episodeId":key.chapter_id,"context":{}}]);
                let raw = service.browse(key.source,park_ffi::BrowseMethod::Danmaku,args.to_string(),cancel).ok()?.content?;
                let data: serde_json::Value = serde_json::from_str(&raw).ok()?;
                Some(data["items"].as_array()?.iter().filter_map(|row| Some((
                    row["time"].as_f64()?,row["lane"].as_u64()? as usize,row["text"].as_str()?.to_owned()
                ))).collect::<Vec<_>>())
            }).await;
            let valid = move || active.borrow().as_ref().is_some_and(|v| Arc::ptr_eq(v,&current));
            if !valid() { return; }
            let Ok(Some(rows)) = rows else {
                if let (Some(btn), Some(p)) = (button.upgrade(),owner.upgrade()) {
                    btn.set_active(false);
                    btn.set_label(&p.app.tr("重试弹幕"));
                }
                return;
            };
            if rows.is_empty() { return; }
            glib::timeout_add_local(Duration::from_millis(33),move || {
                let Some(p) = owner.upgrade().filter(|p| valid() && !p.closed.get()) else {
                    return glib::ControlFlow::Break;
                };
                let Some(time) = p.pipeline.query_position::<gst::ClockTime>() else {
                    return glib::ControlFlow::Continue;
                };
                let now = time.mseconds() as f64 / 1000.0;
                let width = layer.width() as f64;
                let mut shown = [false;4];
                let start = rows.partition_point(|row| row.0 <= now - 6.0);
                for (time,lane,text) in rows[start..].iter().take_while(|row| row.0 <= now) {
                    let Some(label) = labels.get(*lane) else { continue };
                    if label.text().as_str() != text { label.set_text(text); }
                    shown[*lane] = true;
                    let x = width - (width + label.width() as f64) * (now - time) / 6.0;
                    layer.move_(label,x,10.0 + 32.0 * *lane as f64);
                }
                for (label,visible) in labels.iter().zip(shown) { label.set_visible(visible); }
                glib::ControlFlow::Continue
            });
        });
    });
}
