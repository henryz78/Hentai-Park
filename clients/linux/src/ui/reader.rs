use super::*;
use park_ffi::{ChapterImages, PageImage, PageTurn, StorageError};
use std::{
    cell::Cell,
    time::{SystemTime, UNIX_EPOCH},
};
mod strip;
mod text;

// Decoding is CPU- and I/O-bound. Only the immutable pixel buffer crosses
// threads. GTK owns the texture and drops it as soon as the page changes.
pub(super) struct Pixels {
    width: i32,
    height: i32,
    stride: usize,
    alpha: bool,
    bytes: glib::Bytes,
    pub(super) metadata: String,
}

#[derive(Default, Clone, Copy)]
pub(super) struct PageFilter {
    grayscale: bool,
    invert: bool,
    dim: f64,
    warm: f64,
}

impl PageFilter {
    pub(super) fn read(app: &App) -> Self {
        Self {
            grayscale: app.pref_bool("readerGrayscale"),
            invert: app.pref_bool("readerInvert"),
            dim: app.pref_f64("readerDim").unwrap_or_default().clamp(0., 0.8),
            warm: app
                .pref_f64("readerWarm")
                .unwrap_or_default()
                .clamp(0., 0.5),
        }
    }

    // Work on decoded page bytes only. Keep alpha, caches and exports intact.
    pub(super) fn apply(self, bytes: &mut [u8], channels: usize) {
        if !self.grayscale && !self.invert && self.dim == 0. && self.warm == 0. {
            return;
        }
        let mut table = [[0u8; 256]; 3];
        for (channel, tint) in [255., 152., 0.].into_iter().enumerate() {
            for (index, value) in table[channel].iter_mut().enumerate() {
                let base = if self.invert { 255 - index } else { index };
                *value = (base as f64 * (1. - self.dim) * (1. - self.warm) + tint * self.warm)
                    .round() as u8;
            }
        }
        for pixel in bytes.chunks_exact_mut(channels) {
            if self.grayscale {
                let y = (54 * u32::from(pixel[0])
                    + 183 * u32::from(pixel[1])
                    + 19 * u32::from(pixel[2])
                    + 128)
                    >> 8;
                pixel[..3].fill(y as u8);
            }
            for c in 0..3 {
                pixel[c] = table[c][pixel[c] as usize];
            }
        }
    }
}

impl Pixels {
    pub(super) fn decode_cover(
        image: Arc<PageImage>,
        thumbnail: bool,
        region: Option<[u32; 4]>,
        blur: bool,
    ) -> UiResult<Self> {
        Self::decode_with(image, thumbnail, region, blur, PageFilter::default())
    }
    fn page(image: Arc<PageImage>, filter: PageFilter) -> UiResult<Self> {
        Self::decode_with(image, false, None, false, filter)
    }
    fn decode_with(
        image: Arc<PageImage>,
        thumbnail: bool,
        region: Option<[u32; 4]>,
        blur: bool,
        filter: PageFilter,
    ) -> UiResult<Self> {
        let path = image.path().map_err(|_| "加载失败")?;
        let open = || {
            image::ImageReader::open(&path)
                .and_then(|r| r.with_guessed_format())
                .map_err(|_| "无法读取文件，请重试")
        };
        let source = open()?;
        let format = source
            .format()
            .and_then(|f| f.extensions_str().first().copied())
            .unwrap_or("image");
        let (w, h) = source.into_dimensions().map_err(|_| {
            image.invalidate();
            "服务器返回的不是图片"
        })?;
        if w == 0 || h == 0 || u64::from(w) * u64::from(h) > 64_000_000 {
            return Err("服务器返回的不是图片");
        }
        let bitmap = open()?.decode().map_err(|_| {
            image.invalidate();
            "服务器返回的不是图片"
        })?;
        let bitmap = if let Some([x, y, width, height]) = region {
            if width == 0
                || height == 0
                || x.checked_add(width).is_none_or(|right| right > w)
                || y.checked_add(height).is_none_or(|bottom| bottom > h)
            {
                return Err("服务器返回的不是图片");
            }
            bitmap.crop_imm(x, y, width, height)
        } else {
            bitmap
        };
        let bitmap = if blur {
            bitmap.thumbnail(28, 32).blur(2.8)
        } else if thumbnail {
            bitmap.thumbnail(640, 720)
        } else {
            bitmap
        };
        let width = bitmap.width() as i32;
        let height = bitmap.height() as i32;
        let alpha = bitmap.color().has_alpha();
        let (stride, mut bytes) = if alpha {
            (4, bitmap.into_rgba8().into_raw())
        } else {
            (3, bitmap.into_rgb8().into_raw())
        };
        filter.apply(&mut bytes, stride);
        Ok(Self {
            width,
            height,
            stride: width as usize * stride,
            alpha,
            bytes: glib::Bytes::from_owned(bytes),
            metadata: format!("{} · {} × {}", format.to_uppercase(), w, h),
        })
    }
    pub(super) fn texture(self) -> gdk::MemoryTexture {
        let format = if self.alpha {
            gdk::MemoryFormat::R8g8b8a8
        } else {
            gdk::MemoryFormat::R8g8b8
        };
        gdk::MemoryTexture::new(self.width, self.height, format, &self.bytes, self.stride)
    }
}

