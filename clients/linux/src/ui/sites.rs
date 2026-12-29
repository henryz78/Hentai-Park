use super::*;
use park_ffi::PluginOffer;
mod home;
mod maintenance;
mod rankings;
mod reverse;
mod tools;

pub(super) fn discover(shell: Rc<Shell>) {
    let p = shell.page(&shell.tr("发现"), true);
    loading(&p.body, &shell.app);
    let service = shell.app.service.clone();
    p.scope.clone().run(
        move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
        move |result| {
            let data = match result {
                Ok(data) => data,
                Err(e) => {
                    failure(&p.body, &shell.app.clone(), e, move || {
                        discover(shell.clone())
                    });
                    return;
                }
            };
            clear(&p.body);
            let shortcuts = row(8);
            let available = |cap: &str| {
                rows(&data)
                    .iter()
                    .filter(|v| v["enabled"] != false && v[cap] == true)
                    .cloned()
                    .collect::<Vec<_>>()
            };
            let charts = available("rankings");
            if !charts.is_empty() {
                let s = shell.clone();
                let all_sites = rows(&data).to_vec();
                shortcuts.append(&button(&shell.tr("排行榜"), move || {
                    rankings::open(s.clone(), &all_sites)
                }));
            }
            let services = available("reverse");
            if !services.is_empty() {
                let s = shell.clone();
                shortcuts.append(&button(&shell.tr("图片反搜"), move || {
                    reverse::open(s.clone(), &services)
                }));
            }
            if shortcuts.first_child().is_some() {
                p.body.append(&shortcuts);
            }
            let search = gtk::SearchEntry::new();
            search.set_placeholder_text(Some(&shell.tr("搜索站点")));
            p.body.append(&search);
            let shelves = column(12);
            p.body.append(&shelves);
            home::render(&shell, &p, rows(&data), &shelves);
            let list = gtk::ListBox::builder()
                .selection_mode(gtk::SelectionMode::None)
                .build();
            list.add_css_class("boxed-list");
            p.body.append(&list);
            let mut entries = Vec::new();
            let mut destinations = Vec::new();
            for site in rows(&data)
                .iter()
                .filter(|s| s["enabled"] != false && (s["feed"] == true || s["search"] == true))
            {
                let key = string(site, "key");
                let name = string(site, "name");
                let caption = if name.is_empty() { key.clone() } else { name };
                let directory = row(10);
                directory.set_margin_top(10);
                directory.set_margin_bottom(10);
                directory.set_margin_start(12);
                directory.set_margin_end(12);
                let name = label(&caption);
                name.set_hexpand(true);
                directory.append(&name);
                let category = string(site, "category");
                let group = shell.tr(crate::app::category_name(&category));
                if !group.is_empty() {
                    directory.append(&dim_label(&group));
                }
                directory.append(&gtk::Image::from_icon_name("go-next-symbolic"));
                let list_row = gtk::ListBoxRow::new();
                list_row.set_child(Some(&directory));
                list_row.set_activatable(true);
                list.append(&list_row);
                destinations.push((key.clone(), caption.clone()));
                entries.push((
                    list_row,
                    format!("{caption} {key} {category} {group}").to_lowercase(),
                ));
            }
            let s = shell.clone();
            list.connect_row_activated(move |_, row| {
                if let Some((id, name)) = destinations.get(row.index() as usize) {
                    browse::site(s.clone(), id.clone(), name.clone());
                }
            });
            if entries.is_empty() {
                list.set_visible(false);
                search.set_visible(false);
                p.body.append(&crate::ui::page_message(
                    "network-workgroup-symbolic",
                    &shell.tr("还没有启用的站点"),
                ));
            }
            let empty = dim_label(&shell.tr("没有找到"));
            empty.set_visible(false);
            p.body.append(&empty);
            search.connect_search_changed(move |input| {
                let q = input.text().trim().to_lowercase();
                shelves.set_visible(q.is_empty());
                let mut found = false;
                for (row, name) in &entries {
                    let visible = name.contains(&q);
                    row.set_visible(visible);
                    found |= visible;
                }
                list.set_visible(found);
                empty.set_visible(!q.is_empty() && !found);
            });
        },
    );
}

