use super::*;
use std::path::PathBuf;

fn encode(path: PathBuf) -> UiResult<Vec<u8>> {
    let invalid = |_| "图片无法处理";
    let reader = image::ImageReader::open(path)
        .and_then(|r| r.with_guessed_format())
        .map_err(invalid)?;
    let image = reader.decode().map_err(|_| "图片无法处理")?;
    compress(image)
}

fn compress(image: image::DynamicImage) -> UiResult<Vec<u8>> {
    for bound in [1280, 960, 720, 480] {
        let limit = bound.min(image.width().max(image.height()));
        let resized = image.thumbnail(limit, limit);
        let mut bytes = std::io::Cursor::new(Vec::new());
        resized
            .write_to(&mut bytes, image::ImageFormat::Png)
            .map_err(|_| "图片无法处理")?;
        if bytes.get_ref().len() <= 1_800_000 {
            return Ok(bytes.into_inner());
        }
    }
    Err("图片无法处理")
}

fn service_header(shell: &Shell, title: &str, choices: &[gtk::ToggleButton]) -> gtk::Box {
    let header = row(8);
    let title = label(&shell.tr(title));
    title.add_css_class("heading");
    title.set_hexpand(true);
    header.append(&title);
    let all = shell.tr("全选");
    let none = shell.tr("取消全选");
    let toggle = gtk::Button::with_label(&all);
    toggle.add_css_class("flat");
    let buttons = Rc::new(choices.to_vec());
    for choice in choices {
        let (buttons, weak, all, none) = (
            Rc::downgrade(&buttons),
            toggle.downgrade(),
            all.clone(),
            none.clone(),
        );
        choice.connect_toggled(move |_| {
            if let (Some(group), Some(toggle)) = (buttons.upgrade(), weak.upgrade()) {
                toggle.set_label(if group.iter().all(|c| c.is_active()) {
                    &none
                } else {
                    &all
                });
            }
        });
    }
    toggle.connect_clicked(move |_| {
        let active = !buttons.iter().all(|b| b.is_active());
        for b in buttons.iter() {
            b.set_active(active);
        }
    });
    header.append(&toggle);
    header
}