pub fn offline_reader(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    open_book(parent, app, key, title, true, false, Rc::default());
}

#[derive(Clone)]
struct ChapterCursor {
    picker: glib::WeakRef<gtk::DropDown>,
    entries: Rc<Vec<(String, String)>>,
    offset: Rc<Cell<Option<i64>>>,
}

impl ChapterCursor {
    fn select(&self, index: usize, offset: i64) -> bool {
        let Some(picker) = self.picker.upgrade() else {
            return false;
        };
        if index >= self.entries.len() || picker.selected() as usize == index {
            return false;
        }
        self.offset.set(Some(offset));
        picker.set_selected(index as u32);
        true
    }
}

pub fn open_book(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
    novel: bool,
    chapters: Rc<Vec<(String, String)>>,
) {
    let keep = if novel {
        "novelKeepScreenOn"
    } else {
        "keepScreenOn"
    };
    let window = reader_window(parent, &title, app.pref_bool(keep));
    let root = column(4);
    let content = column(6);
    content.set_vexpand(true);
    window.set_child(Some(&root));
    let scope = Scope::default();
    let cancel = scope.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    let host = window.downgrade();
    let body = content.downgrade();
    let owner = app.clone();
    let chapter = key.clone();
    let labels = chapters
        .iter()
        .map(|row| row.1.as_str())
        .collect::<Vec<_>>();
    let picker = gtk::DropDown::from_strings(&labels);
    let cursor = ChapterCursor {
        picker: picker.downgrade(),
        entries: chapters.clone(),
        offset: Rc::default(),
    };
    let open = move |id: String, title: String| {
        let (Some(window), Some(content)) = (host.upgrade(), body.upgrade()) else {
            return;
        };
        scope.cancel();
        clear(&content);
        window.set_title(Some(&title));
        let target = ChapterKey {
            chapter_id: id,
            ..chapter.clone()
        };
        if novel {
            text::load(
                &scope,
                content,
                owner.clone(),
                target,
                title,
                offline,
                cursor.offset.take(),
                cursor.clone(),
            );
        } else {
            load_chapter(
                window,
                content,
                scope.clone(),
                owner.clone(),
                target,
                title,
                offline,
            );
        }
    };
    open(key.chapter_id.clone(), title);
    if chapters.len() > 1 {
        let nav = row(8);
        picker.set_enable_search(true);
        picker.set_hexpand(true);
        picker.set_tooltip_text(Some(&app.tr("章节目录")));
        let initial = chapters
            .iter()
            .position(|c| c.0 == key.chapter_id)
            .unwrap_or(0);
        picker.set_selected(initial as u32);
        let prev = gtk::Button::with_label(&app.tr("上一章"));
        let next = gtk::Button::with_label(&app.tr("下一章"));
        prev.set_sensitive(initial > 0);
        next.set_sensitive(initial + 1 < chapters.len());
        for (button, delta) in [(&prev, -1), (&next, 1)] {
            let target = picker.downgrade();
            button.connect_clicked(move |_| {
                if let Some(picker) = target.upgrade() {
                    picker.set_selected(picker.selected().saturating_add_signed(delta));
                }
            });
        }
        nav.append(&prev);
        nav.append(&picker);
        nav.append(&next);
        picker.connect_selected_notify(move |picker| {
            let index = picker.selected() as usize;
            if let Some((id, title)) = chapters.get(index) {
                prev.set_sensitive(index > 0);
                next.set_sensitive(index + 1 < chapters.len());
                open(id.clone(), title.clone());
            }
        });
        root.append(&nav);
    }
    root.append(&content);
    window.present();
}

