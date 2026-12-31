use super::*;
use park_ffi::{TavernChat, TavernOutput};
use std::io::Read;
use std::sync::Mutex;

fn message_text(editor: &gtk::TextView) -> String {
    let buffer = editor.buffer();
    buffer.text(&buffer.start_iter(), &buffer.end_iter(), true).to_string()
}

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("酒馆"), false);
    let list = column(8);
    let actions = row(8);
    for (caption, kind) in [("角色卡", "character"), ("世界书", "lorebook")] {
        let s = shell.clone();
        actions.append(&button(
            &format!("{} · {}", s.tr("新建"), s.tr(caption)),
            move || {
                let page = s.page(&s.tr(caption), false);
                let (store, private, s) = (s.app.store.clone(), s.app.incognito(), s.clone());
                page.scope.clone().run(
                    move |_| {
                        store
                            .tavern_editor(None, kind.into(), private)
                            .map_err(|_| "加载失败")
                    },
                    move |r| match r {
                        Ok(editor) => edit(s, &page, editor, None, kind),
                        Err(e) => page.body.append(&label(&s.tr(e))),
                    },
                );
            },
        ));
    }
    page.body.append(&actions);
    let (s, p, l) = (shell.clone(), page.clone(), list.clone());
    page.body.append(&button(&shell.tr("导入"), move || {
        let (s, p, l) = (s.clone(), p.clone(), l.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let Ok(file) = gtk::FileDialog::new().open_future(Some(&s.window)).await else {
                return;
            };
            if !p.scope.current(&token) {
                return;
            }
            let Some(path) = file.path() else { return };
            let store = s.app.store.clone();
            p.scope.clone().run(
                move |_| {
                    let mut bytes = Vec::new();
                    std::fs::File::open(path)
                        .map_err(|_| "无法读取文件，请重试")?
                        .take(32 * 1024 * 1024 + 1)
                        .read_to_end(&mut bytes)
                        .map_err(|_| "无法读取文件，请重试")?;
                    store
                        .import_tavern_file(bytes)
                        .map_err(|_| "酒馆资源格式无效")
                },
                move |result| match result {
                    Ok(()) => catalog(s, p, l),
                    Err(e) => l.prepend(&label(&s.tr(e))),
                },
            );
        });
    }));
    page.body.append(&list);
    let (s, p, l) = (shell.clone(), page.clone(), list.downgrade());
    list.connect_map(move |_| {
        if let Some(list) = l.upgrade() {
            catalog(s.clone(), p.clone(), list)
        }
    });
    catalog(shell, page, list);
}

pub(super) fn session(shell: Rc<Shell>, id: String, title: &str) {
    let page = shell.page(title, false);
    let (store, private) = (shell.app.store.clone(), shell.app.incognito());
    page.scope.clone().run(
        move |_| store.open_tavern_chat(id, private).map_err(|_| "加载失败"),
        move |result| conversation(shell, page, result),
    );
}

fn catalog(shell: Rc<Shell>, page: Page, list: gtk::Box) {
    loading(&list, &shell.app);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| store.tavern_catalog().map_err(|_| "加载失败"),
        move |result| {
            clear(&list);
            let items = match result {
                Ok(v) => v,
                Err(e) => {
                    list.append(&label(&shell.tr(e)));
                    return;
                }
            };
            if items.is_empty() {
                list.append(&crate::ui::page_message(
                    "user-available-symbolic",
                    &shell.tr("暂无内容"),
                ));
            }
            for item in items {
                let key = match item.kind.as_str() {
                    "session" => "会话",
                    "lorebook" => "世界书",
                    _ => "角色卡",
                };
                let caption = format!("{} · {}", shell.tr(key), item.title);
                let s = shell.clone();
                let line = row(6);
                list.append(&line);
                let (id, pinned, session) = (item.id.clone(), item.pinned, item.kind == "session");
                let open = button(&caption, move || {
                    if item.kind == "session" {
                        self::session(s.clone(), item.id.clone(), &item.title);
                        return;
                    }
                    let page = s.page(&item.title, false);
                    let (id, kind, store, private, s) = (
                        item.id.clone(),
                        item.kind.clone(),
                        s.app.store.clone(),
                        s.app.incognito(),
                        s.clone(),
                    );
                    {
                        let (card, uid) = (kind == "character", id.clone());
                        page.scope.clone().run(
                            move |_| {
                                store
                                    .tavern_editor(Some(id), kind, private)
                                    .map_err(|_| "加载失败")
                            },
                            move |result| {
                                let editor = match result {
                                    Ok(v) => v,
                                    Err(e) => {
                                        page.body.append(&label(&s.tr(e)));
                                        return;
                                    }
                                };
                                if card {
                                    let s = s.clone();
                                    let uid = uid.clone();
                                    page.body.append(&button(&s.tr("新建会话"), move || {
                                        let next = s.page(&s.tr("新建会话"), false);
                                        let (s, store, uid) =
                                            (s.clone(), s.app.store.clone(), uid.clone());
                                        next.scope.clone().run(
                                            move |_| {
                                                store
                                                    .create_tavern_chat(uid, private)
                                                    .map_err(|_| "加载失败")
                                            },
                                            move |result| conversation(s, next, result),
                                        );
                                    }));
                                }
                                edit(
                                    s,
                                    &page,
                                    editor,
                                    Some(uid),
                                    if card { "character" } else { "lorebook" },
                                );
                            },
                        );
                    }
                });
                open.set_hexpand(true);
                line.append(&open);
                for remove in [false, true] {
                    if session && !remove {
                        continue;
                    }
                    let caption = if remove {
                        "删除"
                    } else if pinned {
                        "取消置顶"
                    } else {
                        "置顶"
                    };
                    let (s, p, l, id) = (shell.clone(), page.clone(), list.clone(), id.clone());
                    line.append(&button(&shell.tr(caption), move || {
                        let (s, p, l, id) = (s.clone(), p.clone(), l.clone(), id.clone());
                        let token = p.scope.token();
                        glib::spawn_future_local(async move {
                            if remove {
                                let dlg = gtk::AlertDialog::builder()
                                    .message(s.tr(if session {
                                        "删除会话？"
                                    } else {
                                        "删除已保存的资源？"
                                    }))
                                    .buttons([s.tr("取消"), s.tr("删除")])
                                    .cancel_button(0)
                                    .default_button(0)
                                    .build();
                                if dlg.choose_future(Some(&s.window)).await != Ok(1)
                                    || !p.scope.current(&token)
                                {
                                    return;
                                }
                            }
                            let store = s.app.store.clone();
                            p.scope.clone().run(
                                move |_| {
                                    if session {
                                        store.delete_tavern_session(id)
                                    } else if remove {
                                        store.delete_tavern_resource(id)
                                    } else {
                                        store.pin_tavern_resource(id, !pinned)
                                    }
                                    .map_err(|_| "操作失败，请重试")
                                },
                                move |r| {
                                    if r.is_ok() {
                                        catalog(s, p, l)
                                    } else {
                                        l.prepend(&label(&s.tr("操作失败，请重试")))
                                    }
                                },
                            );
                        });
                    }));
                }
            }
        },
    );
}