pub(super) fn open(shell: Rc<Shell>, sites: &[Value]) {
    let page = shell.page(&shell.tr("图片反搜"), false);
    let title = label(&shell.tr("寻找图片出处"));
    title.add_css_class("park-hero-title");
    page.body.append(&title);
    page.body.append(&dim_label(
        &shell.tr("从截图或插画查找出处，再用作品名或番号搜索资源"),
    ));
    let preview = gtk::Picture::new();
    preview.set_visible(false);
    preview.set_size_request(100, 220);
    preview.set_content_fit(gtk::ContentFit::Contain);
    preview.set_can_shrink(true);
    let pick = gtk::Button::new();
    pick.add_css_class("park-reverse-picker");
    pick.set_tooltip_text(Some(&shell.tr("选择图片")));
    let area = column(0);
    let empty = column(6);
    empty.set_halign(gtk::Align::Center);
    empty.set_valign(gtk::Align::Center);
    empty.set_vexpand(true);
    let icon = gtk::Image::from_icon_name("image-x-generic-symbolic");
    icon.set_pixel_size(40);
    empty.append(&icon);
    let prompt = label(&shell.tr("选择图片"));
    prompt.set_halign(gtk::Align::Center);
    prompt.add_css_class("heading");
    empty.append(&prompt);
    empty.append(&dim_label(&shell.tr("支持截图、插画和照片")));
    area.append(&empty);
    area.append(&preview);
    pick.set_child(Some(&area));
    let search = gtk::Button::with_label(&shell.tr("开始反搜"));
    search.set_sensitive(false);
    search.add_css_class("suggested-action");
    let out = column(6);
    let bytes = Rc::new(RefCell::new(Vec::new()));
    page.body.append(&pick);
    let crop = gtk::Button::with_label(&shell.tr("裁剪图片"));
    let actions = row(8);
    let edits = row(8);
    edits.append(&crop);
    edits.set_visible(false);
    preview.connect_paintable_notify({
        let edits = edits.clone();
        move |picture| {
            let loaded = picture.paintable().is_some();
            picture.set_visible(loaded);
            empty.set_visible(!loaded);
            edits.set_visible(loaded);
        }
    });
    let paste = gtk::Button::with_label(&shell.tr("粘贴图片"));
    actions.append(&paste);
    actions.append(&edits);
    {
        let (s, p, preview, bytes, out) = (
            shell.clone(),
            page.scope.clone(),
            preview.clone(),
            bytes.clone(),
            out.clone(),
        );
        paste.connect_clicked(move |button| {
            let (s, p, preview, bytes, out) = (
                s.clone(),
                p.clone(),
                preview.clone(),
                bytes.clone(),
                out.clone(),
            );
            let token = p.token();
            button
                .clipboard()
                .read_texture_async(gio::Cancellable::NONE, move |result| {
                    if !p.current(&token) {
                        return;
                    }
                    let Ok(Some(tex)) = result else {
                        return show_toast(&s.window, &s.tr("剪贴板没有可粘贴的图片"));
                    };
                    let png = tex.save_to_png_bytes();
                    let scope = p.clone();
                    p.run(
                        move |_| {
                            compress(image::load_from_memory(&png).map_err(|_| "图片无法处理")?)
                        },
                        move |result| match result {
                            Ok(png) => {
                                let Ok(image) = gdk::Texture::from_bytes(&glib::Bytes::from(&png))
                                else {
                                    return show_toast(&s.window, &s.tr("图片无法处理"));
                                };
                                scope.cancel();
                                clear(&out);
                                *bytes.borrow_mut() = png;
                                preview.set_paintable(Some(&image));
                            }
                            Err(e) => show_toast(&s.window, &s.tr(e)),
                        },
                    );
                });
        });
    }
    {
        let (s, p, preview, bytes, out) = (
            shell.clone(),
            page.scope.clone(),
            preview.clone(),
            bytes.clone(),
            out.clone(),
        );
        crop.connect_clicked(move |_| {
            crop_editor(
                s.clone(),
                p.clone(),
                preview.clone(),
                bytes.clone(),
                out.clone(),
            );
        });
    }
    {
        let (s, p, preview, bytes, out, search) = (
            shell.clone(),
            page.scope.clone(),
            preview.clone(),
            bytes.clone(),
            out.clone(),
            search.clone(),
        );
        edits.append(&button(&s.tr("移除图片"), move || {
            p.cancel();
            clear(&out);
            preview.set_paintable(gdk::Paintable::NONE);
            bytes.borrow_mut().clear();
            search.set_sensitive(false);
        }));
    }
    page.body.append(&actions);
    let mut choices = Vec::new();
    let options = column(8);
    for (kind, title) in [
        ("general", "通用"),
        ("gallery", "本子"),
        ("anime", "里番"),
        ("jav", "JAV"),
    ] {
        let mut group = sites
            .iter()
            .filter(|site| match site["reverseCategory"].as_str() {
                Some(v @ ("gallery" | "anime" | "jav")) => v == kind,
                _ => kind == "general",
            })
            .peekable();
        if group.peek().is_none() {
            continue;
        }
        let flow = gtk::FlowBox::builder()
            .selection_mode(gtk::SelectionMode::None)
            .min_children_per_line(1)
            .max_children_per_line(16)
            .column_spacing(8)
            .row_spacing(8)
            .css_classes(["park-tags"])
            .build();
        let mut members = Vec::new();
        for site in group {
            let check = choice_button(&string(site, "name"));
            let mut note = string(site, "description");
            if site["vpnHint"] == true {
                if !note.is_empty() {
                    note.push_str(" · ");
                }
                note.push_str(&shell.tr("在中国大陆访问可能需要 VPN 或代理"));
            }
            if !note.is_empty() {
                check.set_tooltip_text(Some(&note));
            }
            members.push(check.clone());
            let (p, o) = (page.scope.clone(), out.downgrade());
            check.connect_toggled(move |_| {
                p.cancel();
                if let Some(o) = o.upgrade() {
                    clear(&o);
                }
            });
            append_chip(&flow, &check);
            choices.push((string(site, "key"), string(site, "name"), check));
        }
        options.append(&service_header(&shell, title, &members));
        options.append(&flow);
    }
    let buttons: Vec<_> = choices.iter().map(|(_, _, c)| c.clone()).collect();
    if buttons.is_empty() {
        page.body.append(&label(&shell.tr("没有启用的反搜服务")));
    } else {
        page.body
            .append(&service_header(&shell, "选择服务（可多选）", &buttons));
        page.body.append(&options);
    }
    let refresh = {
        let (search, preview) = (search.downgrade(), preview.downgrade());
        let all: Vec<_> = buttons.iter().map(|c| c.downgrade()).collect();
        Rc::new(move || {
            if let (Some(search), Some(image)) = (search.upgrade(), preview.upgrade()) {
                search.set_sensitive(
                    image.paintable().is_some()
                        && all
                            .iter()
                            .any(|c| c.upgrade().is_some_and(|b| b.is_active())),
                );
            }
        })
    };
    for button in &buttons {
        let update = refresh.clone();
        button.connect_toggled(move |_| update());
    }
    preview.connect_paintable_notify(move |_| refresh());
    page.body.append(&label(
        &shell.tr("点击搜索后，图片会上传至所选服务；请勿上传私人或敏感图片"),
    ));
    let cancel = gtk::Button::with_label(&shell.tr("取消"));
    cancel.set_visible(false);
    cancel
        .bind_property("visible", &search, "visible")
        .invert_boolean()
        .sync_create()
        .build();
    page.body.append(&search);
    page.body.append(&cancel);
    {
        let (scope, out) = (page.scope.clone(), out.clone());
        cancel.connect_clicked(move |cancel| {
            scope.cancel();
            clear(&out);
            cancel.set_visible(false);
        });
    }
    for button in &buttons {
        let cancel = cancel.clone();
        button.connect_toggled(move |_| cancel.set_visible(false));
    }
    {
        let cancel = cancel.clone();
        preview.connect_paintable_notify(move |_| cancel.set_visible(false));
    }
    if !shell.app.incognito() {
        let (s, scope, preview, bytes, choices, out) = (
            shell.clone(),
            page.scope.clone(),
            preview.clone(),
            bytes.clone(),
            choices.clone(),
            out.clone(),
        );
        let stop = cancel.clone();
        actions.append(&button(&s.tr("反搜历史"), move || {
            stop.set_visible(false);
            let (s, preview, bytes, choices, out) = (
                s.clone(),
                preview.clone(),
                bytes.clone(),
                choices.clone(),
                out.clone(),
            );
            scope.cancel();
            history(s, scope.clone(), out, move |image, png, sources| {
                for (key, _, check) in &choices {
                    check.set_active(sources.iter().any(|source| source == key));
                }
                preview.set_paintable(Some(&image));
                *bytes.borrow_mut() = png;
            });
        }));
    }
    page.body.append(&out);
    {
        let (s, p, bytes, out, preview) = (
            shell.clone(),
            page.scope.clone(),
            bytes.clone(),
            out.clone(),
            preview.clone(),
        );
        let drop_target = gtk::DropTarget::new(gio::File::static_type(), gdk::DragAction::COPY);
        drop_target.connect_drop(move |_, value, _, _| {
            let Ok(file) = value.get::<gio::File>() else {
                return false;
            };
            let Some(path) = file.path() else {
                return false;
            };
            let (s, scope, bytes, out, preview) = (
                s.clone(),
                p.clone(),
                bytes.clone(),
                out.clone(),
                preview.clone(),
            );
            p.run(
                move |_| encode(path),
                move |result| {
                    let texture = result.and_then(|png| {
                        let img = gdk::Texture::from_bytes(&glib::Bytes::from(&png))
                            .map_err(|_| "图片无法处理")?;
                        *bytes.borrow_mut() = png;
                        Ok(img)
                    });
                    match texture {
                        Ok(img) => {
                            scope.cancel();
                            clear(&out);
                            preview.set_paintable(Some(&img));
                        }
                        Err(e) => out.append(&label(&s.tr(e))),
                    }
                },
            );
            true
        });
        pick.add_controller(drop_target);
    }
    {
        let (s, p, bytes, out) = (
            shell.clone(),
            page.scope.clone(),
            bytes.clone(),
            out.clone(),
        );
        pick.connect_clicked(move |_| {
            let picker = gtk::FileDialog::builder()
                .title(s.tr("选择图片"))
                .modal(true)
                .build();
            let (s, p, bytes, out, preview) = (
                s.clone(),
                p.clone(),
                bytes.clone(),
                out.clone(),
                preview.clone(),
            );
            let token = p.token();
            let parent = s.window.clone();
            picker.open(Some(&parent), gio::Cancellable::NONE, move |result| {
                let Some(path) = result.ok().and_then(|file| file.path()) else {
                    return;
                };
                if !p.current(&token) {
                    return;
                }
                let scope = p.clone();
                p.run(
                    move |_| encode(path),
                    move |result| {
                        let texture = result.and_then(|png| {
                            let img = gdk::Texture::from_bytes(&glib::Bytes::from(&png))
                                .map_err(|_| "图片无法处理")?;
                            *bytes.borrow_mut() = png;
                            Ok(img)
                        });
                        match texture {
                            Ok(img) => {
                                scope.cancel();
                                clear(&out);
                                preview.set_paintable(Some(&img));
                            }
                            Err(e) => out.append(&label(&s.tr(e))),
                        }
                    },
                );
            });
        });
    }
    let page = page.scope;
    search.connect_clicked(move |_| {
        page.cancel();
        clear(&out);
        let selected = choices
            .iter()
            .filter(|(_, _, c)| c.is_active())
            .collect::<Vec<_>>();
        if selected.is_empty() {
            out.append(&label(&shell.tr("没有启用的反搜服务")));
            return;
        }
        if !shell.app.incognito() {
            let keys = selected.iter().map(|item| item.0.clone()).collect();
            let (store, png, s, output) = (
                shell.app.store.clone(),
                bytes.borrow().clone(),
                shell.clone(),
                out.clone(),
            );
            page.run(
                move |_| {
                    let time = glib::DateTime::now_utc()
                        .and_then(|date| date.format_iso8601())
                        .map_err(|_| "保存失败")?;
                    store
                        .remember_reverse_image(png, keys, time.to_string())
                        .map_err(|_| "保存失败")
                },
                move |res| {
                    if let Err(e) = res {
                        output.prepend(&label(&s.tr(e)));
                    }
                },
            );
        }
        cancel.set_visible(true);
        let remaining = Rc::new(std::cell::Cell::new(selected.len()));
        for (key, name, _) in selected {
            let (pending, cancel) = (remaining.clone(), cancel.clone());
            let done = move || {
                pending.set(pending.get() - 1);
                if pending.get() == 0 {
                    cancel.set_visible(false);
                }
            };
            out.append(&label(name));
            let group = column(6);
            out.append(&group);
            inline_loading(&group, &shell.app);
            let service = shell.app.service.clone();
            let (s, p, key, png) = (
                shell.clone(),
                page.clone(),
                key.clone(),
                bytes.borrow().clone(),
            );
            let (source, image) = (key.clone(), png.clone());
            page.run(
                move |r| {
                    let query = service
                        .reverse_image(key.clone(), png, r.clone())
                        .map_err(source_error)?;
                    if query.browser_url().is_some() {
                        let manifest =
                            parse(&service.source_manifest(key, r).map_err(source_error)?)?;
                        let domains: Vec<String> = rows(&manifest["domains"])
                            .iter()
                            .filter_map(Value::as_str)
                            .map(str::to_owned)
                            .collect();
                        return Ok((query, Some(domains)));
                    }
                    Ok((query, None))
                },
                move |result| {
                    let (query, domains) = match result {
                        Ok(pair) => pair,
                        Err(e) => {
                            done();
                            clear(&group);
                            return group.append(&label(&s.tr(e)));
                        }
                    };
                    let Some(domains) = domains else {
                        done();
                        return candidates(s, p, group, Ok(query));
                    };
                    let token = p.token();
                    glib::spawn_future_local(async move {
                        let result = crate::browser::reverse_upload(
                            &s.app.browser,
                            &source,
                            &query,
                            domains,
                            image,
                            || p.current(&token),
                        )
                        .await;
                        if !p.current(&token) {
                            return;
                        }
                        match result {
                            Ok((url, html)) => p.clone().run(
                                move |r| query.browser_result(url, html, r).map_err(source_error),
                                move |result| {
                                    done();
                                    candidates(s, p, group, result)
                                },
                            ),
                            Err(e) => {
                                done();
                                clear(&group);
                                group.append(&label(&s.tr(e)));
                            }
                        }
                    });
                },
            );
        }
    });
}

