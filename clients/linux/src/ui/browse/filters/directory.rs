use super::*;

pub(in crate::ui::browse) struct Directory {
    pub(super) key: String,
    pub(super) item: Value,
    pub(super) multi: bool,
    pub(in crate::ui::browse) first: bool,
    pub(in crate::ui::browse) label: String,
    pub(in crate::ui::browse) keys: HashSet<String>,
}

pub(in crate::ui::browse) fn directory(c: &Catalog) -> Option<Directory> {
    let declaration = &c.channel()["directory"];
    let first = match declaration["mode"].as_str()? {
        "page" => true,
        "shortcut" => false,
        _ => return None,
    };
    let key = declaration["option"].as_str()?.to_string();
    let item = c.fields().iter().find(|v| v["key"] == key)?;
    let multi = match item["type"].as_str().unwrap_or("select") {
        "multi" => true,
        "select" => false,
        _ => return None,
    };
    let mut keys = HashSet::from([key.clone()]);
    loop {
        let count = keys.len();
        for field in c.fields() {
            if keys.contains(&string(field, "key")) {
                keys.extend(
                    rows(&field["dependsOn"])
                        .iter()
                        .filter_map(Value::as_str)
                        .map(String::from),
                );
            }
        }
        if keys.len() == count {
            break;
        }
    }
    let label = item["label"]
        .as_str()
        .filter(|s| !s.is_empty())
        .unwrap_or("分类")
        .to_string();
    Some(Directory {
        key,
        item: item.clone(),
        multi,
        first,
        label,
        keys,
    })
}

pub(in crate::ui::browse) fn show_directory(
    c: Rc<Catalog>,
    body: &gtk::Box,
    d: Directory,
    inline: bool,
) {
    let header = row(8);
    if inline && c.shell.tr(&d.label) != c.shell.tr(&string(c.channel(), "label")) {
        let title = section_heading(&c.shell.tr(&d.label));
        title.set_hexpand(true);
        header.append(&title);
    }
    if !inline && c.manifest["capabilities"]["search"] == true {
        let current = c.clone();
        header.append(&button(&c.shell.tr("搜索作品"), move || {
            open_site_search(&current)
        }));
    }
    let area = column(12);
    let apply = gtk::Button::new();
    let clear_choices = d
        .multi
        .then(|| gtk::Button::with_label(&c.shell.tr("清除本组")));
    if let Some(reset) = &clear_choices {
        apply.add_css_class("suggested-action");
        header.append(reset);
        header.append(&apply);
    }
    if header.first_child().is_some() {
        if inline {
            header.set_margin_bottom(6);
        }
        body.append(&header);
    }
    body.append(&area);
    let editor = Rc::new(Editor {
        draft: RefCell::new(c.options.borrow().clone()),
        options: c.fields().to_vec(),
        catalog: c.clone(),
        area: area.clone(),
        scope: Scope::default(),
        cache: Cache::default(),
        directory: Some(d),
        clear_choices,
        active_choices: glib::WeakRef::new(),
        blocked: RefCell::default(),
        apply: apply.clone(),
    });
    if let Some(reset) = &editor.clear_choices {
        let weak = Rc::downgrade(&editor);
        reset.connect_clicked(move |_| {
            let Some(editor) = weak.upgrade() else { return };
            let Some(d) = &editor.directory else { return };
            // Include checked rows outside the current lookup. Keep its term visible.
            let term = editor.catalog.lookup.upgrade().map(|input| input.text());
            editor.update_draft(&d.key, json!([]));
            editor.render();
            if let (Some(input), Some(text)) = (editor.catalog.lookup.upgrade(), term) {
                input.set_text(&text);
            }
        });
    }
    let weak = Rc::downgrade(&editor);
    apply.connect_clicked(move |_| {
        if let Some(editor) = weak.upgrade() {
            let Some(d) = &editor.directory else { return };
            let selected = editor.selected(&d.item);
            let caption = if rows(&selected).is_empty() {
                editor.catalog.shell.tr("全部")
            } else {
                editor
                    .catalog
                    .shell
                    .tr("已选 {count}")
                    .replace("{count}", &rows(&selected).len().to_string())
            };
            editor.results(&caption);
        }
    });
    editor.render();
    // The directory remains mounted beneath the result page, preserving its query and position.
    let scope = editor.scope.clone();
    area.connect_unrealize(move |area| {
        scope.cancel();
        clear(area);
    });
}