fn reader_window(
    parent: &gtk::ApplicationWindow,
    title: &str,
    keep_screen_on: bool,
) -> gtk::Window {
    let window = gtk::Window::builder()
        .title(title)
        .transient_for(parent)
        .destroy_with_parent(true)
        .modal(true)
        .default_width(900)
        .default_height(720)
        .build();
    window.set_titlebar(Some(&gtk::HeaderBar::new()));
    if keep_screen_on {
        if let Some(application) = parent.application() {
            let cookie = application.inhibit(
                Some(parent),
                gtk::ApplicationInhibitFlags::IDLE,
                Some("HentaiPark reader"),
            );
            if cookie != 0 {
                window.connect_close_request(move |_| {
                    application.uninhibit(cookie);
                    glib::Propagation::Proceed
                });
            }
        }
    }
    window
}

fn load_chapter(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
) {
    loading(&content, &app);
    let (store, service, identity) = (app.store.clone(), app.service.clone(), key.clone());
    let cache = app.cache.to_string_lossy().into_owned();
    scope.clone().run(
        move |r| {
            let images = match store.chapter_images(identity.clone(), cache) {
                Ok(images) => images,
                Err(StorageError::UnavailableDownload) if !offline => service
                    .comic_chapter(store.clone(), identity.clone(), r)
                    .map_err(source_error)?,
                Err(_) => return Err("加载失败"),
            };
            let mode = store
                .reader_mode(identity.clone())
                .map_err(|_| "加载失败")?;
            let index = store
                .read(identity)
                .map_err(|_| "加载失败")?
                .map(|p| p.page_index)
                .unwrap_or_default();
            Ok((images, index, mode))
        },
        move |result| match result {
            Ok((images, index, mode)) => {
                let count = images.count();
                if count <= 0 {
                    clear(&content);
                    content.append(&label(&app.tr("暂无内容")));
                    return;
                }
                let mode = mode
                    .or_else(|| app.pref("readerMode").as_i64().map(|n| n as i32))
                    .unwrap_or(1);
                if mode == 0 {
                    strip::show(
                        window, content, scope, app, key, title, images, index, offline,
                    );
                    return;
                }
                clear(&content);
                let tools = row(8);
                margins(&tools, 6);
                tools.set_halign(gtk::Align::Center);

                let picture = gtk::Picture::new();
                let picture2 = gtk::Picture::new();
                picture.set_can_shrink(true);
                picture2.set_can_shrink(true);
                picture.set_valign(gtk::Align::Center);
                picture2.set_valign(gtk::Align::Center);
                picture2.set_visible(false);
                let pictures = row(4);
                pictures.set_halign(gtk::Align::Center);
                pictures.append(&picture);
                pictures.append(&picture2);
                let viewport = gtk::ScrolledWindow::builder()
                    .hexpand(true)
                    .vexpand(true)
                    .child(&pictures)
                    .build();
                let chrome = mount_canvas(&content, &viewport, &tools);
                let message = column(4);
                content.append(&message);
                let spin = gtk::SpinButton::with_range(1.0, count as f64, 1.0);
                spin.set_value((index.clamp(0, i64::from(count - 1)) + 1) as f64);
                let prev = gtk::Button::with_label(&app.tr("上一页"));
                let next = gtk::Button::with_label(&app.tr("下一页"));
                tools.append(&prev);
                spin.update_property(&[gtk::accessible::Property::Label(&app.tr("页码"))]);
                tools.append(&spin);
                let position = gtk::ProgressBar::new();
                position.set_fraction(spin.value() / count as f64);
                position.set_visible(count > 1);
                position.update_property(&[gtk::accessible::Property::Label(&app.tr("阅读进度"))]);
                content.append(&position);
                tools.append(&gtk::Label::new(Some(&format!("/ {count}"))));
                tools.append(&next);
                {
                    let (w, c, s, a, k, t) = (
                        window.downgrade(),
                        content.downgrade(),
                        scope.clone(),
                        app.clone(),
                        key.clone(),
                        title.clone(),
                    );
                    tools.append(&button(&a.tr("上下滚动（条漫）"), move || {
                        let (Some(window), Some(content)) = (w.upgrade(), c.upgrade()) else {
                            return;
                        };
                        switch_mode(
                            window,
                            content,
                            s.clone(),
                            a.clone(),
                            k.clone(),
                            t.clone(),
                            offline,
                            0,
                        )
                    }));
                }
                let reader = Rc::new(Reader {
                    app: app.clone(),
                    key,
                    title,
                    scope,
                    images,
                    picture,
                    picture2,
                    message,
                    prev: prev.clone(),
                    next: next.clone(),
                    zoom: Cell::new(1.0),
                    zoom_reset: gtk::Button::with_label("100%"),
                    index: Cell::new(index as i32),
                    dual: Cell::new(false),
                    cover: Cell::new(app.pref("readerCoverSingle") != false),
                    stride: Cell::new(1),
                    wide: RefCell::default(),
                    rtl: mode == 2,
                    split: Cell::new(false),
                    second_half: Cell::new(false),
                    backward: Cell::new(false),
                });
                let weak = Rc::downgrade(&reader);
                attach_zoom(&viewport, move |step| {
                    if let Some(r) = weak.upgrade() {
                        r.set_zoom(r.zoom.get() + step);
                    }
                });
                let zoom_out = gtk::Button::with_label("−");
                let zoom_in = gtk::Button::with_label("+");
                let zoom_reset = &reader.zoom_reset;
                let dual = gtk::ToggleButton::with_label(&app.tr("双页"));
                let zoom = row(0);
                zoom.add_css_class("linked");
                for (button, title) in [(&zoom_out, "缩小"), (zoom_reset, "重置缩放"), (&zoom_in, "放大")] {
                    let name = app.tr(title);
                    button.set_tooltip_text(Some(&name));
                    button.update_property(&[gtk::accessible::Property::Label(&name)]);
                    zoom.append(button);
                }
                tools.append(&gtk::Separator::new(gtk::Orientation::Vertical));
                tools.append(&zoom);
                {
                    let r = reader.clone();
                    zoom_out.connect_clicked(move |_| {
                        r.set_zoom(r.zoom.get() - 0.1);
                    });
                }
                {
                    let r = reader.clone();
                    zoom_in.connect_clicked(move |_| {
                        r.set_zoom(r.zoom.get() + 0.1);
                    });
                }
                {
                    let weak = Rc::downgrade(&reader);
                    zoom_reset.connect_clicked(move |_| {
                        let Some(r) = weak.upgrade() else { return };
                        r.set_zoom(1.0);
                    });
                }
                dual.set_tooltip_text(Some(&app.tr("双页阅读")));
                tools.append(&dual);
                let cover = gtk::CheckButton::with_label(&app.tr("首页单独显示"));
                cover.set_active(reader.cover.get());
                cover.set_visible(false);
                tools.append(&cover);
                let owner = reader.clone();
                cover.connect_toggled(move |button| {
                    owner.cover.set(button.is_active());
                    show_image(owner.clone(), owner.index.get());
                });
                {
                    let r = reader.clone();
                    dual.connect_toggled(move |button| {
                        r.dual.set(button.is_active());
                        cover.set_visible(button.is_active());
                        show_image(r.clone(), r.index.get());
                    });
                }
                {
                    let r = Rc::downgrade(&reader);
                    let s = spin.downgrade();
                    prev.connect_clicked(move |_| {
                        if let (Some(r), Some(s)) = (r.upgrade(), s.upgrade()) {
                            r.turn(&s, -1);
                        }
                    });
                }
                {
                    let r = Rc::downgrade(&reader);
                    let s = spin.downgrade();
                    next.connect_clicked(move |_| {
                        if let (Some(r), Some(s)) = (r.upgrade(), s.upgrade()) {
                            r.turn(&s, 1);
                        }
                    });
                }
                let r = reader.clone();
                spin.connect_value_changed(move |s| {
                    position.set_fraction(s.value() / count as f64);
                    show_image(r.clone(), s.value_as_int() - 1);
                });
                let weak_reader = Rc::downgrade(&reader);
                let target = spin.downgrade();
                attach_taps(&viewport, &chrome, &app, mode, move |step| {
                    if let (Some(r), Some(s)) = (weak_reader.upgrade(), target.upgrade()) {
                        r.turn(&s, step);
                    }
                });
                let keys = gtk::EventControllerKey::new();
                let weak = window.downgrade();
                let s = spin.downgrade();
                let weak_reader = Rc::downgrade(&reader);
                keys.connect_key_pressed(move |_, key, _, flags| {
                    let Some(w) = weak.upgrade() else {
                        return glib::Propagation::Proceed;
                    };
                    let Some(s) = s.upgrade() else {
                        return glib::Propagation::Proceed;
                    };
                    if !w.is_active()
                        || s.has_focus()
                        || flags.intersects(
                            gdk::ModifierType::CONTROL_MASK
                                | gdk::ModifierType::ALT_MASK
                                | gdk::ModifierType::SUPER_MASK,
                        )
                    {
                        return glib::Propagation::Proceed;
                    }
                    if key == gdk::Key::Escape {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.close()
                        }
                    } else if key == gdk::Key::F11 {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.fullscreen()
                        }
                    } else if key == gdk::Key::plus || key == gdk::Key::equal {
                        if let Some(reader) = weak_reader.upgrade() {
                            reader.set_zoom(reader.zoom.get() + 0.1);
                        }
                        return glib::Propagation::Stop;
                    } else if key == gdk::Key::minus {
                        if let Some(reader) = weak_reader.upgrade() {
                            reader.set_zoom(reader.zoom.get() - 0.1);
                        }
                        return glib::Propagation::Stop;
                    } else if !flags.is_empty() || s.has_focus() {
                        return glib::Propagation::Proceed;
                    } else if key == gdk::Key::Page_Down
                        || key == gdk::Key::space
                        || key
                            == if mode == 2 {
                                gdk::Key::Left
                            } else {
                                gdk::Key::Right
                            }
                    {
                        if let Some(r) = weak_reader.upgrade() {
                            r.turn(&s, 1);
                        }
                    } else if matches!(key, gdk::Key::Left | gdk::Key::Right | gdk::Key::Page_Up) {
                        if let Some(r) = weak_reader.upgrade() {
                            r.turn(&s, -1);
                        }
                    } else {
                        return glib::Propagation::Proceed;
                    }
                    glib::Propagation::Stop
                });
                window.add_controller(keys.clone());
                let weak = window.downgrade();
                // Toggling chrome unmaps the spin button, not the chapter.
                viewport.connect_unrealize(move |_| {
                    if let Some(w) = weak.upgrade() {
                        w.remove_controller(&keys);
                    }
                });
                show_image(reader, spin.value_as_int() - 1);
            }
            Err(e) => {
                let c = content.clone();
                failure(&content, &app.clone(), e, move || {
                    load_chapter(
                        window.clone(),
                        c.clone(),
                        scope.clone(),
                        app.clone(),
                        key.clone(),
                        title.clone(),
                        offline,
                    )
                });
            }
        },
    );
}

