use super::*;
use glib::BoxedAnyObject;
use std::rc::Weak;

struct LibraryEntry {
    work: park_ffi::LibraryWork,
    cover: String,
    search_blob: String,
    stored: Value,
}

fn collect_search_blob(work: &park_ffi::LibraryWork, stored: &Value) -> String {
    let mut parts = vec![work.title.clone(), work.source.clone()];
    parts.extend(work.category_names.iter().cloned());
    for author in rows(&stored["authors"]).iter().filter_map(Value::as_str) {
        parts.push(author.to_owned());
    }
    for tag in rows(&stored["tags"]) {
        if let Some(s) = tag.as_str() {
            parts.push(s.to_owned());
        } else {
            for t in rows(&tag["tags"]) {
                if let Some(name) = t["name"].as_str() {
                    parts.push(name.to_owned());
                }
            }
        }
    }
    parts.join(" ").to_lowercase()
}

type Identity = (String, String);

impl LibraryEntry {
    fn identity(&self) -> Identity {
        (self.work.source.clone(), self.work.work_id.clone())
    }

    fn history_label(&self) -> String {
        // GTK alert details have no scroll area. Bound each preview, including
        // long identifiers, and preserve both ends so similar names can differ.
        fn preview(text: &str) -> String {
            let line = text.replace(['\n', '\r'], " ");
            if line.chars().count() <= 48 {
                return line;
            }
            let tail = line.char_indices().rev().nth(11).unwrap().0;
            format!(
                "{}…{}",
                line.chars().take(32).collect::<String>(),
                &line[tail..]
            )
        }
        format!(
            "{} · {} · {}",
            preview(&self.work.title),
            preview(&self.work.source),
            preview(&self.work.work_id)
        )
    }
}

pub(super) struct Shelf {
    selecting: Cell<bool>,
    selected: RefCell<HashSet<Identity>>,
    committing: Cell<bool>,
    select: gtk::Button,
    origins: gtk::Box,
    selection: gtk::Box,
    count: gtk::Label,
    all: gtk::Button,
    mark: gtk::Button,
    remove: gtk::Button,
    private: gtk::Label,
    shell: Rc<Shell>,
    scope: Scope,
    favorites: Cell<bool>,
    search: gtk::SearchEntry,
    list: gio::ListStore,
    status: gtk::Box,
    viewport: gtk::ScrolledWindow,
    entries: RefCell<Vec<Rc<LibraryEntry>>>,
    matches: RefCell<Vec<Rc<LibraryEntry>>>,
    source_names: RefCell<HashMap<String, String>>,
    pending: RefCell<Vec<(String, gtk::Picture, String)>>,
    loading: Cell<bool>,
}

