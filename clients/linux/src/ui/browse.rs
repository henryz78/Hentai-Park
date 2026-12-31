use super::*;
use park_ffi::{BrowseMethod, DownloadBook, OfflineChapter};
use std::{cell::Cell, collections::VecDeque};

// 作者候选和主页交给独立面板，作者的作品仍使用当前目录和分页器。
mod authors;
mod comments;
mod community;
pub(super) mod covers;
mod filters;
mod migration;
use migration::migrate;
mod recommendations;
pub(super) mod suggestions;

pub(super) fn site(shell: Rc<Shell>, source: String, name: String) {
    let p = shell.page(&name, false);
    manifest(shell.clone(), p.clone(), source, move |s, p, m| {
        let latest = ["latest", "recent", "new"].into_iter().find(|key|
            s.app.pref("homePreferLatest") == true && rows(&m["feeds"]).iter().any(|f| f["key"] == *key));
        let feed = latest.or_else(|| m["defaultFeed"].as_str())
            .or_else(|| m["feeds"][0]["key"].as_str())
            .unwrap_or("")
            .to_string();
        // 作者和作品的输入互斥显示。单独容纳作品区，切换时不销毁已加载的目录。
        let author_mode = authors::enabled(&m);
        let mut works = p.clone();
        if author_mode {
            works.body = column(14);
        }
        let list = Catalog::new(s.clone(), works, Rc::new(m), feed, false);
        let search = gtk::SearchEntry::new();
        let toolbar = row(8);
        let work_tools = if author_mode { row(8) } else { toolbar.clone() };
        let can_search = list.manifest["capabilities"]["search"] == true;
        let target = Rc::downgrade(&list);
        let search_works = button(&s.tr("搜索作品"), move || {
            if let Some(c) = target.upgrade() {
                open_site_search(&c);
            }
        });
        let feeds = rows(&list.manifest["feeds"]);
        if feeds.len() > 1 {
            let labels: Vec<_> = feeds.iter().map(|f| list.option_label(&string(f, "label"))).collect();
            let choices =
                gtk::DropDown::from_strings(&labels.iter().map(String::as_str).collect::<Vec<_>>());
            choices.set_enable_search(feeds.len() > 8);
            choices.update_property(&[gtk::accessible::Property::Label(&s.tr("目录"))]);
            let selected = feeds
                .iter()
                .position(|f| f["key"] == list.feed.borrow().as_str());
            choices.set_selected(selected.map_or(gtk::INVALID_LIST_POSITION, |i| i as u32));
            let c = list.clone();
            let field = search.clone();
            let action = search_works.clone();
            choices.connect_selected_notify(move |v| {
                if let Some(feed) = rows(&c.manifest["feeds"]).get(v.selected() as usize) {
                    *c.feed.borrow_mut() = string(feed, "key");
                    c.query.borrow_mut().clear();
                    field.set_text("");
                    let directory = filters::directory(&c).is_some_and(|d| d.first);
                    field.set_visible(!directory);
                    action.set_visible(directory);
                    c.enter_feed();
                }
            });
            work_tools.append(&choices);
        }
        p.body.append(&toolbar);
        if can_search {
            let directory = filters::directory(&list).is_some_and(|d| d.first);
            search.set_visible(!directory);
            search_works.set_visible(directory);
            bind_site_search(&list, &search);
            work_tools.append(&search);
            work_tools.append(&search_works);
        } else {
            bind_directory_focus(&list, &p);
        }
        let actions = column(2);
        let (s1, m) = (s.clone(), list.manifest.clone());
        actions.append(&button(&s.tr("站点设置"), move || {
            super::site_settings::open(s1.clone(), m.clone())
        }));
        if list.manifest["account"].is_object() {
            let (s1, m) = (s.clone(), list.manifest.clone());
            actions.append(&button(&s.tr("站点账号"), move || {
                super::site_settings::account(s1.clone(), m.clone())
            }));
        }
        if let Some(url) = list.manifest["homepage"].as_str().filter(|s| !s.is_empty()) {
            let (s, p, k, url) = (
                s.clone(),
                p.clone(),
                string(&list.manifest, "key"),
                url.to_owned(),
            );
            let tr = s.tr("打开原站");
            actions.append(&button(&tr, move || {
                open_site(s.clone(), p.clone(), k.clone(), url.clone())
            }));
        }
        community::actions(&list, &actions);
        let more = more_menu(&actions, &s.tr("更多"));
        more.set_hexpand(!can_search);
        more.set_halign(gtk::Align::End);
        toolbar.append(&more);
        list.mount();
        if author_mode {
            authors::bind_search(&list, &p, &toolbar, &work_tools);
        }
        if !list.feed.borrow().is_empty() {
            list.enter_feed();
        }
    });
}

fn bind_site_search(list: &Rc<Catalog>, search: &gtk::SearchEntry) {
    search.set_hexpand(true);
    search.set_placeholder_text(Some(&list.shell.tr("在此站点搜索")));
    let c = list.clone();
    let pending = Scope::default();
    let request = pending.clone();
    search.connect_activate(move |v| {
        let next = v.text().trim().to_string();
        request.cancel();
        // 仅在提交时交给当前站点解析所属域名的链接，不把地址转发至其他源。
        if !c.can_resolve_link(&next) {
            c.submit_keyword(next);
            return;
        }
        let catalog = c.clone();
        let field = v.downgrade();
        read_scoped(
            c.shell.clone(),
            request.clone(),
            string(&c.manifest, "key"),
            BrowseMethod::ResolveContentLink,
            json!([next]),
            true,
            move |result| {
                if !field.upgrade().is_some_and(|entry| entry.is_mapped()) {
                    return;
                }
                match result {
                    Ok(target) if target["type"] == "work" => {
                        let id = string(&target, "id");
                        if id.is_empty() || id.len() > 8192 {
                            catalog.shell.toast(&catalog.shell.tr("站点返回了无效结果"));
                            return;
                        }
                        let item = json!({"id":id,"title":catalog.shell.tr("作品详情")});
                        detail(catalog.shell.clone(), catalog.manifest.clone(), item);
                    }
                    Ok(target) if target["type"] == "search" && authors::enabled(&catalog.manifest) => {
                        authors::open(catalog.shell.clone(), catalog.manifest.clone(), string(&target, "url"));
                    }
                    Ok(_) => catalog.submit_keyword(next),
                    Err(message) => catalog.shell.toast(&catalog.shell.tr(message)),
                }
            },
        );
    });
    let c = list.clone();
    search.connect_changed(move |v| {
        pending.cancel();
        if v.text().trim().is_empty() && !c.query.borrow().is_empty() {
            c.query.borrow_mut().clear();
            c.enter_feed();
        }
    });
    let field = search.clone();
    let current = Rc::downgrade(list);
    list.page.set_search_focus(move || {
        if field.is_visible() {
            field.grab_focus();
        } else if let Some(c) = current.upgrade() {
            focus_directory(&c);
        }
    });
    if list.manifest["capabilities"]["searchSuggestions"] == true {
        suggestions::attach(
            &list.shell,
            &list.page.body,
            search,
            Some(string(&list.manifest, "key")),
        );
    }
}

fn bind_directory_focus(c: &Rc<Catalog>, page: &Page) {
    let current = Rc::downgrade(c);
    page.set_search_focus(move || {
        if let Some(c) = current.upgrade() {
            focus_directory(&c);
        }
    });
}

fn focus_directory(c: &Rc<Catalog>) {
    if let Some(field) = c.lookup.upgrade().filter(|entry| entry.is_mapped()) {
        field.grab_focus();
    } else if c.manifest["capabilities"]["search"] == true {
        open_site_search(c);
    }
}

// A directory lookup never submits a query to a source. Use a separate page
// for work search so that Back returns to the same choices and scroll position.
fn open_site_search(c: &Rc<Catalog>) {
    let page = c.shell.page(&string(&c.manifest, "name"), false);
    let search = gtk::SearchEntry::new();
    let list = Catalog::new(
        c.shell.clone(),
        page.clone(),
        c.manifest.clone(),
        String::new(),
        false,
    );
    list.layout_override.set(c.layout_override.get());
    list.set_layout(
        c.layout_override
            .get()
            .unwrap_or_else(|| list_layout(&c.manifest)),
    );
    page.body.append(&search);
    bind_site_search(&list, &search);
    list.mount();
    list.enter_feed();
    search.grab_focus();
}

pub(super) fn manifest(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    ready: impl FnOnce(Rc<Shell>, Page, Value) + 'static,
) {
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| parse(&service.source_manifest(source, r).map_err(source_error)?),
        move |m| {
            clear(&page.body);
            match m {
                Ok(m) => ready(shell, page, m),
                Err(e) => page.body.append(&label(&shell.tr(e))),
            }
        },
    );
}

fn open_site(shell: Rc<Shell>, page: Page, source: String, url: String) {
    let (service, site, address) = (shell.app.service.clone(), source.clone(), url.clone());
    page.scope.clone().run(
        move |r| {
            service
                .site_document(site, address, false, r)
                .map_err(source_error)
        },
        move |result| match result {
            Ok(session) => crate::browser::open_site(
                &shell.window,
                &shell.app.browser,
                &source,
                session,
                &url,
                false,
                &shell.tr("完成"),
                |_| {},
            ),
            Err(e) => page.body.append(&label(&shell.tr(e))),
        },
    );
}

// The core retains the original authorized read and decides whether it may be
// repeated. Closing a verification window never runs the read again.
pub(super) fn read(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    method: BrowseMethod,
    args: Value,
    done: impl FnOnce(UiResult<Value>) + 'static,
) {
    read_mode(shell, page, source, method, args, true, done);
}

pub(super) fn read_mode(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    method: BrowseMethod,
    args: Value,
    interactive: bool,
    done: impl FnOnce(UiResult<Value>) + 'static,
) {
    read_scoped(shell, page.scope, source, method, args, interactive, done);
}

fn read_scoped(
    shell: Rc<Shell>,
    scope: Scope,
    source: String,
    method: BrowseMethod,
    args: Value,
    interactive: bool,
    done: impl FnOnce(UiResult<Value>) + 'static,
) {
    let (service, site) = (shell.app.service.clone(), source.clone());
    let token = scope.token();
    scope.clone().run(
        move |r| {
            let manifest = parse(
                &service
                    .source_manifest(site.clone(), r.clone())
                    .map_err(source_error)?,
            )?;
            if manifest["account"]["required"] == true
                || manifest["account"]["managedAccount"] == true
            {
                if !service
                    .site_account(site.clone(), r.clone())
                    .map_err(source_error)?
                    .logged_in
                {
                    return Err("需要登录");
                }
            }
            service
                .browse(site, method, args.to_string(), r)
                .map_err(source_error)
        },
        move |result| {
            let reply = match result {
                Ok(reply) => reply,
                Err(e) => {
                    done(Err(e));
                    return;
                }
            };
            if let Some(payload) = reply.content {
                done(parse(&payload));
                return;
            }
            let Some(manual) = reply
                .confirmation
                .filter(|m| interactive && m.can_read_again())
            else {
                done(Err("站点验证暂未完成"));
                return;
            };
            let intent = manual.clone();
            scope.clone().run(
                move |r| intent.session(r).map_err(source_error),
                move |result| {
                    let session = match result {
                        Ok(s) => s,
                        Err(e) => {
                            done(Err(e));
                            return;
                        }
                    };
                    let done = RefCell::new(Some(done));
                    crate::browser::open_site(
                        &shell.window,
                        &shell.app.browser,
                        &source,
                        session,
                        &manual.url(),
                        false,
                        &shell.tr("完成"),
                        move |ok| {
                            let Some(callback) = done.borrow_mut().take() else {
                                return;
                            };
                            if !scope.current(&token) {
                                return;
                            }
                            if !ok {
                                callback(Err("站点验证暂未完成"));
                                return;
                            }
                            let intent = manual.clone();
                            scope.run(
                                move |r| parse(&intent.read_again(r).map_err(source_error)?),
                                callback,
                            );
                        },
                    );
                },
            );
        },
    );
}