fn switch_mode(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
    mode: i32,
) {
    scope.cancel();
    let store = app.store.clone();
    let identity = key.clone();
    scope.clone().run(
        move |_| {
            store
                .set_reader_mode(identity, Some(mode))
                .map_err(|_| "操作失败，请重试")
        },
        move |result| match result {
            Ok(()) => load_chapter(window, content, scope, app, key, title, offline),
            Err(e) => content.append(&label(&app.tr(e))),
        },
    );
}

fn save_position(
    app: &Rc<App>,
    key: &ChapterKey,
    title: &str,
    index: i64,
    count: i64,
    finished: bool,
    message: &gtk::Box,
) {
    if app.incognito() {
        return;
    }
    let turn = PageTurn {
        key: key.clone(),
        history_chapter_id: Some(key.chapter_id.clone()),
        chapter_title: Some(title.to_owned()),
        page_index: index,
        page_count: count,
        updated_ms: now(),
    };
    let store = app.store.clone();
    let hold = gio::Application::default().map(|a| a.hold());
    let message = message.downgrade();
    let app = app.clone();
    glib::spawn_future_local(async move {
        let saved = gio::spawn_blocking(move || {
            store.save_reading_progress(turn, finished, Request::new())
        }).await;
        if !matches!(saved, Ok(Ok(_))) {
            if let Some(m) = message.upgrade() {
                m.append(&label(&app.tr("操作失败，请重试")));
            }
        }
        drop(hold);
    });
}