fn load_origins(shell: Rc<Shell>, scope: Scope, host: gtk::Box) {
    clear(&host);
    let service = shell.app.service.clone();
    scope.clone().run(
        move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
        move |result| {
            let data = match result {
                Ok(data) => data,
                Err(_) => {
                    let target = host.downgrade();
                    host.append(&pill_button(&shell.tr("站点加载失败，请重试"), move || {
                        if let Some(host) = target.upgrade() {
                            load_origins(shell.clone(), scope.clone(), host);
                        }
                    }));
                    return;
                }
            };
            let menu = gtk::Popover::new();
            let options = column(4);
            for site in rows(&data).iter().filter(|s| s["enabled"] != false && s["favorites"] == true) {
                let (owner, key, pop) = (shell.clone(), string(site, "key"), menu.downgrade());
                options.append(&button(&string(site, "name"), move || {
                    if let Some(pop) = pop.upgrade() { pop.popdown(); }
                    site_settings::open_favorites(owner.clone(), key.clone());
                }));
            }
            if options.first_child().is_some() {
                let scroll = gtk::ScrolledWindow::builder().child(&options)
                    .hscrollbar_policy(gtk::PolicyType::Never)
                    .max_content_height(320).propagate_natural_height(true).build();
                menu.set_child(Some(&scroll));
                host.append(&gtk::MenuButton::builder().label(shell.tr("原站收藏")).popover(&menu).build());
            }
        },
    );
}

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("书库"), true);
    let top = row(8);
    let bar = row(6);
    let search = gtk::SearchEntry::new();
    search.set_hexpand(true);
    search.set_placeholder_text(Some(&shell.tr("搜索作品名、标签或作者")));
    top.append(&search);
    top.append(&shell.recent_changes_menu());
    page.body.append(&top);

    let fav_btn = gtk::ToggleButton::with_label(&shell.tr("收藏"));
    let hist_btn = gtk::ToggleButton::with_label(&shell.tr("最近阅读"));
    hist_btn.set_group(Some(&fav_btn));
    fav_btn.set_active(true);
    let views = row(0);
    views.add_css_class("linked");
    views.append(&fav_btn);
    views.append(&hist_btn);
    bar.append(&views);
    bar.append(&gtk::Separator::new(gtk::Orientation::Vertical));
    let s = shell.clone();
    let categories = button(&shell.tr("分类"), move || categories::open(s.clone(), None));
    categories.add_css_class("flat");
    bar.append(&categories);
    let origins = row(6);
    bar.append(&origins);
    let more = gtk::Popover::new();
    let actions = column(4);
    for (title, folders_only) in [("只读文件夹", true), ("酒馆", false)] {
        let (s, pop) = (shell.clone(), more.downgrade());
        actions.append(&button(&shell.tr(title), move || {
            if let Some(pop) = pop.upgrade() { pop.popdown(); }
            if folders_only { folders::open(s.clone()); } else { tavern::open(s.clone()); }
        }));
    }
    more.set_child(Some(&actions));
    bar.append(&gtk::MenuButton::builder().label(shell.tr("更多")).popover(&more).build());
    page.body.append(&bar);
    load_origins(shell.clone(), page.scope.clone(), origins.clone());

    // The GridView must own its viewport for recycling to work.
    page.scroll.set_vscrollbar_policy(gtk::PolicyType::Never);
    let status = column(8);
    page.body.append(&status);
    let selection = column(4);
    let commands = row(6);
    let cancel = gtk::Button::with_label(&shell.tr("取消选择"));
    let select = gtk::Button::with_label(&shell.tr("选择作品"));
    let count = label("");
    count.set_hexpand(true);
    let all = gtk::Button::new();
    let mark = gtk::Button::with_label(&shell.tr("标为已读"));
    let remove = gtk::Button::new();
    remove.add_css_class("destructive-action");
    let private = dim_label(&shell.tr("无痕模式下无法更改已读状态"));
    let context = row(6);
    context.append(&cancel);
    context.append(&count);
    context.append(&all);
    selection.append(&context);
    commands.append(&mark);
    commands.append(&remove);
    selection.append(&commands);
    selection.append(&private);
    selection.set_visible(false);
    page.body.append(&selection);
    let shelf = Rc::new(Shelf {
        selecting: Cell::new(false),
        selected: RefCell::default(),
        committing: Cell::new(false),
        count,
        all,
        mark,
        remove,
        select,
        origins,
        selection,
        private,
        shell: shell.clone(),
        scope: page.scope.clone(),
        favorites: Cell::new(true),
        search: search.clone(),
        list: gio::ListStore::new::<BoxedAnyObject>(),
        viewport: gtk::ScrolledWindow::builder()
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .build(),
        status,
        entries: RefCell::default(),
        matches: RefCell::default(),
        source_names: RefCell::default(),
        pending: RefCell::default(),
        loading: Cell::new(false),
    });
    shell.library.replace(Rc::downgrade(&shelf));
    for (b, enable) in [(&shelf.select, true), (&cancel, false)] {
        let weak = Rc::downgrade(&shelf);
        b.connect_clicked(move |_| {
            if let Some(shelf) = weak.upgrade() {
                shelf.set_selecting(enable);
            }
        });
    }
    let weak = Rc::downgrade(&shelf);
    shelf.all.connect_clicked(move |_| {
        if let Some(shelf) = weak.upgrade() {
            shelf.select_all();
        }
    });
    for (b, remove) in [(&shelf.remove, true), (&shelf.mark, false)] {
        let weak = Rc::downgrade(&shelf);
        b.connect_clicked(move |_| {
            if let Some(shelf) = weak.upgrade() {
                shelf.apply_selected(remove);
            }
        });
    }
    let keys = gtk::EventControllerKey::new();
    let weak = Rc::downgrade(&shelf);
    keys.connect_key_pressed(move |_, key, _, state| {
        let Some(s) = weak.upgrade().filter(|s| s.selecting.get()) else {
            return glib::Propagation::Proceed;
        };
        if key == gdk::Key::Escape {
            s.set_selecting(false);
        } else if state.contains(gdk::ModifierType::CONTROL_MASK)
            && key == gdk::Key::a
            && !gtk::prelude::GtkWindowExt::focus(&s.shell.window)
                .is_some_and(|w| w.is::<gtk::Editable>())
        {
            if s.selected.borrow().len() < s.matches.borrow().len() {
                s.select_all();
            }
        } else {
            return glib::Propagation::Proceed;
        }
        glib::Propagation::Stop
    });
    page.body.add_controller(keys);
    let factory = gtk::SignalListItemFactory::new();
    let weak = Rc::downgrade(&shelf);
    factory.connect_bind(move |_, object| {
        let Some(shelf) = weak.upgrade() else { return };
        let cell = object.downcast_ref::<gtk::ListItem>().unwrap();
        let Some(item) = cell.item().and_downcast::<BoxedAnyObject>() else {
            return;
        };
        let card = shelf.card(&item.borrow::<Rc<LibraryEntry>>());
        cell.set_child(Some(&card));
    });
    factory.connect_unbind(|_, object| {
        object
            .downcast_ref::<gtk::ListItem>()
            .unwrap()
            .set_child(gtk::Widget::NONE);
    });
    let grid = gtk::GridView::new(
        Some(gtk::NoSelection::new(Some(shelf.list.clone()))),
        Some(factory),
    );
    grid.set_min_columns(1);
    grid.add_css_class("park-library");
    grid.set_max_columns(grid_columns(&shell.app, 8));
    shelf.viewport.set_child(Some(&grid));
    page.body.append(&shelf.viewport);
    let adj = shelf.viewport.vadjustment();
    for resize in [false, true] {
        let weak = Rc::downgrade(&shelf);
        let more = move |a: &gtk::Adjustment| {
            if a.page_size() > 0. && a.value() + a.page_size() >= a.upper() - 240. {
                if let Some(shelf) = weak.upgrade() {
                    shelf.append_page();
                }
            }
        };
        if resize {
            adj.connect_changed(more);
        } else {
            adj.connect_value_changed(more);
        }
    }
    let weak = Rc::downgrade(&shelf);
    search.connect_changed(move |_| {
        if let Some(shelf) = weak.upgrade() {
            shelf.filter();
        }
    });
    page.set_search_focus(move || {
        search.grab_focus();
    });
    for (selected, current, other) in [(true, &fav_btn, &hist_btn), (false, &hist_btn, &fav_btn)] {
        let weak = Rc::downgrade(&shelf);
        let inactive = other.downgrade();
        current.connect_toggled(move |b| {
            if !b.is_active() {
                return;
            }
            let Some(shelf) = weak.upgrade() else { return };
            if shelf.committing.get() {
                if selected != shelf.favorites.get() {
                    if let Some(other) = inactive.upgrade() {
                        other.set_active(true);
                    }
                }
                return;
            }
            if shelf.favorites.replace(selected) != selected {
                shelf.selecting.set(false);
                shelf.selected.borrow_mut().clear();
                shelf.selection.set_visible(false);
                shelf.entries.borrow_mut().clear();
                shelf.matches.borrow_mut().clear();
                shelf.list.remove_all();
            }
            shelf.origins.set_visible(selected && !shelf.selecting.get());
            shelf.reload();
        });
    }
    let weak = Rc::downgrade(&shelf);
    grid.connect_map(move |grid| {
        if let Some(shelf) = weak.upgrade() {
            grid.set_max_columns(grid_columns(&shelf.shell.app, 8));
            if !shelf.favorites.get() && !shelf.loading.get() {
                shelf.reload();
            }
        }
    });
    shelf.reload();
    page.set_refresh(move || shelf.reload());
}

