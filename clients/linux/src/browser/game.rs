use super::*;
use park_ffi::OnlineGame;

pub fn open_game(
    parent: &gtk::ApplicationWindow,
    host: &Host,
    app: Rc<crate::app::App>,
    source: String,
    game: Arc<OnlineGame>,
    title: &str,
    error: &str,
) {
    let window = gtk::Window::builder()
        .title(title)
        .transient_for(parent)
        .destroy_with_parent(true)
        .modal(true)
        .default_width(960)
        .default_height(680)
        .build();
    window.set_titlebar(Some(&gtk::HeaderBar::new()));
    let message = gtk::Label::new(Some(error));
    let spinner = gtk::Spinner::new();
    spinner.start();
    window.set_child(Some(&spinner));
    window.present();
    let host = host.clone();
    glib::spawn_future_local(async move {
        if mount(&window, &host, app, source, &game, message.label().as_str())
            .await
            .is_err()
        {
            window.set_child(Some(&message));
        }
    });
}

async fn mount(
    window: &gtk::Window,
    host: &Host,
    app: Rc<crate::app::App>,
    source: String,
    game: &Arc<OnlineGame>,
    error: &str,
) -> Result<()> {
    let address = game.url();
    if !game.allows_document(address.clone()) || !game.allows_resource(address.clone()) {
        return Err("BLOCKED");
    }
    let url = Url::parse(&address).map_err(|_| "BLOCKED")?;
    let domain = url.host_str().ok_or("BLOCKED")?.replace('.', r"\.");
    let filter = json!([
        {"trigger":{"url-filter":".*"},"action":{"type":"block"}},
        {"trigger":{"url-filter":format!("^https://{domain}/")},"action":{"type":"ignore-previous-rules"}},
        {"trigger":{"url-filter":"^data:"},"action":{"type":"ignore-previous-rules"}}
    ]);
    let game_host = Host::new(
        host.0.data.join("games"),
        host.0.cache.join("games"),
        host.0.private,
    );
    let profile = game.profile_name();
    let store = webkit6::UserContentFilterStore::new(
        host.0.cache.join("game-filters").to_str().ok_or("CONFIG")?,
    );
    let compiled = store
        .save_future(
            &profile,
            &glib::Bytes::from_owned(filter.to_string().into_bytes()),
        )
        .await
        .map_err(|_| "CONFIG")?;
    if !window.is_visible() {
        return Err("CANCELLED");
    }
    let session = game_host.profile(&profile)?;
    let view = game_host.view(&session, None);
    let guard = game.clone();
    policy(&view, move |uri| guard.allows_document(uri.to_owned()));
    view.user_content_manager()
        .ok_or("CONFIG")?
        .add_filter(&compiled);
    let key = (game_host.0.id, profile);
    window.connect_unrealize(move |_| {
        PROFILES.with_borrow_mut(|profiles| {
            profiles.sessions.remove(&key);
        });
    });
    let layout = gtk::Box::new(gtk::Orientation::Vertical, 6);
    view.set_vexpand(true);
    let stage = gtk::Overlay::new();
    stage.set_child(Some(&view));
    stage.set_vexpand(true);
    layout.append(&stage);
    let scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .build();
    let bar = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let pad = gtk::Box::new(gtk::Orientation::Horizontal, 4);
    let toggle = gtk::ToggleButton::with_label(&app.tr("显示虚拟按键"));
    pad.set_visible(false);
    let keys = pad.clone();
    let a = app.clone();
    toggle.connect_toggled(move |b| {
        keys.set_visible(b.is_active());
        b.set_label(&a.tr(if b.is_active() {
            "隐藏虚拟按键"
        } else {
            "显示虚拟按键"
        }));
    });
    bar.append(&toggle);
    let overlay = gtk::ScrolledWindow::builder()
        .child(&pad)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .halign(gtk::Align::Fill)
        .valign(gtk::Align::End)
        .build();
    pad.set_halign(gtk::Align::Center);
    pad.bind_property("visible", &overlay, "visible")
        .sync_create()
        .build();
    stage.add_overlay(&overlay);
    let full = gtk::Button::with_label(&app.tr("全屏"));
    let win = window.downgrade();
    full.connect_clicked(move |_| {
        if let Some(w) = win.upgrade() {
            if w.is_fullscreen() {
                w.unfullscreen();
            } else {
                w.fullscreen();
            }
        }
    });
    bar.append(&full);
    let origin = url.origin().ascii_serialization();
    let ctrl = Rc::new(Cell::new(false));
    for (caption, key) in [
        ("←", "ArrowLeft"),
        ("↑", "ArrowUp"),
        ("↓", "ArrowDown"),
        ("→", "ArrowRight"),
        ("Z", "z"),
        ("X", "x"),
        ("Enter", "Enter"),
        ("Esc", "Escape"),
        ("Ctrl", "Control"),
    ] {
        let b = gtk::Button::with_label(caption);
        b.set_focus_on_click(false);
        b.set_size_request(44, 44);
        let label = match key {
            "ArrowLeft" => app.tr("左"),
            "ArrowRight" => app.tr("右"),
            "ArrowUp" => app.tr("上"),
            "ArrowDown" => app.tr("下"),
            _ => caption.to_string(),
        };
        b.update_property(&[gtk::accessible::Property::Label(&label)]);
        b.set_tooltip_text(Some(&label));
        let click = gtk::GestureClick::new();
        click.set_propagation_phase(gtk::PropagationPhase::Capture);
        let (v, o) = (view.downgrade(), origin.clone());
        let held = Rc::new(Cell::new(false));
        let control = ctrl.clone();
        let fire = Rc::new(move |down| {
            if held.replace(down) == down {
                return;
            }
            let Some(v) = v.upgrade() else { return };
            if key == "Control" {
                control.set(down);
            }
            let params = json!({"origin":o,"key":key,"down":down,"ctrl":control.get()});
            glib::spawn_future_local(async move {
                let _=evaluate(&v,r#"const {origin,key,down,ctrl}=JSON.parse(payload);
                if(location.origin===origin)(document.activeElement||document.body).dispatchEvent(new KeyboardEvent(down?'keydown':'keyup',{key,code:key==='Control'?'ControlLeft':key.length===1?'Key'+key.toUpperCase():key,ctrlKey:ctrl,bubbles:true,cancelable:true}));return 'ok'"#,&params).await;
            });
        });
        let keyboard = gtk::EventControllerKey::new();
        keyboard.set_propagation_phase(gtk::PropagationPhase::Capture);
        let down = fire.clone();
        keyboard.connect_key_pressed(move |_, k, _, _| {
            if matches!(k, gtk::gdk::Key::space | gtk::gdk::Key::Return | gtk::gdk::Key::KP_Enter) {
                down(true);
                return glib::Propagation::Stop;
            }
            glib::Propagation::Proceed
        });
        let up = fire.clone();
        keyboard.connect_key_released(move |_, k, _, _| {
            if matches!(k, gtk::gdk::Key::space | gtk::gdk::Key::Return | gtk::gdk::Key::KP_Enter) {
                up(false);
            }
        });
        let lost = fire.clone();
        b.connect_has_focus_notify(move |b| { if !b.has_focus() { lost(false); } });
        b.add_controller(keyboard);
        // GTK can emit clicked after the gesture release. Only replay activations
        // that did not already dispatch their physical press and release.
        let pointer = Rc::new(Cell::new(false));
        let tracking = pointer.clone();
        let press = fire.clone();
        click.connect_pressed(move |_, _, _, _| {
            tracking.set(true);
            press(true);
        });
        let release = fire.clone();
        let tracking = pointer.clone();
        let finish = Rc::new(move || {
            release(false);
            let tracking = tracking.clone();
            glib::idle_add_local_once(move || tracking.set(false));
        });
        let up = finish.clone();
        click.connect_released(move |_, _, _, _| up());
        let hide = fire.clone();
        b.connect_unmap(move |_| hide(false));
        let blur = fire.clone();
        window.connect_is_active_notify(move |w| {
            if !w.is_active() {
                blur(false);
            }
        });
        // Accessible activation does not necessarily produce a key or pointer event.
        let activate = fire.clone();
        b.connect_clicked(move |_| {
            if pointer.get() { return; }
            activate(true);
            activate(false);
        });
        click.connect_cancel(move |_, _| finish());
        b.add_controller(click);
        pad.append(&b);
    }
    for import in [false, true] {
        let b = gtk::Button::with_label(&app.tr(if import {
            "导入游戏存档（仅 localStorage）"
        } else {
            "导出游戏存档（仅 localStorage）"
        }));
        let (w, v, s, g, o, a, row) = (
            window.downgrade(),
            view.downgrade(),
            source.clone(),
            game.clone(),
            origin.clone(),
            app.clone(),
            bar.downgrade(),
        );
        b.connect_clicked(move |_| {
            let (Some(w), Some(v), Some(row)) = (w.upgrade(), v.upgrade(), row.upgrade()) else {
                return;
            };
            let (s, g, o, a) = (s.clone(), g.clone(), o.clone(), a.clone());
            row.set_sensitive(false);
            glib::spawn_future_local(async move {
                if transfer(&w, &v, &s, &g, &o, &a, import).await.is_err() && w.is_visible() {
                    gtk::AlertDialog::builder()
                        .message(a.tr("游戏存档操作失败"))
                        .build()
                        .show(Some(&w));
                }
                row.set_sensitive(true);
            });
        });
        bar.append(&b);
    }
    scroll.set_child(Some(&bar));
    layout.append(&scroll);
    window.set_child(Some(&layout));
    let weak = view.downgrade();
    window.connect_close_request(move |_| {
        if let Some(view) = weak.upgrade() {
            view.stop_loading();
        }
        glib::Propagation::Proceed
    });
    if let Some(player) = game.player() {
        let movie = game.movie();
        if !game.allows_resource(player.clone())
            || !game.allows_resource(movie.clone())
            || [&player, &movie]
                .iter()
                .any(|v| Url::parse(v).map_or(true, |u| u.origin() != url.origin()))
        {
            return Err("BLOCKED");
        }
        let args = json!([player, movie, error])
            .to_string()
            .replace('<', r"\u003c");
        let html = include_str!("ruffle.html").replace("__PARK_ARGUMENTS__", &args);
        view.load_html(&html, Some(&address));
    } else {
        view.load_uri(&address);
    }
    view.grab_focus();
    Ok(())
}

async fn evaluate(view: &WebView, script: &str, input: &Value) -> Result<String> {
    let args = glib::VariantDict::new(None);
    args.insert("payload", input.to_string());
    view.call_async_javascript_function_future(
        script,
        Some(&args.end()),
        Some("org.hentaipark.game"),
        None,
    )
    .await
    .map(|v| v.to_string())
    .map_err(|_| "GAME")
}

async fn transfer(
    w: &gtk::Window,
    v: &WebView,
    source: &str,
    game: &OnlineGame,
    origin: &str,
    app: &crate::app::App,
    import: bool,
) -> Result<()> {
    const LIMIT: usize = 12 * 1024 * 1024;
    let valid = || w.is_visible() && v.uri().is_some_and(|u| game.allows_document(u.to_string()));
    if !valid() {
        return Err("GAME");
    }
    let chooser = gtk::FileDialog::builder().initial_name("game.json").build();
    let file = if import {
        chooser.open_future(Some(w)).await
    } else {
        chooser.save_future(Some(w)).await
    };
    let Ok(file) = file else { return Ok(()) };
    let path = file.path().ok_or("GAME")?;
    if import {
        let data: Value = gio::spawn_blocking(move || {
            use std::io::Read;
            let mut buf = vec![];
            std::fs::File::open(path)
                .ok()?
                .take(LIMIT as u64 + 1)
                .read_to_end(&mut buf)
                .ok()?;
            if buf.len() > LIMIT {
                return None;
            }
            serde_json::from_slice(&buf).ok()
        })
        .await
        .map_err(|_| "GAME")?
        .ok_or("GAME")?;
        if data["origin"] != origin
            || data["game"] != game.storage_id()
            || data["source"] != source
            || !data["localStorage"]
                .as_object()
                .is_some_and(|m| m.values().all(Value::is_string))
        {
            return Err("GAME");
        }
        let dlg = gtk::AlertDialog::builder()
            .message(app.tr("导入游戏存档"))
            .buttons([app.tr("取消"), app.tr("导入")])
            .cancel_button(0)
            .default_button(0)
            .build();
        if dlg.choose_future(Some(w)).await != Ok(1) {
            return Ok(());
        }
        if !valid()||evaluate(v,r#"const x=JSON.parse(payload);if(x.origin!==location.origin)throw Error();
        const old=Object.entries(localStorage);function put(a){localStorage.clear();for(const [k,b] of a)localStorage.setItem(k,b)}
        try{put(Object.entries(x.localStorage));return 'ok'}catch(e){put(old);throw e}"#,&data).await?!="ok"{return Err("GAME")}
        v.reload();
    } else {
        if !valid() {
            return Err("GAME");
        }
        let raw=evaluate(v,r#"if(location.origin!==JSON.parse(payload))throw Error();return JSON.stringify(Object.fromEntries(Object.entries(localStorage)))"#,&json!(origin)).await?;
        if raw.len() > LIMIT {
            return Err("GAME");
        }
        let storage: Value = serde_json::from_str(&raw).map_err(|_| "GAME")?;
        let out=json!({"source":source,"game":game.storage_id(),"origin":origin,"localStorage":storage}).to_string();
        if out.len() > LIMIT {
            return Err("GAME");
        }
        file.replace_contents_future(out.into_bytes(), None, false, gio::FileCreateFlags::PRIVATE)
            .await
            .map_err(|_| "GAME")?;
    }
    Ok(())
}
