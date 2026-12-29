use super::*;
use park_ffi::BrowseMethod;
use std::collections::VecDeque;
mod files;
pub(crate) use files::download_imports;

fn action_group() -> gtk::Box {
    let group = column(0);
    group.add_css_class("park-action-group");
    group
}

fn append_action(group: &gtk::Box, action: &gtk::Button, icon: &str) {
    if group.first_child().is_some() {
        group.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    }
    let title = action.label().unwrap_or_default();
    let content = row(12);
    let name = label(&title);
    name.set_hexpand(true);
    content.append(&gtk::Image::from_icon_name(icon));
    content.append(&name);
    content.append(&gtk::Image::from_icon_name("go-next-symbolic"));
    action.set_child(Some(&content));
    action.add_css_class("flat");
    action.update_property(&[gtk::accessible::Property::Label(&title)]);
    group.append(action);
}

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("更多"), true);
    let query = gtk::SearchEntry::new();
    query.set_placeholder_text(Some(&shell.tr("在所有站点搜索标题")));
    page.body.append(&query);
    browse::suggestions::attach(&shell, &page.body, &query, None);
    let field = query.clone();
    page.set_search_focus(move || {
        field.grab_focus();
    });
    let excluded = shell.app.exclusions.clone();
    let scope = gtk::Expander::new(Some(&shell.tr("参与搜索的站点")));
    let choices = column(3);
    scope.set_child(Some(&choices));
    page.body.append(&scope);
    let editor_scope = Scope::default();
    let range = scope.downgrade();
    let editor = editor_scope.clone();
    let s = shell.clone();
    let field = query.downgrade();
    let load_range = move || {
        let Some(range) = range.upgrade() else { return };
        editor.cancel();
        let service = s.app.service.clone();
        let (s, choices, input, worker) =
            (s.clone(), choices.clone(), field.clone(), editor.clone());
        editor.run(
            move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
            move |result| {
                clear(&choices);
                let sites = match result {
                    Ok(v) => v,
                    Err(k) => {
                        choices.append(&label(&s.tr(k)));
                        return;
                    }
                };
                let keys = Rc::new(
                    rows(&sites)
                        .iter()
                        .filter(|v| searchable(v))
                        .map(|v| v["key"].clone())
                        .collect::<Vec<_>>(),
                );
                let apply = gtk::Button::with_label(&s.tr("搜索"));
                let message = label("");
                let update = {
                    let (range, keys, excluded, title, apply) = (
                        range.downgrade(),
                        keys.clone(),
                        s.app.exclusions.clone(),
                        s.tr("参与搜索的站点"),
                        apply.downgrade(),
                    );
                    Rc::new(move || {
                        let n = keys
                            .iter()
                            .filter(|key| !excluded.borrow().contains(key))
                            .count();
                        if let Some(range) = range.upgrade() {
                            range.set_label(Some(&format!("{title} · {n}/{}", keys.len())));
                        }
                        if let Some(b) = apply.upgrade() {
                            b.set_sensitive(n > 0);
                        }
                    })
                };
                update();
                if keys.is_empty() {
                    choices.append(&dim_label(&s.tr("暂无可用的搜索站点")));
                    let open = s.clone();
                    choices.append(&button(&s.tr("站点管理"), move || {
                        sites::manage(open.clone())
                    }));
                    return;
                }
                let bar = row(6);
                bar.append(&apply);
                choices.append(&bar);
                apply.connect_clicked(move |_| {
                    if let Some(entry) = input.upgrade() {
                        if entry.text().trim().is_empty() {
                            entry.grab_focus();
                        } else {
                            entry.emit_activate();
                        }
                    }
                });
                for site in rows(&sites).iter().filter(|v| searchable(v)) {
                    let check = gtk::CheckButton::with_label(&string(site, "name"));
                    let key = site["key"].clone();
                    let excluded = s.app.exclusions.clone();
                    check.set_active(!excluded.borrow().contains(&key));
                    let (refresh, msg) = (update.clone(), message.clone());
                    check.connect_toggled(move |b| {
                        let mut values = excluded.borrow_mut();
                        values.retain(|v| v != &key);
                        if !b.is_active() {
                            values.push(key.clone());
                        }
                        drop(values);
                        msg.set_text("");
                        refresh();
                    });
                    choices.append(&check);
                }
                let save = gtk::Button::with_label(&s.tr("保存"));
                bar.append(&save);
                bar.append(&message);
                let list = choices.downgrade();
                save.connect_clicked(move |_| {
                    let (store, msg, s) = (s.app.store.clone(), message.clone(), s.clone());
                    let value = json!(s.app.exclusions.borrow().as_slice()).to_string();
                    let view = list.upgrade();
                    if let Some(c) = &view {
                        c.set_sensitive(false);
                    }
                    worker.run(
                        move |_| {
                            store
                                .save_preference("aggregateExcluded".into(), value)
                                .map_err(|_| "操作失败，请重试")
                        },
                        move |r| {
                            if let Some(c) = view {
                                c.set_sensitive(true);
                            }
                            msg.set_label(&s.tr(r.err().unwrap_or("已保存")));
                        },
                    );
                });
            },
        );
    };
    if page.scroll.is_mapped() {
        load_range();
    }
    page.scroll.connect_map(move |_| load_range());
    page.scroll
        .connect_unrealize(move |_| editor_scope.cancel());
    let shortcuts = column(14);
    page.body.append(&shortcuts);
    let actions = action_group();
    shortcuts.append(&actions);
    for (key, icon, open) in [
        (
            "订阅更新",
            "mail-unread-symbolic",
            subscriptions as fn(Rc<Shell>),
        ),
        ("书库更新", "view-refresh-symbolic", updates),
        ("播放列表", "view-list-symbolic", author_lists::saved),
    ] {
        let next = shell.clone();
        let action = button(&shell.tr(key), move || open(next.clone()));
        append_action(&actions, &action, icon);
    }
    files::controls(shell.clone(), page.clone(), &shortcuts);
    let out = column(8);
    page.body.append(&out);
    let (results, active) = (out.clone(), page.scope.clone());
    query.connect_changed(move |entry| {
        shortcuts.set_visible(entry.text().trim().is_empty());
        if entry.text().trim().is_empty() {
            active.cancel();
            clear(&results);
        }
    });
    query.connect_activate(move |entry| {
        page.scope.cancel();
        clear(&out);
        let word = entry.text().trim().to_owned();
        if word.is_empty() {
            return;
        }
        loading(&out, &shell.app);
        let (out, s, p) = (out.clone(), shell.clone(), page.clone());
        let service = s.app.service.clone();
        let excluded = excluded.borrow().clone();
        let scope = scope.clone();
        page.scope.run(
            move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
            move |result| {
                clear(&out);
                match result {
                    Err(key) => out.append(&label(&s.tr(key))),
                    Ok(sites) => {
                        let available = rows(&sites).iter().filter(|v| searchable(v)).count();
                        let sites: VecDeque<_> = rows(&sites)
                            .iter()
                            .filter(|v| searchable(v) && !excluded.contains(&v["key"]))
                            .cloned()
                            .collect();
                        out.append(&label(&format!(
                            "{} · {} {}/{}",
                            word,
                            s.tr("参与搜索的站点"),
                            sites.len(),
                            available
                        )));
                        if sites.is_empty() {
                            out.append(&label(&s.tr(if available == 0 {
                                "暂无可用的搜索站点"
                            } else {
                                "没有可参与本次聚合搜索的站点，请重新选择范围。"
                            })));
                            scope.set_expanded(true);
                            scope.grab_focus();
                            p.scroll.vadjustment().set_value(0.);
                            return;
                        }
                        scope.set_expanded(false);
                        let queue = Rc::new(RefCell::new(sites));
                        for _ in 0..3 {
                            search_next(
                                s.clone(),
                                p.clone(),
                                out.clone(),
                                word.clone(),
                                queue.clone(),
                            );
                        }
                    }
                }
            },
        );
    });
}