fn candidates(
    s: Rc<Shell>,
    p: Scope,
    group: gtk::Box,
    result: UiResult<Arc<park_ffi::ReverseQuery>>,
) {
    clear(&group);
    let (query, values) =
        match result.and_then(|q| Ok((q.clone(), parse(&q.preview().map_err(source_error)?)?))) {
            Ok(pair) => pair,
            Err(e) => return group.append(&label(&s.tr(e))),
        };
    render(&s, &group, &values);
    if query.has_more() {
        more_candidates(s, p, group, query, None);
    }
}

fn more_candidates(
    s: Rc<Shell>,
    p: Scope,
    group: gtk::Box,
    query: Arc<park_ffi::ReverseQuery>,
    error: Option<&str>,
) {
    let footer = column(4);
    group.append(&footer);
    if let Some(key) = error {
        footer.append(&label(&s.tr(key)));
    }
    let g = group.downgrade();
    let target = footer.downgrade();
    footer.append(&button(&s.tr("加载更多"), move || {
        let Some(group) = g.upgrade() else { return };
        let (s, q, prior, scope) = (s.clone(), query.clone(), query.clone(), p.clone());
        let Some(footer) = target.upgrade() else {
            return;
        };
        inline_loading(&footer, &s.app);
        p.run(
            move |r| {
                let next = if q.has_continuation() {
                    q.next_batch(r).map_err(source_error)?
                } else {
                    q
                };
                let rows: Value = parse(&next.batch_rows().map_err(source_error)?)?;
                Ok((next, rows))
            },
            move |result| match result {
                Ok((next, rows)) => {
                    clear(&group);
                    render(&s, &group, &rows);
                    if next.has_continuation() {
                        more_candidates(s, scope, group, next, None);
                    }
                }
                Err(e) => {
                    group.remove(&footer);
                    more_candidates(s, scope, group, prior, Some(e));
                }
            },
        );
    }));
}

