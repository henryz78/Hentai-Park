// 站内作者目录。仅在插件注册完整能力时启用，作者候选不进入作品缓存。
// 入口先切换搜索范围，显式提交后按 UID 合并候选；主页按插件指定栏目复用作品目录。
// 站点路径、登录与分栏规则由插件决定，图片仍走站点的受控图片加载器。
use super::*;

// 输入链接及候选、栏目响应在渲染前统一校验。
pub(super) mod data;

/// 三种入口必须能够汇入同一条主页和作品分页链路。
pub(super) fn enabled(manifest: &Value) -> bool {
    let caps = &manifest["capabilities"];
    caps["search"] == true
        && caps["resolveContentLink"] == true
        && caps["searchAuthors"] == true
        && caps["searchLink"] == true
}

/// 作者查询独立于已加载的作品列表。切换范围、清空关键词与离页均可取消请求。
struct AuthorSearch {
    list: Rc<Catalog>,
    entry: glib::WeakRef<gtk::SearchEntry>,
    scope: Scope,
    seen: RefCell<HashSet<String>>,
    stalled_pages: Cell<u8>,
    results: gtk::Box,
    footer: gtk::Box,
}

/// 仅显示一个输入框，作者输入不触发作品联想，也不带入作品排序和已记住的筛选。
pub(super) fn bind_search(
    list: &Rc<Catalog>,
    page: &Page,
    toolbar: &gtk::Box,
    work_tools: &gtk::Box,
) {
    let shell = &list.shell;
    let mode = gtk::DropDown::from_strings(&[&shell.tr("作品"), &shell.tr("作者")]);
    mode.update_property(&[gtk::accessible::Property::Label(&shell.tr("搜索"))]);
    let entry = gtk::SearchEntry::new();
    let hint = shell.tr("作者昵称、UID 或主页链接");
    entry.set_placeholder_text(Some(&hint));
    entry.update_property(&[gtk::accessible::Property::Label(&hint)]);
    entry.set_hexpand(true);
    entry.set_visible(false);
    work_tools.set_hexpand(true);
    // 原工具栏末尾保留站点账号和设置菜单。
    toolbar.prepend(&entry);
    toolbar.prepend(work_tools);
    toolbar.prepend(&mode);

    let panel = column(10);
    panel.set_visible(false);
    let search = Rc::new(AuthorSearch {
        list: list.clone(),
        entry: entry.downgrade(),
        scope: Scope::default(),
        seen: RefCell::default(),
        stalled_pages: Cell::new(0),
        results: column(6),
        footer: column(6),
    });
    panel.append(&search.results);
    panel.append(&search.footer);
    page.body.append(&list.page.body);
    page.body.append(&panel);
    let state = search.clone();
    entry.connect_changed(move |_| state.reset());
    let state = search.clone();
    entry.connect_activate(move |_| state.submit(1));
    let scope = search.scope.clone();
    entry.connect_root_notify(move |field| {
        if field.root().is_none() {
            scope.cancel();
        }
    });

    // 快捷键只作用于当前范围，保留目录原有的焦点与刷新策略。
    let focus = page.focus_search.borrow().clone();
    let field = entry.downgrade();
    page.set_search_focus(move || {
        if let Some(field) = field.upgrade().filter(|v| v.is_visible()) {
            field.grab_focus();
        } else if let Some(action) = &focus {
            action();
        }
    });
    let refresh = page.refresh_action.borrow().clone();
    let state = search.clone();
    page.set_refresh(move || {
        if state.entry.upgrade().is_some_and(|v| v.is_visible()) {
            state.submit(1);
        } else if let Some(action) = &refresh {
            action();
        }
    });

    let tools = work_tools.clone();
    mode.connect_selected_notify(move |selector| {
        let author = selector.selected() == 1;
        tools.set_visible(!author);
        search.list.page.body.set_visible(!author);
        panel.set_visible(author);
        entry.set_visible(author);
        if author {
            entry.grab_focus();
        } else {
            search.reset();
            if let Some(action) = search.list.page.focus_search.borrow().as_ref() {
                action();
            }
            search.list.check_next();
        }
    });
}

