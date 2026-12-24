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

pub(super) struct Shelf {
    shell: Rc<Shell>,
    scope: Scope,
    favorites: Cell<bool>,
    search: gtk::SearchEntry,
    list: gio::ListStore,
    status: gtk::Box,
    entries: RefCell<Vec<BoxedAnyObject>>,
    matches: RefCell<Vec<BoxedAnyObject>>,
    pending: RefCell<Vec<(String, gtk::Picture, String)>>,
    loading: Cell<bool>,
}

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("书库"), true);
    let top = row(8);
    let bar = row(6);
    let search = gtk::SearchEntry::new();
    search.set_hexpand(true);
    search.set_placeholder_text(Some(&shell.tr("搜索作品名、标签或作者")));
    top.append(&search);
    page.body.append(&top);

    let fav_btn = gtk::Button::with_label(&shell.tr("收藏"));
    fav_btn.add_css_class("park-pill");
    let hist_btn = gtk::Button::with_label(&shell.tr("最近阅读"));
    hist_btn.add_css_class("park-pill");
    bar.append(&fav_btn);
    bar.append(&hist_btn);
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("分类"), move || {
        categories::open(s.clone(), None)
    }));
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("只读文件夹"), move || {
        folders::open(s.clone())
    }));
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("酒馆"), move || {
        tavern::open(s.clone())
    }));
    page.body.append(&bar);

    // The GridView must own its viewport for recycling to work.
    page.scroll.set_vscrollbar_policy(gtk::PolicyType::Never);
    let status = column(8);
    page.body.append(&status);
    let shelf = Rc::new(Shelf {
        shell: shell.clone(),
        scope: page.scope.clone(),
        favorites: Cell::new(true),
        search: search.clone(),
        list: gio::ListStore::new::<BoxedAnyObject>(),
        status,
        entries: RefCell::default(),
        matches: RefCell::default(),
        pending: RefCell::default(),
        loading: Cell::new(false),
    });
    shell.library.replace(Rc::downgrade(&shelf));
    let factory = gtk::SignalListItemFactory::new();
    let weak = Rc::downgrade(&shelf);
    factory.connect_bind(move |_, object| {
        let Some(shelf) = weak.upgrade() else { return };
        let cell = object.downcast_ref::<gtk::ListItem>().unwrap();
        let Some(item) = cell.item().and_downcast::<BoxedAnyObject>() else {
            return;
        };
        let card = shelf.card(&item.borrow::<LibraryEntry>());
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
    let viewport = gtk::ScrolledWindow::builder()
        .child(&grid)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .vexpand(true)
        .build();
    page.body.append(&viewport);
    let adj = viewport.vadjustment();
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
    search.connect_search_changed(move |_| {
        if let Some(shelf) = weak.upgrade() {
            shelf.filter();
        }
    });
    page.set_search_focus(move || {
        search.grab_focus();
    });
    fav_btn.add_css_class("park-tab-active");
    for (selected, current, other) in [(true, &fav_btn, &hist_btn), (false, &hist_btn, &fav_btn)] {
        let weak = Rc::downgrade(&shelf);
        let inactive = other.downgrade();
        current.connect_clicked(move |b| {
            let Some(shelf) = weak.upgrade() else { return };
            b.add_css_class("park-tab-active");
            if let Some(other) = inactive.upgrade() {
                other.remove_css_class("park-tab-active");
            }
            if shelf.favorites.replace(selected) != selected {
                shelf.entries.borrow_mut().clear();
                shelf.matches.borrow_mut().clear();
                shelf.list.remove_all();
            }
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
        if !self.favorites.get() || favorite || self.loading.get() {
            self.reload();
            return;
        }
        let removed = |entry: &BoxedAnyObject| {
            let row = entry.borrow::<LibraryEntry>();
            row.work.source == source && row.work.work_id == work_id
        };
        self.entries.borrow_mut().retain(|row| !removed(row));
        let index = self.matches.borrow().iter().position(removed);
        if let Some(i) = index {
            self.matches.borrow_mut().remove(i);
            if i < self.list.n_items() as usize {
                self.list.remove(i as u32);
            }
            self.update_status();
        }
    }

    pub(super) fn reload(self: &Rc<Self>) {
        self.scope.cancel();
        self.pending.borrow_mut().clear();
        self.loading.set(true);
        clear(&self.status);
        self.status.append(&dim_label(&self.shell.tr("加载中…")));
        let favorites = self.favorites.get();
        let store = self.shell.app.store.clone();
        let weak = Rc::downgrade(self);
        self.scope.run(
            move |request| {
                let rows = store
                    .library_shelf(favorites, &request)
                    .map_err(|_| "加载失败")?;
                Ok(rows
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
                    .collect::<Vec<_>>())
            },
            move |result| {
                let Some(shelf) = weak.upgrade() else { return };
                shelf.loading.set(false);
                match result {
                    Ok(entries) => {
                        shelf
                            .entries
                            .replace(entries.into_iter().map(BoxedAnyObject::new).collect());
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
            .filter(|row| {
                query.is_empty() || row.borrow::<LibraryEntry>().search_blob.contains(&query)
            })
            .cloned()
            .collect();
        let visible = 24.max(self.list.n_items() as usize).min(matches.len());
        self.matches.replace(matches);
        self.list
            .splice(0, self.list.n_items(), &self.matches.borrow()[..visible]);
        self.update_status();
    }

    fn append_page(&self) {
        let pos = self.list.n_items() as usize;
        let entries = self.matches.borrow();
        if pos < entries.len() {
            self.list
                .splice(pos as u32, 0, &entries[pos..(pos + 24).min(entries.len())]);
        }
    }

    fn update_status(self: &Rc<Self>) {
        let shell = &self.shell;
        let favorites = self.favorites.get();
        clear(&self.status);
        let total = self.entries.borrow().len();
        let count = self.matches.borrow().len();
        let filtered = !self.search.text().trim().is_empty();
        if total > 0 {
            let header = row(8);
            let number = if filtered {
                format!("{count}/{total}")
            } else {
                total.to_string()
            };
            let caption = dim_label(&shell.tr("{value0} 部作品").replace("{value0}", &number));
            caption.set_hexpand(true);
            header.append(&caption);
            if !favorites && !filtered {
                let rows = self
                    .entries
                    .borrow()
                    .iter()
                    .filter_map(|entry| {
                        let e = entry.borrow::<LibraryEntry>();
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
            let empty = dim_label(&shell.tr(if total > 0 {
                "没有匹配的记录"
            } else if favorites {
                "还没有收藏"
            } else {
                "暂无浏览记录"
            }));
            empty.set_halign(gtk::Align::Center);
            empty.set_margin_top(32);
            self.status.append(&empty);
            if favorites && total == 0 {
                let hint = dim_label(&shell.tr("在作品详情页点“收藏”，作品就会出现在这里"));
                hint.set_halign(gtk::Align::Center);
                self.status.append(&hint);
            }
        }
    }

    fn card(self: &Rc<Self>, entry: &LibraryEntry) -> gtk::Box {
        let shell = &self.shell;
        let work = &entry.work;
        let favorites = self.favorites.get();
        let data_saving = shell.app.data_saving();
        let outer = column(6);
        outer.add_css_class("park-card-box");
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
            title_lbl.add_css_class("park-card-title");
            title_lbl.set_lines(if work.media == "game" { 3 } else { 2 });
            title_lbl.set_ellipsize(gtk::pango::EllipsizeMode::End);
            title_lbl.set_width_chars(16);
            title_lbl.set_max_width_chars(22);
            inner.append(&title_lbl);
        }

        let mut meta_parts = vec![work.source.clone()];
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
        outer.append(&open_btn);

        let footer = row(6);
        if work.favorite {
            let (s, id) = (shell.clone(), (work.source.clone(), work.work_id.clone()));
            let cat_btn = button(&shell.tr("分类"), move || {
                categories::open(s.clone(), Some(id.clone()))
            });
            cat_btn.add_css_class("park-chip");
            footer.append(&cat_btn);
        }
        if !favorites {
            if let Some(stamp) = work.history_ms {
                let rem = self.remove_visits(
                    vec![(work.source.clone(), work.work_id.clone(), stamp)],
                    false,
                );
                rem.add_css_class("park-chip");
                footer.append(&rem);
            }
        }
        if footer.first_child().is_some() {
            outer.append(&footer);
        }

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
                            .map_err(|_| "操作失败，请重试")
                    },
                    move |result| match result {
                        Err(key) => s.toast(&s.tr(key)),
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
