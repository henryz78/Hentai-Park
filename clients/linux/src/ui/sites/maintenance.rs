use super::*;

const VERSION: &str = env!("CARGO_PKG_VERSION");

pub(super) fn batch(shell: Rc<Shell>, entries: &[(Value, String)], installed: &[Value]) {
    let page = shell.page(&shell.tr("批量操作"), false);
    let actions = row(6);
    page.body.append(&actions);
    let domains = park_ffi::discovery_domains(Vec::new(), "all".into(), "all".into());
    let mut labels = vec![shell.tr("使用站点默认")];
    labels.extend(
        domains
            .iter()
            .map(|id| shell.tr(crate::app::category_name(id))),
    );
    let category =
        gtk::DropDown::from_strings(&labels.iter().map(String::as_str).collect::<Vec<_>>());
    let grouping = row(6);
    grouping.append(&category);
    page.body.append(&grouping);
    let mut personal = Vec::new();
    let mut choices = Vec::new();
    let all = gtk::CheckButton::with_label(&shell.tr("全选"));
    page.body.append(&all);
    for (entry, title) in entries {
        let key = string(entry, "key");
        let check = gtk::CheckButton::with_label(title);
        page.body.append(&check);
        if !park_storage::plugins::is_official(entry) {
            personal.push((key.clone(), check.clone(), entry.to_string()));
        }
        choices.push((key, check));
    }
    let mut uninstall = None;
    if !personal.is_empty() {
        let (s, p) = (shell.clone(), page.clone());
        let remove = button(&shell.tr("卸载"), move || {
            let items: Vec<_> = personal
                .iter()
                .filter(|(_, check, _)| check.is_active())
                .map(|(key, check, row)| (key.clone(), check.clone(), row.clone()))
                .collect();
            if items.is_empty() {
                return;
            }
            let (s, p) = (s.clone(), p.clone());
            let token = p.scope.token();
            glib::spawn_future_local(async move {
                let names = items
                    .iter()
                    .map(|(key, _, _)| key.as_str())
                    .collect::<Vec<_>>()
                    .join("、");
                let dialog=gtk::AlertDialog::builder()
                    .message(s.tr("卸载所选第三方站点？"))
                    .detail(format!("{}\n{}",s.tr("这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。"),names))
                    .buttons([s.tr("取消"),s.tr("卸载")]).cancel_button(0).default_button(0).build();
                if dialog.choose_future(Some(&s.window)).await != Ok(1) || !p.scope.current(&token)
                {
                    return;
                }
                let service = s.app.service.clone();
                let host = s.app.browser.clone();
                let expected = items
                    .iter()
                    .map(|(_, _, row)| row.clone())
                    .collect::<Vec<_>>();
                p.body.set_sensitive(false);
                p.scope.clone().run(
                    move |request| {
                        let mut completed = 0;
                        for row in expected {
                            let result = service
                                .preview_installed_plugin(
                                    row,
                                    "uninstall".into(),
                                    None,
                                    VERSION.into(),
                                    request.clone(),
                                )
                                .and_then(|offer| {
                                    service.confirm_plugin(
                                        offer,
                                        Box::new(host.clone()),
                                        request.clone(),
                                    )
                                });
                            if let Err(e) = result {
                                return Ok((completed, Some(source_error(e))));
                            }
                            completed += 1;
                        }
                        Ok((completed, None))
                    },
                    move |result| {
                        p.body.set_sensitive(true);
                        match result {
                            Ok((_, None)) => manage(s),
                            Ok((completed, Some(error))) => {
                                for (_, check, _) in items.iter().take(completed) {
                                    check.set_sensitive(false);
                                    check.set_active(false);
                                }
                                p.body.prepend(&label(&format!(
                                    "{} / {} · {} · {}",
                                    completed,
                                    items.len(),
                                    items[completed].0,
                                    s.tr(error)
                                )));
                            }
                            Err(e) => s.toast(&s.tr(e)),
                        }
                    },
                );
            });
        });
        remove.add_css_class("destructive-action");
        grouping.append(&remove);
        uninstall = Some(remove.downgrade());
    }
    let choices = Rc::new(choices);
    let changing = Rc::new(Cell::new(false));
    let order = installed
        .iter()
        .map(|e| string(e, "key"))
        .collect::<Vec<_>>();
    let metadata = entries
        .iter()
        .map(|(e, _)| {
            (
                e["enabled"] != false,
                e["categoryOverride"].as_str().map(String::from),
                !park_storage::plugins::is_official(e),
            )
        })
        .collect::<Vec<_>>();
    let dropdown = category.clone();
    let domain_names = domains.clone();
    let (s, p, selected) = (shell.clone(), page.clone(), choices.clone());
    let apply = button(&shell.tr("选择分类"), move || {
        let keys: Vec<_> = selected
            .iter()
            .filter(|(_, c)| c.is_sensitive() && c.is_active())
            .map(|(k, _)| k.clone())
            .collect();
        if keys.is_empty() {
            return;
        }
        let domain = category
            .selected()
            .checked_sub(1)
            .and_then(|i| domains.get(i as usize))
            .cloned();
        let service = s.app.service.clone();
        act(s.clone(), p.clone(), move |request| {
            service.edit_plugins(keys, "category".into(), domain, request)
        });
    });
    grouping.append(&apply);
    let mut commands = Vec::new();
    for (name, action) in [
        ("启用", "enable"),
        ("停用", "disable"),
        ("置顶", "first"),
        ("置底", "last"),
    ] {
        let (shell, page, choices) = (shell.clone(), page.clone(), choices.clone());
        let action_button = button(&shell.tr(name), move || {
            let keys: Vec<_> = choices
                .iter()
                .filter(|(_, check)| check.is_sensitive() && check.is_active())
                .map(|(key, _)| key.clone())
                .collect();
            if keys.is_empty() {
                return;
            }
            let service = shell.app.service.clone();
            act(shell.clone(), page.clone(), move |r| {
                service.edit_plugins(keys, action.into(), None, r)
            });
        });
        actions.append(&action_button);
        commands.push((action, action_button.downgrade()));
    }
    let checks = choices
        .iter()
        .map(|(key, b)| (key.clone(), b.downgrade()))
        .collect::<Vec<_>>();
    let master = all.downgrade();
    let group = dropdown.downgrade();
    let set_category = apply.downgrade();
    let title = shell.tr("全选");
    let flag = changing.clone();
    let refresh = Rc::new(move || {
        if flag.replace(true) {
            return;
        }
        let target = group
            .upgrade()
            .and_then(|b| b.selected().checked_sub(1))
            .and_then(|i| domain_names.get(i as usize));
        let mut selected = HashSet::new();
        let (mut enable, mut disable, mut category, mut remove) = (false, false, false, false);
        let mut total = 0;
        for ((key, check), (enabled, domain, third_party)) in checks.iter().zip(&metadata) {
            let Some(b) = check.upgrade().filter(|b| b.is_sensitive()) else {
                continue;
            };
            total += 1;
            if !b.is_active() {
                continue;
            }
            selected.insert(key.as_str());
            enable |= !enabled;
            disable |= enabled;
            category |= domain.as_ref() != target;
            remove |= third_party;
        }
        let n = selected.len();
        if let Some(b) = master.upgrade() {
            b.set_sensitive(total > 0);
            b.set_active(n > 0 && n == total);
            b.set_inconsistent(n > 0 && n < total);
            b.set_label(Some(&format!("{title} · {n}/{total}")));
        }
        if let Some(b) = set_category.upgrade() {
            b.set_sensitive(category);
        }
        if let Some(b) = uninstall.as_ref().and_then(|w| w.upgrade()) {
            b.set_sensitive(remove);
        }
        for &(action, ref weak) in &commands {
            let Some(button) = weak.upgrade() else {
                continue;
            };
            let changed = match action {
                "enable" => enable,
                "disable" => disable,
                "first" => order.iter().take(n).any(|k| !selected.contains(k.as_str())),
                "last" => order
                    .iter()
                    .rev()
                    .take(n)
                    .any(|k| !selected.contains(k.as_str())),
                _ => false,
            };
            button.set_sensitive(changed);
        }
        flag.set(false);
    });
    for (_, item) in choices.iter() {
        let sync = refresh.clone();
        item.connect_toggled(move |_| sync());
    }
    let sync = refresh.clone();
    dropdown.connect_selected_notify(move |_| sync());
    refresh();
    all.connect_toggled(move |all| {
        if changing.replace(true) {
            return;
        }
        for (_, item) in choices.iter() {
            if item.is_sensitive() {
                item.set_active(all.is_active());
            }
        }
        changing.set(false);
        refresh();
    });
}