#[derive(Clone, Default, PartialEq)]
struct LocalFilters {
    show_blocked: bool,
    hide_previews: bool,
    form: String,
    language: String,
}

struct Catalog {
    list_layout: Cell<bool>,
    layout_override: Cell<Option<bool>>,
    layout_button: gtk::Button,
    filters: RefCell<LocalFilters>,
    controls: gtk::Box,
    filter_button: gtk::Button,
    directory_button: gtk::Button,
    album_button: glib::WeakRef<gtk::Button>,
    option_copy: park_domain::LocalizedCopy,
    lookup: glib::WeakRef<gtk::SearchEntry>,
    context: gtk::Label,
    empty_hint: gtk::Box,
    loaded: RefCell<Vec<(Vec<Value>, Option<Value>)>>,
    explicit_search: bool,
    loading_page: Cell<Option<usize>>,
    displayed: RefCell<Value>,
    next: Cell<Option<usize>>,
    empty: Cell<u8>,
    seen: RefCell<HashSet<String>>,
    footer: gtk::Box,
    size: Cell<Option<(i32, i32)>>,
    grid: RefCell<Option<gtk::FlowBox>>,
    clips: ShortList,
    shell: Rc<Shell>,
    page: Page,
    manifest: Rc<Value>,
    // 有值时由插件的作者栏目地址决定请求，不叠加站内搜索或推荐筛选。
    author_link: RefCell<Option<String>>,
    feed: RefCell<String>,
    query: RefCell<String>,
    options: RefCell<Value>,
    preset: RefCell<Value>,
    common: RefCell<Value>,
    jump: Cell<Option<usize>>,
    jump_cursors: RefCell<Vec<Value>>,
    cursors: RefCell<Vec<Value>>,
    out: gtk::Box,
}

impl Catalog {
    fn new(
        shell: Rc<Shell>,
        page: Page,
        m: Rc<Value>,
        feed: String,
        explicit_search: bool,
    ) -> Rc<Self> {
        Rc::new(Self {
            option_copy: park_domain::LocalizedCopy::new(&shell.app.locale(), m["i18n"].clone()),
            shell,
            page,
            list_layout: Cell::new(list_layout(&m)),
            layout_override: Cell::new(None),
            layout_button: gtk::Button::new(),
            manifest: m,
            author_link: RefCell::default(),
            feed: RefCell::new(feed),
            filters: Default::default(),
            controls: row(6),
            filter_button: gtk::Button::new(),
            directory_button: gtk::Button::new(),
            album_button: glib::WeakRef::new(),
            lookup: glib::WeakRef::new(),
            context: dim_label(""),
            empty_hint: column(6),
            loaded: Default::default(),
            explicit_search,
            loading_page: Cell::new(None),
            displayed: RefCell::new(Value::Null),
            footer: column(6),
            next: Cell::new(None),
            empty: Cell::new(0),
            seen: RefCell::new(HashSet::new()),
            size: Cell::new(None),
            grid: RefCell::new(None),
            clips: Default::default(),
            preset: RefCell::new(Value::Null),
            common: RefCell::new(json!({})),
            query: RefCell::new(String::new()),
            options: RefCell::new(json!({})),
            jump: Cell::new(None),
            jump_cursors: RefCell::default(),
            cursors: RefCell::new(vec![Value::Null]),
            out: column(6),
        })
    }

    fn searching(&self) -> bool {
        self.explicit_search || !self.query.borrow().is_empty()
    }

    // 静态筛选词优先采用插件翻译，动态内容保留原文。
    fn option_label(&self, key: &str) -> String {
        self.option_copy.text(key, &Default::default())
    }

    fn submit_keyword(self: &Rc<Self>, next: String) {
        if next != *self.query.borrow() {
            *self.query.borrow_mut() = next;
            self.enter_feed();
        } else if !next.is_empty() {
            self.reload();
        }
    }

    fn can_resolve_link(&self, input: &str) -> bool {
        self.manifest["capabilities"]["resolveContentLink"] == true
            && authors::data::site_url(&self.manifest, input)
    }

    fn channel(&self) -> &Value {
        if self.searching() {
            return &Value::Null;
        }
        rows(&self.manifest["feeds"])
            .iter()
            .find(|feed| feed["key"] == self.feed.borrow().as_str())
            .unwrap_or(&Value::Null)
    }

    fn fields(&self) -> &[Value] {
        if self.searching() {
            rows(&self.manifest["searchFilters"])
        } else {
            rows(&self.channel()["options"])
        }
    }

    fn update_controls(&self) {
        self.controls.set_visible(true);
        let directory = filters::directory(self);
        self.directory_button.set_visible(directory.is_some());
        if let Some(d) = &directory {
            self.directory_button.set_label(&self.shell.tr(&d.label));
        }
        let f = self.filters.borrow();
        let remote = self.options.borrow();
        if let Some(album) = self.album_button.upgrade() {
            let disabled = self.fields().iter().any(|field| {
                let value = remote.get(string(field, "key")).unwrap_or(&field["default"]);
                rows(&field["values"]).iter().any(|choice| {
                    choice["albumAvailable"] == false && choice["value"] == *value
                })
            });
            album.set_visible(self.channel()["albumAvailable"] != false && !disabled);
        }
        let count = usize::from(f.show_blocked)
            + usize::from(f.hide_previews)
            + usize::from(!f.form.is_empty())
            + usize::from(!f.language.is_empty())
            + self
                .fields()
                .iter()
                .filter(|opt| {
                    let key = string(opt, "key");
                    !directory.as_ref().is_some_and(|d| d.keys.contains(&key))
                        && remote.get(&key).is_some_and(|value| {
                            value != &opt["default"]
                                && !value.is_null()
                                && value != ""
                                && value.as_array().is_none_or(|v| !v.is_empty())
                        })
                })
                .count()
            + self
                .common
                .borrow()
                .as_object()
                .map_or(0, |common| common.len());
        let mut caption = self.shell.tr("筛选");
        if count > 0 {
            caption.push_str(&format!(" · {count}"));
        }
        self.filter_button.set_label(&caption);
        self.context
            .set_visible(self.searching() && !self.query.borrow().is_empty());
        if self.searching() {
            self.context.set_text(&format!(
                "{} · {}",
                self.shell.tr("搜索"),
                self.query.borrow()
            ));
        }
    }

    fn no_matches(self: &Rc<Self>) {
        clear(&self.empty_hint);
        if self.grid.borrow().is_some() || self.loaded.borrow().is_empty() {
            return;
        }
        let filtered = self
            .loaded
            .borrow()
            .iter()
            .any(|(items, _)| !items.is_empty());
        self.empty_hint.append(&label(&self.shell.tr(if filtered {
            "已加载的作品中没有符合条件的结果。"
        } else {
            "暂无内容"
        })));
        let f = self.filters.borrow();
        if filtered && (f.hide_previews || !f.form.is_empty() || !f.language.is_empty()) {
            let weak = Rc::downgrade(self);
            let caption = format!(
                "{} · {}",
                self.shell.tr("清除筛选"),
                self.shell.tr("当前结果")
            );
            self.empty_hint.append(&button(&caption, move || {
                if let Some(c) = weak.upgrade() {
                    let show_blocked = c.filters.borrow().show_blocked;
                    c.filters.replace(LocalFilters {
                        show_blocked,
                        ..Default::default()
                    });
                    c.update_controls();
                    c.refilter();
                }
            }));
        }
    }

    fn set_layout(&self, list: bool) {
        self.list_layout.set(list);
        self.layout_button.set_icon_name(if list {
            "view-grid-symbolic"
        } else {
            "view-list-symbolic"
        });
        self.layout_button
            .set_tooltip_text(Some(&self.shell.tr(if list {
                "切换为网格"
            } else {
                "切换为列表"
            })));
    }

    fn append_matches(self: &Rc<Self>, mut items: Vec<Value>, continuation: Option<Value>) -> bool {
        let c = self;
        let source = string(&c.manifest, "key");
        let f = self.filters.borrow();
        items.retain(|item| {
            let media = rows(&item["media"]);
            let preview = item["previewOnly"] == true
                || (!media.is_empty() && media.iter().all(|m| m["previewOnly"] == true));
            let matches = |key: &str, want: &str, allowed: &[&str]| {
                want.is_empty()
                    || want == "all"
                    || want
                        == item[key]
                            .as_str()
                            .filter(|value| allowed.contains(value))
                            .unwrap_or("unknown")
            };
            (f.show_blocked || !blocked(&c.shell, &source, item))
                && !(f.hide_previews && preview)
                && matches(
                    "voiceMediaForm",
                    &f.form,
                    &["audioOnly", "videoOnly", "mixed"],
                )
                && matches(
                    "voiceLanguageStatus",
                    &f.language,
                    &["chineseSpoken", "chineseSubtitled", "foreignOriginal"],
                )
        });
        if items.is_empty() {
            return false;
        }
        if c.layout_override.get().is_none() && c.grid.borrow().is_none() {
            c.set_layout(
                list_layout(&c.manifest) || items.iter().all(|item| item["mediaKind"] == "novel"),
            );
        }
        let list = c.list_layout.get();
        let (w, h) = c
            .size
            .get()
            .unwrap_or_else(|| card_dimensions(&c.manifest, &items));
        c.size.set(Some((w, h)));
        let clips = is_short_list(&c.manifest).then(|| {
            let mut feed = c.clips.borrow_mut();
            if c.grid.borrow().is_none() { feed.0.clear(); }
            feed.0.extend_from_slice(&items);
            feed.1 = continuation.clone();
            &c.clips
        });
        let grid = c
            .grid
            .borrow_mut()
            .get_or_insert_with(|| {
                short_video_button(&c.shell, &c.out, &c.manifest, &items, continuation, clips);
                let grid = card_grid(&c.shell.app, list);
                c.out.append(&grid);
                grid
            })
            .clone();
        let covers = Covers::default();
        for item in items {
            grid.insert(
                &browse_card(&c.shell, &c.manifest, &item, w, h, list, &covers, clips),
                -1,
            );
        }
        load_source_covers(
            &c.shell.app,
            &c.page.scope,
            source,
            covers,
            Default::default(),
        );

        true
    }
    fn refilter(self: &Rc<Self>) {
        self.grid.take();
        clear(&self.out);
        self.size.set(None);
        for (items, next) in self.loaded.borrow().iter() {
            self.append_matches(items.clone(), next.clone());
        }
        self.no_matches();
    }