fn edit(
    s: Rc<Shell>,
    page: &Page,
    editor: park_ffi::TavernEditor,
    id: Option<String>,
    kind: &'static str,
) {
    let Ok(doc) = parse(&editor.content) else {
        return;
    };
    if let Some(uid) = id.clone() {
        let s = s.clone();
        page.body.append(&button(&s.tr("文本版本历史"), move || {
            let (uid, store, page, s) = (
                uid.clone(),
                s.app.store.clone(),
                s.page(&s.tr("文本版本历史"), false),
                s.clone(),
            );
            page.scope.clone().run(
                move |_| store.tavern_text_revisions(uid).map_err(|_| "加载失败"),
                move |result| match result {
                    Ok(list) if !list.is_empty() => {
                        for rev in list {
                            let date = glib::DateTime::from_unix_local(rev.saved_at / 1000)
                                .ok()
                                .and_then(|v| v.format("%F %T").ok())
                                .unwrap_or_default();
                            let item = gtk::Expander::new(Some(&date));
                            let body = label(&rev.content);
                            body.set_selectable(true);
                            item.set_child(Some(&body));
                            page.body.append(&item);
                        }
                    }
                    other => page
                        .body
                        .append(&label(&s.tr(other.err().unwrap_or("没有找到")))),
                },
            );
        }));
    }
    let wrapped = doc["data"].is_object();
    let source = if wrapped { &doc["data"] } else { &doc };
    let mut fields = vec![];
    for (key, caption) in [
        ("name", "名称"),
        ("description", "描述"),
        ("personality", "性格"),
        ("scenario", "场景"),
        ("first_mes", "开场白"),
        ("entries", "世界书词条"),
    ] {
        if kind == "lorebook" && !matches!(key, "name" | "entries")
            || kind == "character" && key == "entries"
        {
            continue;
        }
        let field = gtk::TextView::builder()
            .wrap_mode(gtk::WrapMode::WordChar)
            .accepts_tab(false)
            .build();
        let text = if key == "entries" {
            serde_json::to_string_pretty(&source[key]).unwrap_or_default()
        } else {
            string(source, key)
        };
        field.buffer().set_text(&text);
        page.body.append(&label(&if key == "entries" {
            format!("{} · JSON", s.tr(caption))
        } else {
            s.tr(caption)
        }));
        let scroll = gtk::ScrolledWindow::builder()
            .child(&field)
            .min_content_height(if key == "name" { 34 } else { 90 })
            .build();
        page.body.append(&scroll);
        fields.push((key, field));
    }
    let status = label("");
    let save = gtk::Button::with_label(&s.tr("保存"));
    page.body.append(&status);
    page.body.append(&save);
    let page = page.clone();
    save.connect_clicked(move |btn| {
        let mut doc = doc.clone();
        let target = if wrapped { &mut doc["data"] } else { &mut doc };
        for (key, field) in &fields {
            let b = field.buffer();
            let text = b.text(&b.start_iter(), &b.end_iter(), false);
            if *key == "name" && text.trim().is_empty() {
                status.set_label(&s.tr("角色名称不能为空"));
                return;
            }
            target[*key] = if *key == "entries" {
                match parse(&text) {
                    Ok(v) if v.is_array() => v,
                    _ => {
                        status.set_label(&s.tr("酒馆资源格式无效"));
                        return;
                    }
                }
            } else {
                json!(text.as_str())
            };
        }
        let (store, private, uid, key, previous) = (
            s.app.store.clone(),
            s.app.incognito(),
            id.clone(),
            editor.key.clone(),
            editor.recovered.then(|| editor.content.clone()),
        );
        let (s, btn, status) = (s.clone(), btn.clone(), status.clone());
        btn.set_sensitive(false);
        page.scope.run(
            move |_| {
                let content = doc.to_string();
                if previous.is_some() && !private {
                    store
                        .write_tavern_draft(key.clone(), content.clone(), previous)
                        .map_err(|_| "操作失败，请重试")?;
                }
                store
                    .save_tavern_card(uid, kind.into(), key, content, private)
                    .map_err(|_| "操作失败，请重试")
            },
            move |r| {
                if let Err(e) = r {
                    btn.set_sensitive(true);
                    status.set_label(&s.tr(e));
                } else {
                    s.pop();
                }
            },
        );
    });
}