pub(crate) fn searchable(site: &Value) -> bool {
    site["search"] == true
        && site["enabled"] != false
        && site["metadata"] != true
        && site["reverseOnly"] != true
        && site["rankingOnly"] != true
}

fn insert_search_group(out: &gtk::Box, child: &impl IsA<gtk::Widget>, rank: u8) {
    child.set_widget_name(&format!("search-group-{rank}"));
    let mut last = out.last_child();
    while let Some(widget) = last.as_ref() {
        if !widget.widget_name().starts_with("search-group-")
            || widget.widget_name() <= child.widget_name()
        {
            break;
        }
        last = widget.prev_sibling();
    }
    out.insert_child_after(child, last.as_ref());
}

pub(super) fn search_next(
    shell: Rc<Shell>,
    page: Page,
    out: gtk::Box,
    word: String,
    sites: Rc<RefCell<VecDeque<Value>>>,
) {
    let Some(site) = sites.borrow_mut().pop_front() else {
        return;
    };
    let key = string(&site, "key");
    let name = string(&site, "name");
    let service = shell.app.service.clone();
    let query = word.clone();
    let translate = shell.app.pref_bool("autoTranslateSearch") && !shell.app.incognito();
    page.scope.clone().run(
        move |request| {
            if site["accountRequired"] == true
                && !service
                    .site_account(key.clone(), request.clone())
                    .map_err(source_error)?
                    .logged_in
            {
                return Err("需要登录");
            }
            let terms = if translate {
                service.search_terms(query, string(&site, "language"), request.clone())
            } else {
                vec![query]
            };
            let mut items = Vec::new();
            let mut seen = std::collections::HashSet::new();
            let mut loaded = Vec::new();
            for term in terms {
                let reply = service.browse(
                    key.clone(),
                    BrowseMethod::Search,
                    json!([{"keyword":term,"page":1,"filters":{}}]).to_string(),
                    request.clone(),
                );
                let data = match reply
                    .map_err(source_error)
                    .and_then(|r| parse(&r.content.ok_or("站点验证暂未完成")?))
                {
                    Ok(data) => data,
                    Err(_) if !loaded.is_empty() => continue,
                    Err(e) => return Err(e),
                };
                loaded.push(term);
                items.extend(
                    rows(&data["items"])
                        .iter()
                        .filter(|item| seen.insert(string(item, "id")))
                        .cloned(),
                );
            }
            let manifest = parse(
                &service
                    .source_manifest(key.clone(), request)
                    .map_err(source_error)?,
            )?;
            Ok((manifest, items, loaded))
        },
        {
            let site_name = name;
            move |result: UiResult<(Value, Vec<Value>, Vec<String>)>| {
                match result {
                    Ok((manifest, items, terms)) => {
                        let total = items.len();
                        let mut items = items
                            .into_iter()
                            .filter(|item| {
                                !crate::media::is_blocked(
                                    &shell.app,
                                    &string(&manifest, "key"),
                                    item,
                                )
                            })
                            .collect::<Vec<_>>();
                        let rank = |row: &Value| -> u8 {
                            let title = string(row, "title").to_lowercase();
                            let tags = row["tags"].to_string().to_lowercase();
                            terms
                                .iter()
                                .map(|term| {
                                    let key = term.to_lowercase();
                                    if title == key
                                        || string(row, "id") == *term
                                        || string(row, "workCode") == *term
                                    {
                                        0
                                    } else if title.contains(&key) || tags.contains(&key) {
                                        1
                                    } else {
                                        2
                                    }
                                })
                                .min()
                                .unwrap_or(2)
                        };
                        items.sort_by_cached_key(rank);
                        let priority = items.first().map(rank).unwrap_or(3);
                        let name = string(&manifest, "name");
                        let section =
                            gtk::Expander::new(Some(&format!("{name} ({})", items.len())));
                        let list = column(4);
                        let manifest = Rc::new(manifest);
                        for term in &terms {
                            browse::term(
                                &list,
                                shell.clone(),
                                manifest.clone(),
                                &shell.tr("搜索站点"),
                                json!({"keyword":term}),
                            );
                        }
                        if total > items.len() {
                            list.append(&dim_label(
                                &shell
                                    .tr("已隐藏 {count} 部")
                                    .replace("{count}", &(total - items.len()).to_string()),
                            ));
                        } else if total == 0 {
                            list.append(&dim_label(&shell.tr("没有找到相关作品")));
                        }
                        if !items.is_empty() {
                            browse::cards(shell.clone(), &page, &list, manifest, items, None);
                        }
                        section.set_expanded(true);
                        section.set_child(Some(&list));
                        insert_search_group(&out, &section, priority);
                    }
                    Err(key) => {
                        insert_search_group(
                            &out,
                            &label(&format!("{} · {}", site_name, shell.tr(key))),
                            4,
                        );
                    }
                }
                search_next(shell, page, out, word, sites);
            }
        },
    );
}