fn history(
    shell: Rc<Shell>,
    scope: Scope,
    out: gtk::Box,
    select: impl Fn(gdk::Texture, Vec<u8>, Vec<Value>) + 'static,
) {
    loading(&out, &shell.app);
    let store = shell.app.store.clone();
    let select = Rc::new(select);
    scope.clone().run(
        move |_| {
            let saved = store.reverse_history().map_err(source_error)?;
            Ok((parse(&saved.entries())?, saved))
        },
        move |res| {
            clear(&out);
            let (entries, saved) = match res {
                Ok(pair) => pair,
                Err(e) => return out.append(&label(&shell.tr(e))),
            };
            if rows(&entries).is_empty() {
                return out.append(&crate::ui::page_message(
                    "document-open-recent-symbolic",
                    &shell.tr("暂无反搜历史"),
                ));
            }
            out.append(&label(&shell.tr("载入图片后可重新搜索")));
            for entry in rows(&entries) {
                let line = row(6);
                out.append(&line);
                let id = string(entry, "id");
                let sources = rows(&entry["sources"]).to_vec();
                let (s, scope_load, saved, image_id, choose, output) = (
                    shell.clone(),
                    scope.clone(),
                    saved.clone(),
                    id.clone(),
                    select.clone(),
                    out.downgrade(),
                );
                let load = button(&string(entry, "time"), move || {
                    let (saved, id, s, choose, sources, output) = (
                        saved.clone(),
                        image_id.clone(),
                        s.clone(),
                        choose.clone(),
                        sources.clone(),
                        output.clone(),
                    );
                    scope_load.cancel();
                    scope_load.run(
                        move |_| saved.picture(id).map_err(source_error),
                        move |res| {
                            let Some(out) = output.upgrade() else {
                                return;
                            };
                            clear(&out);
                            match res.and_then(|png| {
                                let texture = gdk::Texture::from_bytes(&glib::Bytes::from(&png))
                                    .map_err(|_| "图片无法处理")?;
                                Ok((texture, png))
                            }) {
                                Ok((image, png)) => choose(image, png, sources),
                                Err(e) => out.append(&label(&s.tr(e))),
                            }
                        },
                    );
                });
                load.set_hexpand(true);
                line.append(&load);
                let (s, scope_remove, weak) = (shell.clone(), scope.clone(), line.downgrade());
                line.append(&button(&shell.tr("删除"), move || {
                    let (store, id, s, weak) =
                        (s.app.store.clone(), id.clone(), s.clone(), weak.clone());
                    scope_remove.run(
                        move |_| store.remove_reverse_images(vec![id]).map_err(source_error),
                        move |res| {
                            if let Some(line) = weak.upgrade() {
                                match res {
                                    Ok(()) => line.set_visible(false),
                                    Err(e) => line.append(&label(&s.tr(e))),
                                }
                            }
                        },
                    );
                }));
            }
        },
    );
}