impl AuthorSearch {
    /// 让旧查询、迟到的请求和头像失效。翻页时不调用，保留前几页候选。
    fn reset(&self) {
        self.scope.cancel();
        self.seen.borrow_mut().clear();
        self.stalled_pages.set(0);
        clear(&self.results);
        clear(&self.footer);
    }

    /// 显式提交主页链接只接受插件识别的作者目标，裸 UID 和昵称由插件区分。
    fn submit(self: &Rc<Self>, page: usize) {
        let Some(entry) = self.entry.upgrade() else {
            return;
        };
        let keyword = entry.text().trim().to_string();
        if page == 1 {
            self.reset();
        }
        if keyword.is_empty() {
            return;
        }
        let shell = &self.list.shell;
        let manifest = &self.list.manifest;
        let address = keyword.contains("://");
        if address && !self.list.can_resolve_link(&keyword) {
            self.footer
                .append(&label(&shell.tr("无法识别作者主页链接")));
            return;
        }
        let (method, args) = if address {
            (BrowseMethod::ResolveContentLink, json!([keyword]))
        } else {
            (
                BrowseMethod::SearchAuthors,
                json!([{"keyword":keyword,"page":page}]),
            )
        };
        if page == 1 {
            loading(&self.footer, &shell.app);
        } else {
            inline_loading(&self.footer, &shell.app);
        }
        let state = self.clone();
        read_scoped(
            shell.clone(),
            self.scope.clone(),
            string(manifest, "key"),
            method,
            args,
            true,
            move |result| {
                clear(&state.footer);
                let result = result.and_then(|response| {
                    if address {
                        if response["type"] != "search" {
                            return Err("无法识别作者主页链接");
                        }
                        if state.entry.upgrade().is_some_and(|field| field.is_mapped()) {
                            open(
                                state.list.shell.clone(),
                                state.list.manifest.clone(),
                                string(&response, "url"),
                            );
                        }
                        Ok(())
                    } else {
                        state.append(&response, page)
                    }
                });
                if let Err(message) = result {
                    let shell = &state.list.shell;
                    if message == "需要登录"
                        && !address
                        && !keyword.chars().all(|c| c.is_ascii_digit())
                    {
                        state.footer.append(&label(
                            &shell.tr("昵称搜索需要登录，仍可输入 UID 或主页链接。"),
                        ));
                        let (s, m) = (shell.clone(), state.list.manifest.clone());
                        state.footer.append(&button(&shell.tr("站点账号"), move || {
                            super::super::site_settings::account(s.clone(), m.clone());
                        }));
                    } else {
                        let retry = Rc::downgrade(&state);
                        failure(&state.footer, &shell.app, message, move || {
                            if let Some(current) = retry.upgrade() {
                                current.submit(page);
                            }
                        });
                    }
                }
            },
        );
    }

    /// 候选按钮只打开作者主页，不登记历史、收藏等作品行为。
    fn append(self: &Rc<Self>, response: &Value, page: usize) -> UiResult<()> {
        let (shell, manifest) = (&self.list.shell, &self.list.manifest);
        let (items, more) = data::candidates(manifest, response, &mut self.seen.borrow_mut())?;
        self.stalled_pages.set(if items.is_empty() {
            self.stalled_pages.get() + 1
        } else {
            0
        });
        let more = more && self.stalled_pages.get() < 3;
        let covers = Covers::default();
        for item in items {
            let (s, m, url) = (shell.clone(), manifest.clone(), string(item, "url"));
            let action = gtk::Button::new();
            action.set_child(Some(&identity(shell, item, &covers)));
            action.connect_clicked(move |_| open(s.clone(), m.clone(), url.clone()));
            self.results.append(&action);
        }
        load_source_covers(
            &shell.app,
            &self.scope,
            string(manifest, "key"),
            covers,
            Default::default(),
        );
        if self.seen.borrow().is_empty() && !more {
            self.footer.append(&label(&shell.tr("没有找到匹配的作者")));
        } else if more {
            let state = Rc::downgrade(self);
            self.footer.append(&button(&shell.tr("加载更多"), move || {
                if let Some(state) = state.upgrade() {
                    state.submit(page + 1);
                }
            }));
        }
        Ok(())
    }
}

