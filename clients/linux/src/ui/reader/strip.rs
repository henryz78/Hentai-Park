use super::*;
use std::collections::BTreeMap;
use std::time::Duration;

#[derive(Clone, Copy, PartialEq)]
enum LoadState {
    Idle,
    Loading,
    Ready,
    Failed,
}

struct Tile {
    position: i32,
    body: gtk::Overlay,
    picture: gtk::Picture,
    status: gtk::Box,
    scope: Scope,
    state: Cell<LoadState>,
    aspect: Cell<f64>,
}

impl Tile {
    fn resize(&self, width: i32) {
        let height = (f64::from(width) / self.aspect.get()).round() as i32;
        if self.picture.width_request() != width || self.picture.height_request() != height {
            self.picture.set_size_request(width, height.max(1));
        }
    }

    fn unload(&self) {
        self.scope.cancel();
        self.picture.set_paintable(gdk::Paintable::NONE);
        self.picture.set_alternative_text(None);
        clear(&self.status);
        self.state.set(LoadState::Idle);
    }

    fn bounds(&self, scroll: &gtk::ScrolledWindow) -> Option<(f32, f32)> {
        // GTK binds placeholders ahead of allocation. Their zero bounds at the
        // origin do not mean that the corresponding pages are on screen.
        if !self.body.is_mapped() || self.body.width() <= 0 || self.body.height() <= 0 {
            return None;
        }
        let rect = self.body.compute_bounds(scroll)?;
        Some((rect.y(), rect.y() + rect.height()))
    }

    fn load(self: &Rc<Self>, images: Arc<ChapterImages>, app: Rc<App>) {
        if self.state.get() != LoadState::Idle {
            return;
        }
        self.state.set(LoadState::Loading);
        inline_loading(&self.status, &app);
        let tile = self.clone();
        let index = self.position;
        let crop = app.pref_bool("readerCrop");
        let filter = PageFilter::read(&app);
        self.scope.run(
            move |r| {
                Pixels::page(
                    images
                        .image(index, crop, false, r)
                        .map_err(|_| "加载失败")?,
                    filter,
                )
            },
            move |result| {
                clear(&tile.status);
                match result {
                    Ok(pixels) => {
                        tile.state.set(LoadState::Ready);
                        tile.picture.set_alternative_text(Some(&pixels.metadata));
                        let (w, h) = (pixels.width, pixels.height);
                        tile.picture.set_paintable(Some(&pixels.texture()));
                        // Preserve the allocation after eviction so the scrollbar does not jump.
                        tile.aspect.set(f64::from(w) / f64::from(h));
                        tile.resize(tile.picture.width_request().max(1));
                    }
                    Err(key) => {
                        tile.state.set(LoadState::Failed);
                        let retry = Rc::downgrade(&tile);
                        failure(&tile.status, &app, key, move || {
                            if let Some(tile) = retry.upgrade() {
                                tile.unload();
                            }
                        });
                    }
                }
            },
        );
    }
}