fn tap_step(layout: i64, x: f64, y: f64, flip_x: bool, flip_y: bool) -> i32 {
    let x = if flip_x { 1. - x } else { x };
    let y = if flip_y { 1. - y } else { y };
    let (a, b) = (1. / 3., 2. / 3.);
    let middle = (a..=b).contains(&x);
    match layout {
        1 if !middle => {
            if x < a {
                -1
            } else {
                1
            }
        }
        2 if middle && (a..=b).contains(&y) => 0,
        2 if y < a || x < a && y <= b => -1,
        2 => 1,
        3 if y >= a => {
            if x < a {
                -1
            } else {
                1
            }
        }
        4 if !middle => 1,
        4 if y > b => -1,
        _ => 0,
    }
}

fn half_bounds(width: usize, right: bool) -> std::ops::Range<usize> {
    if right {
        width / 2..width
    } else {
        0..width / 2
    }
}

fn attach_zoom(scroll: &gtk::ScrolledWindow, change: impl Fn(f64) + 'static) {
    let wheel = gtk::EventControllerScroll::new(gtk::EventControllerScrollFlags::VERTICAL);
    wheel.set_propagation_phase(gtk::PropagationPhase::Capture);
    wheel.connect_scroll(move |event, _, dy| {
        if !event.current_event_state().contains(gdk::ModifierType::CONTROL_MASK) {
            return glib::Propagation::Proceed;
        }
        change(-dy.clamp(-1., 1.) * 0.1);
        glib::Propagation::Stop
    });
    scroll.add_controller(wheel);
}

