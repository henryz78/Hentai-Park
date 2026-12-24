use super::*;
use std::{collections::BTreeMap, path::PathBuf};

#[derive(Default)]
struct Package {
    installed: Option<[u64; 3]>,
    local: Option<([u64; 3], PathBuf)>,
    remote: Option<[u64; 3]>,
}
type Catalog = BTreeMap<(String, String), Package>;

fn version(value: &str) -> Option<[u64; 3]> {
    value
        .split('.')
        .map(str::parse)
        .collect::<Result<Vec<_>, _>>()
        .ok()?
        .try_into()
        .ok()
}

fn local_packs(list: &mut Catalog) {
    let Ok(root) = crate::app::assets() else {
        return;
    };
    let Ok(dirs) = root.join("tag_translations").read_dir() else {
        return;
    };
    for dir in dirs.flatten() {
        let Some(site) = dir.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        let Ok(files) = dir.path().read_dir() else {
            continue;
        };
        for file in files.flatten() {
            let path = file.path();
            if !path.extension().is_some_and(|ext| ext == "json") {
                continue;
            }
            let Some(locale) = path.file_stem().and_then(|s| s.to_str()) else {
                continue;
            };
            let Ok(bytes) = std::fs::read(&path) else {
                continue;
            };
            if let Some(v) = park_domain::TagDictionary::package_version(&bytes, &site, locale) {
                list.entry((site.clone(), locale.to_owned()))
                    .or_default()
                    .local = Some((v, path.clone()));
            }
        }
    }
}

pub(in crate::ui::sites) fn packs(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("翻译包管理"), false);
    show(shell, page.scope, page.body, None, false);
}

fn show(
    s: Rc<Shell>,
    scope: Scope,
    body: gtk::Box,
    remote: Option<Arc<park_ffi::DictionaryIndex>>,
    check: bool,
) {
    scope.cancel();
    loading(&body, &s.app);
    let (store, service) = (s.app.store.clone(), s.app.service.clone());
    scope.clone().run(
        move |r| {
            let mut list = Catalog::new();
            local_packs(&mut list);
            let installed = parse(&store.dictionary_inventory().map_err(|_| "加载失败")?)?;
            for item in rows(&installed) {
                let site = string(item, "source");
                let locale = string(item, "locale");
                let bytes = store
                    .installed_dictionary(site.clone(), locale.clone())
                    .map_err(|_| "加载失败")?;
                let v = bytes
                    .and_then(|b| park_domain::TagDictionary::package_version(&b, &site, &locale));
                list.entry((site, locale)).or_default().installed = Some(v.unwrap_or_default());
            }
            let index = if check {
                service.official_dictionaries(r).ok()
            } else {
                remote
            };
            if let Some(idx) = &index {
                for entry in rows(&parse(&idx.packages())?) {
                    list.entry((string(entry, "source"), string(entry, "locale")))
                        .or_default()
                        .remote = version(&string(entry, "version"));
                }
            }
            Ok((list, index))
        },
        move |res| {
            clear(&body);
            let target = body.downgrade();
            let (sh, sc) = (s.clone(), scope.clone());
            body.append(&pill_button(&s.tr("检查更新"), move || {
                if let Some(body) = target.upgrade() {
                    show(sh.clone(), sc.clone(), body, None, true);
                }
            }));
            let Ok((list, index)) = res else {
                body.append(&label(&s.tr("加载失败")));
                return;
            };
            if check && index.is_none() {
                body.append(&label(&s.tr("官方词包网络请求失败")));
            }
            for ((site, locale), package) in list {
                let bar = row(8);
                let mut title = format!("{site} · {locale}");
                if let Some([a, b, c]) = package.installed {
                    title.push_str(&format!(" · {a}.{b}.{c}"));
                }
                let name = label(&title);
                name.set_hexpand(true);
                bar.append(&name);
                body.append(&bar);
                let mut choices = Vec::new();
                if let Some((v, path)) = package.local.filter(|(v, _)| Some(*v) > package.installed)
                {
                    choices.push(("安装内置词包", Some(path), Some(v)));
                }
                if let Some(v) = package.remote.filter(|v| {
                    Some(*v) > package.installed
                        && choices.iter().all(|(_, _, local)| Some(*v) > *local)
                }) {
                    choices.push((
                        if package.installed.is_some() {
                            "更新"
                        } else {
                            "下载"
                        },
                        None,
                        Some(v),
                    ));
                }
                if package.installed.is_some() {
                    choices.push(("删除", None, None));
                }
                for (title, path, v) in choices {
                    let (s, scope, site, locale, index, target) = (
                        s.clone(),
                        scope.clone(),
                        site.clone(),
                        locale.clone(),
                        index.clone(),
                        body.downgrade(),
                    );
                    let action = button(&s.tr(title), move || {
                        let Some(body) = target.upgrade() else { return };
                        body.set_sensitive(false);
                        let (s, sc, site, locale, path, next, index) = (
                            s.clone(),
                            scope.clone(),
                            site.clone(),
                            locale.clone(),
                            path.clone(),
                            index.clone(),
                            index.clone(),
                        );
                        let (store, service) = (s.app.store.clone(), s.app.service.clone());
                        scope.run(
                            move |r| {
                                if v.is_none() {
                                    return store
                                        .remove_dictionary(site, locale)
                                        .map_err(|_| "操作失败，请重试");
                                }
                                let bytes = match path {
                                    Some(local) => std::fs::read(local).map_err(|_| "加载失败")?,
                                    None => service
                                        .official_dictionary(
                                            index.ok_or("词包索引无效")?,
                                            site.clone(),
                                            locale.clone(),
                                            r,
                                        )
                                        .map_err(source_error)?,
                                };
                                store
                                    .install_dictionary(site, locale, bytes)
                                    .map_err(|_| "翻译包安装失败，请重试")
                            },
                            move |result| {
                                body.set_sensitive(true);
                                match result {
                                    Ok(()) => {
                                        s.toast(&s.tr(if v.is_some() {
                                            "翻译包已安装"
                                        } else {
                                            "词库已移除"
                                        }));
                                        show(s, sc, body, next, false);
                                    }
                                    Err(e) => s.toast(&s.tr(e)),
                                }
                            },
                        );
                    });
                    if let Some([a, b, c]) = v {
                        action.set_tooltip_text(Some(&format!("{a}.{b}.{c}")));
                    }
                    bar.append(&action);
                }
            }
        },
    );
}