impl Editor {
    fn results(&self, caption: &str) {
        if !self.blocked.borrow().is_empty() {
            return;
        }
        let c = &self.catalog;
        let page = c.shell.page(caption, false);
        let list = Catalog::new(
            c.shell.clone(),
            page,
            c.manifest.clone(),
            c.feed.borrow().clone(),
            false,
        );
        list.options.replace(self.draft.borrow().clone());
        list.common.replace(c.common.borrow().clone());
        list.preset.replace(c.preset.borrow().clone());
        list.filters.replace(c.filters.borrow().clone());
        list.list_layout.set(c.list_layout.get());
        list.mount();
        list.reload();
    }

    pub(super) fn single_directory(
        self: &Rc<Self>,
        field: &gtk::Box,
        opt: &Value,
        values: &[Value],
    ) {
        let input = gtk::SearchEntry::new();
        if values.len() > 8 {
            self.prepare_lookup(&input, opt);
            input.set_hexpand(false);
            input.set_width_request(320);
            input.set_halign(gtk::Align::Start);
            field.append(&input);
        }
        let grid = gtk::FlowBox::builder()
            .selection_mode(gtk::SelectionMode::None)
            .homogeneous(true)
            .min_children_per_line(1)
            .max_children_per_line(4)
            .column_spacing(10)
            .row_spacing(10)
            .build();
        grid.add_css_class("park-directory-grid");
        field.append(&grid);
        let mut choices = Vec::new();
        for choice in values {
            let name = string(choice, "label");
            let title = if opt["dynamic"] == true {
                name
            } else {
                self.catalog.shell.tr(&name)
            };
            let caption = title.clone();
            let (k, value, editor) = (string(opt, "key"), choice["value"].clone(), self.clone());
            let open = button(&title, move || {
                if !editor.blocked.borrow().is_empty() {
                    return;
                }
                editor.change(&k, value.clone());
                editor.results(&caption);
            });
            open.add_css_class("park-directory-item");
            open.set_halign(gtk::Align::Fill);
            if let Some(text) = open.child().and_downcast::<gtk::Label>() {
                text.set_wrap(true);
                text.set_xalign(0.);
            }
            open.set_sensitive(self.apply.is_sensitive());
            self.apply
                .bind_property("sensitive", &open, "sensitive")
                .sync_create()
                .build();
            let child = gtk::FlowBoxChild::new();
            child.set_child(Some(&open));
            grid.insert(&child, -1);
            choices.push((title.to_lowercase(), child));
        }
        attach_lookup(&self.catalog.shell, &input, field, choices);
    }
}

impl Editor {
    pub(super) fn prepare_lookup(&self, input: &gtk::SearchEntry, opt: &Value) {
        let shell = &self.catalog.shell;
        let label = shell.tr(&string(opt, "label"));
        let hint = shell.tr("在{category}中搜索").replace("{category}", &label);
        input.set_placeholder_text(Some(&hint));
        input.update_property(&[gtk::accessible::Property::Label(&hint)]);
        input.set_margin_bottom(8);
        if self.directory.is_some() {
            self.catalog.lookup.set(Some(input));
        }
    }
}

pub(super) fn attach_lookup<W: IsA<gtk::Widget> + 'static>(
    shell: &Shell,
    search: &gtk::SearchEntry,
    field: &gtk::Box,
    choices: Vec<(String, W)>,
) {
    let empty = dim_label(&shell.tr("没有匹配的记录"));
    empty.set_visible(false);
    field.append(&empty);
    search.connect_search_changed(move |entry| {
        let term = entry.text().trim().to_lowercase();
        let mut any = false;
        for (title, item) in &choices {
            let matched = title.contains(&term);
            item.set_visible(matched);
            any |= matched;
        }
        empty.set_visible(!any);
    });
}