    fn mount(self: &Rc<Self>) {
        let bar = &self.controls;
        self.page.body.append(&self.context);
        let c = Rc::downgrade(self);
        self.filter_button.connect_clicked(move |_| {
            if let Some(c) = c.upgrade() {
                filters::open(c);
            }
        });
        let c = self.clone();
        self.page.set_refresh(move || {
            if c.controls.is_visible() {
                c.reload();
            } else {
                c.enter_feed();
            }
        });
        bar.append(&self.filter_button);
        let c = Rc::downgrade(self);
        self.directory_button.connect_clicked(move |_| {
            let Some(c) = c.upgrade() else { return };
            if let Some(d) = filters::directory(&c) {
                let page = c.shell.page(&c.shell.tr(&d.label), false);
                bind_directory_focus(&c, &page);
                filters::show_directory(c, &page.body, d, false);
            }
        });
        bar.append(&self.directory_button);
        let toggle = &self.layout_button;
        self.set_layout(self.list_layout.get());
        let owner = Rc::downgrade(self);
        toggle.connect_clicked(move |_| {
            let Some(c) = owner.upgrade() else { return };
            let anchor = c.grid.borrow().as_ref().and_then(|grid| {
                let mut child = grid.first_child();
                let mut i = 0;
                while let Some(card) = child {
                    if let Some(rect) = card.compute_bounds(&c.page.scroll) {
                        if rect.y() + rect.height() > 0. {
                            return Some((i, rect.y()));
                        }
                    }
                    child = card.next_sibling();
                    i += 1;
                }
                None
            });
            let list = !c.list_layout.get();
            c.layout_override.set(Some(list));
            c.set_layout(list);
            if c.loaded.borrow().is_empty() {
                return;
            }
            c.refilter();
            if let Some((position, offset)) = anchor {
                let card = c
                    .grid
                    .borrow()
                    .as_ref()
                    .and_then(|grid| grid.child_at_index(position));
                if let Some(card) = card {
                    c.page.scroll.add_tick_callback(move |view, _| {
                        if card.parent().is_some() && card.height() == 0 && view.is_mapped() {
                            return glib::ControlFlow::Continue;
                        }
                        if let Some(rect) = card.compute_bounds(view) {
                            let adj = view.vadjustment();
                            adj.set_value(adj.value() + f64::from(rect.y() - offset));
                        }
                        glib::ControlFlow::Break
                    });
                }
            }
        });
        bar.append(toggle);
        let popup = gtk::Popover::new();
        let jump = gtk::MenuButton::builder()
            .label(self.shell.tr("跳转指定页"))
            .popover(&popup)
            .build();
        let number = gtk::Entry::builder()
            .width_chars(5)
            .max_length(9)
            .input_purpose(gtk::InputPurpose::Digits)
            .placeholder_text(self.shell.tr("页码"))
            .build();
        let weak = Rc::downgrade(self);
        let input = number.clone();
        let panel = popup.downgrade();
        let go = button(&self.shell.tr("确定"), move || {
            let Some(c) = weak.upgrade() else {
                return;
            };
            let Some(target) = input.text().trim().parse::<usize>().ok().filter(|v| *v > 0) else {
                input.grab_focus();
                return;
            };
            if c.displayed.borrow().is_null() || c.loading_page.get().is_some() {
                return;
            }
            if let Some(panel) = panel.upgrade() {
                panel.popdown();
            }
            // Stage a copy so cancelling a forward jump keeps the live cursor.
            let start = c.next.get().filter(|&n| n < target).unwrap_or(0);
            c.jump.set(Some(target));
            *c.jump_cursors.borrow_mut() = c.cursors.borrow()[..=start].to_vec();
            c.load(start);
        });
        number.update_property(&[gtk::accessible::Property::Label(&self.shell.tr("页码"))]);
        go.set_sensitive(false);
        let confirm = go.downgrade();
        number.connect_changed(move |entry| {
            if let Some(go) = confirm.upgrade() {
                go.set_sensitive(entry.text().trim().parse::<usize>().is_ok_and(|n| n > 0));
            }
        });
        let confirm = go.downgrade();
        number.connect_activate(move |_| {
            if let Some(go) = confirm.upgrade().filter(|button| button.is_sensitive()) {
                go.emit_clicked();
            }
        });
        let content = row(8);
        content.append(&number);
        content.append(&go);
        popup.set_child(Some(&content));
        popup.connect_show(move |_| {
            number.grab_focus();
            number.select_region(0, -1);
        });
        bar.append(&jump);
        self.page.body.append(bar);
        self.page.body.append(&self.out);
        self.page.body.append(&self.empty_hint);
        self.resume_on_map();
        self.update_controls();
    }

    fn enter_feed(self: &Rc<Self>) {
        self.jump.set(None);
        *self.displayed.borrow_mut() = Value::Null;
        self.page.scope.cancel();
        self.loaded.borrow_mut().clear();
        self.next.set(None);
        self.loading_page.set(None);
        clear(&self.footer);
        clear(&self.out);
        clear(&self.empty_hint);
        self.grid.take();
        self.context.set_visible(false);
        self.controls.set_visible(false);
        if !self.searching() && self.feed.borrow().is_empty() {
            return;
        }
        if self.shell.app.data_saving()
            && !self.searching()
            && !filters::directory(self).is_some_and(|d| d.first)
        {
            let c = self.clone();
            self.footer
                .append(&button(&self.shell.tr("加载更多"), move || {
                    filters::restore(c.clone())
                }));
        } else {
            filters::restore(self.clone());
        }
    }
    fn resume_on_map(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        self.shell.window.connect_is_active_notify(move |_| {
            if let Some(c) = weak.upgrade() {
                c.check_next();
            }
        });
        self.page.body.append(&self.footer);
        let weak = Rc::downgrade(self);
        self.page.attach_auto_paginate(move || {
            if let Some(c) = weak.upgrade() {
                c.check_next();
            }
        });
    }
    fn check_next(self: &Rc<Self>) {
        if self.shell.app.data_saving()
            || !self.shell.window.is_active()
            || !self.page.scroll.is_mapped()
            || !self.page.body.is_mapped()
            || self.jump.get().is_some()
            || self.loading_page.get().is_some()
            || *self.filters.borrow() != LocalFilters::default()
            || self.empty.get() >= 4
        {
            return;
        }
        let a = self.page.scroll.vadjustment();
        if a.page_size() > 0.
            && a.value() + a.page_size() >= a.upper() - self.footer.height() as f64
        {
            if let Some(index) = self.next.get() {
                self.load(index);
            }
        }
    }
    fn reload(self: &Rc<Self>) {
        self.jump.set(None);
        *self.cursors.borrow_mut() = vec![Value::Null];
        if self.author_link.borrow().is_none() && self.displayed.borrow().is_null() {
            filters::load_restored(self.clone());
        } else {
            self.load(0);
        }
    }
    fn add_cancel_jump(self: &Rc<Self>) {
        if self.jump.get().is_none() {
            return;
        }
        let weak = Rc::downgrade(self);
        self.footer.append(&button(&self.shell.tr("取消"), move || {
            if let Some(c) = weak.upgrade() {
                c.page.scope.cancel();
                c.loading_page.set(None);
                c.jump.set(None);
                c.jump_cursors.borrow_mut().clear();
                clear(&c.footer);
                if let Some(index) = c.next.get() {
                    c.add_next(index);
                }
            }
        }));
    }
    fn add_next(self: &Rc<Self>, index: usize) {
        // 普通站点浏览使用滚动触发器。省流量、局部筛选等禁用自动分页时保留手动入口。
        if !self.shell.app.data_saving() && *self.filters.borrow() == LocalFilters::default() {
            inline_loading(&self.footer, &self.shell.app);
            return;
        }
        let next = self.clone();
        self.footer
            .append(&button(&self.shell.tr("加载更多"), move || {
                next.empty.set(0);
                next.load(index);
            }));
    }
    fn load(self: &Rc<Self>, index: usize) {
        self.loading_page.set(Some(index));
        if self.jump.get().is_none() {
            self.next.set(None);
        }
        if index == 0 {
            self.page.scope.cancel();
        }
        if self.loaded.borrow().is_empty() {
            loading(&self.footer, &self.shell.app);
        } else {
            inline_loading(&self.footer, &self.shell.app);
        }
        self.add_cancel_jump();
        let query = self.query.borrow().clone();
        let key = string(&self.manifest, "key");
        let c = self.clone();
        let cursor = if self.jump.get().is_some() {
            self.jump_cursors.borrow()[index].clone()
        } else {
            self.cursors.borrow()[index].clone()
        };
        let (method, args) = if let Some(url) = self.author_link.borrow().as_deref() {
            (
                BrowseMethod::SearchLink,
                json!([url, {"page":index+1,"cursor":cursor}]),
            )
        } else if query.is_empty() && !self.explicit_search {
            (
                BrowseMethod::Feed,
                json!([*self.feed.borrow(),{"page":index+1,"cursor":cursor,"options":*self.options.borrow(),"common":*self.common.borrow()}]),
            )
        } else {
            (
                BrowseMethod::Search,
                json!([{"page":index+1,"cursor":cursor,"keyword":query,"filters":*self.options.borrow(),"common":*self.common.borrow()}]),
            )
        };
        let same = self.displayed.borrow().eq(&args);
        if index == 0 && !same && self.jump.get().is_none() {
            self.loaded.borrow_mut().clear();
            self.grid.take();
            clear(&self.empty_hint);
            clear(&self.out);
        }
        let next_args = args.clone();
        let short_method = match method {
            BrowseMethod::Feed => "feed",
            BrowseMethod::SearchLink => "searchLink",
            _ => "search",
        };
        read(
            self.shell.clone(),
            self.page.clone(),
            key,
            method,
            args,
            move |result| {
                c.loading_page.set(None);
                let data = match result {
                    Ok(data) => data,
                    Err(e) => {
                        if matches!(
                            e,
                            "需要登录" | "访问受限，请在原站检查权限" | "站点验证暂未完成"
                        ) {
                            clear(&c.out);
                            c.grid.take();
                            c.seen.borrow_mut().clear();
                            c.loaded.borrow_mut().clear();
                            c.next.set(None);
                        }
                        let retry = c.clone();
                        failure(&c.footer, &c.shell.app, e, move || retry.load(index));
                        c.add_cancel_jump();
                        return;
                    }
                };
                if let Some(target) = c.jump.get().filter(|_| data["hasNext"] == true) {
                    let cursor = data["cursor"].clone();
                    if !cursor.is_null() && c.jump_cursors.borrow()[..=index].contains(&cursor) {
                        let retry = c.clone();
                        failure(
                            &c.footer,
                            &c.shell.app,
                            "分页链接重复，请重试重新加载。",
                            move || {
                                *retry.jump_cursors.borrow_mut() = vec![Value::Null];
                                retry.load(0);
                            },
                        );
                        c.add_cancel_jump();
                        return;
                    }
                    if index + 1 < target {
                        c.jump_cursors.borrow_mut().truncate(index + 1);
                        c.jump_cursors.borrow_mut().push(cursor);
                        c.load(index + 1);
                        return;
                    }
                }
                let jumped = c.jump.take().is_some();
                if jumped {
                    *c.cursors.borrow_mut() = c.jump_cursors.take();
                    c.next.set(None);
                }
                if index == 0 || jumped {
                    c.loaded.borrow_mut().clear();
                    *c.displayed.borrow_mut() = next_args.clone();
                    c.seen.borrow_mut().clear();
                    c.empty.set(0);
                    c.size.set(None);
                    c.grid.take();
                    clear(&c.out);
                    if !same || jumped {
                        c.page.scroll.vadjustment().set_value(0.);
                    }
                }
                clear(&c.footer);
                let next_cursor = data["cursor"].clone();
                let has_next = data["hasNext"] == true
                    && (next_cursor.is_null()
                        || !c.cursors.borrow()[..=index].contains(&next_cursor));
                if data["hasNext"] == true && !has_next {
                    let retry = c.clone();
                    failure(
                        &c.footer,
                        &c.shell.app,
                        "分页链接重复，请重试重新加载。",
                        move || retry.reload(),
                    );
                }
                if has_next {
                    c.cursors.borrow_mut().truncate(index + 1);
                    c.cursors.borrow_mut().push(next_cursor);
                    c.next.set(Some(index + 1));
                    c.add_next(index + 1);
                }
                let mut items = rows(&data["items"]).to_vec();
                items.extend(
                    rows(&data["sections"])
                        .iter()
                        .flat_map(|v| rows(&v["items"]).iter().cloned()),
                );
                let continuation = has_next.then(
                    || json!({"method":short_method,"args":next_args,"cursor":data["cursor"]}),
                );
                items.retain(|item| {
                    let id = string(item, "id");
                    !id.is_empty() && c.seen.borrow_mut().insert(id)
                });
                c.loaded
                    .borrow_mut()
                    .push((items.clone(), continuation.clone()));
                if !c.append_matches(items, continuation) {
                    c.empty.set(c.empty.get().saturating_add(1));
                    if !has_next
                        || *c.filters.borrow() != LocalFilters::default()
                        || c.empty.get() >= 4
                    {
                        c.no_matches();
                    }
                } else {
                    c.empty.set(0);
                    clear(&c.empty_hint);
                }
                c.out.clone().add_tick_callback(move |_, _| {
                    c.check_next();
                    glib::ControlFlow::Break
                });
            },
        );
    }
}

