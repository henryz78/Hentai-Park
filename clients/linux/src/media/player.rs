use super::{child, downloads, live, voice, App};
use gst::prelude::*;
use gtk::gdk::prelude::DeviceExt as _;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{
    ChapterKey, DownloadBook, OfflineChapter, PlaybackSession, Request,
    SourceFailure, VideoLines,
};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    sync::Arc,
    time::Duration,
};
mod checkpoint;
mod chrome;
mod system;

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
    let window = child(&app, parent, &app.tr("下载"), 360, 220);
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
    next: Option<SequencePlayback>,
    pipeline: gst::Element,
    speed: Cell<f64>,
    live: Cell<bool>,
    paused: Cell<bool>,
    boosted: Cell<bool>,
    audio_only: Cell<bool>,
    boost_label: gtk::Label,
    status: gtk::Label,
    clock: gtk::Label,
    seek: gtk::Scale,
    preview: Cell<bool>,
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
    stopped: Cell<bool>,
    restore_rate: Cell<bool>,
    resume: Cell<u64>,
    private: Cell<bool>,
    writes: RefCell<Arc<Request>>,
    last_saved: Rc<Cell<Option<(i64, u64)>>>,
    pending_save: Rc<Cell<Option<(i64, u64)>>>,
}

impl Player {
    fn release(&self) {
        system::remove(self);
        self.boosted.set(false);
        self.audio_only.set(false);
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
        self.preview.set(false);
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
        self.writes.replace(self.app.playback_writes.borrow().clone());
        let key = self.key.clone();
        let origin = self.origin.clone();
        let prepared = self.next.as_ref().and_then(|state| state.prepared.take());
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
                    Origin::Recording(id, volume, position) => Ok((
                        None,
                        Some(MediaRoute::Playback(
                            store.play_recording_volume(id, volume, request)?,
                        )),
                        private,
                        if private { 0 } else { position.load(std::sync::atomic::Ordering::Relaxed) },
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
                        Some(match prepared {
                            Some(lines) => lines,
                            None => service.video_lines(key.source, key.work_id, key.chapter_id, request)?,
                        }),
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
                            .or_else(|| p.next.as_ref()?.playback.from_start.take().then_some(0))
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

    fn attach(self: &Rc<Self>, route: MediaRoute) {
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
        self.stopped.set(false);
        self.playing.set(!paused);
        system::publish(self);
        self.toggle.set_sensitive(true);
        play_icon(&self.toggle, &self.app, !paused);
    }

    fn stop(&self) {
        if self.stopped.get() {
            return;
        }
        self.save();
        // READY releases the active sinks and resets playback. A flushing seek
        // during an asynchronous pause can block the GTK main loop.
        if self.pipeline.set_state(gst::State::Ready).is_err() {
            self.fail("加载失败");
            return;
        }
        self.playing.set(false);
        self.stopped.set(true);
        self.restore_rate.set(true);
        self.boosted.set(false);
        self.boost_label.set_visible(false);
        self.preview.set(false);
        self.resume.set(0);
        self.seek.set_value(0.);
        self.seek.set_sensitive(false);
        if !self.live.get() {
            self.clock.set_text("0:00");
        }
        play_icon(&self.toggle, &self.app, false);
        system::notify_status(self);
    }

    fn toggle(self: &Rc<Self>) {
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
        self.stopped.set(false);
        self.playing.set(play);
        if let Some(next) = &self.next { next.playback.paused.set(!play); }
        system::publish(self);
        play_icon(&self.toggle, &self.app, play);
        if !play {
            self.save();
        }
    }

    fn hold_rate(&self) -> f64 {
        self.app.pref_i64("videoLongPressSpeed").filter(|v| (2..=4).contains(v)).unwrap_or(2) as f64
    }

    fn tap_seconds(&self) -> i64 {
        self.app.pref_i64("videoDoubleTapSeekSeconds").filter(|v| [5,10,15,30].contains(v)).unwrap_or(5)
    }

    fn current_rate(&self) -> f64 {
        if self.boosted.get() {
            self.hold_rate()
        } else {
            self.speed.get()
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
            if !self.playing.get() || !self.apply_rate(self.hold_rate()) {
                return;
            }
        } else {
            self.apply_rate(self.speed.get());
        }
        self.boosted.set(held);
        self.boost_label.set_label(&format!("{}×",self.hold_rate()));
        self.boost_label.set_visible(held);
        system::notify_status(self);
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

    fn seek_timeline(&self, mut at: u64) {
        if let Some(a) = self.album.as_ref().filter(|a| a.combined()) {
            let mut index = 0;
            {
                let lengths = a.lengths.borrow();
                while index + 1 < lengths.len() && at >= lengths[index] {
                    at -= lengths[index];
                    index += 1;
                }
            }
            if index != a.index.get() {
                a.start_paused.set(!self.playing.get());
                a.select(index, Some(at));
                return;
            }
        }
        self.seek_to(at);
    }

    fn seek_to(&self, seconds: u64) -> bool {
        self.seek_at(gst::ClockTime::from_seconds(seconds))
    }

    fn seek_at(&self, position: gst::ClockTime) -> bool {
        if self.live.get() {
            return false;
        }
        let accepted = self.pipeline
            .seek(
                self.current_rate(),
                // Snapping to the previous keyframe can undo a whole short skip.
                gst::SeekFlags::FLUSH | gst::SeekFlags::ACCURATE,
                gst::SeekType::Set,
                position,
                gst::SeekType::None,
                gst::ClockTime::NONE,
            )
            .is_ok();
        if accepted {
            system::seeked(self, position.useconds() as i64);
        }
        accepted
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
                gst::MessageView::StreamsSelected(selected) => {
                    let audio = selected
                        .streams()
                        .any(|s| s.stream_type().contains(gst::StreamType::AUDIO));
                    let video = selected
                        .streams()
                        .any(|s| s.stream_type().contains(gst::StreamType::VIDEO));
                    self.audio_only.set(audio && !video && !self.live.get());
                }
                gst::MessageView::Eos(_) => {
                    if let Some(a) = self
                        .album
                        .as_ref()
                        .filter(|a| a.autoplay.get() && a.index.get() + 1 < a.tracks.len()
                            && a.window.upgrade().is_some_and(|w| w.is_active() ||
                                (self.app.pref_bool("voiceBackgroundPlayback") && !self.app.incognito())))
                    {
                        self.save();
                        a.start_paused.set(false);
                        a.select(a.index.get() + 1, Some(0));
                        return;
                    }
                    if let Some(next) = &self.next {
                        match (next.ended)() {
                            EndAction::Advanced => return,
                            EndAction::Repeat if self.seek_to(0) => return,
                            _ => {}
                        }
                    }
                    self.save();
                    let _ = self.pipeline.set_state(gst::State::Paused);
                    self.seek_to(0);
                    self.playing.set(false);
                    self.stopped.set(true);
                    system::notify_status(self);
                    play_icon(&self.toggle, &self.app, false);
                }
                gst::MessageView::AsyncDone(_) if !self.stopped.get() => {
                    if let Some(start) = self.next.as_ref().and_then(|state| state.ready.take()) {
                        start();
                    }
                    let restore = self.restore_rate.take();
                    let resume = self.resume.replace(0);
                    if resume > 0 {
                        self.seek_to(resume);
                    } else if restore
                        && self.speed.get() != 1.
                        && !self.apply_rate(self.speed.get())
                    {
                        self.speed.set(1.);
                        if let Some(album) = &self.album {
                            album.speed.set(1.);
                        }
                    }
                    self.status.set_text("");
                }
                _ => {}
            }
        }
        if self.stopped.get() {
            return;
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
        if self.seek.is_sensitive() != (duration > 0) {
            self.seek.set_sensitive(duration > 0);
            system::notify_status(self);
        }
        if duration == 0 {
            self.preview.set(false);
        }
        self.seek.set_range(0., total.max(1) as f64);
        let elapsed = if self.preview.get() {
            self.seek.value() as u64
        } else {
            self.seek
                .set_value(if total > 0 { elapsed as f64 } else { 0. });
            elapsed
        };
        let time = if total > 0 {
            format!("{} / {}", playback_time(elapsed), playback_time(total))
        } else {
            playback_time(elapsed)
        };
        self.seek.update_property(&[gtk::accessible::Property::ValueText(&time)]);
        self.clock.set_text(&time);
        if seconds > 0 && seconds % 5 == 0 {
            self.save();
        }
    }
}

fn playback_time(seconds: u64) -> String {
    let minutes = seconds / 60;
    if minutes >= 60 {
        format!("{}:{:02}:{:02}", minutes / 60, minutes % 60, seconds % 60)
    } else {
        format!("{}:{:02}", minutes, seconds % 60)
    }
}

pub(super) struct SequenceState {
    paused: Cell<bool>,
    volume: Cell<f64>,
    speed: Cell<f64>,
    pub from_start: Cell<bool>,
}

impl Default for SequenceState {
    fn default() -> Self {
        Self {
            paused: Cell::new(false),
            volume: Cell::new(1.0),
            speed: Cell::new(1.0),
            from_start: Cell::new(false),
        }
    }
}

pub(super) struct SequencePlayback {
    pub playback: Rc<SequenceState>,
    pub ended: Box<dyn Fn() -> EndAction>,
    pub ready: RefCell<Option<Box<dyn FnOnce()>>>,
    pub prepared: RefCell<Option<Arc<VideoLines>>>,
}

pub(super) enum EndAction {
    Advanced,
    Repeat,
    Stop,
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
    Recording(String, u32, Arc<std::sync::atomic::AtomicU64>),
}

fn play_icon(button: &gtk::Button, app: &App, playing: bool) {
    button.set_icon_name(if playing {
        "media-playback-pause-symbolic"
    } else {
        "media-playback-start-symbolic"
    });
    let label = app.tr(if playing { "暂停" } else { "播放" });
    button.set_tooltip_text(Some(&label));
    button.update_property(&[gtk::accessible::Property::Label(&label)]);
}

fn audio_view(player: &Rc<Player>) -> gtk::Box {
    let content = gtk::Box::new(gtk::Orientation::Vertical, 16);
    content.set_valign(gtk::Align::Center);
    content.set_margin_start(18);
    content.set_margin_end(18);
    let cover = gtk::Image::from_icon_name("audio-x-generic-symbolic");
    cover.set_pixel_size(56);
    cover.set_halign(gtk::Align::Center);
    cover.add_css_class("park-audio-art");
    content.append(&cover);
    let title = gtk::Label::new(Some(&player.title));
    title.set_ellipsize(gtk::pango::EllipsizeMode::End);
    title.set_wrap(true);
    title.set_lines(2);
    title.set_max_width_chars(48);
    title.set_justify(gtk::Justification::Center);
    title.add_css_class("park-hero-title");
    title.set_tooltip_text(Some(&player.title));
    content.append(&title);
    let transport = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    transport.set_halign(gtk::Align::Center);
    let play = gtk::Button::new();
    play.add_css_class("circular");
    play.add_css_class("suggested-action");
    play.add_css_class("park-audio-play");
    play.set_size_request(56, 56);
    let weak = Rc::downgrade(player);
    play.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.toggle();
        }
    });
    let app = player.app.clone();
    player.toggle.connect_icon_name_notify({
        let button = play.downgrade();
        move |source| {
            if let Some(button) = button.upgrade() {
                play_icon(
                    &button,
                    &app,
                    source.icon_name().as_deref() == Some("media-playback-pause-symbolic"),
                );
            }
        }
    });
    play_icon(&play, &player.app, player.playing.get());
    player
        .toggle
        .bind_property("sensitive", &play, "sensitive")
        .sync_create()
        .build();
    for (offset, name) in [(-15, "快退 {seconds} 秒"), (15, "快进 {seconds} 秒")] {
        let skip = gtk::Button::with_label(if offset < 0 { "−15" } else { "+15" });
        let description = player.app.tr(name).replace("{seconds}", "15");
        skip.set_tooltip_text(Some(&description));
        skip.update_property(&[gtk::accessible::Property::Label(&description)]);
        skip.add_css_class("flat");
        skip.set_size_request(48, 44);
        let weak = Rc::downgrade(player);
        skip.connect_clicked(move |_| {
            if let Some(p) = weak.upgrade() {
                p.skip(offset);
            }
        });
        transport.append(&skip);
        if offset < 0 {
            transport.append(&play);
        }
    }
    content.append(&transport);
    content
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
    let window = child(&app, parent, &title, 860, 540);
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
    next: Option<SequencePlayback>,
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
    picture.add_css_class("park-video-picture");
    picture.set_vexpand(true);
    picture.set_hexpand(true);
    picture.set_can_shrink(true);
    pipeline.set_property("video-sink", &sink);
    let toggle = gtk::Button::new();
    play_icon(&toggle, &app, false);
    let full = gtk::Button::from_icon_name("view-fullscreen-symbolic");
    full.add_css_class("flat");
    full.set_tooltip_text(Some(&app.tr("全屏")));
    full.update_property(&[gtk::accessible::Property::Label(&app.tr("全屏"))]);
    let retry = gtk::Button::with_label(&app.tr("重试"));
    retry.set_visible(false);
    toggle.set_sensitive(false);
    let seek = gtk::Scale::with_range(gtk::Orientation::Horizontal, 0.0, 1.0, 1.0);
    seek.set_draw_value(false);
    seek.update_property(&[gtk::accessible::Property::Label(&app.tr("播放位置"))]);
    seek.set_direction(gtk::TextDirection::Ltr);
    seek.set_hexpand(true);
    let choice = gtk::DropDown::from_strings(&[]);
    choice.set_visible(false);
    let status = gtk::Label::new(None);
    let clock = gtk::Label::new(None);
    clock.set_direction(gtk::TextDirection::Ltr);
    let volume = gtk::VolumeButton::new();
    let level = album.as_ref().map(|a| a.volume.get()).or_else(|| next.as_ref().map(|n| n.playback.volume.get())).unwrap_or(1.);
    volume.set_value(level);
    pipeline.set_property("volume", level);
    volume.set_tooltip_text(Some(&app.tr("音量")));
    let stage = gtk::Overlay::new();
    let surfaces = gtk::Stack::new();
    surfaces.add_named(&picture, Some("video"));
    stage.set_child(Some(&surfaces));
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
    let panel = gtk::Box::new(gtk::Orientation::Vertical, 6);
    panel.set_margin_start(12);
    panel.set_margin_end(12);
    panel.set_margin_top(4);
    panel.set_margin_bottom(10);
    status.set_wrap(true);
    status.set_visible(false);
    status.connect_label_notify(|label| label.set_visible(!label.text().is_empty()));
    outer.append(&panel);
    panel.append(&status);
    let timeline = gtk::MenuButton::builder()
        .label(app.tr("字幕时间轴"))
        .build();
    let track_picker = if let Some(a) = album.clone() {
        let advance = gtk::CheckButton::with_label(&app.tr("自动连播"));
        advance.set_active(a.autoplay.get());
        let state = a.clone();
        advance.connect_toggled(move |b| state.autoplay.set(b.is_active()));
        let background = gtk::CheckButton::with_label(&app.tr("后台播放"));
        background.set_active(app.pref_bool("voiceBackgroundPlayback"));
        let owner = app.clone();
        background.connect_toggled(move |button| {
            let value = button.is_active();
            owner.set_pref_in_memory("voiceBackgroundPlayback", value.into());
            let store = owner.store.clone();
            gio::spawn_blocking(move || store.save_preference("voiceBackgroundPlayback".into(), value.to_string()));
        });
        let options = gtk::Box::new(gtk::Orientation::Horizontal, 10);
        if a.tracks.len() > 1 { options.append(&advance); }
        options.append(&background);
        panel.append(&options);
        let merge = gtk::CheckButton::with_label(&app.tr("合并曲目时间轴与字幕"));
        merge.set_active(a.joined.get());
        merge
            .bind_property("active", &timeline, "visible")
            .sync_create()
            .build();
        let state = a.clone();
        merge.connect_toggled(move |b| state.joined.set(b.is_active()));
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 10);
        let titles = a.tracks.iter().map(|t| t.1.as_str()).collect::<Vec<_>>();
        let picker = gtk::DropDown::from_strings(&titles);
        picker.set_hexpand(true);
        picker.set_tooltip_text(Some(&app.tr("当前曲目")));
        picker.set_selected(a.index.get() as u32);
        picker.set_enable_search(titles.len() > 8);
        line.append(&picker);
        line.append(&merge);
        panel.append(&line);
        Some(picker)
    } else {
        None
    };
    panel.append(&seek);
    for button in [&toggle, &retry] {
        controls.append(button);
    }
    controls.append(&volume);
    clock.set_hexpand(true);
    clock.set_halign(gtk::Align::Start);
    controls.append(&clock);
    let control_strip = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .child(&controls)
        .build();
    panel.append(&control_strip);
    panel.append(&choice);
    let speed = album.as_ref().map(|a| a.speed.get()).or_else(|| next.as_ref().map(|n| n.playback.speed.get())).unwrap_or(1.);
    let player = Rc::new(Player {
        root: outer.downgrade(),
        web: Cell::new(false),
        app,
        key,
        title,
        origin,
        captions,
        paused: Cell::new(album.as_ref().is_some_and(|a| a.start_paused.take()) || next.as_ref().is_some_and(|n| n.playback.paused.get())),
        album,
        next,
        pipeline,
        live: Cell::new(false),
        boosted: Cell::new(false),
        audio_only: Cell::new(false),
        boost_label,
        speed: Cell::new(speed),
        status,
        clock,
        seek: seek.clone(),
        preview: Cell::new(false),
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
        stopped: Cell::new(false),
        restore_rate: Cell::new(speed != 1.),
        resume: Cell::new(0),
        private: Cell::new(true),
        writes: RefCell::new(Request::new()),
        last_saved: Default::default(),
        pending_save: Default::default(),
    });
    if let Some(picker) = track_picker {
        let weak = Rc::downgrade(&player);
        picker.connect_selected_notify(move |picker| {
            let Some(p) = weak.upgrade() else { return };
            if let Some(album) = &p.album {
                let index = picker.selected() as usize;
                if index < album.tracks.len() && index != album.index.get() {
                    album.start_paused.set(!p.playing.get());
                    album.select(index, None);
                }
            }
        });
    }
    let rate = gtk::DropDown::from_strings(&["0.5×", "0.75×", "1×", "1.25×", "1.5×", "2×"]);
    rate.set_tooltip_text(Some(&player.app.tr("倍速")));
    const RATES: [f64; 6] = [0.5, 0.75, 1., 1.25, 1.5, 2.];
    rate.set_selected(RATES.iter().position(|v| *v == speed).unwrap_or(2) as u32);
    let weak = Rc::downgrade(&player);
    rate.connect_selected_notify(move |select| {
        if let Some(p) = weak.upgrade() {
            let Some(&value) = RATES.get(select.selected() as usize) else {
                return;
            };
            if p.speed.get() == value {
                return;
            }
            p.boost(false);
            if p.apply_rate(value) {
                p.speed.set(value);
                if let Some(next) = &p.next { next.playback.speed.set(value); }
                if let Some(album) = &p.album {
                    album.speed.set(value);
                }
                system::notify_status(&p);
            } else {
                select.set_selected(
                    RATES.iter().position(|v| *v == p.speed.get()).unwrap_or(2) as u32
                );
            }
        }
    });
    controls.append(&rate);
    controls.append(&full);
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
        panel.append(&timeline);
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
                        } else if let Some(p) = p.upgrade() {
                            album.start_paused.set(!p.playing.get());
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
    // Observe the sequence in capture phase without claiming GtkRange's drag.
    let input = gtk::EventControllerLegacy::new();
    input.set_propagation_phase(gtk::PropagationPhase::Capture);
    input.connect_event(move |_, event| {
        if let Some(p) = weak.upgrade() {
            match event.event_type() {
                gdk::EventType::ButtonPress | gdk::EventType::TouchBegin => p.preview.set(true),
                gdk::EventType::ButtonRelease | gdk::EventType::TouchEnd if p.preview.take() => {
                    p.seek_timeline(p.seek.value() as u64);
                }
                gdk::EventType::TouchCancel | gdk::EventType::GrabBroken => p.preview.set(false),
                _ => {}
            }
        }
        glib::Propagation::Proceed
    });
    seek.add_controller(input);
    let weak = Rc::downgrade(&player);
    seek.connect_change_value(move |_, _, value| {
        if let Some(p) = weak.upgrade().filter(|p| !p.preview.get()) {
            p.seek_timeline(value.max(0.) as u64);
        }
        glib::Propagation::Proceed
    });
    let weak = Rc::downgrade(&player);
    volume.connect_value_changed(move |_, value| {
        if let Some(p) = weak.upgrade() {
            p.pipeline.set_property("volume", value);
            if let Some(next) = &p.next { next.playback.volume.set(value); }
            if let Some(album) = &p.album {
                album.volume.set(value);
            }
            system::notify_status(&p);
        }
    });
    let win = window.downgrade();
    let button = full.downgrade();
    let language = player.app.clone();
    let changed = window.connect_fullscreened_notify(move |window| {
        if window.is_fullscreen() {
            window.add_css_class("park-fullscreen-video");
        } else {
            window.remove_css_class("park-fullscreen-video");
        }
        if let Some(button) = button.upgrade() {
            let (name, label) = if window.is_fullscreen() {
                ("view-restore-symbolic", "退出全屏")
            } else {
                ("view-fullscreen-symbolic", "全屏")
            };
            button.set_icon_name(name);
            button.set_tooltip_text(Some(&language.tr(label)));
            button.update_property(&[gtk::accessible::Property::Label(&language.tr(label))]);
        }
    });
    let changed = RefCell::new(Some(changed));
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
    let pending = Rc::new(RefCell::new(None::<glib::SourceId>));
    let click = pending.clone();
    tap.connect_pressed(move |_, _, _, _| {
        if let Some(id) = click.borrow_mut().take() {
            id.remove();
        }
        if let Some(area) = area.upgrade() {
            area.grab_focus();
        }
    });
    let win = window.downgrade();
    let area = picture.downgrade();
    let click = pending.clone();
    tap.connect_released(move |gesture, count, x, _| {
        let (Some(p), Some(area), Some(w)) = (weak.upgrade(), area.upgrade(), win.upgrade()) else {
            return;
        };
        let touch = gesture
            .current_event_device()
            .is_some_and(|device| device.source() == gdk::InputSource::Touchscreen);
        if count == 1 && !touch {
            let delay = area.settings().gtk_double_click_time().max(1) as u64;
            let (weak, win, timer) = (weak.clone(), win.clone(), click.clone());
            let id = glib::timeout_add_local_once(Duration::from_millis(delay), move || {
                timer.borrow_mut().take();
                if let Some(p) = weak.upgrade().filter(|p| !p.closed.get() && !p.web.get()) {
                    if win.upgrade().is_some_and(|w| w.is_active()) {
                        p.toggle();
                    }
                }
            });
            click.replace(Some(id));
        } else if count == 2 {
            if !touch {
                fullscreen(&w);
                return;
            }
            let fraction = x / f64::from(area.width().max(1));
            if fraction < 0.2 {
                p.skip(-p.tap_seconds());
            } else if fraction > 0.8 {
                p.skip(p.tap_seconds());
            } else {
                p.toggle();
            }
        }
    });
    let cancel = pending.clone();
    outer.connect_unmap(move |_| {
        if let Some(id) = cancel.borrow_mut().take() {
            id.remove();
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
        if let Some(id) = pending.borrow_mut().take() {
            id.remove();
        }
        if let Some(p) = active.upgrade().filter(|_| !w.is_active()) {
            if p.album.is_some() && (!p.app.pref_bool("voiceBackgroundPlayback") || p.app.incognito()) {
                p.paused.set(true);
                if p.playing.get() { p.toggle(); }
            }
            p.boost(false);
            p.preview.set(false);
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
            gdk::Key::f if !p.audio_only.get() => fullscreen(&w),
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
    surfaces.add_named(&audio_view(&player), Some("audio"));
    let overlay = chrome::Chrome::install(&stage, outer, &panel, &picture);
    let surface = surfaces.downgrade();
    let fullscreen_button = full.downgrade();
    let speed_picker = rate.clone();
    let weak = Rc::downgrade(&player);
    glib::timeout_add_local(Duration::from_millis(200), move || {
        let Some(p) = weak.upgrade().filter(|p| !p.closed.get()) else {
            return glib::ControlFlow::Break;
        };
        if p.web.get() {
            return glib::ControlFlow::Break;
        }
        p.tick();
        let audio = p.audio_only.get();
        if RATES.get(speed_picker.selected() as usize) != Some(&p.speed.get()) {
            let index = RATES.iter().position(|v| *v == p.speed.get()).unwrap_or(2);
            speed_picker.set_selected(index as u32);
        }
        if let (Some(surface), Some(full)) = (surface.upgrade(), fullscreen_button.upgrade()) {
            let name = if audio { "audio" } else { "video" };
            if surface.visible_child_name().as_deref() != Some(name) {
                surface.set_visible_child_name(name);
                full.set_visible(!audio);
                p.toggle.set_visible(!audio);
            }
        }
        overlay.update(!audio && p.playing.get() && !p.retry.is_visible());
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
        if let Some(window) = owner.upgrade() {
            if let Some(id) = handler.take() {
                window.disconnect(id);
            }
            window.remove_css_class("park-fullscreen-video");
            if let Some(id) = changed.take() {
                window.disconnect(id);
            }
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
    autoplay: Cell<bool>,
    index: Cell<usize>,
    start: Cell<Option<u64>>,
    start_paused: Cell<bool>,
    // These belong to the listening session, not the individual pipeline.
    speed: Cell<f64>,
    volume: Cell<f64>,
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
    let w = child(&app, parent, &tracks[index].1, 860, 540);
    let lengths = RefCell::new(vec![0; tracks.len()]);
    Rc::new(Album {
        window: w.downgrade(),
        app,
        origin,
        cues: RefCell::new(vec![vec![]; tracks.len()]),
        tracks,
        lengths,
        joined: Cell::new(false),
        autoplay: Cell::new(true),
        index: Cell::new(index),
        start: Cell::new(None),
        start_paused: Cell::new(false),
        speed: Cell::new(1.),
        volume: Cell::new(1.),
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