struct Output(Arc<Mutex<String>>);
impl TavernOutput for Output {
    fn delta(&self, text: String) {
        if let Ok(mut buf) = self.0.lock() {
            buf.push_str(&text);
        }
    }
}

// The transcript already follows the bottom unless the reader has scrolled up.
// Render only a bounded tail while streaming. The complete text is kept by Output.
fn follow_output(history: &gtk::Box, scope: &Scope, buffer: &Arc<Mutex<String>>) -> gtk::Label {
    let preview = label("");
    preview.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    preview.set_max_width_chars(72);
    preview.set_visible(false);
    history.append(&preview);
    let weak = preview.downgrade();
    let stream = Arc::downgrade(buffer);
    let (scope, token) = (scope.clone(), scope.token());
    let mut displayed = 0;
    glib::timeout_add_local(Duration::from_millis(120), move || {
        let Some(label) = weak.upgrade() else { return glib::ControlFlow::Break };
        if !scope.current(&token) || label.parent().is_none() {
            return glib::ControlFlow::Break;
        }
        let Some(stream) = stream.upgrade() else { return glib::ControlFlow::Break };
        if label.is_mapped() || label.parent().is_some_and(|parent| parent.is_mapped()) {
            if let Ok(text) = stream.try_lock() {
                if displayed != text.len() {
                    displayed = text.len();
                    let start = text.char_indices().rev().nth(4095).map_or(0, |(i, _)| i);
                    let tail = text[start..].to_owned();
                    drop(text);
                    label.set_text(&tail);
                    label.set_visible(true);
                }
            }
        }
        glib::ControlFlow::Continue
    });
    preview
}

fn finish_turn(
    chat: &TavernChat, mode: &str, input: &str, reply: String, generated: UiResult<()>,
) -> UiResult<(Value, UiResult<()>)> {
    let empty = reply.trim().is_empty();
    let generated = if empty && generated.is_ok() {
        Err("生成失败，请检查模型连接后重试")
    } else {
        generated
    };
    let status = match generated {
        Ok(()) => "complete",
        Err("已取消") => "cancelled",
        Err(_) => "error",
    };
    let text = if empty { "" } else { &reply };
    let mut doc = chat
        .change(json!({"action":"finish","text":text,"status":status}).to_string())
        .map_err(|_| "操作失败，请重试")?;
    // begin clears the input. Restore only an unanswered turn, including when
    // the page has been closed, without replacing a more recent draft.
    if mode == "reply" && empty {
        doc = chat
            .change(json!({"action":"input","expected":"","text":input}).to_string())
            .map_err(|_| "草稿保存不可用")?;
    }
    Ok((parse(&doc)?, generated))
}

async fn edit_message(shell: &Shell, original: &str) -> Option<String> {
    let dialog = gtk::Window::builder()
        .title(shell.tr("编辑消息"))
        .transient_for(&shell.window)
        .modal(true)
        .destroy_with_parent(true)
        .default_width(480)
        .default_height(320)
        .build();
    dialog.set_titlebar(Some(&gtk::HeaderBar::new()));
    let body = column(12);
    margins(&body, 16);
    let view = gtk::TextView::builder()
        .wrap_mode(gtk::WrapMode::WordChar)
        .build();
    let buffer = view.buffer();
    buffer.set_text(original);
    body.append(
        &gtk::ScrolledWindow::builder()
            .child(&view)
            .vexpand(true)
            .build(),
    );
    let controls = row(8);
    controls.set_halign(gtk::Align::End);
    let (tx, rx) = futures_channel::oneshot::channel();
    let answer = Rc::new(RefCell::new(Some(tx)));
    let save = answer.clone();
    let weak = dialog.downgrade();
    controls.append(&button(&shell.tr("取消"), move || {
        if let Some(dialog) = weak.upgrade() {
            dialog.close();
        }
    }));
    controls.append(&button(&shell.tr("保存"), move || {
        let text = buffer
            .text(&buffer.start_iter(), &buffer.end_iter(), true)
            .to_string();
        if !text.trim().is_empty() {
            if let Some(tx) = save.borrow_mut().take() {
                let _ = tx.send(text);
            }
        }
    }));
    dialog.connect_hide(move |_| {
        answer.borrow_mut().take();
    });
    body.append(&controls);
    dialog.set_child(Some(&body));
    dialog.present();
    view.grab_focus();
    let result = rx.await.ok();
    dialog.close();
    result
}