// Keep the image allocation stable while the tool strip is shown or hidden.
fn mount_canvas(
    content: &gtk::Box,
    view: &gtk::ScrolledWindow,
    tools: &gtk::Box,
) -> gtk::ScrolledWindow {
    let stage = gtk::Overlay::new();
    stage.set_vexpand(true);
    stage.set_child(Some(view));
    let chrome = gtk::ScrolledWindow::builder()
        .valign(gtk::Align::Start)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .child(tools)
        .build();
    chrome.add_css_class("background");
    stage.add_overlay(&chrome);
    content.append(&stage);
    chrome
}

fn attach_taps(
    scroll: &gtk::ScrolledWindow,
    chrome: &gtk::ScrolledWindow,
    app: &App,
    mode: i32,
    turn: impl Fn(i32) + 'static,
) {
    let enabled = app.pref_bool("tapToPage");
    let chrome = chrome.downgrade();
    let mut layout = app.pref_i64("readerTapLayout").unwrap_or(0);
    if layout == 0 {
        layout = if mode == 0 { 2 } else { 1 };
    }
    let flip_x = (mode == 2) != app.pref_bool("readerTapInvertH");
    let flip_y = app.pref_bool("readerTapInvertV");
    let tap = gtk::GestureClick::new();
    tap.set_button(1);
    let weak = scroll.downgrade();
    let origin = Rc::new(Cell::new(None));
    let press = origin.clone();
    tap.connect_pressed(move |_, _, x, y| press.set(Some((x, y))));
    let drag = origin.clone();
    tap.connect_stopped(move |_| drag.set(None));
    tap.connect_released(move |_, n, x, y| {
        let Some((start_x, start_y)) = origin.take() else {
            return;
        };
        let Some(view) = weak.upgrade() else {
            return;
        };
        if n != 1
            || (x - start_x).hypot(y - start_y) > 8.
            || view.width() <= 0
            || view.height() <= 0
        {
            return;
        }
        let step = tap_step(
            layout,
            x / view.width() as f64,
            y / view.height() as f64,
            flip_x,
            flip_y,
        );
        if enabled && step != 0 {
            turn(step);
        } else if let Some(bar) = chrome.upgrade() {
            bar.set_visible(!bar.is_visible());
        }
    });
    scroll.add_controller(tap);
}