pub(super) fn blocked(shell: &Shell, source: &str, item: &Value) -> bool {
    crate::media::is_blocked(&shell.app, source, item)
}

fn short_video_button(
    shell: &Rc<Shell>,
    out: &gtk::Box,
    manifest: &Value,
    entries: &[Value],
    next: Option<Value>,
    queue: Option<&ShortList>,
) {
    if !entries.is_empty()
        && (manifest["category"] == "shortvideo" || manifest["postShortVideos"] == true)
    {
        let s = shell.clone();
        let site = string(manifest, "key");
        let videos = queue.cloned().unwrap_or_else(|| Rc::new(RefCell::new((entries.to_vec(), next))));
        let shorts = button(&shell.tr("短视频模式"), move || {
            let (items, next) = &*videos.borrow();
            crate::media::paged_short_videos(
                &s.window, s.app.clone(), site.clone(), Rc::new(items.clone()), next.clone(), None,
            )
        });
        shorts.set_halign(gtk::Align::Start);
        shorts.add_css_class("suggested-action");
        out.append(&shorts);
    }
}

fn list_layout(m: &Value) -> bool {
    match m["browseLayout"].as_str() {
        Some("grid") => false,
        Some("list") => true,
        _ => m["type"] == "novel" || m["type"] == "article",
    }
}
fn card_grid(app: &App, list: bool) -> gtk::FlowBox {
    gtk::FlowBox::builder()
        .homogeneous(true)
        .selection_mode(gtk::SelectionMode::None)
        .column_spacing(8)
        .row_spacing(10)
        .min_children_per_line(1)
        .max_children_per_line(if list { 1 } else { grid_columns(app, 16) })
        .build()
}
pub(super) fn card_dimensions(m: &Value, items: &[Value]) -> (i32, i32) {
    let mut ratios: Vec<_> = items
        .iter()
        .filter_map(|v| v["coverAspect"].as_f64())
        .filter(|a| a.is_finite() && *a > 0.)
        .collect();
    ratios.sort_by(f64::total_cmp);
    let fallback = match m["type"].as_str() {
        Some("video" | "article") => 16. / 9.,
        Some("voice" | "game") => 1.,
        _ => 0.7,
    };
    let aspect = if m["type"] == "novel" {
        0.7
    } else {
        ratios
            .get(ratios.len() / 2)
            .copied()
            .unwrap_or(fallback)
            .clamp(0.5, 1.9)
    };
    let w = if aspect > 1. { 240 } else { 156 };
    (w, (w as f64 / aspect).round() as i32)
}
// A mapped GTK child may still be outside a scrolled viewport.
pub(super) fn translate_visible(shell: &Rc<Shell>, label: &gtk::Label) {
    if !shell.app.pref_bool("autoTranslateContent") {
        return;
    }
    let original = label.text().to_string();
    if !original.chars().any(char::is_alphabetic) || url::Url::parse(&original).is_ok() {
        return;
    }
    let scope = Scope::default();
    let cancel = scope.clone();
    label.connect_unmap(move |_| cancel.cancel());
    let weak_shell = Rc::downgrade(shell);
    label.connect_map(move |label| {
        let (weak, shell, scope, token, original) = (
            label.downgrade(),
            weak_shell.clone(),
            scope.clone(),
            scope.token(),
            original.clone(),
        );
        glib::timeout_add_local(std::time::Duration::from_millis(250), move || {
            let (Some(label), Some(shell)) = (weak.upgrade(), shell.upgrade()) else {
                return glib::ControlFlow::Break;
            };
            if !scope.current(&token)
                || label.text().as_str() != original
                || !shell.app.pref_bool("autoTranslateContent")
            {
                return glib::ControlFlow::Break;
            }
            if !shell.window.is_active() || label.width() <= 0 {
                return glib::ControlFlow::Continue;
            }
            let mut parent = label.parent();
            while let Some(view) = parent {
                if view.is::<gtk::ScrolledWindow>()
                    && !label.compute_bounds(&view).is_some_and(|r| {
                        r.y() < view.height() as f32
                            && r.y() + r.height() > 0.
                            && r.x() < view.width() as f32
                            && r.x() + r.width() > 0.
                    })
                {
                    return glib::ControlFlow::Continue;
                }
                parent = view.parent();
            }
            let target = match shell.app.locale().as_str() {
                "zh-Hans" => "zh-CN",
                "zh-Hant" => "zh-TW",
                other => other,
            }
            .to_owned();
            let (service, text) = (shell.app.service.clone(), original.clone());
            let weak = weak.clone();
            scope.run(
                move |r| {
                    service
                        .translate_text(text, target, r)
                        .map_err(source_error)
                },
                move |result| {
                    if let (Some(label), Ok(text)) = (weak.upgrade(), result) {
                        if !text.trim().is_empty() {
                            label.set_text(&text);
                        }
                    }
                },
            );
            glib::ControlFlow::Break
        });
    });
}

pub(super) fn build_work_card(
    shell: &Rc<Shell>,
    manifest: &Rc<Value>,
    item: &Value,
    w: i32,
    h: i32,
    list: bool,
    covers: &Covers,
) -> gtk::Button {
    browse_card(shell, manifest, item, w, h, list, covers, None)
}

type ShortList = Rc<RefCell<(Vec<Value>, Option<Value>)>>;

fn is_short_list(manifest: &Value) -> bool {
    manifest["category"] == "shortvideo" && manifest["capabilities"]["videos"] == true
}

#[allow(clippy::too_many_arguments)]
fn browse_card(
    shell: &Rc<Shell>, manifest: &Rc<Value>, item: &Value, w: i32, h: i32, list: bool,
    covers: &Covers, clips: Option<&ShortList>,
) -> gtk::Button {
    let (button, title, _) = card_with_action(shell, manifest, item, w, h, list, covers, clips);
    translate_visible(shell, &title);
    button
}

pub(super) struct CardFrame {
    frame: gtk::Widget,
    title: gtk::Label,
    meta: gtk::Label,
}

impl CardFrame {
    pub(super) fn resize(&self, (width, height): (i32, i32)) {
        self.frame.set_size_request(width, height);
        self.title.set_max_width_chars(width / 10);
        self.meta.set_max_width_chars(width / 10);
    }
}

pub(super) fn work_card_with_title(
    shell: &Rc<Shell>,
    manifest: &Rc<Value>,
    item: &Value,
    w: i32,
    h: i32,
    list: bool,
    covers: &Covers,
) -> (gtk::Button, gtk::Label, Option<CardFrame>) {
    card_with_action(shell, manifest, item, w, h, list, covers, None)
}