impl Shelf {
    pub(super) fn changed(self: &Rc<Self>, source: &str, work_id: &str, favorite: bool) {
        if !self.favorites.get() || favorite || self.loading.get() || self.committing.get() {
            self.reload();
            return;
        }
        let removed =
            |row: &Rc<LibraryEntry>| row.work.source == source && row.work.work_id == work_id;
        self.entries.borrow_mut().retain(|row| !removed(row));
        let index = self.matches.borrow().iter().position(removed);
        if let Some(i) = index {
            self.matches.borrow_mut().remove(i);
            self.selected
                .borrow_mut()
                .remove(&(source.to_owned(), work_id.to_owned()));
            if i < self.list.n_items() as usize {
                self.list.remove(i as u32);
            }
            self.update_status();
        }
    }

    pub(super) fn reload(self: &Rc<Self>) {
        if self.committing.get() {
            return;
        }
        self.scope.cancel();
        self.pending.borrow_mut().clear();
        self.loading.set(true);
        self.viewport.set_sensitive(false);
        self.selection.set_sensitive(false);
        clear(&self.status);
        self.status.append(&dim_label(&self.shell.tr("加载中…")));
        let favorites = self.favorites.get();
        let store = self.shell.app.store.clone();
        let service = self.shell.app.service.clone();
        let weak = Rc::downgrade(self);
        self.scope.run(
            move |request| {
                let mut names = HashMap::new();
                if let Ok(raw) = service.discovery_sources(request.clone()) {
                    if let Ok(list) = parse(&raw) {
                        for site in rows(&list) {
                            let key = string(site, "key");
                            let name = string(site, "name");
                            if !key.is_empty() && !name.is_empty() {
                                names.insert(key, name);
                            }
                        }
                    }
                }
                let rows = store
                    .library_shelf(favorites, &request)
                    .map_err(|_| "加载失败")?;
                let entries = rows
                    .into_iter()
                    .map(|(work, stored)| {
                        let cover = string(&stored, "cover");
                        let search_blob = collect_search_blob(&work, &stored);
                        LibraryEntry {
                            work,
                            cover,
                            search_blob,
                            stored,
                        }
                    })
                    .collect::<Vec<_>>();
                Ok((entries, names))
            },
            move |result| {
                let Some(shelf) = weak.upgrade() else { return };
                shelf.loading.set(false);
                shelf.viewport.set_sensitive(true);
                match result {
                    Ok((entries, names)) => {
                        if !names.is_empty() {
                            shelf.source_names.replace(names);
                        }
                        shelf
                            .entries
                            .replace(entries.into_iter().map(Rc::new).collect());
                        shelf.filter();
                    }
                    Err(key) => {
                        clear(&shelf.status);
                        failure(&shelf.status, &shelf.shell.app, key, move || {
                            if let Some(shelf) = weak.upgrade() {
                                shelf.reload();
                            }
                        });
                    }
                }
            },
        );
    }