fn bundled_terms(locale: &str) -> UiResult<String> {
    let file = crate::app::assets()
        .map_err(|_| "加载失败")?
        .join("worldbook_terms")
        .join(format!("{locale}.json"));
    let raw = std::fs::read_to_string(file).map_err(|_| "加载失败")?;
    let terms = parse(&raw)?;
    if !terms["terms"].is_object() {
        return Err("加载失败");
    }
    Ok(terms["terms"].to_string())
}

fn transcript(history: &gtk::Box) -> gtk::ScrolledWindow {
    let scroll = gtk::ScrolledWindow::builder()
        .vexpand(true)
        .min_content_height(112)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .child(
            &gtk::Viewport::builder()
                .scroll_to_focus(false)
                .child(history)
                .build(),
        )
        .build();
    let tail = Rc::new(Cell::new(true));
    let following = tail.clone();
    let adjustment = scroll.vadjustment();
    adjustment.connect_value_changed(move |a| {
        following.set(a.value() + a.page_size() >= a.upper() - 8.);
    });
    // GTK computes its viewport transform during allocation. Scroll after allocation
    // so the content moves along with the thumb on first presentation.
    let queued = Rc::new(Cell::new(false));
    adjustment.connect_changed(move |a| {
        if tail.get() && !queued.replace(true) {
            let (pending, weak) = (queued.clone(), a.downgrade());
            glib::idle_add_local_once(move || {
                pending.set(false);
                if let Some(adj) = weak.upgrade() {
                    adj.set_value((adj.upper() - adj.page_size()).max(adj.lower()));
                }
            });
        }
    });
    scroll
}

mod draft;