// Keep display metadata separate from the exact record used by preview_installed_plugin.
fn site_filters(
    shell: &Shell,
    parent: &gtk::Box,
    entries: &[Value],
    changed: impl Fn(Vec<usize>, bool) + 'static,
) {
    let search = gtk::SearchEntry::new();
    search.set_placeholder_text(Some(&shell.tr("搜索站点")));
    search.set_hexpand(true);
    let mut categories = vec![String::new()];
    let mut names = vec![shell.tr("全部分类")];
    let mut terms = Vec::new();
    for entry in entries {
        let id = entry["category"]
            .as_str()
            .filter(|v| !v.is_empty())
            .unwrap_or("other");
        let title = shell.tr(crate::app::category_name(id));
        if !categories.iter().any(|c| c == id) {
            categories.push(id.to_owned());
            names.push(title.clone());
        }
        let text = [
            string(entry, "name"),
            string(entry, "key"),
            string(entry, "description"),
            id.to_owned(),
            title,
        ]
        .join(" ")
        .to_lowercase();
        terms.push((id.to_owned(), text));
    }
    let picker = gtk::DropDown::from_strings(&names.iter().map(String::as_str).collect::<Vec<_>>());
    let bar = row(8);
    bar.append(&search);
    bar.append(&picker);
    parent.append(&bar);
    let count = dim_label("");
    parent.append(&count);
    let empty = shell.tr("没有找到");
    let (input, menu) = (search.downgrade(), picker.downgrade());
    let apply = Rc::new(move || {
        let (Some(input), Some(menu)) = (input.upgrade(), menu.upgrade()) else {
            return;
        };
        let q = input.text().trim().to_lowercase();
        let selected = &categories[menu.selected() as usize];
        let found: Vec<_> = terms
            .iter()
            .enumerate()
            .filter_map(|(i, (id, text))| {
                ((selected.is_empty() || selected == id) && text.contains(&q)).then_some(i)
            })
            .collect();
        count.set_text(&if found.is_empty() {
            empty.clone()
        } else {
            format!("{} / {}", found.len(), terms.len())
        });
        changed(found, !selected.is_empty() || !q.is_empty());
    });
    apply();
    let update = apply.clone();
    search.connect_search_changed(move |_| update());
    picker.connect_selected_notify(move |_| apply());
}

pub(super) fn manage(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("站点管理"), true);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| {
            let registry = parse(&service.plugin_registry(r.clone()).map_err(source_error)?)?;
            let mut plugins = rows(&registry["sources"]).to_vec();
            plugins.sort_by_key(|v| v["order"].as_i64().unwrap_or(i64::MAX));
            let mut descriptions = Vec::new();
            for entry in &plugins {
                let key = string(entry, "key");
                let mut info = service
                    .plugin_description(key.clone(), r.clone())
                    .ok()
                    .and_then(|s| parse(&s).ok())
                    .unwrap_or_else(|| entry.clone());
                info["key"] = Value::String(key.clone());
                if string(&info, "name").is_empty() {
                    info["name"] = Value::String(key);
                }
                descriptions.push(info);
            }
            Ok((plugins, descriptions))
        },
        move |result| {
            clear(&page.body);
            let (plugins, descriptions) = match result {
                Ok(x) => x,
                Err(e) => {
                    failure(&page.body, &shell.app.clone(), e, move || {
                        manage(shell.clone())
                    });
                    return;
                }
            };
            let actions = row(8);
            let (s, p) = (shell.clone(), page.clone());
            actions.append(&button(&shell.tr("检查更新"), move || {
                updates(s.clone(), p.clone())
            }));
            let (s, p) = (shell.clone(), page.clone());
            actions.append(&button(&shell.tr("导入"), move || {
                import(s.clone(), p.clone())
            }));
            let s = shell.clone();
            actions.append(&button(&shell.tr("添加站点"), move || {
                maintenance::add(s.clone())
            }));
            let plugins = Rc::new(plugins);
            let visible = Rc::new(RefCell::new(Vec::<usize>::new()));
            let (s, items, found, labels) = (
                shell.clone(),
                plugins.clone(),
                visible.clone(),
                descriptions.clone(),
            );
            let batch = button(&shell.tr("批量操作"), move || {
                let entries: Vec<_> = found
                    .borrow()
                    .iter()
                    .map(|&i| (items[i].clone(), string(&labels[i], "name")))
                    .collect();
                maintenance::batch(s.clone(), &entries, &items)
            });
            actions.append(&batch);
            page.body.append(&actions);
            let bar = column(2);
            let s = shell.clone();
            bar.append(&button(&shell.tr("站点测速排序"), move || {
                tools::speed(s.clone())
            }));
            let s = shell.clone();
            bar.append(&button(&shell.tr("翻译包管理"), move || {
                tools::packs(s.clone())
            }));
            actions.append(&more_menu(&bar, &shell.tr("更多")));
            let list = column(6);
            let mut lines = Vec::new();
            for (index, plugin) in plugins.iter().enumerate() {
                let key = string(plugin, "key");
                let title = string(&descriptions[index], "name");
                let line = row(8);
                line.add_css_class("park-site-row");
                let (s, entry, name) = (shell.clone(), plugin.clone(), title.clone());
                let caption = button(if title.is_empty() { &key } else { &title }, move || {
                    maintenance::installed(s.clone(), entry.clone(), &name)
                });
                caption.set_tooltip_text(Some(&format!("{} · {}", key, string(plugin, "version"))));
                caption.add_css_class("flat");
                let version = string(plugin, "version");
                let text = column(2);
                let heading = label(if title.is_empty() { &key } else { &title });
                heading.add_css_class("heading");
                text.append(&heading);
                if !version.is_empty() {
                    text.append(&dim_label(&format!("{key} · {version}")));
                }
                caption.set_child(Some(&text));
                caption.set_hexpand(true);
                line.append(&caption);
                let mut moves = Vec::new();
                for up in [true, false] {
                    let (items, found) = (plugins.clone(), visible.clone());
                    let (s, p, k) = (shell.clone(), page.clone(), key.clone());
                    let action =
                        button(&shell.tr(if up { "上移" } else { "下移" }), move || {
                            let service = s.app.service.clone();
                            let found = found.borrow();
                            let Some(pos) = found.iter().position(|&i| i == index) else {
                                return;
                            };
                            let Some(&adjacent) =
                                found.get(if up { pos.wrapping_sub(1) } else { pos + 1 })
                            else {
                                return;
                            };
                            let (k, anchor) = (k.clone(), string(&items[adjacent], "key"));
                            act(s.clone(), p.clone(), move |r| {
                                service.move_plugin(k, anchor, !up, r)
                            });
                        });
                    action.set_tooltip_text(Some(&shell.tr(if up { "上移" } else { "下移" })));
                    action.set_icon_name(if up {
                        "go-up-symbolic"
                    } else {
                        "go-down-symbolic"
                    });
                    action.add_css_class("flat");
                    line.append(&action);
                    moves.push(action);
                }
                let enabled = plugin["enabled"] != false;
                let toggle = gtk::Switch::new();
                toggle.set_valign(gtk::Align::Center);
                let hint = format!("{} · {}", shell.tr("启用"), title);
                toggle.set_tooltip_text(Some(&hint));
                toggle.update_property(&[gtk::accessible::Property::Label(&hint)]);
                toggle.set_active(enabled);
                let (s, p) = (shell.clone(), page.clone());
                toggle.connect_active_notify(move |t| {
                    let (service, key, v) = (s.app.service.clone(), key.clone(), t.is_active());
                    act(s.clone(), p.clone(), move |r| {
                        service.set_plugin_enabled(key, v, r)
                    });
                });
                line.append(&toggle);
                list.append(&line);
                lines.push((line, moves));
            }
            site_filters(&shell, &page.body, &descriptions, move |found, _| {
                batch.set_sensitive(!found.is_empty());
                let indices: HashSet<_> = found.iter().copied().collect();
                for (i, (line, moves)) in lines.iter().enumerate() {
                    line.set_visible(indices.contains(&i));
                    moves[0].set_sensitive(found.first() != Some(&i));
                    moves[1].set_sensitive(found.last() != Some(&i));
                }
                *visible.borrow_mut() = found;
            });
            page.body.append(&list);
        },
    );
}