fn render(shell: &Rc<Shell>, group: &gtk::Box, items: &Value) {
    if rows(items).is_empty() {
        group.append(&label(&shell.tr("暂无内容")));
        return;
    }
    for item in rows(items) {
        let text = label(&string(item, "title"));
        text.set_selectable(true);
        text.add_css_class("heading");
        browse::translate_visible(shell, &text);
        group.append(&text);
        if let Some(description) = item["description"].as_str().filter(|v| !v.trim().is_empty()) {
            let body = label(description);
            browse::translate_visible(shell, &body);
            group.append(&body);
        }
        if let Some(score) = item["similarity"].as_f64() {
            group.append(&dim_label(
                &shell
                    .tr("相似度 {score}%")
                    .replace("{score}", &score.to_string()),
            ));
        }
        if item["uncertain"] == true {
            group.append(&label(&shell.tr("服务标记为低可信候选，请核对")));
        }
        let word = item["keyword"]
            .as_str()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| item["title"].as_str().unwrap_or_default())
            .to_owned();
        let s = shell.clone();
        group.append(&button(&s.tr("搜索资源"), move || {
            rankings::resources(s.clone(), word.clone(), String::new())
        }));
        if let Some(value) = item["details"].as_object() {
            let info = gtk::Expander::new(Some(&shell.tr("原站信息")));
            let value = label(&serde_json::to_string_pretty(value).unwrap_or_default());
            value.set_selectable(true);
            info.set_child(Some(&value));
            group.append(&info);
        }
        if let Some(url) = item["url"]
            .as_str()
            .and_then(|s| url::Url::parse(s).ok())
            .filter(|u| {
                matches!(u.scheme(), "https" | "http")
                    && u.has_host()
                    && u.username().is_empty()
                    && u.password().is_none()
            })
        {
            let title = shell.tr(if item["indirect"] == true {
                "打开链接"
            } else {
                "打开原站"
            });
            let link = gtk::LinkButton::with_label(url.as_str(), &title);
            link.set_halign(gtk::Align::Start);
            group.append(&link);
        }
        for key in ["keyword", "description"] {
            if let Some(value) = item[key].as_str().filter(|s| !s.is_empty()) {
                let sub = label(value);
                sub.set_selectable(true);
                sub.add_css_class("dim-label");
                group.append(&sub);
            }
        }
    }
}

