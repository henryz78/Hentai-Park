use super::*;

pub(super) fn speed(s: Rc<Shell>) {
    let page = s.page(&s.tr("站点测速排序"), false);
    let service = s.app.service.clone();
    loading(&page.body, &s.app);
    page.scope.clone().run(
        move |r| {
            let data = parse(&service.discovery_sources(r.clone()).map_err(source_error)?)?;
            let mut results = vec![];
            for site in rows(&data).iter().filter(|v| v["enabled"] != false) {
                let start = Instant::now();
                let time = if let Some(key) = site["entryFeed"]["key"].as_str() {
                    let args = json!([key,{"page":1,"cursor":null,"options":{},"common":{}}]);
                    match service.browse(
                        string(site, "key"),
                        park_ffi::BrowseMethod::Feed,
                        args.to_string(),
                        r.clone(),
                    ) {
                        Ok(response) if response.content.is_some() => {
                            Ok(start.elapsed().as_millis())
                        }
                        Ok(_) => Err("无列表入口或需配置，未测速"),
                        Err(e) => {
                            if matches!(e, park_ffi::SourceFailure::Cancelled) {
                                return Err("加载失败");
                            }
                            Err(source_error(e))
                        }
                    }
                } else {
                    Err("无列表入口或需配置，未测速")
                };
                results.push((string(site, "key"), string(site, "name"), time));
            }
            results.sort_by_key(|v| v.2.unwrap_or(u128::MAX));
            Ok(results)
        },
        move |r| {
            clear(&page.body);
            match r {
                Err(e) => page.body.append(&label(&s.tr(e))),
                Ok(items) => {
                    for (key, name, ms) in items {
                        let text = ms.map(|v| format!("{v} ms")).unwrap_or_else(|e| s.tr(e));
                        let s = s.clone();
                        page.body
                            .append(&button(&format!("{name} · {text}"), move || {
                                browse::site(s.clone(), key.clone(), name.clone())
                            }));
                    }
                }
            }
        },
    );
}

pub(super) fn packs(s: Rc<Shell>) {
    let page = s.page(&s.tr("翻译包管理"), false);
    let (store, service) = (s.app.store.clone(), s.app.service.clone());
    loading(&page.body, &s.app);
    page.scope.clone().run(
        move |r| {
            let installed = parse(&store.dictionary_inventory().map_err(|_| "加载失败")?)?;
            let index = service.official_dictionaries(r).ok();
            let mut list = rows(&installed).to_vec();
            if let Some(ref idx) = index {
                for entry in rows(&parse(&idx.packages())?) {
                    if !list.contains(entry)
                        && !list.iter().any(|v| {
                            v["source"] == entry["source"] && v["locale"] == entry["locale"]
                        })
                    {
                        list.push(entry.clone())
                    }
                }
            }
            list.sort_by_key(|v| (string(v, "source"), string(v, "locale")));
            Ok((list, installed, index))
        },
        move |r| {
            clear(&page.body);
            let Ok((list, installed, index)) = r else {
                page.body.append(&label(&s.tr("加载失败")));
                return;
            };
            if index.is_none() {
                page.body.append(&label(&s.tr("官方词包网络请求失败")))
            }
            for item in list {
                let (site, locale) = (string(&item, "source"), string(&item, "locale"));
                let bar = row(8);
                let name = label(&format!("{site} · {locale}"));
                name.set_hexpand(true);
                bar.append(&name);
                let present = rows(&installed).contains(&item);
                let save =
                    gtk::Button::with_label(&s.tr(if present { "更新" } else { "下载" }));
                save.set_sensitive(index.is_some());
                let del = gtk::Button::with_label(&s.tr("删除"));
                del.set_sensitive(present);
                bar.append(&save);
                bar.append(&del);
                page.body.append(&bar);
                for (remove, b) in [(true, &del), (false, &save)] {
                    let (s, site, locale, index, scope, bar, del, save) = (
                        s.clone(),
                        site.clone(),
                        locale.clone(),
                        index.clone(),
                        page.scope.clone(),
                        bar.downgrade(),
                        del.downgrade(),
                        save.downgrade(),
                    );
                    b.connect_clicked(move |_| {
                        let (s, site, locale, index, store, service) = (
                            s.clone(),
                            site.clone(),
                            locale.clone(),
                            index.clone(),
                            s.app.store.clone(),
                            s.app.service.clone(),
                        );
                        let (Some(bar), Some(del), Some(save)) =
                            (bar.upgrade(), del.upgrade(), save.upgrade())
                        else {
                            return;
                        };
                        bar.set_sensitive(false);
                        scope.run(
                            move |r| {
                                if remove {
                                    return store
                                        .remove_dictionary(site, locale)
                                        .map_err(|_| "操作失败，请重试");
                                }
                                let bytes = service
                                    .official_dictionary(
                                        index.ok_or("词包索引无效")?,
                                        site.clone(),
                                        locale.clone(),
                                        r,
                                    )
                                    .map_err(source_error)?;
                                store
                                    .install_dictionary(site, locale, bytes)
                                    .map_err(|_| "翻译包安装失败，请重试")
                            },
                            move |res| {
                                bar.set_sensitive(true);
                                match res {
                                    Ok(()) => {
                                        del.set_sensitive(!remove);
                                        save.set_label(&s.tr(if remove {
                                            "下载"
                                        } else {
                                            "更新"
                                        }));
                                        s.toast(&s.tr(if remove {
                                            "词库已移除"
                                        } else {
                                            "翻译包已安装"
                                        }))
                                    }
                                    Err(e) => s.toast(&s.tr(e)),
                                }
                            },
                        )
                    });
                }
            }
        },
    );
}