    fn filter(self: &Rc<Self>) {
        if self.loading.get() {
            return;
        }
        let query = self.search.text().trim().to_lowercase();
        let matches: Vec<_> = self
            .entries
            .borrow()
            .iter()
            .filter(|row| query.is_empty() || row.search_blob.contains(&query))
            .cloned()
            .collect();
        if self.selecting.get() {
            let valid = matches.iter().map(|v| v.identity()).collect::<HashSet<_>>();
            self.selected.borrow_mut().retain(|key| valid.contains(key));
        }
        let visible = 24.max(self.list.n_items() as usize).min(matches.len());
        self.matches.replace(matches);
        // GtkGridView can retain the old child for identical GObjects after a splice.
        // A new wrapper rebinds the recycled cell even when only the selection mode changed.
        let cells = self.matches.borrow()[..visible]
            .iter()
            .cloned()
            .map(BoxedAnyObject::new)
            .collect::<Vec<_>>();
        self.list.splice(0, self.list.n_items(), &cells);
        self.update_status();
    }

    fn append_page(&self) {
        let pos = self.list.n_items() as usize;
        let entries = self.matches.borrow();
        if pos < entries.len() {
            let cells = entries[pos..(pos + 24).min(entries.len())]
                .iter()
                .cloned()
                .map(BoxedAnyObject::new)
                .collect::<Vec<_>>();
            self.list.splice(pos as u32, 0, &cells);
        }
    }

