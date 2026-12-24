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

mod dictionaries;
pub(super) use dictionaries::packs;