fn subscriptions(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("订阅更新"), false);
    let status = label("");
    let list = column(8);
    let target = gtk::ComboBoxText::new();
    let input = gtk::Entry::new();
    input.set_placeholder_text(Some(&shell.tr("订阅目标")));
    page.body.append(&target);
    page.body.append(&input);
    let service = shell.app.service.clone();
    let locale = shell.app.locale();
    let dims = Rc::new(RefCell::new(Vec::<(String, String)>::new()));
    let (d, selector) = (dims.clone(), target.clone());
    let (msg, s) = (status.clone(), shell.clone());
    page.scope.run(
        move |r| service.subscription_sites(locale, r).map_err(source_error),
        move |result| match result {
            Ok(sites) => {
                for site in sites {
                    for dim in site.dimensions {
                        selector.append_text(&format!("{} · {}", site.name, dim.label));
                        d.borrow_mut().push((site.key.clone(), dim.key));
                    }
                }
                selector.set_active(Some(0));
            }
            Err(key) => msg.set_text(&s.tr(key)),
        },
    );
    let bar = row(8);
    for add in [true, false] {
        let key = if add {
            "添加订阅"
        } else {
            "检查订阅更新"
        };
        let (s, p, out, msg, dims, target, input) = (
            shell.clone(),
            page.clone(),
            list.clone(),
            status.clone(),
            dims.clone(),
            target.clone(),
            input.clone(),
        );
        let action = gtk::Button::with_label(&shell.tr(key));
        action.connect_clicked(move |b| {
            let selected = target
                .active()
                .and_then(|i| dims.borrow().get(i as usize).cloned());
            let value = input.text().to_string();
            if add && (selected.is_none() || value.trim().is_empty()) {
                return;
            }
            let (service, store) = (s.app.service.clone(), s.app.store.clone());
            let (s, p, out, msg, b) = (s.clone(), p.clone(), out.clone(), msg.clone(), b.clone());
            b.set_sensitive(false);
            msg.set_text(&s.tr("加载中…"));
            p.scope.clone().run(
                move |r| {
                    if let Some((key, dimension)) = selected.filter(|_| add) {
                        service
                            .save_subscription(store, None, key, dimension, value, String::new(), r)
                            .map_err(source_error)?;
                    } else {
                        let stats = parse(
                            &service
                                .check_subscriptions(store, true, r)
                                .map_err(source_error)?,
                        )?;
                        if stats["failed"].as_u64().unwrap_or(0) > 0 {
                            return Err("操作失败，请重试");
                        }
                    }
                    Ok(())
                },
                move |result| {
                    b.set_sensitive(true);
                    let succeeded = result.is_ok();
                    msg.set_text(&s.tr(result.err().unwrap_or("完成")));
                    if succeeded && !add {
                        // This is an explicit foreground action.  Keep the
                        // notification generic so shell history never gets a
                        // work title or source name.
                        show_system_notification(
                            &s.window,
                            &s.tr("订阅更新"),
                            &s.tr("订阅更新检查完成"),
                        );
                    }
                    load_subscriptions(s, p, out);
                },
            );
        });
        bar.append(&action);
    }
    page.body.append(&bar);
    page.body.append(&status);
    page.body.append(&list);
    load_subscriptions(shell, page, list);
}