    fn update_status(self: &Rc<Self>) {
        let shell = &self.shell;
        let favorites = self.favorites.get();
        clear(&self.status);
        let total = self.entries.borrow().len();
        let count = self.matches.borrow().len();
        let filtered = !self.search.text().trim().is_empty();
        self.update_selection();
        if total > 0 && !self.selecting.get() {
            let header = row(8);
            let number = if filtered {
                format!("{count}/{total}")
            } else {
                total.to_string()
            };
            let caption = dim_label(&shell.tr("{value0} 部作品").replace("{value0}", &number));
            caption.set_hexpand(true);
            header.append(&caption);
            self.select.set_sensitive(count > 0);
            header.append(&self.select);
            if !favorites && !filtered {
                let rows = self
                    .entries
                    .borrow()
                    .iter()
                    .filter_map(|e| {
                        e.work
                            .history_ms
                            .map(|stamp| (e.work.source.clone(), e.work.work_id.clone(), stamp))
                    })
                    .collect();
                header.append(&self.remove_visits(rows, true));
            }
            self.status.append(&header);
        }
        if count == 0 {
            let text = shell.tr(if total > 0 {
                "没有匹配的记录"
            } else if favorites {
                "还没有收藏"
            } else {
                "暂无浏览记录"
            });
            let icon = if total > 0 {
                "edit-find-symbolic"
            } else if favorites {
                "starred-symbolic"
            } else {
                "document-open-recent-symbolic"
            };
            self.status.append(&page_message(icon, &text));
            if favorites && total == 0 {
                let hint = dim_label(&shell.tr("在作品详情页点“收藏”，作品就会出现在这里"));
                hint.set_halign(gtk::Align::Center);
                hint.set_justify(gtk::Justification::Center);
                self.status.append(&hint);
            }
        }
    }

    fn set_selecting(self: &Rc<Self>, enabled: bool) {
        if self.committing.get() || self.loading.get() {
            return;
        }
        self.selecting.set(enabled);
        self.selected.borrow_mut().clear();
        self.filter();
        if enabled {
            self.all.grab_focus();
        } else {
            self.select.grab_focus();
        }
    }

    fn select_all(self: &Rc<Self>) {
        if self.committing.get() || self.loading.get() {
            return;
        }
        let mut selected = self.selected.borrow_mut();
        let matches = self.matches.borrow();
        if selected.len() == matches.len() {
            selected.clear();
        } else {
            selected.extend(matches.iter().map(|v| v.identity()));
        }
        drop(selected);
        drop(matches);
        self.filter();
    }

    fn update_selection(&self) {
        let active = self.selecting.get();
        self.selection.set_visible(active);
        self.origins.set_visible(self.favorites.get() && !active);
        if !active {
            return;
        }
        let n = self.selected.borrow().len();
        let total = self.matches.borrow().len();
        let favorites = self.favorites.get();
        let private = self.shell.app.incognito();
        self.selection
            .set_sensitive(!self.loading.get() && !self.committing.get());
        self.count.set_text(
            &self
                .shell
                .tr("已选 {count}")
                .replace("{count}", &n.to_string()),
        );
        self.all
            .set_label(&self.shell.tr(if total > 0 && n == total {
                "取消全选"
            } else {
                "全选"
            }));
        self.all.set_sensitive(total > 0);
        self.mark.set_visible(favorites);
        self.mark.set_sensitive(n > 0 && !private);
        self.private.set_visible(favorites && private);
        self.remove
            .set_label(&self.shell.tr(if favorites { "取消收藏" } else { "移除" }));
        self.remove.set_sensitive(n > 0);
    }

