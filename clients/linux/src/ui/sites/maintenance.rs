use super::*;

const VERSION: &str = env!("CARGO_PKG_VERSION");

pub(super) fn batch(shell: Rc<Shell>, entries: &Value) {
    let page = shell.page(&shell.tr("批量操作"), false);
    let actions = row(6);
    page.body.append(&actions);
    let domains = park_ffi::discovery_domains(Vec::new(), "all".into(), "all".into());
    let mut labels = vec![shell.tr("默认")];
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
    for entry in rows(entries) {
        let key = string(entry, "key");
        let check = gtk::CheckButton::with_label(entry["name"].as_str().unwrap_or(&key));
        page.body.append(&check);
        if !park_storage::plugins::is_official(entry) {
            personal.push((key.clone(), check.clone(), entry.to_string()));
        }
        choices.push((key, check));
    }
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
                                    check.set_active(false);
                                    check.set_sensitive(false);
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
    }
    let choices = Rc::new(choices);
    let checks = choices.clone();
    all.connect_toggled(move |all| {
        for (_, item) in checks.iter() {
            item.set_active(item.is_sensitive() && all.is_active())
        }
    });
    let (s, p, selected) = (shell.clone(), page.clone(), choices.clone());
    grouping.append(&button(&shell.tr("选择分类"), move || {
        let keys: Vec<_> = selected
            .iter()
            .filter(|(_, c)| c.is_active())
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
    }));
    for (name, action) in [
        ("启用", "enable"),
        ("停用", "disable"),
        ("置顶", "first"),
        ("置底", "last"),
    ] {
        let (shell, page, choices) = (shell.clone(), page.clone(), choices.clone());
        actions.append(&button(&shell.tr(name), move || {
            let keys: Vec<_> = choices
                .iter()
                .filter(|(_, check)| check.is_active())
                .map(|(key, _)| key.clone())
                .collect();
            if keys.is_empty() {
                return;
            }
            let service = shell.app.service.clone();
            act(shell.clone(), page.clone(), move |r| {
                service.edit_plugins(keys, action.into(), None, r)
            });
        }));
    }
}

pub(super) fn installed(shell: Rc<Shell>, entry: Value) {
    let key = string(&entry, "key");
    let page = shell.page(entry["name"].as_str().unwrap_or(&key), false);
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
                        move |r| parse(&service.plugin_repository(raw, r).map_err(source_error)?),
                        move |result| {
                            clear(&out);
                            match result {
                                Ok(entries) => repository_list(s, p, &out, &entries),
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

fn repository_list(shell: Rc<Shell>, page: Page, out: &gtk::Box, entries: &Value) {
    if rows(entries).is_empty() {
        out.append(&label(&shell.tr("暂无内容")));
        return;
    }
    for entry in rows(entries) {
        let (shell, page, entry) = (shell.clone(), page.clone(), entry.clone());
        let line = row(8);
        let info = column(2);
        info.set_hexpand(true);
        let name = string(&entry, "name");
        info.append(&label(if name.is_empty() {
            entry["key"].as_str().unwrap_or_default()
        } else {
            &name
        }));
        let mut meta = Vec::new();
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
                            Ok(()) => updates(s, p),
                            Err(e) => p.body.prepend(&label(&s.tr(e))),
                        },
                    );
                },
            ));
        }
        line.append(&button(&shell.tr("安装"), move || {
            let (service, s, p, entry) = (
                shell.app.service.clone(),
                shell.clone(),
                page.clone(),
                entry.clone(),
            );
            p.scope.clone().run(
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
                move |res| review(s, p, res),
            );
        }));
        out.append(&line);
    }
}