fn load_subscriptions(shell: Rc<Shell>, page: Page, out: gtk::Box) {
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| parse(&store.subscription_updates().map_err(source_error)?),
        move |result| {
            clear(&out);
            let data = match result {
                Ok(v) => v,
                Err(key) => {
                    out.append(&label(&shell.tr(key)));
                    return;
                }
            };
            for target in rows(&data["targets"]) {
                let line = row(6);
                line.append(&label(&format!(
                    "{} · {}",
                    string(target, "source"),
                    string(target, "label")
                )));
                let (s, p, list, id) = (
                    shell.clone(),
                    page.clone(),
                    out.clone(),
                    string(target, "id"),
                );
                for (field, caption) in [("enabled", "自动检查订阅"), ("notify", "订阅通知")]
                {
                    let toggle = gtk::CheckButton::with_label(&s.tr(caption));
                    toggle.set_active(target[field] == true);
                    let (store, p, id, msg, s) = (
                        s.app.store.clone(),
                        p.clone(),
                        id.clone(),
                        list.clone(),
                        s.clone(),
                    );
                    toggle.connect_toggled(move |b| {
                        let (store, id, b, msg, s) =
                            (store.clone(), id.clone(), b.clone(), msg.clone(), s.clone());
                        let on = b.is_active();
                        b.set_sensitive(false);
                        p.scope.run(
                            move |_| {
                                store
                                    .set_subscription_option(
                                        id,
                                        (field == "enabled").then_some(on),
                                        (field == "notify").then_some(on),
                                    )
                                    .map_err(source_error)
                            },
                            move |r| {
                                b.set_sensitive(true);
                                if let Err(e) = r {
                                    msg.prepend(&label(&s.tr(e)));
                                }
                            },
                        );
                    });
                    line.append(&toggle);
                }
                line.append(&button(&s.tr("删除"), move || {
                    let (store, id, s, p, list) = (
                        s.app.store.clone(),
                        id.clone(),
                        s.clone(),
                        p.clone(),
                        list.clone(),
                    );
                    p.scope.clone().run(
                        move |_| store.remove_subscription(id).map_err(source_error),
                        move |r| {
                            if r.is_ok() {
                                load_subscriptions(s, p, list);
                            } else {
                                list.append(&label(&s.tr("操作失败，请重试")));
                            }
                        },
                    );
                }));
                out.append(&line);
            }
            if rows(&data["events"]).is_empty() {
                out.append(&crate::ui::page_message(
                    "mail-unread-symbolic",
                    &shell.tr("暂无订阅更新"),
                ));
            }
            for event in rows(&data["events"]) {
                let line = row(4);
                let (sh, entry) = (shell.clone(), event.clone());
                line.append(&button(&string(event, "title"), move || {
                    browse::event(sh.clone(), entry.clone())
                }));
                if event["unread"] == true {
                    let (s, p, dest, key) = (
                        shell.clone(),
                        page.clone(),
                        out.clone(),
                        string(event, "key"),
                    );
                    line.append(&button(&s.tr("标为已读"), move || {
                        let (s, p, dest, store, key) = (
                            s.clone(),
                            p.clone(),
                            dest.clone(),
                            s.app.store.clone(),
                            key.clone(),
                        );
                        p.scope.clone().run(
                            move |_| store.read_subscription_event(key).map_err(source_error),
                            move |v| match v {
                                Ok(()) => load_subscriptions(s, p, dest),
                                Err(k) => dest.prepend(&label(&s.tr(k))),
                            },
                        );
                    }));
                }
                out.append(&line);
            }
        },
    );
}