    fn apply_selected(self: &Rc<Self>, remove: bool) {
        let s = self.shell.clone();
        let favorites = self.favorites.get();
        if self.loading.get()
            || self.committing.get()
            || !self.selecting.get()
            || (!remove && (!favorites || s.app.incognito()))
        {
            return;
        }
        let ids = self.selected.borrow().clone();
        let mut preview = Vec::new();
        let entries: Vec<_> = self
            .matches
            .borrow()
            .iter()
            .filter_map(|entry| {
                let (source, work) = entry.identity();
                if !ids.contains(&(source.clone(), work.clone())) {
                    return None;
                }
                if remove && preview.len() < 3 {
                    preview.push(if favorites {
                        entry.work.title.clone()
                    } else {
                        entry.history_label()
                    });
                }
                Some((source, work, entry.work.history_ms))
            })
            .collect();
        if ids.is_empty() || ids.len() != entries.len() {
            return;
        }
        let shelf = self.clone();
        let token = self.scope.token();
        glib::spawn_future_local(async move {
            if remove {
                let n = entries.len().to_string();
                let title = if favorites {
                    s.tr("取消收藏 {value0} 部作品？").replace("{value0}", &n)
                } else {
                    s.tr("删除选中的历史记录？")
                };
                if entries.len() > preview.len() {
                    preview.push("…".into());
                }
                let detail = if favorites {
                    preview.join("\n")
                } else {
                    format!(
                        "{}\n{}\n\n{}",
                        s.tr("已选 {count}").replace("{count}", &n),
                        s.tr("从继续阅读与历史中移除，章节的已读状态会保留。"),
                        preview.join("\n")
                    )
                };
                let dlg = gtk::AlertDialog::builder()
                    .message(title)
                    .detail(detail)
                    .buttons([
                        s.tr("取消"),
                        s.tr(if favorites { "取消收藏" } else { "移除" }),
                    ])
                    .cancel_button(0)
                    .default_button(0)
                    .build();
                if dlg.choose_future(Some(&s.window)).await != Ok(1) {
                    return;
                }
            }
            if !shelf.scope.current(&token)
                || shelf.favorites.get() != favorites
                || *shelf.selected.borrow() != ids
                || !shelf.selecting.get()
                || shelf.committing.replace(true)
            {
                return;
            }
            shelf.update_selection();
            shelf.viewport.set_sensitive(false);
            shelf.search.set_sensitive(false);
            let store = s.app.store.clone();
            shelf.scope.clone().run(
                move |_| {
                    if favorites {
                        let works = entries
                            .into_iter()
                            .map(|(source, work, _)| park_ffi::FavoriteIdentity { source, work })
                            .collect();
                        let edit = if remove {
                            park_ffi::FavoriteEdit::Remove
                        } else {
                            park_ffi::FavoriteEdit::MarkRead
                        };
                        store
                            .edit_favorites(works, edit)
                            .map_err(|_| "批量操作失败，请重试")
                    } else {
                        let rows = entries
                            .into_iter()
                            .map(|(source, work, stamp)| {
                                Ok(park_ffi::HistoryPosition {
                                    source,
                                    work,
                                    time_ms: stamp.ok_or("历史记录已变化，本次未删除。请核对后重试。")?,
                                    chapter_title: None,
                                    page_count: 0,
                                    position: None,
                                })
                            })
                            .collect::<UiResult<_>>()?;
                        store
                            .remove_history_positions(rows)
                            .map_err(|error| match error {
                                park_ffi::StorageError::Conflict => "历史记录已变化，本次未删除。请核对后重试。",
                                _ => "批量操作失败，请重试",
                            })
                    }
                },
                move |result| {
                    shelf.committing.set(false);
                    shelf.viewport.set_sensitive(true);
                    shelf.search.set_sensitive(true);
                    match result {
                        Ok(()) => {
                            shelf.selecting.set(false);
                            shelf.selected.borrow_mut().clear();
                            shelf.selection.set_visible(false);
                            s.toast(&s.tr("完成"));
                            shelf.reload();
                        }
                        Err(key) => {
                            if key == "历史记录已变化，本次未删除。请核对后重试。" {
                                shelf.selected.borrow_mut().clear();
                                shelf.reload();
                            }
                            shelf.update_selection();
                            s.toast(&s.tr(key));
                        }
                    }
                },
            );
        });
    }