pub(super) fn installed(shell: Rc<Shell>, entry: Value, title: &str) {
    let key = string(&entry, "key");
    let page = shell.page(title, false);
    let official = park_storage::plugins::is_official(&entry);
    let origin = shell.tr(if official {
        "内置站点"
    } else {
        "第三方站点"
    });
    page.body.append(&label(&format!(
        "{}  ·  {}  ·  {}",
        origin,
        key,
        string(&entry, "version")
    )));
    if let Some(url) = entry["url"].as_str().and_then(|s| url::Url::parse(s).ok()) {
        page.body.append(&label(url.host_str().unwrap_or_default()));
    }
    let actions: &[(&str, &str)] = if official {
        &[("恢复内置版本", "restore")]
    } else if entry["url"].as_str().is_some_and(|v| !v.is_empty()) {
        &[("检查更新", "update"), ("卸载此站点", "uninstall")]
    } else {
        &[("卸载此站点", "uninstall")]
    };
    for &(title, action) in actions {
        let (s, p, old, source) = (shell.clone(), page.clone(), entry.to_string(), key.clone());
        page.body.append(&button(&shell.tr(title), move || {
            let (service, s, p, old, source) = (
                s.app.service.clone(),
                s.clone(),
                p.clone(),
                old.clone(),
                source.clone(),
            );
            p.scope.clone().run(
                move |request| {
                    let bundled = if action == "restore" {
                        if !park_storage::recovery::valid_key(&source) {
                            return Err("站点返回了无效结果");
                        }
                        let root = crate::app::assets().map_err(|_| "无法读取文件，请重试")?;
                        Some(
                            std::fs::read(root.join("sources").join(format!("{source}.js")))
                                .map_err(|_| "无法读取文件，请重试")?,
                        )
                    } else {
                        None
                    };
                    service
                        .preview_installed_plugin(
                            old,
                            action.into(),
                            bundled,
                            VERSION.into(),
                            request,
                        )
                        .map_err(source_error)
                },
                move |result| review(s, p, result),
            );
        }));
    }
}