#[allow(clippy::too_many_arguments)]
fn card_with_action(
    shell: &Rc<Shell>, manifest: &Rc<Value>, item: &Value, w: i32, h: i32, list: bool,
    covers: &Covers, clips: Option<&ShortList>,
) -> (gtk::Button, gtk::Label, Option<CardFrame>) {
    let cover = string(item, "cover");
    let kind = item["mediaKind"]
        .as_str()
        .filter(|k| !k.is_empty())
        .or_else(|| manifest["type"].as_str())
        .unwrap_or_default();
    let voice = kind == "voice" || manifest["category"] == "asmr";
    let compact = voice && cover.is_empty() && !list;
    let book = !list
        && cover.is_empty()
        && (kind == "novel" || manifest["category"] == "novel")
        && item["coverBlurred"] != true
        && !shell.app.pref_bool("blurCovers");
    let inner = if list || compact { row(10) } else { column(6) };
    let title = covers::text(
        &string(item, "title"),
        if book {
            4
        } else if kind == "game" {
            3
        } else {
            2
        },
    );
    let mut author = covers::author(item);
    if compact {
        if let Some(duration) = item["duration"].as_str().filter(|s| !s.is_empty()) {
            if !author.is_empty() {
                author.push_str(" · ");
            }
            author.push_str(duration);
        }
    }
    let meta = covers::text(&author, 2);
    meta.add_css_class("park-card-meta");
    title.add_css_class("park-card-title");
    title.set_max_width_chars(if list {
        72
    } else if compact {
        21
    } else {
        w / 10
    });
    meta.set_max_width_chars(if list {
        72
    } else if compact {
        21
    } else {
        w / 10
    });
    if !cover.is_empty() && !shell.app.data_saving() {
        let picture = gtk::Picture::new();
        if item["coverBlurred"] == true {
            picture.add_css_class("park-source-blurred");
        }
        picture.set_content_fit(gtk::ContentFit::Contain);
        picture.set_can_shrink(true);
        // The decoded image's natural size must not change the FlowBox column count.
        let frame = gtk::Overlay::new();
        frame.set_size_request(if list { 68 } else { w }, if list { 84 } else { h });
        frame.add_css_class("park-cover-frame");
        frame.set_overflow(gtk::Overflow::Hidden);
        frame.add_overlay(&picture);
        inner.append(&frame);
        covers.borrow_mut().push_back((picture, cover, None));
    } else if book {
        inner.append(&covers::jacket(
            &string(manifest, "key"),
            &string(item, "id"),
            w,
            h,
            &title,
            &meta,
        ));
    } else if compact {
        inner.append(&make_cover_placeholder(48, 48, "asmr", kind));
        inner.set_size_request(248, 76);
    } else if !list {
        inner.append(&make_cover_placeholder(
            w,
            h,
            &string(manifest, "category"),
            kind,
        ));
    }
    // Keep a handle to the frame so resizing a shelf never reloads its images.
    let frame = if list || compact {
        None
    } else {
        inner.first_child().map(|frame| CardFrame {
            frame,
            title: title.clone(),
            meta: meta.clone(),
        })
    };
    if !book && manifest["category"] != "live" {
        let copy = column(4);
        copy.set_valign(if compact || list {
            gtk::Align::Center
        } else {
            gtk::Align::Start
        });
        if !list && !compact {
            title.set_size_request(-1, 38);
            title.set_yalign(0.0);
        }
        copy.append(&title);
        if !author.is_empty() && (voice || matches!(kind, "game" | "novel")) {
            copy.append(&meta);
        }
        inner.append(&copy);
    }
    let b = gtk::Button::new();
    b.update_property(&[gtk::accessible::Property::Label(&string(item, "title"))]);
    b.add_css_class("park-card");
    b.set_child(Some(&inner));
    b.set_tooltip_text(item["title"].as_str());
    let (s, m, work) = (shell.clone(), manifest.clone(), item.clone());
    let open = Rc::new(move || detail(s.clone(), m.clone(), work.clone()));
    if let Some(clips) = clips {
        let (shell, feed, site, id) = (shell.clone(), clips.clone(), string(manifest, "key"), string(item, "id"));
        b.connect_clicked(move |_| {
            let (items, next) = &*feed.borrow();
            crate::media::paged_short_videos(&shell.window, shell.app.clone(), site.clone(),
                Rc::new(items.clone()), next.clone(), Some(&id));
        });
    } else {
        let action = open.clone();
        b.connect_clicked(move |_| action());
    }
    let weak = b.downgrade();
    attach_work_menu(
        &b,
        shell.clone(),
        string(manifest, "key"),
        item.clone(),
        open,
        Some(Rc::new(move |visible| {
            if let Some(card) = weak.upgrade() {
                if let Some(parent) = card.parent().and_downcast::<gtk::FlowBoxChild>() {
                    parent.set_visible(visible);
                }
                card.set_visible(visible);
            }
        })),
    );
    (b, title, frame)
}
pub(super) fn cards(
    shell: Rc<Shell>,
    page: &Page,
    out: &gtk::Box,
    manifest: Rc<Value>,
    items: Vec<Value>,
    next: Option<Value>,
) {
    let source = string(&manifest, "key");
    let entries = items
        .into_iter()
        .filter(|i| !string(i, "id").is_empty() && !blocked(&shell, &source, i))
        .collect::<Vec<_>>();
    if entries.is_empty() {
        out.append(&label(&shell.tr("暂无内容")));
        return;
    }
    let clips = is_short_list(&manifest).then(|| Rc::new(RefCell::new((entries.clone(), next.clone()))));
    short_video_button(&shell, out, &manifest, &entries, next, clips.as_ref());
    let list = list_layout(&manifest);
    let grid = card_grid(&shell.app, list);
    let (w, h) = card_dimensions(&manifest, &entries);
    let covers = Covers::default();
    for item in entries {
        grid.insert(
            &browse_card(&shell, &manifest, &item, w, h, list, &covers, clips.as_ref()),
            -1,
        );
    }
    out.append(&grid);
    load_source_covers(&shell.app, &page.scope, source, covers, Default::default());
}
pub(super) type Covers = Rc<RefCell<VecDeque<(gtk::Picture, String, Option<[u32; 4]>)>>>;
type Failed = Rc<RefCell<HashSet<String>>>;
pub(super) fn load_source_covers(
    app: &App,
    scope: &Scope,
    source: String,
    covers: Covers,
    failed: Failed,
) {
    if covers.borrow().is_empty() || app.data_saving() {
        return;
    }
    let blur = app.pref_bool("blurCovers");
    let (service, store, scope) = (app.service.clone(), app.store.clone(), scope.clone());
    scope.clone().run(
        move |r| {
            service
                .source_images(source, store, r)
                .map_err(source_error)
        },
        move |res| {
            if let Ok(images) = res {
                for _ in 0..3 {
                    next_cover_tracked(
                        scope.clone(),
                        images.clone(),
                        covers.clone(),
                        failed.clone(),
                        blur,
                    );
                }
            }
        },
    );
}
fn next_cover(scope: Scope, images: Arc<park_ffi::SourceImages>, covers: Covers) {
    next_cover_tracked(scope, images, covers, Default::default(), false);
}
pub(super) fn next_cover_tracked(
    scope: Scope,
    images: Arc<park_ffi::SourceImages>,
    covers: Covers,
    failed: Failed,
    blur: bool,
) {
    let Some((picture, address, region)) = covers.borrow_mut().pop_front() else {
        return;
    };
    let loader = images.clone();
    let key = address.clone();
    let obscure = blur || picture.has_css_class("park-source-blurred");
    scope.clone().run(
        move |r| {
            reader::Pixels::decode_cover(
                loader.load(address, r).map_err(source_error)?,
                true,
                region,
                obscure,
            )
        },
        move |result| {
            if let Ok(pixels) = result {
                picture.set_alternative_text(Some(&pixels.metadata));
                picture.set_paintable(Some(&pixels.texture()));
            } else {
                failed.borrow_mut().insert(key);
            }
            next_cover_tracked(scope, images, covers, failed, blur);
        },
    );
}

pub(super) fn stored(shell: Rc<Shell>, source: &str, id: &str) {
    let page = shell.page(&shell.tr("作品详情"), false);
    let source = source.to_owned();
    let id = id.to_owned();
    let (store, site, work) = (shell.app.store.clone(), source.clone(), id.clone());
    manifest(shell, page, source, move |s, p, m| {
        let p2 = p.clone();
        p.scope.run(
            move |_| {
                parse(
                    &store
                        .stored_work(site, work)
                        .map_err(|_| "加载失败")?
                        .ok_or("加载失败")?,
                )
            },
            move |result| match result {
                Ok(i) => load_detail(s, p2, DetailSite(Rc::new(m)), i),
                Err(e) => p2.body.append(&label(&s.tr(e))),
            },
        );
    });
}

// Home shelves carry a lightweight catalog entry. Only a resolved manifest may
// decide which reader, player, download and resource actions are available.
#[derive(Clone)]
struct DetailSite(Rc<Value>);

pub(super) fn detail(shell: Rc<Shell>, site: Rc<Value>, item: Value) {
    let source = string(&site, "key");
    let title = if blocked(&shell, &source, &item) {
        shell.tr("作品详情")
    } else {
        string(&item, "title")
    };
    let page = shell.page(&title, false);
    if site["capabilities"].is_object() {
        load_detail(shell, page, DetailSite(site), item);
    } else {
        manifest(shell, page, source, move |s, p, m| {
            load_detail(s, p, DetailSite(Rc::new(m)), item);
        });
    }
}

fn load_detail(shell: Rc<Shell>, page: Page, DetailSite(manifest): DetailSite, mut preview: Value) {
    loading(&page.body, &shell.app);
    let site = string(&manifest, "key");
    preview["source"] = json!(site);
    let args = json!([preview["id"], preview]);
    let method = if manifest["metadataOnly"] == true {
        BrowseMethod::MetadataDetail
    } else {
        BrowseMethod::Detail
    };
    read(
        shell.clone(),
        page.clone(),
        site.clone(),
        method,
        args,
        move |result| {
            let mut item = match result {
                Ok(item) => item,
                Err(e) => {
                    let target = page.clone();
                    failure(&page.body, &shell.app.clone(), e, move || {
                        load_detail(
                            shell.clone(),
                            target.clone(),
                            DetailSite(manifest.clone()),
                            preview.clone(),
                        )
                    });
                    return;
                }
            };
            if !item.is_object() || item["id"] != preview["id"] || string(&item, "title").is_empty()
            {
                clear(&page.body);
                page.body.append(&label(&shell.tr("站点返回了无效结果")));
                return;
            }
            if item["mediaKind"].is_null() {
                item["mediaKind"] = manifest["type"].clone();
            }
            if string(&item, "cover").is_empty() {
                item["cover"] = preview["cover"].clone();
            }
            if preview["coverBlurred"] == true {
                item["coverBlurred"] = json!(true);
            }
            item["contentDomain"] = manifest["category"].clone();
            prepare_detail(shell, page, manifest, item, false);
        },
    );
}

fn prepare_detail(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, item: Value, revealed: bool) {
    let site = string(&manifest, "key");
    if !revealed && blocked(&shell, &site, &item) {
        clear(&page.body);
        page.body.append(&label(&shell.tr("内容已屏蔽")));
        let body = page.body.clone();
        let caption = shell.tr("显示已屏蔽内容");
        body.append(&button(&caption, move || {
            prepare_detail(
                shell.clone(),
                page.clone(),
                manifest.clone(),
                item.clone(),
                true,
            );
        }));
        return;
    }
    loading(&page.body, &shell.app);
    let store = shell.app.store.clone();
    let locale = shell.app.locale();
    let summary = item.to_string();
    let id = string(&item, "id");
    let private = shell.app.incognito() || manifest["metadataOnly"] == true;
    page.scope.clone().run(
        move |_| {
            let favorite = if private {
                store.is_favorite(site.clone(), id.clone())
            } else {
                store.save_work_summary(site.clone(), summary, None)
            }
            .map_err(|_| "加载失败")?;
            Ok((
                favorite,
                store
                    .installed_dictionary(site.clone(), locale.clone())
                    .map_err(|_| ())
                    .and_then(|pack| {
                        pack.map(|bytes| {
                            park_ffi::SearchDictionary::new(bytes, site.clone(), locale)
                        })
                        .transpose()
                        .map_err(|_| ())
                    }),
                store.last_read_chapter(site, id).map_err(|_| "加载失败")?,
            ))
        },
        move |result| match result {
            Ok((favorite, dictionary, last)) => render_detail(
                shell,
                page,
                manifest,
                Rc::new(item),
                favorite,
                dictionary,
                last,
            ),
            Err(e) => {
                clear(&page.body);
                page.body.append(&label(&shell.tr(e)));
            }
        },
    );
}