fn act(
    shell: Rc<Shell>,
    page: Page,
    perform: impl FnOnce(Arc<Request>) -> Result<(), SourceFailure> + Send + 'static,
) {
    page.body.set_sensitive(false);
    page.scope.clone().run(
        move |r| perform(r).map_err(source_error),
        move |result| {
            page.body.set_sensitive(true);
            match result {
                Ok(()) => manage(shell),
                Err(e) => {
                    page.body.prepend(&label(&shell.tr(e)));
                }
            }
        },
    );
}

fn import(shell: Rc<Shell>, page: Page) {
    let dialog = gtk::FileDialog::builder().title(shell.tr("导入")).build();
    let parent = shell.window.clone();
    let token = page.scope.token();
    dialog.open(Some(&parent), gio::Cancellable::NONE, move |file| {
        let Ok(file) = file else {
            return;
        };
        let Some(path) = file.path() else {
            return;
        };
        if !page.scope.current(&token) {
            return;
        }
        let service = shell.app.service.clone();
        page.scope.clone().run(
            move |r| {
                use std::io::Read;
                let file = std::fs::File::open(path).map_err(|_| "无法读取文件，请重试")?;
                let mut bytes = Vec::new();
                file.take(4 * 1024 * 1024 + 1)
                    .read_to_end(&mut bytes)
                    .map_err(|_| "无法读取文件，请重试")?;
                service
                    .preview_plugin_file(bytes, env!("CARGO_PKG_VERSION").into(), r)
                    .map_err(source_error)
            },
            move |r| review(shell, page, r),
        );
    });
}