pub(super) fn add(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("添加站点"), false);
    let address = gtk::Entry::new();
    address.set_input_purpose(gtk::InputPurpose::Url);
    page.body.append(&label(
        &shell.tr("输入站点脚本（.js）或站点仓库（index.json）的地址。"),
    ));
    page.body.append(&address);
    let bar = row(8);
    page.body.append(&bar);
    let area = column(6);
    page.body.append(&area);
    for repository in [false, true] {
        let (s, p, field, out) = (shell.clone(), page.clone(), address.clone(), area.clone());
        bar.append(&button(
            if repository { "index.json" } else { ".js" },
            move || {
                let raw = field.text().trim().to_owned();
                if raw.is_empty() {
                    return;
                }
                let (s, p, out) = (s.clone(), p.clone(), out.clone());
                p.scope.cancel();
                loading(&out, &s.app);
                let service = s.app.service.clone();
                if repository {
                    p.scope.clone().run(
                        move |r| {
                            let entries = parse(
                                &service
                                    .plugin_repository(raw, r.clone())
                                    .map_err(source_error)?,
                            )?;
                            let registry =
                                parse(&service.plugin_registry(r).map_err(source_error)?)?;
                            Ok((entries, registry))
                        },
                        move |result| {
                            clear(&out);
                            match result {
                                Ok((entries, registry)) => {
                                    repository_list(s, p, &out, &entries, &registry)
                                }
                                Err(e) => out.append(&label(&s.tr(e))),
                            }
                        },
                    );
                } else {
                    p.scope.clone().run(
                        move |r| {
                            service
                                .preview_plugin_url(raw, None, VERSION.into(), r)
                                .map_err(source_error)
                        },
                        move |res| {
                            clear(&out);
                            review(s, p, res);
                        },
                    );
                }
            },
        ));
    }
}