fn crop_editor(
    shell: Rc<Shell>,
    scope: Scope,
    preview: gtk::Picture,
    bytes: Rc<RefCell<Vec<u8>>>,
    out: gtk::Box,
) {
    use std::cell::Cell;
    let Some(image) = preview.paintable() else {
        return;
    };
    let width = image.intrinsic_width() as f64;
    let height = image.intrinsic_height() as f64;
    if width <= 0. || height <= 0. {
        return;
    }
    let title = shell.tr("裁剪图片");
    let window = gtk::Window::builder()
        .title(&title)
        .modal(true)
        .destroy_with_parent(true)
        .transient_for(&shell.window)
        .default_width(720)
        .default_height(580)
        .build();
    let header = gtk::HeaderBar::new();
    let heading = label(&title);
    heading.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    heading.set_max_width_chars(12);
    heading.add_css_class("title");
    header.set_title_widget(Some(&heading));
    window.set_titlebar(Some(&header));
    let esc = gtk::EventControllerKey::new();
    let win = window.downgrade();
    esc.connect_key_pressed(move |_, key, _, _| {
        if key == gdk::Key::Escape {
            if let Some(win) = win.upgrade() {
                win.close();
            }
            return glib::Propagation::Stop;
        }
        glib::Propagation::Proceed
    });
    window.add_controller(esc);
    let shell_box = column(8);
    let body = column(10);
    margins(&body, 12);
    let scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Never)
        .vexpand(true)
        .child(&body)
        .build();
    shell_box.append(&scroll);
    let help = label(&shell.tr("拖动选区或调整四条边界，只保留要搜索的部分。"));
    help.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    let overlay = gtk::Overlay::new();
    let stage = gtk::Picture::for_paintable(&image);
    stage.set_content_fit(gtk::ContentFit::Contain);
    stage.set_can_shrink(true);
    overlay.set_height_request(144);
    overlay.set_child(Some(&stage));
    let canvas = gtk::DrawingArea::new();
    overlay.add_overlay(&canvas);
    overlay.set_vexpand(true);
    body.append(&overlay);
    body.append(&help);

    let bounds = gtk::Grid::builder()
        .row_spacing(8)
        .column_spacing(8)
        .build();
    body.append(&bounds);
    let status = label("");
    status.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    status.set_accessible_role(gtk::AccessibleRole::Status);
    let sides = [
        ("裁剪左边界", width, 0.),
        ("裁剪右边界", width, width),
        ("裁剪上边界", height, 0.),
        ("裁剪下边界", height, height),
    ];
    let edges = std::array::from_fn::<_, 4, _>(|i| {
        let (name, limit, initial) = sides[i];
        let input = gtk::SpinButton::with_range(0., limit, 1.);
        input.set_value(initial);
        input.set_width_chars(4);
        input.set_numeric(false);
        if let Some(text) = input.delegate().and_downcast::<gtk::Text>() {
            text.set_input_purpose(gtk::InputPurpose::Digits);
        }
        input.set_valign(gtk::Align::Center);
        let name = shell.tr(name);
        let title = label(&name);
        title.set_hexpand(true);
        title.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        title.set_mnemonic_widget(Some(&input));
        input.update_property(&[gtk::accessible::Property::Label(&name)]);
        input.update_relation(&[gtk::accessible::Relation::ErrorMessage(&[
            status.upcast_ref()
        ])]);
        // GtkSpinButton normally clamps an invalid draft on Tab, silently
        // enlarging the region. Keep the draft visible until corrected.
        let invalid = Rc::new(Cell::new(false));
        let keep = invalid.clone();
        input.connect_input(move |field| {
            let number = crop_number(field);
            keep.set(number.is_none());
            Some(Ok(number.map_or_else(|| field.value(), f64::from)))
        });
        input.connect_output(move |_| invalid.replace(false).into());
        bounds.attach(&title, 0, i as i32, 1, 1);
        bounds.attach(&input, 1, i as i32, 1, 1);
        input
    });
    let footer = column(8);
    margins(&footer, 12);
    footer.set_margin_top(0);
    footer.append(&status);
    let reset = gtk::Button::with_label(&shell.tr("重置"));
    wrap_chip(&reset);
    body.append(&reset);
    let apply = gtk::Button::with_label(&shell.tr("应用裁剪"));
    apply.add_css_class("suggested-action");
    wrap_chip(&apply);
    footer.append(&apply);
    shell_box.append(&footer);

    let selection = Rc::new(Cell::new(None));
    let fields = edges.each_ref().map(|e| e.downgrade());
    let refresh = {
        let (area, enable, drawing) = (selection.clone(), apply.downgrade(), canvas.downgrade());
        let (status, shell) = (status.clone(), shell.clone());
        Rc::new(move || {
            let (Some(btn), Some(canvas)) = (enable.upgrade(), drawing.upgrade()) else {
                return;
            };
            let [Some(left), Some(right), Some(top), Some(bottom)] =
                fields.each_ref().map(|f| f.upgrade())
            else {
                return;
            };
            if btn.label().as_deref() == Some(&shell.tr("重试")) {
                btn.set_label(&shell.tr("应用裁剪"));
            }
            let fields = [left, right, top, bottom];
            let draft = fields.each_ref().map(crop_number);
            let mut error = draft
                .iter()
                .position(Option::is_none)
                .map(|i| (i, 0, sides[i].1 as u32));
            let [x, right, y, bottom] = draft.map(Option::unwrap_or_default);
            if error.is_none() {
                for (i, start, end) in [(0, x, right), (2, y, bottom)] {
                    if start >= end {
                        let limit = sides[i].1 as u32;
                        error = Some(if start < limit {
                            (i + 1, start + 1, limit)
                        } else {
                            (i, 0, end.saturating_sub(1))
                        });
                        break;
                    }
                }
            }
            for (i, field) in fields.iter().enumerate() {
                let invalid = draft[i].is_none() || error.is_some_and(|(index, _, _)| i == index);
                let state = if invalid {
                    field.add_css_class("error");
                    gtk::AccessibleInvalidState::True
                } else {
                    field.remove_css_class("error");
                    gtk::AccessibleInvalidState::False
                };
                field.update_state(&[gtk::accessible::State::Invalid(state)]);
            }
            let message = if let Some((i, min, max)) = error {
                area.set(None);
                status.add_css_class("error");
                let hint = shell
                    .tr("请输入 {min} 到 {max} 之间的整数像素值。")
                    .replace("{min}", &min.to_string())
                    .replace("{max}", &max.to_string());
                status.update_property(&[gtk::accessible::Property::Description(&hint)]);
                status.set_tooltip_text(Some(&hint));
                format!("{} · \u{2066}{min}–{max}\u{2069}", shell.tr(sides[i].0))
            } else {
                status.set_tooltip_text(None);
                status.update_property(&[gtk::accessible::Property::Description("")]);
                area.set(Some((x, y, right - x, bottom - y)));
                status.remove_css_class("error");
                // Keep width × height in physical order inside right-to-left text.
                shell
                    .tr("选区 {width} × {height} 像素")
                    .replace("{width}", &format!("\u{2066}{}", right - x))
                    .replace("{height}", &format!("{}\u{2069}", bottom - y))
            };
            status.set_text(&message);
            btn.set_sensitive(error.is_none());
            canvas.queue_draw();
        })
    };
    // A single refresh also avoids announcing intermediate rectangles during a drag.
    let updating = Rc::new(Cell::new(false));
    for input in &edges {
        let (refresh, updating) = (refresh.clone(), updating.clone());
        input.connect_changed(move |_| {
            if !updating.get() {
                refresh();
            }
        });
    }
    refresh();
    let set_edges = Rc::new(move |values: [f64; 4]| {
        updating.set(true);
        for (field, value) in edges.iter().zip(values) {
            field.set_value(value);
        }
        updating.set(false);
        refresh();
    });
    let reset_edges = set_edges.clone();
    reset.connect_clicked(move |_| reset_edges([0., width, 0., height]));
    let area = selection.clone();
    canvas.set_draw_func(move |_, ctx, w, h| {
        let Some((x, y, dx, dy)) = area.get() else {
            return;
        };
        let scale = (w as f64 / width).min(h as f64 / height);
        let left = (w as f64 - width * scale) / 2. + x as f64 * scale;
        let top = (h as f64 - height * scale) / 2. + y as f64 * scale;
        ctx.set_fill_rule(gtk::cairo::FillRule::EvenOdd);
        ctx.rectangle(0., 0., w as f64, h as f64);
        ctx.rectangle(left, top, dx as f64 * scale, dy as f64 * scale);
        ctx.set_source_rgba(0., 0., 0., 0.55);
        let _ = ctx.fill_preserve();
        ctx.set_source_rgb(1., 1., 1.);
        ctx.set_line_width(2.);
        let _ = ctx.stroke();
    });
    let drag = gtk::GestureDrag::new();
    drag.connect_drag_update(move |drag, dx, dy| {
        let (Some((x, y)), Some(canvas)) = (drag.start_point(), drag.widget()) else {
            return;
        };
        let w = canvas.width() as f64;
        let h = canvas.height() as f64;
        let scale = (w / width).min(h / height);
        if scale <= 0. {
            return;
        }
        let (left, top) = ((w - width * scale) / 2., (h - height * scale) / 2.);
        let x0 = x.min(x + dx).clamp(left, w - left);
        let x1 = x.max(x + dx).clamp(left, w - left);
        let y0 = y.min(y + dy).clamp(top, h - top);
        let y1 = y.max(y + dy).clamp(top, h - top);
        set_edges([x0 - left, x1 - left, y0 - top, y1 - top].map(|v| (v / scale).round()));
    });
    canvas.add_controller(drag);

    // Closing the editor cancels only this operation, not the page's search.
    let job = Scope::default();
    let cancel = job.clone();
    window.connect_hide(move |_| cancel.cancel());
    let win = window.downgrade();
    let token = scope.token();
    apply.connect_clicked(move |apply| {
        let Some((x, y, w, h)) = selection.get().filter(|_| apply.is_sensitive()) else {
            return;
        };
        if !scope.current(&token) || preview.paintable().as_ref() != Some(&image) {
            if let Some(win) = win.upgrade() {
                win.close();
            }
            show_toast(&shell.window, &shell.tr("选择已变化，请重新确认。"));
            return;
        }
        apply.set_sensitive(false);
        body.set_sensitive(false);
        reset.set_sensitive(false);
        status.remove_css_class("error");
        status.set_tooltip_text(None);
        status.update_property(&[gtk::accessible::Property::Description("")]);
        status.set_text(&shell.tr("正在保存…"));
        let png = bytes.borrow().clone();
        let (preview, bytes, out, s) = (preview.clone(), bytes.clone(), out.clone(), shell.clone());
        let (scope, token, source) = (scope.clone(), token.clone(), image.clone());
        let (win, status, apply) = (win.clone(), status.clone(), apply.clone());
        let (body, reset) = (body.clone(), reset.clone());
        job.run(
            move |_| {
                let image = image::load_from_memory_with_format(&png, image::ImageFormat::Png)
                    .map_err(|_| "图片无法处理")?;
                if x + w > image.width() || y + h > image.height() {
                    return Err("图片无法处理");
                }
                compress(image.crop_imm(x, y, w, h))
            },
            move |result| {
                let Some(win) = win.upgrade().filter(|w| w.is_visible()) else {
                    return;
                };
                if !scope.current(&token) || preview.paintable().as_ref() != Some(&source) {
                    win.close();
                    show_toast(&s.window, &s.tr("选择已变化，请重新确认。"));
                    return;
                }
                let cropped = result.and_then(|png| {
                    let texture = gdk::Texture::from_bytes(&glib::Bytes::from(&png))
                        .map_err(|_| "图片无法处理")?;
                    Ok((texture, png))
                });
                match cropped {
                    Ok((texture, png)) => {
                        scope.cancel();
                        clear(&out);
                        *bytes.borrow_mut() = png;
                        preview.set_paintable(Some(&texture));
                        win.close();
                    }
                    Err(_) => {
                        status.add_css_class("error");
                        let hint = s.tr("无法生成裁剪图片。请缩小选区后重试。");
                        status.set_text(&s.tr("图片无法处理"));
                        status.set_tooltip_text(Some(&hint));
                        status.update_property(&[gtk::accessible::Property::Description(&hint)]);
                        apply.set_label(&s.tr("重试"));
                        body.set_sensitive(true);
                        reset.set_sensitive(true);
                        apply.set_sensitive(true);
                        apply.grab_focus();
                    }
                }
            },
        );
    });
    window.set_child(Some(&shell_box));
    window.present();
}

fn crop_number(field: &gtk::SpinButton) -> Option<u32> {
    let text = field.text();
    let text = text.trim();
    if text.is_empty() || text.chars().count() > 8 {
        return None;
    }
    let number = text.chars().try_fold(0, |n, digit| {
        let value = match digit {
            '٠'..='٩' => digit as u32 - '٠' as u32,
            '۰'..='۹' => digit as u32 - '۰' as u32,
            '０'..='９' => digit as u32 - '０' as u32,
            _ => digit.to_digit(10)?,
        };
        Some(n * 10 + value)
    })?;
    (number <= field.adjustment().upper() as u32).then_some(number)
}