fn render_detail(
    shell: Rc<Shell>,
    page: Page,
    m: Rc<Value>,
    item: Rc<Value>,
    favorite: bool,
    dictionary: Result<Option<Arc<park_ffi::SearchDictionary>>, ()>,
    last: Option<String>,
) {
    clear(&page.body);
    if blocked(&shell, &string(&m, "key"), &item) {
        let (s, p, site, work) = (shell.clone(), page.clone(), m.clone(), item.clone());
        page.body
            .append(&button(&shell.tr("隐藏已屏蔽内容"), move || {
                p.scope.cancel();
                prepare_detail(s.clone(), p.clone(), site.clone(), (*work).clone(), false);
            }));
    }
    let title = label(&string(&item, "title"));
    translate_visible(&shell, &title);
    title.add_css_class("park-hero-title");
    title.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    title.set_selectable(true);
    title.set_hexpand(true);
    let header = row(20);
    header.set_margin_bottom(8);
    let cover = string(&item, "cover");
    let has_cover = !cover.is_empty() && !shell.app.data_saving();
    let (width, height) = card_dimensions(&m, std::slice::from_ref(item.as_ref()));
    if has_cover {
        let picture = gtk::Picture::new();
        if item["coverBlurred"] == true {
            picture.add_css_class("park-source-blurred");
        }
        picture.set_content_fit(gtk::ContentFit::Contain);
        let frame = gtk::Overlay::new();
        frame.set_size_request(width, height);
        frame.set_valign(gtk::Align::Start);
        frame.set_overflow(gtk::Overflow::Hidden);
        frame.add_css_class("park-cover-frame");
        frame.add_overlay(&picture);
        header.append(&frame);
        load_multi_source_covers(
            &shell.app,
            &page.scope,
            vec![(string(&m, "key"), picture, cover)],
        );
    }
    let info = column(10);
    info.set_hexpand(true);
    info.append(&title);
    if let Some(subtitle) = item["subtitle"]
        .as_str()
        .filter(|v| !v.is_empty() && *v != title.text())
    {
        let text = dim_label(subtitle);
        text.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        text.set_selectable(true);
        info.append(&text);
    }
    if let Some(count) = item["characterCount"].as_u64() {
        info.append(&dim_label(&format!("{} · {count}", shell.tr("字数"))));
    }
    info.append(&dim_label(&string(&m, "name")));
    if item["previewOnly"] == true || item["locked"] == true {
        info.append(&dim_label(&shell.tr("公开预览，完整内容请到原站查看")));
    }
    header.append(&info);
    page.body.append(&header);
    let actions = gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .min_children_per_line(1)
        .column_spacing(6)
        .row_spacing(6)
        .halign(gtk::Align::Start)
        .build();
    info.append(&actions);
    let site = string(&m, "key");
    if m["metadataOnly"] != true {
        let value = Rc::new(Cell::new(favorite));
        let fav = gtk::Button::with_label(&shell.tr(if favorite {
            "取消本地收藏"
        } else {
            "加入本地收藏"
        }));
        let (store, s, site, summary) = (
            shell.app.store.clone(),
            shell.clone(),
            site.clone(),
            item.to_string(),
        );
        let source_for_fav = site.clone();
        let work_for_fav = string(&item, "id");
        fav.connect_clicked(move |b| {
            let (store, site, summary, b, value, s) = (
                store.clone(),
                source_for_fav.clone(),
                summary.clone(),
                b.clone(),
                value.clone(),
                s.clone(),
            );
            let desired = !value.get();
            b.set_sensitive(false);
            let id = work_for_fav.clone();
            let src = site.clone();
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || {
                    store.save_work_summary(site, summary, Some(desired))
                })
                .await;
                b.set_sensitive(true);
                match result {
                    Ok(Ok(v)) => {
                        s.favorite_changed(&src, &id, v);
                        value.set(v);
                        b.set_label(&s.tr(if v { "取消本地收藏" } else { "加入本地收藏" }));
                    }
                    _ => s.toast(&s.tr("操作失败，请重试")),
                }
            });
        });
        actions.append(&fav);
        if !shell.app.incognito() {
            let (s, work, target) = (shell.clone(), item.clone(), site.clone());
            let management = column(2);
            management.append(&button(&shell.tr("迁移到其他站点"), move || {
                migrate(s.clone(), target.clone(), work.clone())
            }));
            // Re-evaluate the open detail on both a rule edit and its undo.
            let host = Rc::downgrade(&shell);
            let body = page.body.downgrade();
            let (manifest, detail) = (m.clone(), item.clone());
            let refresh: Rc<dyn Fn(bool)> = Rc::new(move |_| {
                let (Some(host), Some(body)) = (host.upgrade(), body.upgrade()) else {
                    return;
                };
                if let Some(current) = host.current_page().filter(|p| p.body == body) {
                    current.scope.cancel();
                    prepare_detail(host, current, manifest.clone(), (*detail).clone(), false);
                }
            });
            if shell.app.pref("blockedWorks").get(format!("{site}:{}", string(&item, "id"))).is_none() {
                let (s, src, work, update) = (shell.clone(), site.clone(), item.clone(), refresh.clone());
                management.append(&button(&shell.tr("屏蔽作品"), move || {
                    s.block_work(src.clone(), &string(&work, "id"), string(&work, "title"), Some(update.clone()));
                }));
            }
            for author in rows(&item["authors"])
                .iter()
                .filter_map(Value::as_str)
                .map(str::trim)
                .filter(|a| !a.is_empty())
            {
                let (s, name, src, id) = (
                    shell.clone(),
                    author.to_owned(),
                    site.clone(),
                    string(&item, "id"),
                );
                let key = format!("{src}:{}", name.to_lowercase());
                let blocked = !s.app.pref("blockedAuthors")[&key].is_null();
                let label = s.tr(if blocked { "取消屏蔽" } else { "屏蔽作者" });
                let toggle = gtk::Button::with_label(&format!("{label} · {name}"));
                let update = refresh.clone();
                toggle.connect_clicked(move |b| {
                    s.toggle_author_block(src.clone(), name.clone(), &id, b, update.clone());
                });
                management.append(&toggle);
            }
            let more_label = shell.tr("更多");
            let more = more_menu(&management, &more_label);
            more.set_label(&more_label);
            actions.append(&more);
        }
    }
    if m["capabilities"]["comments"] == true && item["commentsAvailable"] != false {
        let (s, site, id) = (shell.clone(), site.clone(), string(&item, "id"));
        actions.append(&button(&shell.tr("评论"), move || {
            comments::open(s.clone(), site.clone(), id.clone(), Value::Null, json!({}))
        }));
    }
    let text = string(&item, "description");
    if !text.is_empty() {
        let l = label(&text);
        translate_visible(&shell, &l);
        l.set_selectable(true);
        l.set_max_width_chars(70);
        l.set_halign(gtk::Align::Start);
        l.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        info.append(&l);
    }
    let tags = column(4);
    let mut groups = Vec::new();
    let authors = detail_flow();
    for author in rows(&item["authors"]).iter().filter_map(Value::as_str) {
        let link = &item["authorSearch"];
        if let Some(url) = link["url"]
            .as_str()
            .filter(|_| rows(&item["authors"]).len() == 1)
        {
            let (s, p, source, url) = (
                shell.clone(),
                page.clone(),
                string(&m, "key"),
                url.to_owned(),
            );
            if item["mediaKind"] == "video" && !shell.app.incognito() {
                let (s, source, url, name) =
                    (s.clone(), source.clone(), url.clone(), author.to_owned());
                page.body.append(&button(&s.tr("作者视频"), move || {
                    author_lists::collect(s.clone(), source.clone(), url.clone(), name.clone())
                }));
            }
            let manifest = m.clone();
            let chip = button(author, move || {
                if authors::enabled(&manifest) {
                    authors::open(s.clone(), manifest.clone(), url.clone());
                } else {
                    open_site(s.clone(), p.clone(), source.clone(), url.clone());
                }
            });
            chip.add_css_class("park-action-tag");
            wrap_chip(&chip);
            append_chip(&authors, &chip);
        } else {
            let action = if rows(&item["authors"]).len() == 1 {
                link.clone()
            } else {
                Value::Null
            };
            let chip = row(0);
            term(&chip, shell.clone(), m.clone(), author, action);
            if let Some(button) = chip.first_child() {
                button.add_css_class("park-action-tag");
                wrap_chip(&button);
            }
            append_chip(&authors, &chip);
        }
    }
    if authors.first_child().is_some() {
        groups.push((shell.tr("作者"), authors));
    }
    let mut candidates = Vec::new();
    let flat = detail_flow();
    let raw = if rows(&item["tagGroups"]).is_empty() {
        &item["tags"]
    } else {
        &item["tagGroups"]
    };
    for group in rows(raw) {
        let ns = string(group, "namespace");
        let nested = group["tags"].is_array();
        let flow = if nested { detail_flow() } else { flat.clone() };
        let entries = if nested {
            rows(&group["tags"])
        } else {
            std::slice::from_ref(group)
        };
        for tag in entries {
            let Some(name) = tag.as_str().or_else(|| tag["name"].as_str()) else {
                continue;
            };
            let local = dictionary
                .as_ref()
                .ok()
                .and_then(Option::as_ref)
                .and_then(|d| d.translation(name.into(), ns.clone()));
            let automatic = dictionary.is_ok()
                && local.is_none()
                && !tag["count"].is_u64()
                && matches!(
                    ns.as_str(),
                    "" | "tag"
                        | "tags"
                        | "genre"
                        | "category"
                        | "categories"
                        | "标签"
                        | "female"
                        | "male"
                        | "mixed"
                        | "other"
                        | "language"
                        | "reclass"
                );
            let mut text = local.clone().unwrap_or_else(|| name.to_owned());
            if let Some(count) = tag["count"].as_u64() {
                text.push_str(&format!("  {count}"));
            }
            let chip = row(0);
            term(&chip, shell.clone(), m.clone(), name, tag.clone());
            if let Some(button) = chip
                .first_child()
                .and_then(|c| c.downcast::<gtk::Button>().ok())
            {
                button.set_label(&text);
                button.add_css_class("park-action-tag");
                wrap_chip(&button);
                button.set_tooltip_text(Some(name));
                let subscription = (m["capabilities"]["subscriptionUpdates"] == true
                    && rows(&m["updateSubscriptions"]["dimensions"])
                        .iter()
                        .any(|d| d["key"] == "filter"))
                .then(|| {
                    (
                        string(&m, "key"),
                        json!({
                            "keyword":tag["keyword"].as_str().unwrap_or(name),
                            "filters":tag["filters"].as_object().cloned().unwrap_or_default()
                        })
                        .to_string(),
                    )
                });
                if automatic {
                    if let Some(label) = button.child().and_downcast::<gtk::Label>() {
                        translate_visible(&shell, &label);
                    }
                }
                let more = gtk::Button::from_icon_name("view-more-symbolic");
                more.set_tooltip_text(Some(&format!("{} · {name}", shell.tr("更多"))));
                more.add_css_class("flat");
                chip.append(&more);
                tag_menu(
                    &button, &more,
                    shell.clone(),
                    &page.scope,
                    name,
                    &ns,
                    local,
                    subscription,
                );
            } else if let Some(label) = chip.first_child().and_downcast::<gtk::Label>() {
                label.set_text(&text);
                label.set_tooltip_text(Some(name));
                if automatic {
                    translate_visible(&shell, &label);
                }
            }
            if let Some(term) = tag["searchTerm"].as_str().filter(|v| !v.is_empty()) {
                let choice = choice_button(&text);
                candidates.push((term.to_owned(), tag["filters"].clone(), choice.clone()));
                chip.append(&choice);
            }
            append_chip(&flow, &chip);
        }
        if nested && flow.first_child().is_some() {
            let title = group["label"]
                .as_str()
                .filter(|v| !v.is_empty())
                .unwrap_or(&ns);
            groups.push((
                shell.tr(if title.is_empty() { "标签" } else { title }),
                flow,
            ));
        }
    }
    if flat.first_child().is_some() {
        groups.push((shell.tr("标签"), flat));
    }
    if !groups.is_empty() {
        let list = column(4);
        let probe = gtk::DrawingArea::new();
        probe.set_content_height(1);
        tags.append(&probe);
        let mut layouts = Vec::new();
        for (title, flow) in groups {
            let line = row(4);
            let heading = dim_label(&title);
            heading.set_valign(gtk::Align::Start);
            heading.set_margin_top(4);
            heading.add_css_class("caption");
            line.append(&heading);
            line.append(&flow);
            list.append(&line);
            layouts.push((line, heading));
        }
        probe.connect_resize(move |_, width, _| {
            let widest = layouts
                .iter()
                .map(|(_, l)| l.create_pango_layout(Some(&l.text())).pixel_size().0 + 12)
                .max()
                .unwrap_or(0)
                .max(48);
            let stacked = widest > width / 3;
            for (line, heading) in &layouts {
                line.set_orientation(if stacked {
                    gtk::Orientation::Vertical
                } else {
                    gtk::Orientation::Horizontal
                });
                heading.set_width_request(if stacked { -1 } else { widest - 4 });
            }
        });
        for (_, _, choice) in &candidates {
            choice.set_visible(false);
        }
        if m["capabilities"]["search"] == true
            && candidates
                .iter()
                .map(|e| &e.0)
                .collect::<HashSet<_>>()
                .len()
                > 1
        {
            tag_selection(&tags, &list, shell.clone(), m.clone(), &item, candidates);
        }
        tags.append(&list);
        page.body.append(&tags);
    }
    if !rows(&item["thumbnails"]).is_empty() || m["capabilities"]["thumbnails"] == true {
        let (s, m, item) = (shell.clone(), m.clone(), item.clone());
        actions.append(&button(&shell.tr("预览图"), move || {
            let page = s.page(&s.tr("预览图"), false);
            thumbnails(s.clone(), page, m.clone(), item.clone(), 1);
        }));
    }
    let kind = string(&item, "mediaKind");
    let capability = match kind.as_str() {
        "comic" => "chapter",
        "novel" => "textChapter",
        "video" => "videos",
        _ => "",
    };
    let native = !capability.is_empty() && m["capabilities"][capability] == true;
    if native || (kind == "video" && m["capabilities"]["webVideo"] == true) {
        let mut chapters = rows(&item["chapters"]).to_vec();
        if chapters.is_empty() && (item["chapters"].is_null() || kind == "video") {
            chapters.push(json!({"id":item["singleChapterId"].as_str().filter(|s|!s.is_empty()).unwrap_or("_"),"title":item["title"]}));
        }
        let directory = Rc::new(chapters.iter().map(|ch| (string(ch,"id"), string(ch,"title"))).collect::<Vec<_>>());
        let drama = (native && kind == "video" && m["category"] != "live" && chapters.len() > 1)
            .then(|| crate::media::episodes(&site, &string(&item, "id"), &chapters, m["category"] == "aiDrama", shell.app.clone()));
        if let Some(target_ch) = last
            .as_ref()
            .and_then(|lid| chapters.iter().find(|c| string(c, "id") == *lid))
            .or_else(|| chapters.first())
        {
            let target_id = string(target_ch, "id");
            if !target_id.is_empty() {
                let target_title = string(target_ch, "title");
                let resuming = last.as_ref() == Some(&target_id);
                let cta_label = shell.tr(if kind == "video" {
                    "播放"
                } else if resuming {
                    "继续阅读"
                } else {
                    "开始阅读"
                });
                let key = ChapterKey {
                    source: site.clone(),
                    work_id: string(&item, "id"),
                    chapter_id: target_id,
                };
                let (s, k, t, media) = (shell.clone(), key, target_title, kind.clone());
                let series = drama.clone();
                let siblings = directory.clone();
                let cta = button(&cta_label, move || match media.as_str() {
                        "comic" => {
                        reader::open_book(&s.window, s.app.clone(), k.clone(), t.clone(), false, false, siblings.clone())
                    }
                    "novel" => reader::open_book(&s.window, s.app.clone(), k.clone(), t.clone(), false, true, siblings.clone()),
                    "video" => if let Some(sequence) = &series {
                        sequence.show_episode(&s.window, &k.chapter_id);
                    } else {
                        crate::media::open_video(&s.window, s.app.clone(), k.clone(), t.clone());
                    },
                    _ => {}
                });
                cta.add_css_class("suggested-action");
                actions.prepend(&cta);
            }
        }
        let marks =
            (!shell.app.incognito() && kind != "video" && !chapters.is_empty()).then(|| {
                read_marks::Selection::new(
                    &shell,
                    &page.scope,
                    &page.body,
                    Some((site.clone(), string(&item, "id"))),
                )
            });
        for ch in chapters {
            let id = string(&ch, "id");
            let title = string(&ch, "title");
            if id.is_empty() {
                continue;
            }
            let key = ChapterKey {
                source: site.clone(),
                work_id: string(&item, "id"),
                chapter_id: id.clone(),
            };
            let line = row(6);
            if let Some(marks) = &marks {
                marks.add(&line, key.clone(), title.clone(), false);
            }
            let resume = last.as_ref() == Some(&id);
            let caption = if ch["title"] == item["title"] {
                shell.tr(if kind == "video" {
                    "播放"
                } else if resume {
                    "继续阅读"
                } else {
                    "开始阅读"
                })
            } else {
                title.clone()
            };
            let (s, k, t, media) = (shell.clone(), key.clone(), title.clone(), kind.clone());
            let series = drama.clone();
                let siblings = directory.clone();
            let start = button(&caption, move || match media.as_str() {
                "comic" => {
                    reader::open_book(&s.window, s.app.clone(), k.clone(), t.clone(), false, false, siblings.clone())
                }
                "novel" => reader::open_book(&s.window, s.app.clone(), k.clone(), t.clone(), false, true, siblings.clone()),
                "video" => if let Some(sequence) = &series {
                    sequence.show_episode(&s.window, &k.chapter_id);
                } else {
                    crate::media::open_video(&s.window, s.app.clone(), k.clone(), t.clone());
                },
                _ => {}
            });
            start.set_hexpand(true);
            if let Some(label) = start.child().and_then(|w| w.downcast::<gtk::Label>().ok()) {
                label.set_xalign(0.0);
                label.set_ellipsize(gtk::pango::EllipsizeMode::End);
            }
            start.add_css_class("flat");
            line.add_css_class("park-site-row");
            line.append(&start);
            if native && m["category"] != "live" {
                let (s, item, m, kind) = (shell.clone(), item.clone(), m.clone(), kind.clone());
                line.append(&button(&shell.tr("下载"), move || {
                    crate::media::enqueue(
                        &s.window,
                        s.app.clone(),
                        DownloadBook {
                            source: string(&m, "key"),
                            work: string(&item, "id"),
                            title: string(&item, "title"),
                            media: kind.clone(),
                            domain: string(&m, "category"),
                            cover: item["cover"].as_str().map(str::to_owned),
                            single_chapter_id: item["singleChapterId"].as_str().map(str::to_owned),
                        },
                        OfflineChapter {
                            id: id.clone(),
                            title: title.clone(),
                        },
                    )
                }));
            }
            page.body.append(&line);
        }
        if let Some(marks) = marks {
            marks.refresh();
        }
    }
    super::extras::detail(shell.clone(), &page, m.clone(), item.clone());
    recommendations::show(shell, page, m, &item);
}