/// 头像固定大小，解码失败仍可用原站昵称与 UID 区分作者。
fn identity(shell: &Shell, item: &Value, covers: &Covers) -> gtk::Box {
    let line = row(10);
    if let Some(address) = item["avatar"]
        .as_str()
        .filter(|value| !value.is_empty() && !shell.app.data_saving())
    {
        let frame = gtk::Overlay::new();
        frame.set_size_request(44, 44);
        frame.set_valign(gtk::Align::Center);
        frame.set_overflow(gtk::Overflow::Hidden);
        frame.add_css_class("park-cover-frame");
        let picture = gtk::Picture::new();
        picture.set_content_fit(gtk::ContentFit::Cover);
        frame.add_overlay(&picture);
        line.append(&frame);
        covers
            .borrow_mut()
            .push_back((picture, address.to_owned(), None));
    }
    let text = column(2);
    text.set_hexpand(true);
    let name = section_heading(&string(item, "name"));
    name.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    text.append(&name);
    let id = dim_label(&format!("UID {}", string(item, "id")));
    id.set_direction(gtk::TextDirection::Ltr);
    text.append(&id);
    line.append(&text);
    line
}

/// 从候选、作品详情或站内链接进入相同子页面，后退时原目录和滚动位置仍在。
pub(super) fn open(shell: Rc<Shell>, manifest: Rc<Value>, url: String) {
    if !data::site_url(&manifest, &url) {
        shell.toast(&shell.tr("无法识别作者主页链接"));
        return;
    }
    let page = shell.page(&shell.tr("浏览作者主页"), false);
    load(shell, page, manifest, url);
}

/// 先读取作者与栏目，再交由现有目录翻页。失败重试复用当前页面。
fn load(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, url: String) {
    loading(&page.body, &shell.app);
    read(
        shell.clone(),
        page.clone(),
        string(&manifest, "key"),
        BrowseMethod::SearchAuthors,
        json!([{"url":url}]),
        move |result| {
            let response = match result.and_then(|value| {
                data::profile(&manifest, &value)?;
                Ok(value)
            }) {
                Ok(value) => value,
                Err(message) => {
                    let (s, p, m) = (shell.clone(), page.clone(), manifest.clone());
                    failure(&page.body, &shell.app, message, move || {
                        load(s.clone(), p.clone(), m.clone(), url.clone())
                    });
                    return;
                }
            };
            clear(&page.body);
            let author = &response["items"][0];
            let covers = Covers::default();
            let header = identity(&shell, author, &covers);
            let (s, p, site, home) = (
                shell.clone(),
                page.clone(),
                string(&manifest, "key"),
                string(author, "url"),
            );
            header.append(&button(&shell.tr("打开原站"), move || {
                open_site(s.clone(), p.clone(), site.clone(), home.clone());
            }));
            page.body.append(&header);

            // 栏目变更只替换当前作品列表，原有 Scope 取消旧栏目加载并阻止迟到结果覆盖。
            let catalog = Catalog::new(
                shell.clone(),
                page.clone(),
                manifest.clone(),
                String::new(),
                false,
            );
            let tabs = row(0);
            tabs.add_css_class("linked");
            let mut group = None;
            let selected = string(&response, "selected");
            catalog.author_link.replace(Some(selected.clone()));
            for tab in rows(&response["tabs"]) {
                let address = string(tab, "url");
                let option =
                    gtk::ToggleButton::with_label(&catalog.option_label(&string(tab, "label")));
                option.set_group(group.as_ref());
                if group.is_none() {
                    group = Some(option.clone());
                }
                option.set_active(address == selected);
                let current = Rc::downgrade(&catalog);
                option.connect_toggled(move |choice| {
                    if let Some(list) = current.upgrade().filter(|_| choice.is_active()) {
                        list.author_link.replace(Some(address.clone()));
                        list.reload();
                    }
                });
                tabs.append(&option);
            }
            page.body.append(&tabs);
            catalog.mount();
            catalog.filter_button.set_visible(false);
            catalog.reload();
            load_source_covers(
                &shell.app,
                &page.scope,
                string(&manifest, "key"),
                covers,
                Default::default(),
            );
        },
    );
}