fn updates(s: Rc<Shell>) {
    let p = s.page(&s.tr("书库更新"), false);
    let groups = gtk::ComboBoxText::new();
    let list = column(6);
    let status = label("");
    p.body.append(&groups);
    let (sh, pg, selector, msg, out) = (
        s.clone(),
        p.clone(),
        groups.clone(),
        status.clone(),
        list.clone(),
    );
    let check = gtk::Button::with_label(&s.tr("检查更新"));
    check.connect_clicked(move |b| {
        let category = selector.active_id().and_then(|id| id.parse().ok());
        let dir = sh
            .app
            .pref("downloadDirectory")
            .as_str()
            .filter(|s| !s.is_empty())
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| sh.app.data.join("downloads"));
        let (service, store, s, p, msg, out, b) = (
            sh.app.service.clone(),
            sh.app.store.clone(),
            sh.clone(),
            pg.clone(),
            msg.clone(),
            out.clone(),
            b.clone(),
        );
        b.set_sensitive(false);
        msg.set_text(&s.tr("正在检查更新…"));
        p.scope.clone().run(
            move |r| {
                parse(
                    &service
                        .check_favorites(store, category, dir.to_string_lossy().into(), true, r)
                        .map_err(source_error)?,
                )
            },
            move |res| {
                b.set_sensitive(true);
                match res {
                    Ok(v) => {
                        let mut text = if v["busy"] == true {
                            s.tr("正在检查更新…")
                        } else {
                            s.tr("{value0} 部作品有 {value1} 个新章节")
                                .replace("{value0}", &v["updated"].to_string())
                                .replace("{value1}", &v["chapters"].to_string())
                        };
                        if v["failed"].as_u64().unwrap_or_default() > 0 {
                            text.push_str(
                                &s.tr("（{value0} 部检查失败）")
                                    .replace("{value0}", &v["failed"].to_string()),
                            );
                        }
                        msg.set_text(&text);
                        update_list(s, p, out, category);
                    }
                    Err(e) => msg.set_text(&s.tr(e)),
                }
            },
        );
    });
    p.body.append(&check);
    p.body.append(&status);
    p.body.append(&list);
    let (sh, pg, out) = (s.clone(), p.clone(), list.clone());
    groups.connect_changed(move |selector| {
        update_list(
            sh.clone(),
            pg.clone(),
            out.clone(),
            selector.active_id().and_then(|id| id.parse().ok()),
        )
    });
    let st = s.app.store.clone();
    p.scope.run(
        move |_| st.library_categories(None, None).map_err(|_| "加载失败"),
        move |v| {
            groups.append(Some("all"), &s.tr("全部分类"));
            match v {
                Ok(cs) => {
                    for c in cs {
                        groups.append(Some(&c.id.to_string()), &c.name)
                    }
                }
                Err(k) => status.set_text(&s.tr(k)),
            };
            groups.set_active(Some(0));
        },
    );
}
fn update_list(s: Rc<Shell>, p: Page, out: gtk::Box, category: Option<i64>) {
    let store = s.app.store.clone();
    let token = glib::uuid_string_random().to_string();
    out.set_widget_name(&token);
    let scope = p.scope.clone();
    p.scope.run(
        move |_| parse(&store.favorite_updates(category).map_err(|_| "加载失败")?),
        move |v| {
            if out.widget_name().as_str() != token {
                return;
            }
            clear(&out);
            match v {
                Ok(data) => {
                    let entries = rows(&data["items"]);
                    if entries.is_empty() {
                        out.append(&label(&s.tr("暂无内容")));
                        return;
                    }
                    let marks = (!s.app.incognito())
                        .then(|| read_marks::Selection::new(&s, &scope, &out, None));
                    for entry in entries {
                        let (sh, site, id) =
                            (s.clone(), string(entry, "source"), string(entry, "id"));
                        let line = row(6);
                        let title = string(entry, "label");
                        if let Some(marks) = &marks {
                            marks.add(
                                &line,
                                ChapterKey {
                                    source: site.clone(),
                                    work_id: id.clone(),
                                    chapter_id: string(entry, "chapter"),
                                },
                                title.clone(),
                                entry["read"] == true,
                            );
                        }
                        let open = button(
                            &format!("{} · {title}", string(entry, "title")),
                            move || browse::stored(sh.clone(), &site, &id),
                        );
                        open.set_hexpand(true);
                        if let Some(text) = open.child().and_downcast::<gtk::Label>() {
                            text.set_ellipsize(gtk::pango::EllipsizeMode::End);
                        }
                        line.append(&open);
                        out.append(&line);
                    }
                }
                Err(k) => out.append(&label(&s.tr(k))),
            }
        },
    );
}
