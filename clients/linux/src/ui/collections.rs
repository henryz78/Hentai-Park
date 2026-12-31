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
    search_page(shell, page, true);
}

pub(super) fn open_search(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("搜索"), false);
    search_page(shell, page, false);
}

fn search_page(shell: Rc<Shell>, page: Page, show_actions: bool) {
    page.global_search.set(true);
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
    if show_actions {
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
    }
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

#[derive(Clone)]
struct SubscriptionList {
    view: gtk::Box,
    revision: Rc<Cell<u64>>,
}

fn subscriptions(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("订阅更新"), false);
    let status = label("");
    status.set_accessible_role(gtk::AccessibleRole::Status);
    status.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    let list = SubscriptionList {
        view: column(12),
        revision: Rc::new(Cell::new(0)),
    };
    let editor = column(8);
    page.body.append(&editor);
    let check = gtk::Button::with_label(&shell.tr("检查订阅更新"));
    wrap_chip(&check);
    page.body.append(&check);
    page.body.append(&status);
    page.body.append(&list.view);

    let (s, p, out) = (shell.clone(), page.clone(), list.clone());
    check.connect_clicked(move |button| {
        if !button.is_sensitive() {
            return;
        }
        button.set_sensitive(false);
        status.set_text(&s.tr("加载中…"));
        let (service, store) = (s.app.service.clone(), s.app.store.clone());
        let (s, p, out, msg, b) = (
            s.clone(),
            p.clone(),
            out.clone(),
            status.clone(),
            button.clone(),
        );
        p.scope.clone().run(
            move |r| {
                let stats = parse(
                    &service
                        .check_subscriptions(store, true, r)
                        .map_err(source_error)?,
                )?;
                if stats["failed"].as_u64().unwrap_or(0) > 0 {
                    return Err("操作失败，请重试");
                }
                Ok(())
            },
            move |result| {
                b.set_sensitive(true);
                msg.set_text(&s.tr(result.err().unwrap_or("完成")));
                if result.is_ok() {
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
    subscription_editor(shell.clone(), page.clone(), editor, list.clone());
    load_subscriptions(shell, page, list);
}

fn subscription_editor(shell: Rc<Shell>, page: Page, editor: gtk::Box, list: SubscriptionList) {
    clear(&editor);
    let state = label(&shell.tr("加载中…"));
    state.set_accessible_role(gtk::AccessibleRole::Status);
    editor.append(&state);
    let service = shell.app.service.clone();
    let locale = shell.app.locale();
    page.scope.clone().run(
        move |r| service.subscription_sites(locale, r).map_err(source_error),
        move |result| {
            let sites = match result {
                Ok(sites) if sites.iter().any(|site| !site.dimensions.is_empty()) => sites,
                other => {
                    let failed = other.is_err();
                    state.set_text(&shell.tr(if failed {
                        "站点加载失败，请重试"
                    } else {
                        "在站点管理中启用或安装站点"
                    }));
                    let open = shell.clone();
                    let manage = button(&shell.tr("站点管理"), move || {
                        sites::manage(open.clone())
                    });
                    wrap_chip(&manage);
                    if !failed {
                        editor.append(&manage);
                    }
                    let weak = editor.downgrade();
                    let retry = button(&shell.tr("重试"), move || {
                        if let Some(editor) = weak.upgrade() {
                            subscription_editor(shell.clone(), page.clone(), editor, list.clone());
                        }
                    });
                    wrap_chip(&retry);
                    editor.append(&retry);
                    return;
                }
            };
            let options = gtk::StringList::new(&[]);
            let mut dims = Vec::new();
            let mut initial = None;
            for site in sites {
                for dim in site.dimensions {
                    if !dim.tag_only && initial.is_none() {
                        initial = Some(options.n_items());
                    }
                    options.append(&format!("{} · {}", site.name, dim.label));
                    dims.push((site.key.clone(), dim));
                }
            }
            let target = gtk::DropDown::builder()
                .model(&options)
                .enable_search(true)
                .build();
            let factory = gtk::SignalListItemFactory::new();
            factory.connect_bind(|_, object| {
                let Some(item) = object.downcast_ref::<gtk::ListItem>() else {
                    return;
                };
                let Some(text) = item.item().and_downcast::<gtk::StringObject>() else {
                    return;
                };
                let title = label(&text.string());
                title.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                title.set_max_width_chars(28);
                item.set_child(Some(&title));
            });
            target.set_factory(Some(&factory));
            target.set_selected(initial.unwrap_or(0));
            target.update_property(&[gtk::accessible::Property::Label(&shell.tr("订阅维度"))]);
            let input = gtk::Entry::new();
            input.set_placeholder_text(Some(&shell.tr("订阅目标")));
            input.update_property(&[gtk::accessible::Property::Label(&shell.tr("订阅目标"))]);
            let help = label("");
            help.set_wrap_mode(gtk::pango::WrapMode::WordChar);
            let add = gtk::Button::with_label(&shell.tr("添加订阅"));
            wrap_chip(&add);
            add.add_css_class("suggested-action");
            let error = label("");
            error.set_accessible_role(gtk::AccessibleRole::Status);
            error.set_wrap_mode(gtk::pango::WrapMode::WordChar);
            input.update_relation(&[gtk::accessible::Relation::ErrorMessage(&[
                error.upcast_ref()
            ])]);
            editor.remove(&state);
            editor.append(&target);
            editor.append(&input);
            editor.append(&help);
            editor.append(&error);
            editor.append(&add);

            let dims = Rc::new(dims);
            let refresh = {
                let (target, input, add) = (target.downgrade(), input.downgrade(), add.downgrade());
                let (s, dims, error) = (shell.clone(), dims.clone(), error.clone());
                Rc::new(move || {
                    let (Some(target), Some(input), Some(add)) =
                        (target.upgrade(), input.upgrade(), add.upgrade())
                    else {
                        return;
                    };
                    let selected = dims.get(target.selected() as usize);
                    let tag = selected.is_some_and(|(_, dim)| dim.tag_only);
                    let hint = if tag {
                        s.tr("打开作品详情页，在标签菜单中选择“{action}”。")
                            .replace("{action}", &s.tr("订阅此标签更新"))
                    } else {
                        selected
                            .map(|(_, dim)| {
                                dim.hint.clone().unwrap_or_else(|| {
                                    s.tr("输入所选站点的{type}，例如名称或原站 ID。")
                                        .replace("{type}", &dim.label)
                                })
                            })
                            .unwrap_or_default()
                    };
                    help.set_text(&hint);
                    input.update_property(&[gtk::accessible::Property::Description(&hint)]);
                    let text = input.text();
                    let value = text.trim();
                    let invalid = if value.encode_utf16().count() > 2048 {
                        Some("订阅目标无效")
                    } else if !value.is_empty()
                        && (tag
                            || selected.is_some_and(|(_, dim)| {
                                dim.key == "filter" && value.starts_with('{')
                            }))
                        && !parse(value)
                            .is_ok_and(|v| v["keyword"].is_string() && v["filters"].is_object())
                    {
                        Some("订阅筛选无效")
                    } else {
                        None
                    };
                    if let Some(key) = invalid {
                        error.add_css_class("error");
                        error.set_text(&s.tr(key));
                    } else {
                        error.remove_css_class("error");
                        error.set_text("");
                    }
                    error.set_visible(invalid.is_some());
                    input.update_state(&[gtk::accessible::State::Invalid(if invalid.is_some() {
                        gtk::AccessibleInvalidState::True
                    } else {
                        gtk::AccessibleInvalidState::False
                    })]);
                    add.set_sensitive(
                        selected.is_some()
                            && !value.is_empty()
                            && invalid.is_none()
                            && input.is_sensitive(),
                    );
                })
            };
            refresh();
            let validate = refresh.clone();
            target.connect_selected_notify(move |_| validate());
            let validate = refresh.clone();
            input.connect_changed(move |_| validate());
            let submit = add.downgrade();
            input.connect_activate(move |_| {
                if let Some(b) = submit.upgrade().filter(|b| b.is_sensitive()) {
                    b.emit_clicked()
                }
            });
            add.connect_clicked(move |button| {
                if !button.is_sensitive() {
                    return;
                }
                let Some((key, dim)) = dims.get(target.selected() as usize) else {
                    return;
                };
                let (key, dimension, value) =
                    (key.clone(), dim.key.clone(), input.text().trim().to_owned());
                button.set_sensitive(false);
                input.set_sensitive(false);
                target.set_sensitive(false);
                error.remove_css_class("error");
                error.set_visible(true);
                error.set_text(&shell.tr("正在保存…"));
                let (s, p, out, msg) = (shell.clone(), page.clone(), list.clone(), error.clone());
                let (input, target, refresh) = (input.clone(), target.clone(), refresh.clone());
                let (service, store) = (s.app.service.clone(), s.app.store.clone());
                page.scope.run(
                    move |r| {
                        if service
                            .save_subscription(store, None, key, dimension, value, String::new(), r)
                            .map_err(|error| match error {
                                SourceFailure::Configuration => "订阅目标无效",
                                SourceFailure::Unsupported => "不支持此订阅维度",
                                error => source_error(error),
                            })?
                        {
                            Ok(())
                        } else {
                            Err("该订阅目标已存在")
                        }
                    },
                    move |result| {
                        input.set_sensitive(true);
                        target.set_sensitive(true);
                        if result.is_ok() {
                            input.set_text("");
                            load_subscriptions(s.clone(), p, out);
                        }
                        refresh();
                        msg.set_visible(true);
                        if result.is_err() {
                            msg.add_css_class("error");
                        }
                        msg.set_text(&s.tr(result.err().unwrap_or("已添加更新订阅")));
                        input.grab_focus();
                    },
                );
            });
        },
    );
}

fn load_subscriptions(shell: Rc<Shell>, page: Page, out: SubscriptionList) {
    let revision = out.revision.get().wrapping_add(1);
    out.revision.set(revision);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| parse(&store.subscription_updates().map_err(source_error)?),
        move |result| {
            if revision != out.revision.get() {
                return;
            }
            clear(&out.view);
            let data = match result {
                Ok(v) => v,
                Err(key) => {
                    out.view.append(&label(&shell.tr(key)));
                    let again = out.clone();
                    out.view.append(&button(&shell.tr("重试"), move || {
                        load_subscriptions(shell.clone(), page.clone(), again.clone());
                    }));
                    return;
                }
            };
            for target in rows(&data["targets"]) {
                let line = column(6);
                let title = format!("{} · {}", string(target, "source"), string(target, "label"));
                let heading = label(&title);
                heading.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                heading.add_css_class("heading");
                line.append(&heading);
                let active = target["errorKey"].as_str().map_or_else(
                    || shell.tr("检查已开启"),
                    |key| shell.tr("检查失败：{code}").replace("{code}", &shell.tr(key)),
                );
                let paused = shell.tr("检查已暂停");
                let state = dim_label(if target["enabled"] == true { &active } else { &paused });
                state.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                state.set_accessible_role(gtk::AccessibleRole::Status);
                line.append(&state);
                let notice = label("");
                notice.set_accessible_role(gtk::AccessibleRole::Status);
                notice.add_css_class("error");
                notice.set_visible(false);
                let id = string(target, "id");
                let remove = gtk::Button::with_label(&shell.tr("移除订阅"));
                wrap_chip(&remove);
                remove.set_halign(gtk::Align::Start);
                for (field, caption) in [("enabled", "自动检查订阅"), ("notify", "订阅通知")]
                {
                    let toggle = gtk::CheckButton::new();
                    let text = label(&shell.tr(caption));
                    text.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                    toggle.set_child(Some(&text));
                    toggle.update_property(&[gtk::accessible::Property::Label(&format!(
                        "{} · {title}",
                        shell.tr(caption)
                    ))]);
                    toggle.set_active(target[field] == true);
                    if field == "enabled" {
                        let (state, active, paused) = (state.clone(), active.clone(), paused.clone());
                        toggle.connect_toggled(move |b| {
                            state.set_text(if b.is_active() { &active } else { &paused });
                        });
                    }
                    let (s, p, id, msg) = (
                        shell.clone(),
                        page.clone(),
                        id.clone(),
                        notice.clone(),
                    );
                    let (store, button, view) = (s.app.store.clone(), toggle.downgrade(), out.clone());
                    let save = page.scope.choice(
                        toggle.is_active(),
                        move |on, _| {
                            store
                                .set_subscription_option(
                                    id.clone(),
                                    (field == "enabled").then_some(on),
                                    (field == "notify").then_some(on),
                                )
                                .map_err(source_error)
                        },
                        move |saved, result| {
                            if let Err(e) = result {
                                if let Some(b) = button.upgrade() {
                                    b.set_active(saved);
                                }
                                msg.set_text(&s.tr(e));
                                msg.set_visible(true);
                            } else {
                                msg.set_visible(false);
                            }
                            if view.revision.get() != revision {
                                // 刷新可能先读取了写入前的值，写入结束后以书库当前状态为准。
                                load_subscriptions(s.clone(), p.clone(), view.clone());
                            }
                        },
                    );
                    toggle.connect_toggled(move |b| save(b.is_active()));
                    line.append(&toggle);
                }
                let (s, p, list) = (shell.clone(), page.clone(), out.clone());
                let guard = line.downgrade();
                let msg = notice.clone();
                remove.update_property(&[gtk::accessible::Property::Label(&format!(
                    "{} · {title}",
                    s.tr("移除订阅")
                ))]);
                remove.connect_clicked(move |button| {
                    let Some(line) = guard.upgrade().filter(|v| v.is_sensitive()) else {
                        return;
                    };
                    let (s, p, id, list, msg, b) = (
                        s.clone(),
                        p.clone(),
                        id.clone(),
                        list.clone(),
                        msg.clone(),
                        button.clone(),
                    );
                    let token = p.scope.token();
                    let dlg = gtk::AlertDialog::builder()
                        .message(s.tr("移除订阅"))
                        .detail(&title)
                        .buttons([s.tr("取消"), s.tr("移除")])
                        .default_button(0)
                        .cancel_button(0)
                        .build();
                    glib::spawn_future_local(async move {
                        if dlg.choose_future(Some(&s.window)).await != Ok(1)
                            || !p.scope.current(&token)
                            || line.parent().is_none()
                        {
                            return;
                        }
                        line.set_sensitive(false);
                        msg.set_visible(false);
                        let store = s.app.store.clone();
                        p.scope.clone().run(
                            move |_| store.remove_subscription(id).map_err(source_error),
                            move |result| {
                                if result.is_ok() {
                                    load_subscriptions(s, p, list);
                                } else {
                                    line.set_sensitive(true);
                                    msg.set_text(&s.tr("操作失败，请重试"));
                                    msg.set_visible(true);
                                    b.grab_focus();
                                }
                            },
                        );
                    });
                });
                line.append(&remove);
                line.append(&notice);
                out.view.append(&line);
            }
            if rows(&data["events"]).is_empty() {
                out.view.append(&crate::ui::page_message(
                    "mail-unread-symbolic",
                    &shell.tr("暂无订阅更新"),
                ));
            }
            for event in rows(&data["events"]) {
                let line = row(4);
                let (sh, entry) = (shell.clone(), event.clone());
                let open = button(&string(event, "title"), move || {
                    browse::event(sh.clone(), entry.clone())
                });
                wrap_chip(&open);
                open.set_hexpand(true);
                line.append(&open);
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
                                Err(k) => dest.view.prepend(&label(&s.tr(k))),
                            },
                        );
                    }));
                }
                out.view.append(&line);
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