pub(super) fn event(shell: Rc<Shell>, event: Value) {
    let source = string(&event, "source");
    let route = &event["route"];
    let page = shell.page(&string(&event, "title"), false);
    if route["kind"] == "post" {
        let (st, key, site) = (
            shell.app.store.clone(),
            string(&event, "key"),
            source.clone(),
        );
        manifest(shell, page, source, move |s, p, m| {
            p.scope.clone().run(
                move |_| st.subscription_post_target(key, site).map_err(source_error),
                move |v| match v {
                    Ok(Some(target)) => community::entries(
                        s,
                        Rc::new(m),
                        json!({"target":target}),
                        false,
                        1,
                        Value::Null,
                    ),
                    _ => p.body.append(&label(&s.tr("暂无内容"))),
                },
            );
        });
        return;
    }
    let id = route["workId"]
        .as_str()
        .filter(|t| !t.is_empty())
        .or_else(|| route["id"].as_str())
        .unwrap_or("")
        .to_string();
    let item = json!({"id":id,"title":event["title"]});
    manifest(shell, page, source, move |s, p, m| {
        load_detail(s, p, DetailSite(Rc::new(m)), item)
    });
}

fn detail_flow() -> gtk::FlowBox {
    gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .min_children_per_line(1)
        .max_children_per_line(32)
        .hexpand(true)
        .column_spacing(4)
        .row_spacing(4)
        .css_classes(["park-tags"])
        .build()
}

fn tag_menu(
    target: &gtk::Button,
    more: &gtk::Button,
    shell: Rc<Shell>,
    scope: &Scope,
    name: &str,
    ns: &str,
    local: Option<String>,
    subscription: Option<(String, String)>,
) {
    let (name, ns, scope) = (name.to_owned(), ns.to_owned(), scope.clone());
    let gesture = gtk::GestureClick::new();
    gesture.set_button(3);
    let show = Rc::new(move |widget: gtk::Widget| {
        let pop = gtk::Popover::new();
        pop.set_parent(&widget);
        let trigger = widget.downgrade();
        pop.connect_closed(move |p| {
            p.unparent();
            if let Some(trigger) = trigger.upgrade().filter(|w| w.is_mapped()) {
                trigger.grab_focus();
            }
        });
        let menu = column(4);
        let (value, weak) = (name.clone(), pop.downgrade());
        menu.append(&button(&shell.tr("复制"), move || {
            widget.clipboard().set_text(&value);
            if let Some(p) = weak.upgrade() {
                p.popdown();
            }
        }));
        let (s, p, text, weak) = (shell.clone(), scope.clone(), name.clone(), pop.downgrade());
        let local = local.clone();
        menu.append(&button(&shell.tr("翻译"), move || {
            if let Some(pop) = weak.upgrade() {
                pop.popdown();
            }
            if let Some(value) = &local {
                s.toast(value);
                return;
            }
            let (service, s, text) = (s.app.service.clone(), s.clone(), text.clone());
            let locale = match s.app.locale().as_str() {
                "zh-Hans" => "zh-CN",
                "zh-Hant" => "zh-TW",
                other => other,
            }
            .to_owned();
            p.run(
                move |r| {
                    service
                        .translate_text(text, locale, r)
                        .map_err(source_error)
                },
                move |v| s.toast(&v.unwrap_or_else(|key| s.tr(key))),
            );
        }));
        if let Some((source, target)) = subscription.clone() {
            let (s, p, text, weak) = (shell.clone(), scope.clone(), name.clone(), pop.downgrade());
            menu.append(&button(&shell.tr("订阅此标签更新"), move || {
                if let Some(pop) = weak.upgrade() {
                    pop.popdown();
                }
                let (service, store, s) = (s.app.service.clone(), s.app.store.clone(), s.clone());
                let (source, target, text) = (source.clone(), target.clone(), text.clone());
                p.run(
                    move |r| {
                        service
                            .save_subscription(
                                store,
                                None,
                                source,
                                "filter".into(),
                                target,
                                text,
                                r,
                            )
                            .map_err(source_error)
                    },
                    move |result| s.toast(&s.tr(match result {
                        Ok(true) => "已添加更新订阅",
                        Ok(false) => "该订阅目标已存在",
                        Err(key) => key,
                    })),
                );
            }));
        }
        let mut rules = vec![("屏蔽「{label}」", name.clone())];
        if !ns.is_empty() {
            rules.push(("仅屏蔽「{label}」", format!("{ns}:{name}")));
        }
        for (prompt, rule) in rules {
            let (s, p, weak) = (shell.clone(), scope.clone(), pop.downgrade());
            menu.append(&button(
                &shell.tr(prompt).replace("{label}", &rule),
                move || {
                    if let Some(pop) = weak.upgrade() {
                        pop.popdown();
                    }
                    let (store, value, s) = (s.app.store.clone(), rule.clone(), s.clone());
                    let rule_for_message = rule.clone();
                    p.run(
                        move |_| store.add_blocked_tag(value).map_err(|_| "保存失败，请重试"),
                        move |result| {
                            let msg = match result {
                                Ok(_) => s
                                    .tr("已屏蔽「{label}」，列表中将隐藏带有该标签的作品")
                                    .replace("{label}", &rule_for_message),
                                Err(e) => s.tr(e),
                            };
                            show_toast(&s.window, &msg);
                        },
                    );
                },
            ));
        }
        pop.set_child(Some(&menu));
        pop.popup();
    });
    let popup = show.clone();
    gesture.connect_pressed(move |g, _, _, _| {
        if let Some(widget) = g.widget() { popup(widget); }
    });
    target.add_controller(gesture);
    for trigger in [target, more] {
        let keys = gtk::EventControllerKey::new();
        let popup = show.clone();
        keys.connect_key_pressed(move |controller, key, _, modifiers| {
            use gtk::gdk::{Key, ModifierType};
            if key == Key::Menu || (key == Key::F10 && modifiers.contains(ModifierType::SHIFT_MASK)) {
                if let Some(widget) = controller.widget() { popup(widget); }
                return glib::Propagation::Stop;
            }
            glib::Propagation::Proceed
        });
        trigger.add_controller(keys);
    }
    let hold = gtk::GestureLongPress::new();
    hold.set_touch_only(true);
    let popup = show.clone();
    hold.connect_pressed(move |gesture, _, _| {
        if let Some(widget) = gesture.widget() {
            gesture.set_state(gtk::EventSequenceState::Claimed);
            popup(widget);
        }
    });
    target.add_controller(hold);
    more.connect_clicked(move |b| show(b.clone().upcast()));
}

