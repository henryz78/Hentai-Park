use super::*;

pub(super) fn migrate(s: Rc<Shell>, target: String, work: Rc<Value>) {
    let page = s.page(&s.tr("迁移选项"), false);
    let store = s.app.store.clone();
    page.body.append(&label(&format!(
        "→ {} · {}",
        target,
        string(&work, "title")
    )));
    let categories = gtk::CheckButton::with_label(&s.tr("复制分类"));
    let progress = gtk::CheckButton::with_label(&s.tr("阅读进度"));
    let remove = gtk::CheckButton::with_label(&s.tr("取消收藏"));
    categories.set_active(true);
    progress.set_active(true);
    page.body.append(&categories);
    page.body.append(&progress);
    page.body.append(&remove);
    page.scope.clone().run(
        move |_| store.library_works().map_err(|_| "加载失败"),
        move |result| {
            let Ok(items) = result else {
                page.body.append(&label(&s.tr("加载失败")));
                return;
            };
            let mut choices = items
                .into_iter()
                .filter(|v| v.favorite && v.source != target && v.media == work["mediaKind"])
                .collect::<Vec<_>>();
            choices.sort_by_key(|v| v.title != string(&work, "title"));
            if choices.is_empty() {
                page.body.append(&label(&s.tr("没有可迁移的目标站点")));
                return;
            }
            for v in choices {
                let (s, target, work, scope, c, p, d) = (
                    s.clone(),
                    target.clone(),
                    work.clone(),
                    page.scope.clone(),
                    categories.clone(),
                    progress.clone(),
                    remove.clone(),
                );
                page.body.append(&button(
                    &format!("{} · {}", v.source, v.title),
                    move || {
                        let (s, scope, src, id, title, to, data, cat, prog, del) = (
                            s.clone(),
                            scope.clone(),
                            v.source.clone(),
                            v.work_id.clone(),
                            v.title.clone(),
                            target.clone(),
                            work.to_string(),
                            c.is_active(),
                            p.is_active(),
                            d.is_active(),
                        );
                        let token = scope.token();
                        let dest = string(&work, "title");
                        glib::spawn_future_local(async move {
                            let dialog = gtk::AlertDialog::builder()
                                .message(format!("{src} · {title} → {to} · {dest}"))
                                .buttons([s.tr("取消"), s.tr("迁移")])
                                .cancel_button(0)
                                .default_button(0)
                                .build();
                            if dialog.choose_future(Some(&s.window)).await != Ok(1)
                                || !scope.current(&token)
                                || s.app.incognito()
                            {
                                return;
                            }
                            let store = s.app.store.clone();
                            scope.run(
                                move |_| {
                                    store
                                        .migrate_favorite(src, id, to, data, cat, prog, del)
                                        .map_err(|_| "操作失败，请重试")
                                },
                                move |result| match result {
                                    Ok(removed) => {
                                        s.pop();
                                        s.toast(&s.tr(if del && !removed {
                                            "已复制到新的站点；未匹配的进度保留在原收藏中"
                                        } else {
                                            "已保存"
                                        }))
                                    }
                                    Err(e) => s.toast(&s.tr(e)),
                                },
                            );
                        });
                    },
                ));
            }
        },
    );
}
