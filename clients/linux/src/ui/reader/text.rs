use super::*;
use std::{
    cell::RefCell,
    io::Write,
    process::{Child, Command, Stdio},
    time::Duration,
};
mod tools;
mod viewport;

fn page_action(
    app: Rc<App>,
    scroll: &gtk::ScrolledWindow,
    cursor: ChapterCursor,
    chapter: &str,
) -> Rc<dyn Fn(f64)> {
    let index = cursor.entries.iter().position(|entry| entry.0 == chapter);
    let adjustment = scroll.vadjustment();
    Rc::new(move |direction| {
        let at_start = adjustment.value() <= adjustment.lower() + 0.5;
        let at_end = adjustment.value() + adjustment.page_size() >= adjustment.upper() - 0.5;
        if let Some(index) = index.filter(|_| app.pref_str("novelMode") == "paged") {
            if direction < 0. && at_start && index > 0 {
                cursor.select(index - 1, i64::MAX);
                return;
            }
            if direction > 0. && at_end {
                cursor.select(index + 1, 0);
                return;
            }
        }
        adjustment.set_value(adjustment.value() + direction * adjustment.page_size());
    })
}

fn paging_options(
    app: &Rc<App>,
    options: &gtk::Box,
    scroll: &gtk::ScrolledWindow,
    auto: &gtk::ToggleButton,
    turn: Rc<dyn Fn(f64)>,
) {
    let paged = gtk::CheckButton::with_label(&app.tr("分页阅读"));
    paged.set_active(app.pref_str("novelMode") == "paged");
    options.append(&paged);
    auto.set_sensitive(!paged.is_active());
    let toggle = auto.downgrade();
    let owner = app.clone();
    paged.connect_toggled(move |button| {
        let enabled = button.is_active();
        if let Some(auto) = toggle.upgrade() {
            if enabled {
                auto.set_active(false);
            }
            auto.set_sensitive(!enabled);
        }
        let mode = json!(if enabled { "paged" } else { "scroll" });
        owner.set_pref_in_memory("novelMode", mode.clone());
        let store = owner.store.clone();
        gio::spawn_blocking(move || store.save_preference("novelMode".into(), mode.to_string()));
    });
    let wheel = gtk::EventControllerScroll::new(
        gtk::EventControllerScrollFlags::VERTICAL | gtk::EventControllerScrollFlags::DISCRETE,
    );
    wheel.set_propagation_phase(gtk::PropagationPhase::Capture);
    let last = Cell::new(None::<std::time::Instant>);
    wheel.connect_scroll(move |controller, _, dy| {
        if !paged.is_active() || dy == 0. || !controller.current_event_state().is_empty() {
            return glib::Propagation::Proceed;
        }
        if !last
            .replace(Some(std::time::Instant::now()))
            .is_some_and(|at| at.elapsed() < Duration::from_millis(190))
        {
            turn(dy.signum());
        }
        glib::Propagation::Stop
    });
    scroll.add_controller(wheel);
}