fn tag_selection(
    parent: &gtk::Box,
    groups: &gtk::Box,
    shell: Rc<Shell>,
    manifest: Rc<Value>,
    item: &Value,
    choices: Vec<(String, Value, gtk::ToggleButton)>,
) {
    let tools = row(6);
    let mode = gtk::ToggleButton::with_label(&shell.tr("多选标签"));
    let submit = gtk::Button::with_label(&shell.tr("搜索"));
    submit.add_css_class("suggested-action");
    submit.set_visible(false);
    tools.append(&mode);
    tools.append(&submit);
    parent.append(&tools);
    let limit = item["tagSearchMaxTerms"].as_u64().unwrap_or(u64::MAX);
    let length = item["tagSearchMaxLength"].as_u64().unwrap_or(u64::MAX);
    let order = Rc::new(RefCell::new(Vec::<String>::new()));
    let choices = Rc::new(choices);
    let refresh = {
        let (order, choices, submit, s) = (
            order.clone(),
            choices.clone(),
            submit.clone(),
            shell.clone(),
        );
        Rc::new(move || {
            let selected = order.borrow();
            submit.set_sensitive(selected.len() >= 2);
            submit.set_label(
                &s.tr("搜索（{count}）")
                    .replace("{count}", &selected.len().to_string()),
            );
            let used =
                selected.join(" ").encode_utf16().count() + usize::from(!selected.is_empty());
            for (term, _, choice) in choices.iter() {
                let on = selected.contains(term);
                choice.set_active(on);
                choice.set_sensitive(
                    on || ((selected.len() as u64) < limit
                        && (used + term.encode_utf16().count()) as u64 <= length),
                );
            }
        })
    };
    for (term, _, choice) in choices.iter() {
        let (term, order, update) = (term.clone(), order.clone(), Rc::downgrade(&refresh));
        choice.connect_toggled(move |c| {
            let Ok(mut order) = order.try_borrow_mut() else {
                return;
            };
            if c.is_active() {
                order.push(term.clone());
            } else {
                order.retain(|t| t != &term);
            }
            drop(order);
            if let Some(update) = update.upgrade() {
                update();
            }
        });
    }
    let (list, s, sequence, go) = (groups.clone(), shell.clone(), order.clone(), submit.clone());
    mode.connect_toggled(move |m| {
        let active = m.is_active();
        sequence.borrow_mut().clear();
        refresh();
        go.set_visible(active);
        m.set_label(&s.tr(if active { "取消" } else { "多选标签" }));
        let mut line = list.first_child();
        while let Some(row) = line {
            let mut child = row.last_child().and_then(|flow| flow.first_child());
            let mut visible = false;
            while let Some(cell) = child {
                if let Some(chip) = cell.first_child() {
                    let toggle = chip
                        .last_child()
                        .and_then(|widget| widget.downcast::<gtk::ToggleButton>().ok());
                    let show = !active || toggle.is_some();
                    cell.set_visible(show);
                    visible |= show;
                    if let Some(toggle) = toggle {
                        if let Some(normal) = toggle.prev_sibling() {
                            normal.set_visible(!active);
                        }
                        toggle.set_visible(active);
                    }
                }
                child = cell.next_sibling();
            }
            row.set_visible(visible);
            line = row.next_sibling();
        }
    });
    let mode = mode.downgrade();
    submit.connect_clicked(move |_| {
        let query = order.borrow().join(" ");
        let filters = choices
            .iter()
            .find(|e| Some(&e.0) == order.borrow().first())
            .map(|e| e.1.clone())
            .unwrap_or_default();
        if let Some(mode) = mode.upgrade() {
            mode.set_active(false);
        }
        open_term(
            shell.clone(),
            manifest.clone(),
            query.clone(),
            query,
            filters,
        );
    });
}

pub(super) fn term(
    target: &gtk::Box,
    shell: Rc<Shell>,
    manifest: Rc<Value>,
    name: &str,
    action: Value,
) {
    if manifest["capabilities"]["search"] != true {
        target.append(&label(name));
        return;
    }
    let keyword = action["keyword"].as_str().unwrap_or(name).to_owned();
    let options = action
        .get("filters")
        .filter(|v| v.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));
    let name = name.to_owned();
    target.append(&button(&name.clone(), move || {
        open_term(
            shell.clone(),
            manifest.clone(),
            name.clone(),
            keyword.clone(),
            options.clone(),
        );
    }));
}

fn open_term(shell: Rc<Shell>, manifest: Rc<Value>, name: String, keyword: String, options: Value) {
    let options = if options.is_object() {
        options
    } else {
        json!({})
    };
    let page = shell.page(&name, false);
    let list = Catalog::new(shell, page, manifest, String::new(), true);
    list.query.replace(keyword);
    list.options.replace(options);
    list.mount();
    list.reload();
}

fn thumbnails(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, work: Rc<Value>, number: u32) {
    page.scope.cancel();
    loading(&page.body, &shell.app);
    let key = string(&manifest, "key");
    let streamed = manifest["capabilities"]["thumbnails"] == true;
    let scope = page.scope.clone();
    let show = {
        let (shell, page, key, work, manifest) = (
            shell.clone(),
            page.clone(),
            key.clone(),
            work.clone(),
            manifest.clone(),
        );
        move |result: UiResult<Value>| {
            clear(&page.body);
            let result = match result {
                Ok(v) => v,
                Err(e) => {
                    let p = page.clone();
                    failure(&page.body, &shell.app.clone(), e, move || {
                        thumbnails(
                            shell.clone(),
                            p.clone(),
                            manifest.clone(),
                            work.clone(),
                            number,
                        )
                    });
                    return;
                }
            };
            let items = rows(&result["thumbnails"]);
            let has_next = result["hasNext"] == true;
            if streamed {
                let nav = row(8);
                for (caption, enabled, n) in [
                    ("上一页", number > 1, number.saturating_sub(1)),
                    ("下一页", has_next, number + 1),
                ] {
                    let (s, p, m, w) =
                        (shell.clone(), page.clone(), manifest.clone(), work.clone());
                    let b = button(&shell.tr(caption), move || {
                        thumbnails(s.clone(), p.clone(), m.clone(), w.clone(), n)
                    });
                    b.set_sensitive(enabled);
                    nav.append(&b);
                }
                page.body.append(&nav);
            }
            if items.is_empty() {
                page.body.append(&label(&shell.tr("暂无内容")));
                return;
            }
            let columns = shell
                .app
                .pref_i64("previewColumns")
                .filter(|n| (2..=8).contains(n))
                .unwrap_or(6) as u32;
            let grid = gtk::FlowBox::builder()
                .selection_mode(gtk::SelectionMode::None)
                .homogeneous(true)
                .min_children_per_line(columns)
                .max_children_per_line(columns)
                .row_spacing(8)
                .column_spacing(8)
                .build();
            let controls = row(8);
            controls.set_halign(gtk::Align::End);
            let picker = gtk::DropDown::from_strings(&["2", "3", "4", "5", "6", "7", "8"]);
            picker.set_selected(columns - 2);
            let text = shell.tr("每行预览数");
            picker.update_property(&[gtk::accessible::Property::Label(&text)]);
            controls.append(&label(&text));
            controls.append(&picker);
            page.body.append(&controls);
            let root = shell.app.data.join("park");
            let (owner, selector) = (Rc::downgrade(&shell), picker.downgrade());
            let save = Scope::default().choice(
                columns,
                move |count, _| {
                    park_storage::backup::set_preferences(
                        &root,
                        [("previewColumns".into(), json!(count))].into_iter(),
                    )
                    .map_err(|_| "保存失败，请重试")
                },
                move |count, result| {
                    let Some(s) = owner.upgrade() else { return };
                    s.app.set_pref_in_memory("previewColumns", json!(count));
                    if let Err(e) = result {
                        if let Some(picker) = selector.upgrade() {
                            picker.set_selected(count - 2);
                        }
                        s.toast(&s.tr(e));
                    }
                },
            );
            let tiles = grid.clone();
            picker.connect_selected_notify(move |picker| {
                let count = picker.selected() + 2;
                tiles.set_min_children_per_line(count);
                tiles.set_max_children_per_line(count);
                save(count);
            });
            let requests = Covers::default();
            for item in items {
                let Some(url) = item.as_str().or_else(|| item["url"].as_str()) else {
                    continue;
                };
                let picture = gtk::Picture::new();
                picture.set_size_request(1, 160);
                picture.set_content_fit(gtk::ContentFit::Contain);
                grid.insert(&picture, -1);
                let part = |k: &str| item[k].as_u64().and_then(|v| u32::try_from(v).ok());
                let region = if item.get("offsetX").is_some() || item.get("offsetY").is_some() {
                    part("width").zip(part("height")).map(|(w, h)| {
                        [
                            part("offsetX").unwrap_or(0),
                            part("offsetY").unwrap_or(0),
                            w,
                            h,
                        ]
                    })
                } else {
                    None
                };
                requests
                    .borrow_mut()
                    .push_back((picture, url.to_owned(), region));
            }
            page.body.append(&grid);
            let (service, store) = (shell.app.service.clone(), shell.app.store.clone());
            scope.clone().run(
                move |r| service.source_images(key, store, r).map_err(source_error),
                move |images| match images {
                    Ok(images) => {
                        for _ in 0..3 {
                            next_cover(scope.clone(), images.clone(), requests.clone());
                        }
                    }
                    Err(e) => page.body.append(&label(&shell.tr(e))),
                },
            );
        }
    };
    if streamed {
        read(
            shell,
            page,
            key,
            BrowseMethod::Thumbnails,
            json!([work["id"], number]),
            show,
        );
    } else {
        show(Ok(json!({"thumbnails":work["thumbnails"]})));
    }
}