pub(super) fn show(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    images: Arc<ChapterImages>,
    start: i64,
    offline: bool,
) {
    clear(&content);
    let count = images.count();
    let start = start.clamp(0, i64::from(count - 1)) as u32;
    let toolbar = row(6);
    margins(&toolbar, 6);
    let mode = app.tr("左右翻页（从左到右）");
    let (w, c, s, a, k, t) = (
        window.downgrade(),
        content.downgrade(),
        scope.clone(),
        app.clone(),
        key.clone(),
        title.clone(),
    );
    toolbar.append(&button(&mode, move || {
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
            1,
        )
    }));
    let index_label = label(&format!("{} / {count}", start + 1));
    index_label.set_wrap(false);
    toolbar.append(&index_label);

    let status = column(2);
    content.append(&status);
    let items = gtk::StringList::new(&[]);
    for index in 0..count {
        items.append(&index.to_string());
    }
    let bound = Rc::new(RefCell::new(BTreeMap::<i32, Rc<Tile>>::new()));
    let factory = gtk::SignalListItemFactory::new();
    let entries = bound.clone();
    factory.connect_bind(move |_, object| {
        let item = object.downcast_ref::<gtk::ListItem>().unwrap();
        let position = item.position() as i32;
        let picture = gtk::Picture::new();
        picture.set_can_shrink(true);
        picture.set_halign(gtk::Align::Center);
        picture.set_height_request(640);
        // The error action belongs inside the page, including on short windows.
        let body = gtk::Overlay::new();
        let status = column(2);
        status.set_valign(gtk::Align::Center);
        body.set_child(Some(&picture));
        body.add_overlay(&status);
        item.set_child(Some(&body));
        entries.borrow_mut().insert(
            position,
            Rc::new(Tile {
                position,
                body,
                picture,
                status,
                scope: Scope::default(),
                state: Cell::new(LoadState::Idle),
                aspect: Cell::new(0.7),
            }),
        );
    });
    let entries = bound.clone();
    factory.connect_unbind(move |_, object| {
        let item = object.downcast_ref::<gtk::ListItem>().unwrap();
        if let Some(tile) = entries.borrow_mut().remove(&(item.position() as i32)) {
            tile.unload();
        }
        item.set_child(gtk::Widget::NONE);
    });
    let list = gtk::ListView::new(Some(gtk::NoSelection::new(Some(items))), Some(factory));
    let scroll = gtk::ScrolledWindow::builder()
        .vexpand(true)
        .child(&list)
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .build();
    let zoom = Rc::new(Cell::new(1.0_f64));
    let reset = gtk::Button::with_label("100%");
    let scale = zoom.clone();
    let display = reset.downgrade();
    let view = scroll.downgrade();
    let tiles = bound.clone();
    let change = move |step: f64| {
        let value = if step == 0. {
            1.
        } else {
            (scale.get() + step).clamp(0.5, 3.)
        };
        scale.set(value);
        if let Some(view) = view.upgrade() {
            let width = (f64::from(view.width()) * value).round() as i32;
            for tile in tiles.borrow().values() {
                tile.resize(width);
            }
        }
        if let Some(display) = display.upgrade() {
            display.set_label(&format!("{:.0}%", value * 100.));
        }
    };
    for (control, name, step) in [
        (gtk::Button::with_label("−"), "缩小", -0.1),
        (reset, "重置缩放", 0.),
        (gtk::Button::with_label("+"), "放大", 0.1),
    ] {
        let name = app.tr(name);
        control.set_tooltip_text(Some(&name));
        control.update_property(&[gtk::accessible::Property::Label(&name)]);
        let change = change.clone();
        control.connect_clicked(move |_| change(step));
        toolbar.append(&control);
    }
    super::attach_zoom(&scroll, move |step| {
        if step != 0. {
            change(step);
        }
    });
    let chrome = super::mount_canvas(&content, &scroll, &toolbar);
    let scroll_target = scroll.downgrade();
    super::attach_taps(&scroll, &chrome, &app, 0, move |step| {
        if let Some(view) = scroll_target.upgrade() {
            let adj = view.vadjustment();
            adj.set_value(adj.value() + f64::from(step) * adj.page_size() * 0.9);
        }
    });
    let weak_list = list.downgrade();
    let entries = bound.clone();
    let mut last = -1;
    let mut saved = -1;
    let mut restoring = start > 0;
    let mut aligned_at: Option<f64> = None;
    let mut backward = false;
    let preloaded = Rc::new(Cell::new(None));
    let warm = preloaded.clone();
    let preload = Scope::default();
    let ahead = preload.clone();
    let update = Rc::new(RefCell::new(move |scroll: &gtk::ScrolledWindow| {
        let height = scroll.height() as f32;
        if scroll.width() <= 0 || height <= 0. {
            return;
        }
        let width = (f64::from(scroll.width()) * zoom.get()).round() as i32;
        for tile in entries.borrow().values() {
            tile.resize(width);
        }
        let adjustment = scroll.vadjustment();
        let at_end = adjustment.value() > 0.
            && adjustment.value() + adjustment.page_size() >= adjustment.upper() - 1.;
        let cursor = if at_end { height - 1. } else { height * 0.45 };
        // Position the saved page once. A slow or failed decode must never pull
        // the user back after a wheel, key or scrollbar gesture.
        if restoring {
            let adjustment = scroll.vadjustment();
            let tile = entries.borrow().get(&(start as i32)).cloned();
            let target = tile.and_then(|t| t.bounds(scroll).map(|(y, _)| (t, y)));
            match (aligned_at, target) {
                (None, None) => {
                    if let Some(list) = weak_list.upgrade() {
                        list.scroll_to(start, gtk::ListScrollFlags::NONE, None);
                    }
                    return;
                }
                (None, Some((tile, y))) => {
                    tile.load(images.clone(), app.clone());
                    adjustment.set_value(adjustment.value() + f64::from(y));
                    aligned_at = Some(adjustment.value());
                    return;
                }
                (Some(anchor), Some((tile, y))) if (adjustment.value() - anchor).abs() < 0.5 => {
                    match tile.state.get() {
                        LoadState::Loading => return,
                        LoadState::Ready => adjustment.set_value(adjustment.value() + f64::from(y)),
                        LoadState::Idle | LoadState::Failed => {}
                    }
                }
                _ => {}
            }
            restoring = false;
        }
        let mut first = count;
        let mut end = -1;
        for tile in entries.borrow().values() {
            let Some((y, bottom)) = tile
                .bounds(scroll)
                .filter(|&(y, bottom)| y < height && bottom > 0.)
            else {
                if tile.state.get() != LoadState::Idle {
                    tile.unload();
                }
                continue;
            };
            first = first.min(tile.position);
            end = end.max(tile.position);
            tile.load(images.clone(), app.clone());
            if (y <= cursor && bottom > cursor) || (at_end && tile.position == count - 1) {
                if last != tile.position {
                    backward = tile.position < last;
                    last = tile.position;
                    index_label.set_text(&format!("{} / {count}", last + 1));
                }
                if tile.state.get() == LoadState::Ready && saved != last {
                    saved = last;
                    save_position(
                        &app,
                        &key,
                        &title,
                        last.into(),
                        count.into(),
                        last == count - 1,
                        &status,
                    );
                }
            }
        }
        let edge = if backward { first } else { end };
        let pages = super::preload_pages(&app);
        let crop = app.pref_bool("readerCrop");
        let next = (first..=end)
            .contains(&last)
            .then_some((edge, backward, pages, crop));
        if warm.replace(next) != next {
            ahead.cancel();
            if next.is_some() {
                super::prefetch(&ahead, &images, edge, backward, pages, crop);
            }
        }
    }));
    // Coalesce wheel, touchpad and scrollbar changes at the next frame, after GTK layout.
    let queued = Rc::new(Cell::new(false));
    let weak = scroll.downgrade();
    let refresh = update.clone();
    scroll.vadjustment().connect_value_changed(move |_| {
        if let Some(view) = weak.upgrade().filter(|v| v.is_mapped()) {
            if queued.replace(true) {
                return;
            }
            let queued = queued.clone();
            let refresh = refresh.clone();
            view.add_tick_callback(move |scroll, _| {
                queued.set(false);
                refresh.borrow_mut()(scroll);
                glib::ControlFlow::Break
            });
        }
    });
    let timer = Rc::new(RefCell::new(None));
    let source = timer.clone();
    let start_timer = move |scroll: &gtk::ScrolledWindow| {
        let weak = scroll.downgrade();
        let update = update.clone();
        *source.borrow_mut() = Some(glib::timeout_add_local(
            Duration::from_millis(160),
            move || {
                let Some(view) = weak.upgrade() else {
                    return glib::ControlFlow::Break;
                };
                update.borrow_mut()(&view);
                glib::ControlFlow::Continue
            },
        ));
    };
    if scroll.is_mapped() {
        start_timer(&scroll);
    }
    scroll.connect_map(start_timer);
    let entries = bound.clone();
    scroll.connect_unmap(move |_| {
        if let Some(id) = timer.borrow_mut().take() {
            id.remove();
        }
        preloaded.set(None);
        preload.cancel();
        for tile in entries.borrow().values() {
            tile.unload();
        }
    });
}