fn repository_type_label(shell: &Shell, kind: &str) -> String {
    let key = match kind {
        "video" => "视频",
        "comic" => "漫画",
        "novel" => "小说",
        "voice" => "音频",
        "game" => "游戏",
        "tavern" => "酒馆",
        "article" => "文章",
        other => other,
    };
    shell.tr(key)
}

struct Choice {
    entry: Value,
    check: gtk::CheckButton,
    new: Cell<bool>,
    shown: Cell<bool>,
}

fn install_next(shell: Rc<Shell>, page: Page, mut pending: VecDeque<Rc<Choice>>) {
    let Some(choice) = pending.pop_front() else {
        manage(shell);
        return;
    };
    let service = shell.app.service.clone();
    let entry = choice.entry.clone();
    page.body.set_sensitive(false);
    page.scope.clone().run(
        move |r| {
            service
                .preview_repository_plugin(
                    string(&entry, "url"),
                    entry["sha256"].as_str().map(str::to_owned),
                    Some(string(&entry, "repositoryUrl")),
                    entry["key"].as_str().map(str::to_owned),
                    VERSION.into(),
                    r,
                )
                .map_err(source_error)
        },
        move |offer| {
            page.body.set_sensitive(true);
            let key = offer
                .as_ref()
                .ok()
                .and_then(|offer| parse(&offer.description()).ok())
                .map(|data| string(&data["manifest"], "key"))
                .unwrap_or_default();
            review_then(shell, page.clone(), offer, move |s| {
                if !key.is_empty() {
                    pending.retain(|row| {
                        if string(&row.entry, "key") != key {
                            return true;
                        }
                        row.new.set(false);
                        row.check.set_active(false);
                        false
                    });
                }
                choice.new.set(false);
                choice.check.set_active(false);
                choice.check.set_sensitive(false);
                install_next(s, page, pending);
            })
        },
    );
}