fn conversation(shell: Rc<Shell>, page: Page, result: UiResult<Arc<TavernChat>>) {
    let chat = match result {
        Ok(c) => c,
        Err(e) => {
            page.body.append(&label(&shell.tr(e)));
            return;
        }
    };
    if shell.app.incognito() {
        chat.make_private();
    }
    let history = column(8);
    let state = label("");
    state.set_accessible_role(gtk::AccessibleRole::Status);
    let expander = |title: &str| {
        let name = shell.tr(title);
        let heading = label(&name);
        heading.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        let section = gtk::Expander::new(None);
        section.set_label_widget(Some(&heading));
        section.update_property(&[gtk::accessible::Property::Label(&name)]);
        section
    };
    let config = expander("AI 服务设置");
    let controls = column(6);
    let base = gtk::Entry::new();
    base.set_placeholder_text(Some("https://example.com/v1"));
    let model = gtk::Entry::new();
    let key = gtk::PasswordEntry::new();
    let optional = shell.tr("可留空，适用于不需要密钥的服务。");
    key.update_property(&[gtk::accessible::Property::Description(&optional)]);
    let secret = key.clone();
    base.connect_changed(move |_| secret.set_text(""));
    controls.append(&label(&shell.tr(
        "酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。",
    )));
    let field = |name: &str, entry: &gtk::Widget| {
        let title = label(&shell.tr(name));
        title.set_mnemonic_widget(Some(entry));
        controls.append(&title);
        controls.append(entry);
    };
    field("接口地址", base.upcast_ref());
    controls.append(&dim_label(&shell.tr("HTTP 仅限本机或可信内网，会明文传输内容，不能使用 API 密钥。")));
    field("模型名称", model.upcast_ref());
    field("API 密钥", key.upcast_ref());
    controls.append(&dim_label(&optional));
    let invalid = label("");
    invalid.set_accessible_role(gtk::AccessibleRole::Alert);
    invalid.add_css_class("error");
    invalid.set_visible(false);
    controls.append(&invalid);
    for entry in [base.upcast_ref::<gtk::Editable>(), model.upcast_ref(), key.upcast_ref()] {
        let error = invalid.clone();
        entry.connect_changed(move |_| error.set_visible(false));
    }
    config.set_child(Some(&controls));
    config.set_expanded(false);
    page.body.append(&config);
    let scroll = transcript(&history);
    page.body.append(&scroll);
    state.set_visible(false);
    state.connect_label_notify(|v| v.set_visible(!v.text().is_empty()));
    page.body.append(&state);
    let bar = row(8);
    let input = gtk::TextView::builder().wrap_mode(gtk::WrapMode::WordChar)
        .top_margin(8).bottom_margin(8).left_margin(8).right_margin(8).build();
    input.update_property(&[gtk::accessible::Property::Label(&shell.tr("输入消息"))]);
    let composer = gtk::ScrolledWindow::builder().child(&input).hexpand(true)
        .hscrollbar_policy(gtk::PolicyType::Never).has_frame(true)
        .min_content_height(48).max_content_height(144).propagate_natural_height(true).build();
    composer.set_tooltip_text(Some(&shell.tr("输入消息")));
    let send = gtk::Button::with_label(&shell.tr("发送"));
    send.set_valign(gtk::Align::End);
    send.set_height_request(44);
    send.add_css_class("suggested-action");
    let submit = send.downgrade();
    let editor = input.downgrade();
    input.buffer().connect_changed(move |_| {
        if let (Some(send), Some(input)) = (submit.upgrade(), editor.upgrade()) {
            send.set_sensitive(input.is_editable() && !message_text(&input).trim().is_empty());
        }
    });
    bar.append(&composer);
    bar.append(&send);
    let stop = gtk::Button::with_label(&shell.tr("停止生成"));
    wrap_chip(&stop);
    stop.set_valign(gtk::Align::End);
    stop.set_height_request(44);
    stop.set_visible(false);
    let running = Rc::new(RefCell::new(None::<Arc<Request>>));
    let pending = running.clone();
    let stopping = shell.tr("正在停止生成…");
    let progress = state.clone();
    let editor = input.clone();
    stop.connect_clicked(move |btn| {
        if let Some(request) = pending.borrow().as_ref() {
            request.cancel();
            progress.set_text(&stopping);
            if btn.has_focus() {
                editor.grab_focus();
            }
            btn.set_sensitive(false);
        }
    });
    bar.append(&stop);
    // At large text sizes a translated action can leave only a few characters for typing.
    let layout = gtk::Overlay::builder().child(&bar).build();
    let probe = gtk::DrawingArea::builder().can_target(false).build();
    layout.add_overlay(&probe);
    let buttons = [send.clone(), stop.clone()];
    probe.connect_resize(move |_, width, _| {
        let longest = buttons.iter()
            .map(|b| b.create_pango_layout(b.label().as_deref()).pixel_size().0)
            .max().unwrap_or(0);
        let stacked = longest + 40 > width / 2;
        bar.set_orientation(if stacked { gtk::Orientation::Vertical } else { gtk::Orientation::Horizontal });
        for button in &buttons {
            button.set_halign(if stacked { gtk::Align::End } else { gtk::Align::Fill });
        }
    });
    page.body.append(&layout);
    let save = gtk::Button::with_label(&shell.tr("导出会话"));
    wrap_chip(&save);
    let (s, p, c) = (shell.clone(), page.clone(), chat.clone());
    save.connect_clicked(move |_| {
        let (s, p, c) = (s.clone(), p.clone(), c.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let file = gtk::FileDialog::builder()
                .initial_name("conversation.json")
                .build()
                .save_future(Some(&s.window))
                .await;
            let Some(path) = file.ok().and_then(|f| f.path()) else {
                return;
            };
            if !p.scope.current(&token) {
                return;
            }
            p.scope.clone().run(
                move |_| {
                    let bytes = c.export_session().map_err(|_| "导出失败，请重试")?;
                    let dir = path.parent().ok_or("导出失败，请重试")?;
                    let tmp =
                        tempfile::NamedTempFile::new_in(dir).map_err(|_| "导出失败，请重试")?;
                    std::fs::write(tmp.path(), bytes).map_err(|_| "导出失败，请重试")?;
                    tmp.persist(path).map_err(|_| "导出失败，请重试")?;
                    Ok(())
                },
                move |v| p.body.append(&label(&s.tr(v.err().unwrap_or("已保存")))),
            );
        });
    });
    let picker = gtk::DropDown::from_strings(&[]);
    picker.set_tooltip_text(Some(&shell.tr("消息操作")));
    picker.update_property(&[gtk::accessible::Property::Label(&shell.tr("消息操作"))]);
    // A long excerpt must not become the minimum width of the entire window.
    let excerpts = gtk::SignalListItemFactory::new();
    excerpts.connect_bind(|_, object| {
        let Some(item) = object.downcast_ref::<gtk::ListItem>() else { return };
        let Some(text) = item.item().and_downcast::<gtk::StringObject>() else { return };
        let content = label(&text.string());
        content.set_wrap(false);
        content.set_ellipsize(gtk::pango::EllipsizeMode::End);
        content.set_tooltip_text(Some(&text.string()));
        content.set_max_width_chars(28);
        item.set_child(Some(&content));
    });
    picker.set_factory(Some(&excerpts));
    let snapshot = Rc::new(RefCell::new(Arc::new(Value::Null)));
    let session_actions = column(8);
    let action_group = || gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .min_children_per_line(1)
        .column_spacing(6)
        .row_spacing(6)
        .build();
    let selected_actions = action_group();
    let generation = action_group();
    let empty = dim_label(&shell.tr("还没有消息"));
    session_actions.append(&empty);
    session_actions.append(&picker);
    session_actions.append(&selected_actions);
    session_actions.append(&generation);
    session_actions.append(&save);
    let tools = expander("消息操作");
    tools.set_child(Some(&session_actions));
    page.body.append(&tools);
    let draft = draft::Draft::attach(&shell, &input, &chat);
    send.set_sensitive(false);
    input.set_editable(false);
    let (editor, submit, feedback) = (input.clone(), send.clone(), state.clone());
    let error = shell.tr("加载失败");
    let c = chat.clone();
    let h = history.clone();
    let selected = picker.clone();
    let loaded = snapshot.clone();
    page.scope.run(
        move |_| parse(&c.document().map_err(|_| "加载失败")?),
        move |result| {
            if let Ok(doc) = result {
                editor.buffer().set_text(&string(&doc, "inputDraft"));
                editor.set_editable(true);
                submit.set_sensitive(!message_text(&editor).trim().is_empty());
                messages(&h, doc, &selected, &loaded);
            } else {
                feedback.set_text(&error);
            }
        },
    );
    let branch = gtk::Button::with_label(&shell.tr("从此处创建分支"));
    wrap_chip(&branch);
    append_chip(&selected_actions, &branch);
    {
        let (s, p, c, picker, snapshot) = (
            shell.clone(),
            page.clone(),
            chat.clone(),
            picker.clone(),
            snapshot.clone(),
        );
        branch.connect_clicked(move |_| {
            let (s, c) = (s.clone(), c.clone());
            let index = picker.selected();
            let expected = snapshot.borrow().clone();
            p.scope.run(
                move |_| {
                    let doc = parse(&c.document().map_err(|_| "加载失败")?)?;
                    if doc["messages"] != expected["messages"]
                        || index as usize >= rows(&doc["messages"]).len()
                    {
                        return Err("暂无可分支的消息");
                    }
                    c.branch(index).map_err(|_| "操作失败，请重试")
                },
                move |result| match result {
                    Ok(next_chat) => {
                        let next = s.page(&s.tr("分支会话"), false);
                        conversation(s, next, Ok(next_chat));
                    }
                    Err(e) => s.toast(&s.tr(e)),
                },
            );
        });
    }
    for (title, keep, edit) in [
        ("编辑消息", None, true),
        ("回滚到此处", Some(true), false),
        ("删除", Some(false), false),
        ("切换候选回复", None, false),
    ] {
        let action = gtk::Button::with_label(&shell.tr(title));
        wrap_chip(&action);
        append_chip(&selected_actions, &action);
        let (s, p, c, h, picker, snapshot) = (
            shell.clone(),
            page.clone(),
            chat.clone(),
            history.clone(),
            picker.clone(),
            snapshot.clone(),
        );
        let update = {
            let (snapshot, action) = (snapshot.clone(), action.downgrade());
            move |picker: &gtk::DropDown| {
                let Some(action) = action.upgrade() else {
                    return;
                };
                let index = picker.selected() as usize;
                let doc = snapshot.borrow();
                let count = rows(&doc["messages"]).len();
                action.set_sensitive(
                    index < count
                        && match keep {
                            Some(true) => index + 1 < count,
                            Some(false) => true,
                            None => {
                                edit || !rows(&doc["alternatives"][index.to_string()]).is_empty()
                            }
                        },
                );
            }
        };
        update(&picker);
        picker.connect_selected_notify(update);
        let actions = session_actions.downgrade();
        let send = send.clone();
        let editor = input.clone();
        action.connect_clicked(move |_| {
            let Some(actions) = actions.upgrade() else { return; };
            let index=picker.selected() as usize;
            let expected=snapshot.borrow().clone();
            let (s,p,c,h,picker,snapshot,actions,send)=(s.clone(),p.clone(),c.clone(),h.clone(),picker.clone(),snapshot.clone(),actions.clone(),send.clone());
            let editor = editor.clone();
            let token=p.scope.token();
            glib::spawn_future_local(async move {
                let mut text=String::new();
                if edit {
                    let Some(value)=edit_message(&s, &string(&expected["messages"][index],"content")).await else {return;};
                    text=value;
                } else if let Some(retain)=keep {
                    let dlg=gtk::AlertDialog::builder()
                        .message(s.tr(if retain {"回滚到此处？"} else {"删除消息？"}))
                        .detail(s.tr(if retain {"保留此条消息，删除后续消息。若要保留原对话，请选择从此处分支。"} else {"将删除此条及后续消息。"}))
                        .buttons([s.tr("取消"),s.tr(if retain {"回滚"} else {"删除"})])
                        .cancel_button(0).default_button(0).build();
                    if dlg.choose_future(Some(&s.window)).await != Ok(1) {return;}
                }
                if !p.scope.current(&token) {return;}
                actions.set_sensitive(false);
                send.set_sensitive(false);
                editor.set_editable(false);
                p.scope.run(move |_| {
                    let doc=parse(&c.document().map_err(|_|"加载失败")?)?;
                    if doc["messages"]!=expected["messages"] || doc["alternatives"]!=expected["alternatives"] {
                        return Err("操作失败，请重试");
                    }
                    let op=if edit {
                        json!({"action":"editMessage","index":index,"expected":doc["messages"][index],"text":text})
                    } else if let Some(retain)=keep {
                        json!({"action":"truncate","index":index,"keep":retain,"expected":doc["messages"][index]})
                    } else { json!({"action":"alternative","index":index}) };
                    parse(&c.change(op.to_string()).map_err(|_|"操作失败，请重试")?)
                },move |result|{
                    actions.set_sensitive(true);
                    editor.set_editable(true);
                    send.set_sensitive(!message_text(&editor).trim().is_empty());
                    match result {
                        Ok(doc)=>{messages(&h,doc,&picker,&snapshot);if keep.is_none(){picker.set_selected(index as u32);}},
                        Err(e)=>s.toast(&s.tr(e)),
                    }
                });
            });
        });
    }
    let regenerate = gtk::Button::with_label(&shell.tr("重新生成"));
    let summary = gtk::Button::with_label(&shell.tr("生成会话摘要"));
    let continuation = gtk::Button::with_label(&shell.tr("续写"));
    for action in [&regenerate, &continuation, &summary] {
        wrap_chip(action);
        append_chip(&generation, action);
    }
    {
        let loaded = snapshot.clone();
        let (selected, generation) = (selected_actions.downgrade(), generation.downgrade());
        let (retry, more, summarize) = (regenerate.downgrade(), continuation.downgrade(), summary.downgrade());
        let update = move |picker: &gtk::DropDown| {
            let doc = loaded.borrow();
            let messages = rows(&doc["messages"]);
            let has_messages = !messages.is_empty();
            let answer = messages.last().is_some_and(|m| m["role"] == "assistant");
            let can_retry = answer && messages.iter().rev().nth(1).is_some_and(|m| m["role"] == "user");
            let can_summarize = has_messages || !string(&doc, "memory").trim().is_empty();
            picker.set_visible(has_messages);
            empty.set_visible(!has_messages);
            if let Some(group) = selected.upgrade() { group.set_visible(has_messages); }
            if let Some(group) = generation.upgrade() { group.set_visible(can_summarize); }
            if let Some(button) = retry.upgrade() { button.set_sensitive(can_retry); }
            if let Some(button) = more.upgrade() { button.set_sensitive(answer); }
            if let Some(button) = summarize.upgrade() { button.set_sensitive(can_summarize); }
        };
        update(&picker);
        picker.connect_selected_notify(update);
    }
    // A stopped completion must not cancel unrelated work on the session page.
    let generation_scope = Scope::default();
    let teardown = generation_scope.clone();
    page.body.connect_unrealize(move |_| teardown.cancel());
    for (trigger, mode) in [
        (send.clone(), "reply"),
        (regenerate, "regenerate"),
        (continuation, "continuation"),
        (summary, "summary"),
    ] {
        let (shell, chat, scope, base, model, key, input, state, config, history, send, actions) = (
            shell.clone(),
            chat.clone(),
            generation_scope.clone(),
            base.clone(),
            model.clone(),
            key.clone(),
            input.clone(),
            state.clone(),
            config.clone(),
            history.clone(),
            send.downgrade(),
            session_actions.downgrade(),
        );
        let (picker, snapshot) = (picker.clone(), snapshot.clone());
        let draft = draft.clone();
        let (stop, running) = (stop.clone(), running.clone());
        let invalid = invalid.clone();
        let fields = controls.clone();
        trigger.connect_clicked(move |_| {
        let Some(send) = send.upgrade() else { return; };
        if running.borrow().is_some() { return; }
        let (picker,loaded)=(picker.clone(),snapshot.clone());
        let text = message_text(&input);
        if mode == "reply" && text.trim().is_empty() {
            return;
        }
        let endpoint = base.text().trim().to_owned();
        let model_name = model.text().trim().to_owned();
        let secret = key.text().to_string();
        let show_error = |field: &gtk::Widget, message: String| {
            config.set_expanded(true);
            fields.reorder_child_after(&invalid, Some(field));
            invalid.set_text(&message);
            invalid.set_visible(true);
            field.grab_focus();
        };
        let required = |name: &str| shell.tr("请填写：{fields}").replace("{fields}", &shell.tr(name));
        if endpoint.is_empty() {
            return show_error(base.upcast_ref(), required("接口地址"));
        }
        if !park_ffi::valid_model_endpoint(endpoint.clone()) {
            return show_error(base.upcast_ref(), shell.tr("接口地址无效"));
        }
        if model_name.is_empty() {
            return show_error(model.upcast_ref(), required("模型名称"));
        }
        if model_name.len() > 200 {
            return show_error(model.upcast_ref(), shell.tr("模型配置无效"));
        }
        if endpoint.starts_with("http:") && !secret.is_empty() {
            return show_error(key.upcast_ref(), shell.tr("HTTP 服务不能发送 API 密钥"));
        }
        if secret.len() > 4096 {
            return show_error(key.upcast_ref(), shell.tr("模型配置无效"));
        }
        let (model, key) = (model_name, secret);
        let (service, chat, state, history, input, send, s) = (
            shell.app.service.clone(),
            chat.clone(),
            state.clone(),
            history.clone(),
            input.clone(),
            send.clone(),
            shell.clone(),
        );
        let Some(actions)=actions.upgrade() else {return;};
        let locale = shell.app.locale();
        let barrier = draft.before_generation();
        actions.set_sensitive(false);
        send.set_sensitive(false);
        input.set_editable(false);
        config.set_expanded(false);
        state.set_text(&shell.tr(if mode == "summary" { "正在生成" } else { "正在生成回复…" }));
        let (stop, running, operation) = (stop.clone(), running.clone(), scope.clone());
        send.set_visible(false);
        stop.set_visible(true);
        stop.set_sensitive(true);
        stop.grab_focus();
        *running.borrow_mut() = Some(scope.token());
        let buf = Arc::new(Mutex::new(String::new()));
        let preview = follow_output(&history, &scope, &buf);
        scope.run(
            move |request| {
                let snapshot = {
                    let _guard = barrier.lock().map_err(|_| "操作失败，请重试")?;
                    if mode!="reply" {draft::Draft::persist(&chat,&text)?;}
                    let snapshot = chat.document().map_err(|_| "加载失败")?;
                    if mode != "summary" {
                        let mut op = json!({"action":"begin","mode":mode,"text":if mode=="reply" {&text} else {""}});
                        if mode == "reply" {
                            let current = parse(&snapshot)?;
                            if let Some(last) = rows(&current["messages"]).last().filter(|m|
                                m["role"] == "user" && m["content"] == text.trim()
                            ) {
                                op["retryUser"] = last.clone();
                            }
                        }
                        chat.change(op.to_string()).map_err(|_| "操作失败，请重试")?;
                    }
                    snapshot
                };
                let summary = mode == "summary";
                let generated = (|| {
                    let messages=if summary {
                        let doc=parse(&snapshot)?;
                        let mut visible=string(&doc,"memory");
                        for m in rows(&doc["messages"]) {
                            let name=string(m,"name");
                            visible.push_str(&format!("\n{}: {}",if name.is_empty(){string(m,"role")}else{name},string(m,"content")));
                        }
                        if visible.trim().is_empty() || visible.len()>256*1024 {return Err("操作失败，请重试")}
                        json!([{"role":"system","content":"Summarize established events, characters, relationships and unresolved goals into concise story memory. Do not invent events."},{"role":"user","content":visible}])
                    }else{
                        parse(&chat.prompt("{}".into(),bundled_terms(&locale)?,mode.into()).map_err(|_|"模型配置无效")?)?["messages"].clone()
                    };
                    service
                        .generate_tavern(
                            endpoint,
                            model,
                            key,
                            messages.to_string(),
                            0.8,
                            4096,
                            request,
                            Box::new(Output(buf.clone())),
                        )
                        .map_err(|error| match error {
                            SourceFailure::Cancelled => "已取消",
                            other => source_error(other),
                        })
                })();
                let reply = buf.lock().map_err(|_| "操作失败，请重试")?.clone();
                if summary {
                    generated?;
                    if reply.trim().is_empty() || reply.len()>256*1024 {return Err("操作失败，请重试")}
                    return Ok((parse(&snapshot)?,Ok(()),Some((chat,snapshot,reply))))
                }
                let (doc, result) = finish_turn(&chat, mode, &text, reply, generated)?;
                Ok((doc, result, None))
            },
            move |result| {
                operation.cancel();
                history.remove(&preview);
                let restore_focus = stop.has_focus();
                stop.set_visible(false);
                send.set_visible(true);
                running.borrow_mut().take();
                input.set_editable(true);
                send.set_sensitive(!message_text(&input).trim().is_empty());
                actions.set_sensitive(true);
                if restore_focus { input.grab_focus(); }
                match result {
                    Ok((_,_,Some((chat,snapshot,reply))))=>{
                        state.set_text("");
                        let page=s.page(&s.tr("生成会话摘要"),false);
                        page.body.append(&label(&reply));
                        let scope=page.scope.clone();
                        page.body.append(&button(&s.tr("保存"),move ||{
                            let (chat,reply,snapshot,s)=(chat.clone(),reply.clone(),snapshot.clone(),s.clone());
                            scope.run(move |_|{
                                if chat.document().ok().as_ref()!=Some(&snapshot){return Err("操作失败，请重试")}
                                chat.change(json!({"action":"details","memory":reply}).to_string()).map_err(|_|"操作失败，请重试")
                            },move |res|match res{Ok(_)=>s.pop(),Err(e)=>s.toast(&s.tr(e))});
                        }));
                    }
                    Ok((doc, generated,None)) => {
                        let unanswered = rows(&doc["messages"]).last()
                            .is_some_and(|last| last["role"] == "user");
                        if mode == "reply" && (!unanswered || generated.is_ok()) {
                            input.set_editable(false);
                            input.buffer().set_text("");
                            input.set_editable(true);
                        }
                        messages(&history, doc, &picker, &loaded);
                        state.set_text(&generated.err().map(|e| s.tr(e)).unwrap_or_default());
                    }
                    Err(e) => state.set_text(&s.tr(e)),
                }
            },
        );
    });
    }
}

