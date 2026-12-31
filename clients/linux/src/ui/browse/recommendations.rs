use super::*;

pub(super) fn show(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, item: &Value) {
    let group = |heading: &str, items: &[Value], remote: bool| {
        if items.is_empty() && !remote {
            return;
        }
        let actions = column(6);
        let section = Rc::new(Section {
            shell: shell.clone(),
            scope: page.scope.clone(),
            manifest: manifest.clone(),
            id: string(item, "id"),
            grid: card_grid(&shell.app, false),
            actions: actions.downgrade(),
            seen: RefCell::new(HashSet::new()),
            clips: is_short_list(&manifest).then(ShortList::default),
            size: Cell::new(None),
        });
        let visible = section.append(items);
        if section.size.get().is_none() && !remote {
            return;
        }
        page.body.append(&section_heading(heading));
        short_video_button(&shell, &page.body, &manifest, &visible, None, section.clips.as_ref());
        page.body.append(&section.grid);
        if remote {
            page.body.append(&actions);
            section.load(1, Value::Null);
        }
    };
    group(&shell.tr("同系列"), rows(&item["series"]), false);
    let related = shell.tr("相关作品");
    for section in rows(&item["relatedSections"]) {
        let name = section["title"].as_str().filter(|s| !s.trim().is_empty());
        let heading = name.map(|title| shell.tr(title));
        group(heading.as_deref().unwrap_or(&related), rows(&section["items"]), false);
    }
    group(
        &related,
        rows(&item["related"]),
        manifest["capabilities"]["related"] == true && item["relatedAvailable"] != false,
    );
}

struct Section {
    shell: Rc<Shell>,
    scope: Scope,
    manifest: Rc<Value>,
    id: String,
    grid: gtk::FlowBox,
    actions: glib::WeakRef<gtk::Box>,
    seen: RefCell<HashSet<String>>,
    clips: Option<ShortList>,
    size: Cell<Option<(i32, i32)>>,
}

impl Section {
    fn append(&self, items: &[Value]) -> Vec<Value> {
        let source = string(&self.manifest, "key");
        let mut seen = self.seen.borrow_mut();
        let works: Vec<_> = items
            .iter()
            .filter(|item| {
                let id = string(item, "id");
                !id.trim().is_empty() && seen.insert(id) && !blocked(&self.shell, &source, item)
            })
            .cloned()
            .collect();
        if works.is_empty() {
            return works;
        }
        let (w, h) = self
            .size
            .get()
            .unwrap_or_else(|| card_dimensions(&self.manifest, &works));
        self.size.set(Some((w, h)));
        let covers = Covers::default();
        if let Some(clips) = &self.clips {
            clips.borrow_mut().0.extend(works.iter().cloned());
        }
        for work in &works {
            let card = browse_card(&self.shell, &self.manifest, work, w, h, false, &covers, self.clips.as_ref());
            self.grid.insert(&card, -1);
        }
        load_source_covers(
            &self.shell.app,
            &self.scope,
            source,
            covers,
            Default::default(),
        );
        works
    }

    fn load(self: &Rc<Self>, number: u64, cursor: Value) {
        let Some(actions) = self.actions.upgrade() else {
            return;
        };
        inline_loading(&actions, &self.shell.app);
        let section = self.clone();
        read_scoped(
            self.shell.clone(),
            self.scope.clone(),
            string(&self.manifest, "key"),
            BrowseMethod::Related,
            json!([self.id, {"page":number, "cursor":cursor}]),
            true,
            move |result| {
                clear(&actions);
                let data = match result {
                    Ok(data) => data,
                    Err(error) => {
                        let retry = section.clone();
                        failure(&actions, &section.shell.app, error, move || {
                            retry.load(number, cursor.clone())
                        });
                        return;
                    }
                };
                if data["reset"] == true {
                    section.grid.remove_all();
                    section.size.set(None);
                    section.seen.borrow_mut().clear();
                }
                let previous = section.seen.borrow().len();
                section.append(rows(&data["items"]));
                let next = data["cursor"].clone();
                if data["hasNext"] == true
                    && (next.is_null() || next != cursor)
                    && (number == 1 || section.seen.borrow().len() > previous)
                {
                    let more = section.clone();
                    actions.append(&button(&section.shell.tr("加载更多"), move || {
                        more.load(number + 1, next.clone())
                    }));
                } else if section.size.get().is_none() {
                    actions.append(&dim_label(&section.shell.tr("暂无内容")));
                }
            },
        );
    }
}