fn repository_list(
    shell: Rc<Shell>,
    page: Page,
    out: &gtk::Box,
    entries: &Value,
    registry: &Value,
) {
    if rows(entries).is_empty() {
        out.append(&label(&shell.tr("暂无内容")));
        return;
    }
    let installed: HashMap<_, _> = rows(&registry["sources"])
        .iter()
        .map(|item| (string(item, "key"), string(item, "origin")))
        .collect();
    out.append(&section_heading(&shell.tr("选择要安装的站点")));
    out.append(&dim_label(&shell.tr("新站点默认全选，安装后启用。")));
    let mut choices = Vec::new();
    let mut lines = Vec::new();
    let list = column(6);
    for entry in rows(entries) {
        let (shell, page, entry) = (shell.clone(), page.clone(), entry.clone());
        let line = row(8);
        let origin = installed.get(&string(&entry, "key"));
        let check = gtk::CheckButton::new();
        let name = string(&entry, "name");
        let key = string(&entry, "key");
        check.set_label(Some(if name.is_empty() { &key } else { &name }));
        check.set_sensitive(origin.is_none_or(|value| value == "url"));
        check.set_active(origin.is_none());
        let info = column(2);
        info.set_hexpand(true);
        info.append(&check);
        let mut meta = Vec::new();
        if origin.is_some() {
            meta.push(shell.tr("已安装"));
        }
        if let Some(cat) = entry["category"].as_str().filter(|s| !s.is_empty()) {
            meta.push(shell.tr(crate::app::category_name(cat)));
        }
        if let Some(ver) = entry["version"].as_str().filter(|s| !s.is_empty()) {
            meta.push(format!("v{ver}"));
        }
        if let Some(kind) = entry["type"].as_str().filter(|s| !s.is_empty()) {
            meta.push(repository_type_label(&shell, kind));
        }
        if !meta.is_empty() {
            info.append(&dim_label(&meta.join(" · ")));
        }
        if let Some(desc) = entry["description"].as_str().filter(|s| !s.is_empty()) {
            info.append(&dim_label(desc));
        }
        line.append(&info);
        if entry["linkVersion"].is_string() {
            let (s, p, key, repo) = (
                shell.clone(),
                page.clone(),
                string(&entry, "key"),
                string(&entry, "repositoryUrl"),
            );
            line.append(&button(
                &s.tr("关联已安装站点并检查更新"),
                move || {
                    let (service, key, repo, s, p) = (
                        s.app.service.clone(),
                        key.clone(),
                        repo.clone(),
                        s.clone(),
                        p.clone(),
                    );
                    p.scope.clone().run(
                        move |r| {
                            service
                                .link_plugin_repository(repo, vec![key], r)
                                .map_err(source_error)
                        },
                        move |result| match result {
                            Ok(()) => updates(s),
                            Err(e) => p.body.prepend(&label(&s.tr(e))),
                        },
                    );
                },
            ));
        }
        list.append(&line);
        lines.push(line);
        choices.push(Rc::new(Choice {
            entry,
            check,
            shown: Cell::new(true),
            new: Cell::new(origin.is_none()),
        }));
    }
    let choices = Rc::new(choices);
    let (p, s, selected) = (page.clone(), shell.clone(), choices.clone());
    let install = button(&shell.tr("安装"), move || {
        let pending = selected
            .iter()
            .filter(|row| row.check.is_active())
            .cloned()
            .collect();
        install_next(s.clone(), p.clone(), pending);
    });
    let all = gtk::CheckButton::with_label(&shell.tr("全选"));
    let count = dim_label("");
    let updating = Rc::new(Cell::new(false));
    let sync = {
        let (all, count, install, choices, updating) = (
            all.downgrade(),
            count.clone(),
            install.downgrade(),
            choices.clone(),
            updating.clone(),
        );
        let text = shell.tr("已选 {count}");
        Rc::new(move || {
            if updating.replace(true) {
                return;
            }
            let (Some(all), Some(install)) = (all.upgrade(), install.upgrade()) else {
                return;
            };
            let n = choices.iter().filter(|r| r.check.is_active()).count();
            let available = choices.iter().any(|r| r.new.get());
            count.set_text(&text.replace("{count}", &n.to_string()));
            install.set_sensitive(n > 0);
            all.set_sensitive(available || n > 0);
            all.set_active(n > 0 && choices.iter().all(|r| !r.new.get() || r.check.is_active()));
            updating.set(false);
        })
    };
    for item in choices.iter() {
        let weak = Rc::downgrade(&sync);
        item.check.connect_toggled(move |_| {
            if let Some(sync) = weak.upgrade() {
                sync()
            }
        });
    }
    sync();
    let change = {
        let (choices, updating, sync) = (choices.clone(), updating.clone(), sync.clone());
        move |select: bool, only: bool| {
            if updating.replace(true) {
                return;
            }
            for item in choices.iter() {
                if !select || only || item.new.get() {
                    item.check
                        .set_active(select && item.new.get() && (!only || item.shown.get()));
                }
            }
            updating.set(false);
            sync();
        }
    };
    let toggle = change.clone();
    all.connect_toggled(move |all| toggle(all.is_active(), false));
    let only = button(&shell.tr("仅选当前结果"), move || change(true, true));
    let bar = row(10);
    bar.append(&all);
    bar.append(&count);
    bar.append(&install);
    let action = only.clone();
    site_filters(&page, &shell, out, rows(entries), move |found, active| {
        action.set_visible(active);
        action.set_sensitive(found.iter().any(|&i| choices[i].new.get()));
        let indices: HashSet<_> = found.into_iter().collect();
        for (i, line) in lines.iter().enumerate() {
            choices[i].shown.set(indices.contains(&i));
            line.set_visible(choices[i].shown.get());
        }
    });
    out.append(&bar);
    out.append(&only);
    out.append(&list);
}