fn updates(shell: Rc<Shell>, _: Page) {
    let page = shell.page(&shell.tr("检查更新"), false);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| {
            service
                .check_all_plugin_updates(env!("CARGO_PKG_VERSION").into(), r)
                .map_err(source_error)
        },
        move |result| {
            clear(&page.body);
            match result {
                Err(e) => page.body.append(&label(&shell.tr(e))),
                Ok(updates) => {
                    if updates.incomplete() {
                        page.body
                            .append(&label(&shell.tr("无法检查官方插件更新，请检查网络后重试")));
                    } else if updates.items().is_empty() {
                        page.body.append(&label(&shell.tr("站点已是最新版本")));
                    }
                    for change in updates.items() {
                        let Ok(info) = parse(&change.description()) else {
                            continue;
                        };
                        let (s, p) = (shell.clone(), page.clone());
                        page.body.append(&button(
                            &format!(
                                "{}   {} → {}",
                                string(&info["existing"], "key"),
                                string(&info["existing"], "version"),
                                string(&info["entry"], "version")
                            ),
                            move || {
                                let (service, c, s, p) =
                                    (s.app.service.clone(), change.clone(), s.clone(), p.clone());
                                p.scope.clone().run(
                                    move |r| {
                                        service
                                            .preview_plugin_change(
                                                c,
                                                env!("CARGO_PKG_VERSION").into(),
                                                r,
                                            )
                                            .map_err(source_error)
                                    },
                                    move |r| review(s, p, r),
                                );
                            },
                        ));
                    }
                }
            }
        },
    );
}

fn review(shell: Rc<Shell>, page: Page, offer: UiResult<Arc<PluginOffer>>) {
    review_then(shell, page, offer, move |s| manage(s));
}

fn review_then(
    shell: Rc<Shell>,
    page: Page,
    offer: UiResult<Arc<PluginOffer>>,
    done: impl FnOnce(Rc<Shell>) + 'static,
) {
    let offer = match offer {
        Ok(o) => o,
        Err(e) => {
            page.body.prepend(&label(&shell.tr(e)));
            return;
        }
    };
    let Ok(data) = parse(&offer.description()) else {
        return;
    };
    let m = if data["withdrawn"] == true {
        &data["existing"]
    } else {
        &data["manifest"]
    };
    let title = format!("{}   {}", string(m, "name"), string(m, "version"));
    let dialog = gtk::Dialog::builder()
        .title(&title)
        .transient_for(&shell.window)
        .destroy_with_parent(true)
        .modal(true)
        .build();
    dialog.add_button(&shell.tr("取消"), gtk::ResponseType::Cancel);
    let reset = data["resetPrivateState"] == true;
    let accept = dialog.add_button(
        &shell.tr(if reset { "替换并重置" } else { "确定" }),
        gtk::ResponseType::Accept,
    );
    let area = dialog.content_area();
    margins(&area, 16);
    if reset {
        accept.add_css_class("destructive-action");
        area.append(&label(&string(m, "key")));
        area.append(&label(&shell.tr("无法核实文件来源。替换后将清除该站点的设置、登录信息、Cookie 和私有数据，需重新登录。书库、阅读进度和下载会保留。")));
    }
    if data["withdrawn"] == true {
        area.append(&label(&shell.tr("卸载此站点")));
        area.append(&label(&shell.tr(
            "这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。",
        )));
    } else {
        if let Some(old) = data["existing"]["version"].as_str() {
            area.append(&label(&format!("{} → {}", old, string(m, "version"))));
        }
        if let Some(host) = data["url"]
            .as_str()
            .and_then(|url| url::Url::parse(url).ok())
            .and_then(|u| u.host_str().map(str::to_owned))
        {
            area.append(&label(&host));
        }
        area.append(&label(
            &shell.tr("站点脚本会以你的身份访问上述站点。只安装你信任的来源。"),
        ));
        area.append(&label(
            &rows(&m["domains"])
                .iter()
                .filter_map(Value::as_str)
                .collect::<Vec<_>>()
                .join(", "),
        ));
        area.append(&label(&string(&data, "sha256")));
    }
    let done = RefCell::new(Some(done));
    let token = page.scope.token();
    dialog.connect_response(move |d, response| {
        d.close();
        if response != gtk::ResponseType::Accept || !page.scope.current(&token) {
            return;
        }
        let (service, host, o) = (
            shell.app.service.clone(),
            shell.app.browser.clone(),
            offer.clone(),
        );
        let Some(done) = done.borrow_mut().take() else {
            return;
        };
        let (s, p) = (shell.clone(), page.clone());
        p.body.set_sensitive(false);
        page.scope.run(
            move |r| {
                service
                    .confirm_plugin(o, Box::new(host), r)
                    .map_err(source_error)
            },
            move |result| {
                p.body.set_sensitive(true);
                match result {
                    Ok(()) => done(s),
                    Err(e) => p.body.prepend(&label(&s.tr(e))),
                }
            },
        );
    });
    dialog.present();
}