pub(super) fn load(
    scope: &Scope,
    content: gtk::Box,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
    jump: Option<i64>,
    chapters: ChapterCursor,
) {
    loading(&content, &app);
    let (store, service, identity) = (app.store.clone(), app.service.clone(), key.clone());
    let retry = scope.clone();
    let locale = app.locale();
    let engine = app
        .pref("translateEngine")
        .as_str()
        .unwrap_or("google")
        .to_owned();
    scope.run(
        move |r| {
            let doc = match store.offline_novel(identity.clone(), locale.clone(), engine.clone()) {
                Ok(doc) => doc,
                Err(StorageError::UnavailableDownload) if !offline => service
                    .novel_chapter(store.clone(), identity.clone(), locale, engine, r)
                    .map_err(source_error)?,
                Err(_) => return Err("加载失败"),
            };
            let progress = store
                .read(identity)
                .map_err(|_| "加载失败")?
                .map(|p| p.page_index)
                .unwrap_or(0);
            // GTK offsets count Unicode scalar values. Shared bookmarks and progress count UTF-16 units.
            let mut offsets = Vec::with_capacity(doc.text.chars().count() + 1);
            offsets.push(0i64);
            for c in doc.text.chars() {
                offsets.push(offsets.last().copied().unwrap() + c.len_utf16() as i64);
            }
            Ok((doc, offsets, progress))
        },
        move |result| {
            clear(&content);
            let (doc, offsets, progress) = match result {
                Ok(v) => v,
                Err(e) => {
                    let c = content.clone();
                    failure(&content, &app.clone(), e, move || {
                        load(
                            &retry,
                            c.clone(),
                            app.clone(),
                            key.clone(),
                            title.clone(),
                            offline,
                            jump,
                            chapters.clone(),
                        )
                    });
                    return;
                }
            };
            let view = gtk::TextView::builder()
                .editable(false)
                .cursor_visible(false)
                .wrap_mode(gtk::WrapMode::WordChar)
                .left_margin(20)
                .right_margin(20)
                .top_margin(16)
                .bottom_margin(20)
                .pixels_below_lines(6)
                .build();
            let title = if doc.title.trim().is_empty() {
                title
            } else {
                doc.title.clone()
            };
            if let Some(w) = content
                .root()
                .and_then(|r| r.downcast::<gtk::Window>().ok())
            {
                w.set_title(Some(&title));
                if !offline && app.pref_bool("autoTranslateContent") && !title.trim().is_empty() {
                    let service = app.service.clone();
                    let target = viewport::target(&app.locale()).to_owned();
                    let original = title.clone();
                    let window = w.downgrade();
                    retry.run(
                        move |r| service.translate_text(original, target, r).map_err(source_error),
                        move |result| {
                            if let (Some(window), Ok(translated)) = (window.upgrade(), result) {
                                window.set_title(Some(&translated));
                            }
                        },
                    );
                }
            }
            view.buffer().set_text(&doc.text);
            let scroll = gtk::ScrolledWindow::builder()
                .child(&view)
                .vexpand(true)
                .build();
            let bar = row(6);
            margins(&bar, 6);
            let options = column(8);
            margins(&options, 12);
            let settings = gtk::Popover::new();
            settings.set_child(Some(&options));
            let appearance = gtk::MenuButton::builder()
                .label("Aa")
                .tooltip_text(app.tr("阅读设置"))
                .popover(&settings)
                .build();
            bar.append(&appearance);
            let page_action = page_action(app.clone(), &scroll, chapters.clone(), &key.chapter_id);
            for (name, direction) in [("上一页", -1.), ("下一页", 1.)] {
                let button = gtk::Button::with_label(&app.tr(name));
                let turn = page_action.clone();
                button.connect_clicked(move |_| turn(direction));
                bar.append(&button);
            }
            let search = gtk::SearchEntry::new();
            search.set_placeholder_text(Some(&app.tr("搜索正文")));
            search.set_tooltip_text(Some(&app.tr("本章搜索")));
            search.set_hexpand(true);
            let target = view.downgrade();
            let cursor = Rc::new(Cell::new(0));
            let reset = cursor.clone();
            search.connect_search_changed(move |_| reset.set(0));
            search.connect_activate(move |entry| {
                let Some(view) = target.upgrade() else { return };
                let text = entry.text();
                let term = text.trim();
                if term.is_empty() {
                    return;
                }
                let buffer = view.buffer();
                let find = |start: gtk::TextIter| {
                    start.forward_search(term, gtk::TextSearchFlags::CASE_INSENSITIVE, None)
                };
                if let Some((mut from, to)) =
                    find(buffer.iter_at_offset(cursor.get())).or_else(|| find(buffer.start_iter()))
                {
                    cursor.set(to.offset());
                    buffer.select_range(&from, &to);
                    view.scroll_to_iter(&mut from, 0., true, 0., 0.);
                    entry.remove_css_class("error");
                } else {
                    entry.add_css_class("error");
                }
            });
            bar.append(&search);
            let more = column(6);
            margins(&more, 8);
            let extras = gtk::Popover::new();
            extras.set_child(Some(&more));
            content.append(&bar);
            content.append(&scroll);
            if jump.is_some() {
                view.grab_focus();
            }
            let keys = gtk::EventControllerKey::new();
            let turn = page_action.clone();
            keys.set_propagation_phase(gtk::PropagationPhase::Capture);
            keys.connect_key_pressed(move |_, key, _, flags| {
                let reverse = key == gdk::Key::space && flags == gdk::ModifierType::SHIFT_MASK;
                if !flags.is_empty() && !reverse {
                    return glib::Propagation::Proceed;
                }
                let step = match key {
                    gdk::Key::space if reverse => -1.,
                    gdk::Key::Left | gdk::Key::Page_Up => -1.,
                    gdk::Key::Right | gdk::Key::Page_Down | gdk::Key::space => 1.,
                    _ => return glib::Propagation::Proceed,
                };
                turn(step);
                glib::Propagation::Stop
            });
            scroll.add_controller(keys);
            let size = gtk::SpinButton::with_range(12., 42., 1.);
            size.set_value(
                app.pref("novelFontSize")
                    .as_f64()
                    .unwrap_or(18.)
                    .clamp(12., 42.),
            );
            size.set_tooltip_text(Some(&app.tr("字号")));
            options.append(&label(&app.tr("字号")));
            options.append(&size);
            let themes = [
                ("system", "跟随系统"),
                ("paper", "纸张"),
                ("white", "白色"),
                ("green", "护眼绿"),
                ("dark", "夜间"),
            ];
            let selector = gtk::DropDown::from_strings(
                &themes
                    .iter()
                    .map(|(_, s)| app.tr(s))
                    .collect::<Vec<_>>()
                    .iter()
                    .map(String::as_str)
                    .collect::<Vec<_>>(),
            );
            selector.set_selected(
                themes
                    .iter()
                    .position(|(id, _)| app.pref("novelTheme").as_str() == Some(*id))
                    .unwrap_or(0) as u32,
            );
            options.append(&selector);
            let speed = gtk::SpinButton::with_range(0.4, 1.6, 0.1);
            speed.set_value(app.pref_f64("novelSpeechRate").unwrap_or(0.5) * 2.);
            options.append(&label(&app.tr("朗读速度")));
            options.append(&speed);
            let auto = gtk::ToggleButton::with_label(&app.tr("自动滚动"));
            let pixels = gtk::SpinButton::with_range(10., 100., 5.);
            pixels.set_value(app.pref_f64("novelAutoScroll").unwrap_or(30.));
            pixels.set_tooltip_text(Some(&app.tr("自动滚动速度")));
            bar.append(&auto);
            paging_options(&app, &options, &scroll, &auto, page_action);
            options.append(&label(&format!("{} (px/s)", app.tr("自动滚动速度"))));
            options.append(&pixels);
            let stop_auto = auto.clone();
            let target = scroll.downgrade();
            auto.connect_toggled(move |button| {
                if !button.is_active() {
                    return;
                }
                let Some(view) = target.upgrade() else {
                    return;
                };
                let active = button.downgrade();
                let rate = pixels.clone();
                let previous = std::cell::Cell::new(None);
                view.add_tick_callback(move |view, clock| {
                    let Some(active) = active.upgrade().filter(|b| b.is_active()) else {
                        return glib::ControlFlow::Break;
                    };
                    let a = view.vadjustment();
                    if !view
                        .root()
                        .and_downcast::<gtk::Window>()
                        .is_some_and(|w| w.is_active())
                        || a.value() + a.page_size() >= a.upper() - 0.5
                    {
                        active.set_active(false);
                        return glib::ControlFlow::Break;
                    }
                    let now = clock.frame_time();
                    let delta =
                        (now - previous.replace(Some(now)).unwrap_or(now)).clamp(0, 100_000);
                    a.set_value(a.value() + rate.value() * delta as f64 / 1_000_000.);
                    glib::ControlFlow::Continue
                });
            });
            let speech: Rc<RefCell<Option<Child>>> = Rc::new(RefCell::new(None));
            let watching = Rc::downgrade(&speech);
            let speak = gtk::Button::with_label(&app.tr("朗读"));
            speak.set_tooltip_text(Some(&app.tr("系统朗读")));
            bar.append(&speak);
            bar.append(
                &gtk::MenuButton::builder()
                    .icon_name("view-more-symbolic")
                    .tooltip_text(app.tr("更多"))
                    .popover(&extras)
                    .build(),
            );
            let control = speak.downgrade();
            let idle_label = app.tr("朗读");
            let failed_label = app.tr("系统朗读不可用");
            glib::timeout_add_local(Duration::from_millis(500), move || {
                let (Some(button), Some(speech)) = (control.upgrade(), watching.upgrade()) else {
                    return glib::ControlFlow::Break;
                };
                let mut process = speech.borrow_mut();
                if let Some(Ok(Some(status))) = process.as_mut().map(Child::try_wait) {
                    process.take();
                    button.set_label(if status.success() {
                        &idle_label
                    } else {
                        &failed_label
                    });
                }
                glib::ControlFlow::Continue
            });
            {
                let speech = speech.clone();
                let target = view.downgrade();
                let app = app.clone();
                speak.connect_clicked(move |button| {
                    if let Some(mut child) = speech.borrow_mut().take() {
                        let _ = child.kill();
                        let _ = child.wait();
                        button.set_label(&app.tr("朗读"));
                        return;
                    }
                    stop_auto.set_active(false);
                    let factor = speed.value();
                    let Some(view) = target.upgrade() else { return };
                    let rect = view.visible_rect();
                    let from = view
                        .iter_at_location(rect.x() + view.left_margin(), rect.y() + 1)
                        .unwrap_or_else(|| view.line_at_y(rect.y()).0);
                    let buffer = view.buffer();
                    let text = buffer.text(&from, &buffer.end_iter(), false).to_string();
                    if text.trim().is_empty() {
                        return;
                    }
                    let child = Command::new("spd-say")
                        .args(["-w", "-e", "-r"])
                        .arg(((factor - 1.) * 100.).round().to_string())
                        .stdin(Stdio::piped())
                        .stdout(Stdio::null())
                        .stderr(Stdio::null())
                        .spawn()
                        .or_else(|_| {
                            Command::new("espeak-ng")
                                .args(["--stdin", "-s"])
                                .arg((175. * factor).round().to_string())
                                .stdin(Stdio::piped())
                                .stdout(Stdio::null())
                                .stderr(Stdio::null())
                                .spawn()
                        });
                    if let Ok(mut child) = child {
                        if let Some(mut input) = child.stdin.take() {
                            gio::spawn_blocking(move || {
                                // Keep input bounded and never interpret a line as an spd-say pipe command.
                                for line in text.lines() {
                                    let mut rest = line;
                                    while !rest.is_empty() {
                                        let n = rest.floor_char_boundary(2048.min(rest.len()));
                                        if writeln!(input, " {}", &rest[..n]).is_err() {
                                            return;
                                        }
                                        rest = &rest[n..];
                                    }
                                }
                            });
                        }
                        *speech.borrow_mut() = Some(child);
                        button.set_label(&app.tr("停止朗读"));
                    } else {
                        button.set_label(&app.tr("系统朗读不可用"));
                    }
                });
            }
            {
                let speech = speech.clone();
                view.connect_unmap(move |_| {
                    if let Some(mut child) = speech.borrow_mut().take() {
                        let _ = child.kill();
                        let _ = child.wait();
                    }
                });
            }
            let offsets = Rc::new(offsets);
            let chapter = key.clone();
            let host = content.downgrade();
            let app_for_jump = app.clone();
            let switch: Rc<dyn Fn(String, i64)> = Rc::new(move |id, offset| {
                if let Some(index) = chapters.entries.iter().position(|entry| entry.0 == id) {
                    if chapters.select(index, offset) {
                        return;
                    }
                }
                if let Some(host) = host.upgrade() {
                    let target = ChapterKey {
                        chapter_id: id.clone(),
                        ..chapter.clone()
                    };
                    retry.cancel();
                    load(
                        &retry,
                        host,
                        app_for_jump.clone(),
                        target,
                        id,
                        offline,
                        Some(offset),
                        chapters.clone(),
                    );
                }
            });
            let preview = label("");
            preview.set_selectable(true);
            let panel = gtk::ScrolledWindow::builder()
                .height_request(120)
                .child(&preview)
                .visible(false)
                .build();
            content.append(&panel);
            tools::add(
                &more,
                &view,
                app.clone(),
                key.clone(),
                offsets.clone(),
                doc,
                switch,
                preview,
                panel,
            );
            let css = gtk::CssProvider::new();
            view.style_context()
                .add_provider(&css, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
            let apply = Rc::new(move |size: f64, style: &str| {
                let colors = match style {
                    "paper" => "background-color:#f6eedb;color:#302a22;",
                    "white" => "background-color:white;color:#1c1c1c;",
                    "green" => "background-color:#d9e7d0;color:#203122;",
                    "dark" => "background-color:#242426;color:#e5e1d9;",
                    _ => "",
                };
                css.load_from_data(&format!(
                    "textview, textview text {{font-size:{size}px;{colors}}}"
                ));
            });
            apply(size.value(), themes[selector.selected() as usize].0);
            let st = app.store.clone();
            let change = apply.clone();
            let choice = selector.downgrade();
            size.connect_value_changed(move |spin| {
                if let Some(choice) = choice.upgrade() {
                    change(spin.value(), themes[choice.selected() as usize].0);
                }
                let st = st.clone();
                let value = spin.value();
                gio::spawn_blocking(move || {
                    st.save_preference("novelFontSize".into(), value.to_string())
                });
            });
            let st = app.store.clone();
            let fontsize = size.downgrade();
            selector.connect_selected_notify(move |widget| {
                let theme = themes[widget.selected() as usize].0;
                if let Some(fontsize) = fontsize.upgrade() {
                    apply(fontsize.value(), theme);
                }
                let st = st.clone();
                gio::spawn_blocking(move || {
                    st.save_preference("novelTheme".into(), json!(theme).to_string())
                });
            });
            let adjust = scroll.vadjustment();
            let weak = view.downgrade();
            let status = column(4);
            content.append(&status);
            let max = *offsets.last().unwrap_or(&0);
            let start = offsets
                .partition_point(|&p| p <= jump.unwrap_or(progress))
                .saturating_sub(1) as i32;
            let anchor = Rc::new(Cell::new(start));
            let pending = Rc::new(Cell::new(false));
            let restore = {
                let anchor = anchor.clone();
                let pending = pending.clone();
                let weak = weak.clone();
                move || {
                    let Some(view) = weak.upgrade() else { return };
                    if pending.replace(true) {
                        return;
                    }
                    let (anchor, pending) = (anchor.clone(), pending.clone());
                    // A tick precedes allocation. Wait for a mapped, measured text viewport.
                    view.add_tick_callback(move |view, _| {
                        let rect = view.visible_rect();
                        if rect.width() <= 1 || rect.height() <= 1 {
                            return glib::ControlFlow::Continue;
                        }
                        let iter = view.buffer().iter_at_offset(anchor.get());
                        let y = view.iter_location(&iter).y() + view.top_margin();
                        let Some(adjust) = view.vadjustment() else {
                            pending.set(false);
                            return glib::ControlFlow::Break;
                        };
                        adjust.set_value(if anchor.get() == 0 { 0. } else { f64::from(y) });
                        pending.set(false);
                        glib::ControlFlow::Break
                    });
                }
            };
            restore();
            // GTK updates the adjustment range after wrapping and CSS font changes,
            // sometimes a frame later than the widget allocation itself.
            adjust.connect_changed(move |_| restore());
            // Capture the line before a resize can supersede the next throttled write.
            let location = anchor.clone();
            let aligning = pending.clone();
            let reader = view.downgrade();
            adjust.connect_value_changed(move |adjust| {
                if aligning.get() {
                    return;
                }
                let Some(view) = reader.upgrade() else { return };
                if adjust.value() <= 0. {
                    location.set(0);
                } else if adjust.value() + adjust.page_size() >= adjust.upper() - 1. {
                    location.set(view.buffer().end_iter().offset());
                } else {
                    // line_at_y returns the beginning of the paragraph, even after wrapping.
                    let rect = view.visible_rect();
                    let y = rect.y() + 1;
                    let mut iter = view
                        .iter_at_location(rect.x() + view.left_margin(), y)
                        .or_else(|| view.iter_at_location(rect.x() + rect.width() / 2, y))
                        .unwrap_or_else(|| view.line_at_y(y).0);
                    if !view.starts_display_line(&iter) {
                        view.backward_display_line_start(&mut iter);
                    }
                    location.set(iter.offset());
                }
            });
            let previous = Cell::new(-1);
            let save = Rc::new(move || {
                let pos = offsets[anchor.get() as usize];
                if previous.replace(pos) != pos {
                    save_position(&app, &key, &title, pos, max + 1, pos == max, &status);
                }
            });
            let final_save = save.clone();
            view.connect_unmap(move |_| final_save());
            glib::timeout_add_local(Duration::from_millis(220), move || {
                let Some(view) = weak.upgrade() else {
                    return glib::ControlFlow::Break;
                };
                if view.is_mapped() {
                    save();
                }
                glib::ControlFlow::Continue
            });
        },
    );
}