fn preload_pages(app: &App) -> i32 {
    app.pref_u64("preloadPages").unwrap_or(2).min(10) as i32
}

// Warm the shared file cache in reading order. Only visible pages need decoded GTK textures.
fn prefetch(
    scope: &Scope,
    images: &Arc<ChapterImages>,
    edge: i32,
    backward: bool,
    pages: i32,
    crop: bool,
) {
    if pages == 0 {
        return;
    }
    let images = images.clone();
    let count = images.count();
    scope.run(
        move |request| {
            for n in 1..=pages {
                let next = if backward {
                    edge - n
                } else {
                    edge.saturating_add(n)
                };
                if !(0..count).contains(&next)
                    || images.image(next, crop, true, request.clone()).is_err()
                {
                    break;
                }
            }
            Ok(())
        },
        |_| {},
    );
}

struct Reader {
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    scope: Scope,
    images: Arc<ChapterImages>,
    picture: gtk::Picture,
    picture2: gtk::Picture,
    message: gtk::Box,
    prev: gtk::Button,
    next: gtk::Button,
    zoom: Cell<f64>,
    zoom_reset: gtk::Button,
    index: Cell<i32>,
    dual: Cell<bool>,
    cover: Cell<bool>,
    stride: Cell<i32>,
    wide: RefCell<std::collections::HashSet<i32>>,
    rtl: bool,
    split: Cell<bool>,
    second_half: Cell<bool>,
    backward: Cell<bool>,
}

impl Reader {
    fn turn(self: &Rc<Self>, spin: &gtk::SpinButton, step: i32) {
        if self.split.get() && !self.dual.get() && self.second_half.get() == (step < 0) {
            self.backward.set(step < 0);
            self.second_half.set(step > 0);
            show_image(self.clone(), self.index.get());
            return;
        }
        let at = self.index.get();
        let next = if step < 0 && self.dual.get() {
            spread_before(at, self.cover.get(), &self.wide.borrow())
        } else if step < 0 {
            at - 1
        } else {
            at + self.stride.get()
        };
        if (0..self.images.count()).contains(&next) {
            spin.set_value(f64::from(next + 1));
        }
    }
    fn set_zoom(&self, value: f64) {
        self.zoom.set(value.clamp(0.5, 3.0));
        for picture in [&self.picture, &self.picture2] {
            if let Some(image) = picture.paintable() {
                picture.set_size_request(
                    (f64::from(image.intrinsic_width()) * self.zoom.get()).round() as i32,
                    (f64::from(image.intrinsic_height()) * self.zoom.get()).round() as i32,
                );
            }
        }
        self.zoom_reset.set_label(&format!("{:.0}%", self.zoom.get() * 100.));
    }
}

pub(super) fn spread_before(at: i32, cover: bool, wide: &std::collections::HashSet<i32>) -> i32 {
    let mut previous = -1;
    let mut page = 0;
    while page < at {
        previous = page;
        page += if (cover && page == 0) || wide.contains(&page) || wide.contains(&(page + 1)) {
            1
        } else {
            2
        };
    }
    previous
}