    fn card(self: &Rc<Self>, entry: &LibraryEntry) -> gtk::Box {
        let shell = &self.shell;
        let work = &entry.work;
        let favorites = self.favorites.get();
        let data_saving = shell.app.data_saving();
        let outer = column(6);
        outer.add_css_class("park-card-box");
        outer.set_halign(gtk::Align::Center);
        let card_w = 176;
        let card_h = 240;

        let open_btn = gtk::Button::new();
        open_btn.add_css_class("flat");
        let inner = column(6);
        let domain = work.content_domain.as_deref().unwrap_or("");
        let book = work.media == "novel"
            && entry.cover.is_empty()
            && entry.stored["coverBlurred"] != true
            && !shell.app.pref_bool("blurCovers");
        if book {
            inner.append(&browse::covers::library_jacket(
                &work,
                &entry.stored,
                card_w,
                card_h,
            ));
        } else if !entry.cover.is_empty() && !data_saving {
            let picture = gtk::Picture::new();
            let frame = gtk::Overlay::new();
            frame.set_size_request(card_w, card_h);
            frame.add_css_class("park-cover-frame");
            frame.add_overlay(&picture);
            inner.append(&frame);
            picture.set_can_shrink(true);
            picture.set_content_fit(gtk::ContentFit::Contain);
            let schedule = self.pending.borrow().is_empty();
            self.pending
                .borrow_mut()
                .push((work.source.clone(), picture, entry.cover.clone()));
            if schedule {
                let weak = Rc::downgrade(self);
                glib::idle_add_local_once(move || {
                    if let Some(shelf) = weak.upgrade() {
                        let mut jobs = shelf.pending.take();
                        jobs.retain(|(_, picture, _)| picture.root().is_some());
                        load_multi_source_covers(&shelf.shell.app, &shelf.scope, jobs);
                    }
                });
            }
        } else {
            inner.append(&make_cover_placeholder(card_w, card_h, domain, &work.media));
        }

        if !book {
            let title_lbl = label(&work.title);
            if !matches!(work.source.as_str(), "local" | "tavern-session") && work.media != "bundle"
            {
                browse::translate_visible(shell, &title_lbl);
            }
            title_lbl.add_css_class("park-card-title");
            title_lbl.set_lines(if work.media == "game" { 3 } else { 2 });
            title_lbl.set_ellipsize(gtk::pango::EllipsizeMode::End);
            title_lbl.set_width_chars(16);
            title_lbl.set_max_width_chars(22);
            inner.append(&title_lbl);
        }

        let source_label = match work.source.as_str() {
            "local" => shell.tr("本地"),
            "tavern-session" => shell.tr("酒馆"),
            key => self
                .source_names
                .borrow()
                .get(key)
                .cloned()
                .unwrap_or_else(|| key.to_owned()),
        };
        let mut meta_parts = vec![source_label];
        if !work.category_names.is_empty() {
            meta_parts.push(work.category_names.join(" · "));
        } else if !favorites {
            if let Some(ch) = work
                .history_chapter
                .as_deref()
                .filter(|s| !s.is_empty() && *s != "_")
            {
                meta_parts.push(ch.to_owned());
            }
            if work.history_page > 0 {
                meta_parts.push(format!("P{}", work.history_page + 1));
            }
        }
        let sub = label(&meta_parts.join(" · "));
        sub.add_css_class("park-card-meta");
        sub.set_lines(1);
        sub.set_ellipsize(gtk::pango::EllipsizeMode::End);
        sub.set_max_width_chars(20);
        inner.append(&sub);
        if self.selecting.get() {
            // Recycled grid cells always derive their check state from the live selection.
            let check = gtk::CheckButton::new();
            check.set_child(Some(&inner));
            check.set_tooltip_text(Some(&work.title));
            let id = entry.identity();
            check.set_active(self.selected.borrow().contains(&id));
            let weak = Rc::downgrade(self);
            check.connect_toggled(move |b| {
                let Some(s) = weak.upgrade() else { return };
                if b.is_active() {
                    s.selected.borrow_mut().insert(id.clone());
                } else {
                    s.selected.borrow_mut().remove(&id);
                }
                s.update_selection();
            });
            outer.append(&check);
            return outer;
        }
        open_btn.set_child(Some(&inner));
        open_btn.set_tooltip_text(Some(&work.title));

        let open_action: Rc<dyn Fn()> = {
            let s = shell.clone();
            let source = work.source.clone();
            let work_id = work.work_id.clone();
            let title = work.title.clone();
            Rc::new(move || {
                if source == "local" {
                    let key = ChapterKey {
                        source: source.clone(),
                        work_id: work_id.clone(),
                        chapter_id: "_".into(),
                    };
                    offline_reader(&s.window, s.app.clone(), key, title.clone());
                } else if source == "tavern-session" {
                    tavern::session(s.clone(), work_id.clone(), &title);
                } else {
                    browse::stored(s.clone(), &source, &work_id);
                }
            })
        };
        {
            let action = open_action.clone();
            open_btn.connect_clicked(move |_| action());
        }

        let card_overlay = gtk::Overlay::new();
        card_overlay.set_child(Some(&open_btn));

        if work.favorite || (!favorites && work.history_ms.is_some()) {
            let pop = gtk::Popover::new();
            let pop_box = column(2);
            margins(&pop_box, 4);
            if work.favorite {
                let (s, id, p) = (
                    shell.clone(),
                    (work.source.clone(), work.work_id.clone()),
                    pop.downgrade(),
                );
                let cat_item = button(&shell.tr("分类"), move || {
                    if let Some(p) = p.upgrade() {
                        p.popdown();
                    }
                    categories::open(s.clone(), Some(id.clone()));
                });
                cat_item.add_css_class("flat");
                cat_item.add_css_class("park-menu-btn");
                pop_box.append(&cat_item);
            }
            if !favorites {
                if let Some(stamp) = work.history_ms {
                    let rem = self.remove_visits(
                        vec![(work.source.clone(), work.work_id.clone(), stamp)],
                        false,
                    );
                    let p = pop.downgrade();
                    rem.connect_clicked(move |_| {
                        if let Some(p) = p.upgrade() {
                            p.popdown();
                        }
                    });
                    rem.add_css_class("flat");
                    rem.add_css_class("park-menu-btn");
                    pop_box.append(&rem);
                }
            }
            pop.set_child(Some(&pop_box));
            let more_btn = gtk::MenuButton::builder()
                .icon_name("view-more-symbolic")
                .popover(&pop)
                .tooltip_text(&shell.tr("更多"))
                .halign(gtk::Align::End)
                .valign(gtk::Align::End)
                .margin_end(2)
                .margin_bottom(2)
                .build();
            more_btn.add_css_class("flat");
            card_overlay.add_overlay(&more_btn);
        }
        outer.append(&card_overlay);

        let mut menu_item = if entry.stored.is_object() {
            entry.stored.clone()
        } else {
            json!({"id": work.work_id, "title": work.title, "cover": entry.cover})
        };
        if string(&menu_item, "id").is_empty() {
            menu_item["id"] = json!(work.work_id);
        }
        if string(&menu_item, "title").is_empty() {
            menu_item["title"] = json!(work.title);
        }
        let hide_ref = outer.downgrade();
        attach_work_menu(
            &outer,
            shell.clone(),
            work.source.clone(),
            menu_item,
            open_action,
            Some(Rc::new(move |visible| {
                if let Some(w) = hide_ref.upgrade() {
                    w.set_visible(visible);
                }
            })),
        );
        outer
    }