fn messages(
    history: &gtk::Box,
    doc: Value,
    picker: &gtk::DropDown,
    snapshot: &RefCell<Arc<Value>>,
) {
    clear(history);
    let doc = Arc::new(doc);
    *snapshot.borrow_mut() = doc.clone();
    let choices = gtk::StringList::new(&[]);
    for (index, message) in rows(&doc["messages"]).iter().enumerate() {
        let excerpt = string(message, "content")
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .chars()
            .take(32)
            .collect::<String>();
        choices.append(&format!("{} · {}", index + 1, excerpt));
    }
    picker.set_model(Some(&choices));
    if choices.n_items() > 0 {
        picker.set_selected(choices.n_items() - 1);
    }
    picker.notify("selected");
    for message in rows(&doc["messages"]) {
        let user = message["role"] == "user";
        let block = column(6);
        block.set_halign(if user {
            gtk::Align::End
        } else {
            gtk::Align::Start
        });
        if user {
            block.add_css_class("card");
        }
        let identity = row(6);
        let icon = if user {
            "avatar-default-symbolic"
        } else {
            "face-smile-symbolic"
        };
        identity.append(&gtk::Image::from_icon_name(icon));
        let author = label(&string(message, "name"));
        author.add_css_class("heading");
        author.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        identity.append(&author);
        block.append(&identity);
        let content = label(&string(message, "content"));
        content.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        content.set_selectable(true);
        content.set_max_width_chars(72);
        block.append(&content);
        history.append(&block);
    }
}