fn show_image(reader: Rc<Reader>, index: i32) {
    let count = reader.images.count();
    // Keep the direction through the asynchronous decode, including spin-button jumps.
    if reader.index.get() != index {
        reader.backward.set(index < reader.index.get());
    }
    if reader.index.get() != index || reader.dual.get() {
        reader
            .second_half
            .set(reader.backward.get() && !reader.dual.get());
    }
    reader.split.set(false);
    reader.index.set(index.clamp(0, count.saturating_sub(1)));
    reader.prev.set_sensitive(index > 0);
    reader.next.set_sensitive(index + 1 < count);
    reader.scope.cancel();
    reader.picture.set_paintable(gdk::Paintable::NONE);
    reader.picture2.set_paintable(gdk::Paintable::NONE);
    reader.picture2.set_visible(false);
    loading(&reader.message, &reader.app);
    let images = reader.images.clone();
    let crop = reader.app.pref_bool("readerCrop");
    let filter = PageFilter::read(&reader.app);
    let dual = reader.dual.get();
    let single = index == 0 && reader.cover.get();
    reader.stride.set(1);
    let allow_split = !dual && reader.app.pref_bool("readerSplitWide");
    let right = reader.rtl != reader.second_half.get();
    reader.scope.clone().run(
        move |r| {
            let mut first = Pixels::page(
                images
                    .image(index, crop, false, r.clone())
                    .map_err(|_| "加载失败")?,
                filter,
            )?;
            let wide = first.width > first.height;
            let split = allow_split && wide;
            if split {
                let bounds = half_bounds(first.width as usize, right);
                let bpp = if first.alpha { 4 } else { 3 };
                let stride = bounds.len() * bpp;
                let mut data = Vec::with_capacity(stride * first.height as usize);
                for row in first.bytes.chunks_exact(first.stride) {
                    data.extend_from_slice(&row[bounds.start * bpp..bounds.end * bpp]);
                }
                first.width = bounds.len() as i32;
                first.stride = stride;
                first.bytes = glib::Bytes::from_owned(data);
            }
            let second = if dual && !single && !wide && index + 1 < count {
                Some(Pixels::page(
                    images
                        .image(index + 1, crop, false, r)
                        .map_err(|_| "加载失败")?,
                    filter,
                )?)
            } else {
                None
            };
            Ok((first, second, split, wide))
        },
        move |result| match result {
            Ok((pixels, second, split, wide)) => {
                if wide {
                    reader.wide.borrow_mut().insert(index);
                }
                let second = second.filter(|p| {
                    if p.width > p.height {
                        reader.wide.borrow_mut().insert(index + 1);
                        false
                    } else {
                        true
                    }
                });
                reader.stride.set(if second.is_some() { 2 } else { 1 });
                reader.split.set(split);
                if !split {
                    reader.second_half.set(false);
                }
                reader
                    .prev
                    .set_sensitive(index > 0 || reader.second_half.get());
                reader.next.set_sensitive(
                    index + reader.stride.get() < count || split && !reader.second_half.get(),
                );
                clear(&reader.message);
                reader.picture.set_alternative_text(Some(&pixels.metadata));
                reader.picture.set_tooltip_text(Some(&pixels.metadata));
                reader.picture.set_size_request(
                    (pixels.width as f64 * reader.zoom.get()).round() as i32,
                    (pixels.height as f64 * reader.zoom.get()).round() as i32,
                );
                reader.picture.set_paintable(Some(&pixels.texture()));
                if let Some(second) = second {
                    reader.picture2.set_visible(true);
                    reader.picture2.set_alternative_text(Some(&second.metadata));
                    reader.picture2.set_tooltip_text(Some(&second.metadata));
                    reader.picture2.set_size_request(
                        (second.width as f64 * reader.zoom.get()).round() as i32,
                        (second.height as f64 * reader.zoom.get()).round() as i32,
                    );
                    reader.picture2.set_paintable(Some(&second.texture()));
                } else {
                    reader.picture2.set_visible(false);
                    reader.picture2.set_paintable(gdk::Paintable::NONE);
                }
                save_position(
                    &reader.app,
                    &reader.key,
                    &reader.title,
                    index.into(),
                    count.into(),
                    index + reader.stride.get() == count && (!split || reader.second_half.get()),
                    &reader.message,
                );
                let backward = reader.backward.get();
                let edge = index + i32::from(reader.stride.get() == 2 && !backward);
                prefetch(
                    &reader.scope,
                    &reader.images,
                    edge,
                    backward,
                    preload_pages(&reader.app),
                    crop,
                );
            }
            Err(e) => {
                let r = reader.clone();
                failure(&reader.message, &reader.app, e, move || {
                    show_image(r.clone(), index)
                });
            }
        },
    );
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}