    fn remove_visits(self: &Rc<Self>, rows: Vec<(String, String, i64)>, all: bool) -> gtk::Button {
        let caption = self.shell.tr(if all { "清空历史" } else { "移除" });
        let weak: Weak<Self> = Rc::downgrade(self);
        button(&caption, move || {
            let Some(shelf) = weak.upgrade() else { return };
            let rows_to_remove = rows.clone();
            let s = shelf.shell.clone();
            let token = shelf.scope.token();
            glib::spawn_future_local(async move {
                let mut detail = s.tr("从继续阅读与历史中移除，章节的已读状态会保留。");
                if all {
                    detail = format!(
                        "{} · {}\n{}",
                        s.tr("全部"),
                        s.tr("{value0} 部作品")
                            .replace("{value0}", &rows_to_remove.len().to_string()),
                        detail
                    );
                }
                if !all {
                    let [(source, work, time)] = rows_to_remove.as_slice() else {
                        return;
                    };
                    let entries = shelf.entries.borrow();
                    let Some(entry) = entries.iter().find(|entry| {
                        entry.work.source == *source
                            && entry.work.work_id == *work
                            && entry.work.history_ms == Some(*time)
                    }) else {
                        s.toast(&s.tr("历史记录已变化，本次未删除。请核对后重试。"));
                        return;
                    };
                    detail = format!("{detail}\n\n{}", entry.history_label());
                }
                let dlg = gtk::AlertDialog::builder()
                    .message(s.tr(if all {
                        "清空历史记录？"
                    } else {
                        "移除"
                    }))
                    .detail(detail)
                    .buttons([s.tr("取消"), s.tr(if all { "清空" } else { "移除" })])
                    .cancel_button(0)
                    .default_button(0)
                    .build();
                if dlg.choose_future(Some(&s.window)).await != Ok(1) || !shelf.scope.current(&token)
                {
                    return;
                }
                let store = s.app.store.clone();
                shelf.scope.clone().run(
                    move |_| {
                        let entries = rows_to_remove
                            .into_iter()
                            .map(|(source, work, time_ms)| park_ffi::HistoryPosition {
                                source,
                                work,
                                time_ms,
                                chapter_title: None,
                                page_count: 0,
                                position: None,
                            })
                            .collect();
                        store
                            .remove_history_positions(entries)
                            .map_err(|error| match error {
                                park_ffi::StorageError::Conflict => "历史记录已变化，本次未删除。请核对后重试。",
                                _ => "操作失败，请重试",
                            })
                    },
                    move |result| match result {
                        Err(key) => {
                            if key == "历史记录已变化，本次未删除。请核对后重试。" {
                                shelf.reload();
                            }
                            s.toast(&s.tr(key));
                        }
                        Ok(_) => {
                            s.toast(&s.tr("完成"));
                            shelf.reload();
                        }
                    },
                );
            });
        })
    }
}
