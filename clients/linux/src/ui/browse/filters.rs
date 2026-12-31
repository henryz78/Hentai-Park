use super::*;
mod common;
mod directory;
mod local;
pub(super) use directory::{directory, show_directory};
use std::{
    collections::{HashMap, HashSet},
    path::Path,
    sync::Mutex,
    time::{Duration, Instant},
};

fn preset_name(c: &Catalog) -> String {
    let feed = (!c.searching()).then(|| c.feed.borrow().clone());
    json!([c.manifest["key"], feed]).to_string()
}

fn reset_keyword(filters: &mut Value, options: &[Value]) {
    let mut keys = HashSet::new();
    loop {
        let len = keys.len();
        for opt in options {
            if opt["keywordDependent"] == true
                || rows(&opt["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|key| keys.contains(key))
            {
                keys.insert(string(opt, "key"));
            }
        }
        if len == keys.len() {
            break;
        }
    }
    if let Some(fields) = filters.as_object_mut() {
        fields.retain(|key, _| !keys.contains(key));
    }
}

fn read_presets(file: &Path) -> UiResult<Value> {
    let raw = match std::fs::read_to_string(file) {
        Ok(raw) => raw,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(json!({})),
        Err(_) => return Err("无法读取文件，请重试"),
    };
    Ok(parse(&raw)?
        .get("rememberedFilters")
        .cloned()
        .unwrap_or_else(|| json!({})))
}

// A category is navigation state. Loading an older preset must not silently
// narrow the initial result set, especially when its editor is now a directory.
fn preset_fields(c: &Catalog, values: &Value) -> Value {
    let mut keep = json!({});
    let directory = directory(c);
    for opt in c.fields() {
        let key = string(opt, "key");
        if opt["type"] == "password"
            || opt["secret"] == true
            || directory.as_ref().is_some_and(|d| d.keys.contains(&key))
        {
            continue;
        }
        if let Some(value) = values.get(&key) {
            keep[key] = if opt["type"] == "multi" && !value.is_array() {
                if present(value) {
                    json!([value])
                } else {
                    json!([])
                }
            } else {
                value.clone()
            };
        }
    }
    keep
}

pub(super) fn restore(c: Rc<Catalog>) {
    c.page.scope.cancel();
    let file = c.shell.app.data.join("park/settings.json");
    let name = preset_name(&c);
    c.page.scope.clone().run(
        move |_| Ok(read_presets(&file)?[name].clone()),
        move |result| match result {
            Ok(p) => {
                *c.options.borrow_mut() = preset_fields(&c, &p["filters"]);
                *c.common.borrow_mut() = p.get("common").cloned().unwrap_or_else(|| json!({}));
                if !c.query.borrow().is_empty() {
                    reset_keyword(
                        &mut c.options.borrow_mut(),
                        rows(&c.manifest["searchFilters"]),
                    );
                }
                *c.preset.borrow_mut() = p;
                clear(&c.footer);
                clear(&c.out);
                if let Some(d) = directory(&c).filter(|d| d.first) {
                    show_directory(c.clone(), &c.out, d, true);
                    return;
                }
                c.update_controls();
                c.reload();
            }
            Err(e) => {
                let retry = c.clone();
                failure(&c.out, &c.shell.app, e, move || restore(retry.clone()));
            }
        },
    );
}

fn present(value: &Value) -> bool {
    !value.is_null() && value != "" && value.as_array().is_none_or(|a| !a.is_empty())
}

// The restored selection and the editor must resolve the same parent values.
fn request_for(c: &Catalog, draft: &Value, opt: &Value) -> Option<Value> {
    let mut parents = json!({});
    for key in rows(&opt["dependsOn"]).iter().filter_map(Value::as_str) {
        let def = c.fields().iter().find(|v| v["key"] == key)?;
        let val = draft.get(key).unwrap_or(&def["default"]);
        if !present(val) || val.is_array() || val.is_object() {
            return None;
        }
        parents[key] = val.clone();
    }
    let search = c.searching();
    let mut query = json!({"scope": if search { "search" } else { "feed" },
                           "filter":opt["key"], "values":parents});
    if opt["keywordDependent"] == true {
        if c.query.borrow().is_empty() {
            return None;
        }
        query["keyword"] = json!(*c.query.borrow());
    }
    if !search {
        query["feed"] = json!(*c.feed.borrow());
    }
    Some(query)
}

fn unavailable(value: &Value, choices: &[Value]) -> bool {
    present(value) && !choices.iter().any(|v| v["value"] == *value)
}

// Never issue a feed/search request with expired saved choices. Keep the
// original draft until the user can inspect it, even when lookup failed.
pub(super) fn load_restored(c: Rc<Catalog>) {
    let mut pending = Vec::new();
    let mut required: HashSet<_> = {
        let draft = c.options.borrow();
        c.fields()
            .iter()
            .filter(|field| matches!(field["type"].as_str(), None | Some("select" | "multi")))
            .map(|field| string(field, "key"))
            .filter(|key| draft.get(key).is_some_and(present))
            .collect()
    };
    // Include implied defaults of dynamic parents. A restored child must not
    // query or submit a group the updated site no longer offers.
    loop {
        let count = required.len();
        for field in c.fields() {
            if required.contains(&string(field, "key")) {
                required.extend(
                    rows(&field["dependsOn"])
                        .iter()
                        .filter_map(Value::as_str)
                        .filter(|key| {
                            c.fields()
                                .iter()
                                .any(|f| f["key"] == *key && f["dynamic"] == true)
                        })
                        .map(String::from),
                );
            }
        }
        if required.len() == count {
            break;
        }
    }
    while !required.is_empty() {
        let Some(field) = c.fields().iter().find(|f| {
            required.contains(&string(f, "key"))
                && !rows(&f["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|k| required.contains(k))
        }) else {
            show_issue(
                &c,
                "请先选择上级条件或输入关键词",
                required.iter().next().map(String::as_str),
            );
            return;
        };
        let key = string(field, "key");
        let draft = c.options.borrow();
        let value = draft.get(&key).unwrap_or(&field["default"]);
        pending.push((request_for(&c, &draft, field), field.clone(), value.clone()));
        required.remove(&key);
    }
    if pending.is_empty() {
        c.load(0);
        return;
    }
    c.page.scope.cancel();
    loading(&c.footer, &c.shell.app);
    let service = c.shell.app.service.clone();
    let site = string(&c.manifest, "key");
    c.page.scope.clone().run(
        move |r| {
            for (query, field, value) in pending {
                let Some(query) = query else {
                    return Ok(Some((
                        "请先选择上级条件或输入关键词",
                        string(&field, "key"),
                    )));
                };
                let data = if field["dynamic"] == true {
                    let result = service
                        .browse(
                            site.clone(),
                            BrowseMethod::FilterOptions,
                            json!([query]).to_string(),
                            r.clone(),
                        )
                        .map_err(source_error)?;
                    parse(&result.content.ok_or("站点验证暂未完成")?)?
                } else {
                    field["values"].clone()
                };
                let choices = data.as_array().ok_or("站点返回了无效结果")?;
                if value.as_array().map_or_else(
                    || unavailable(&value, choices),
                    |items| items.iter().any(|v| unavailable(v, choices)),
                ) {
                    return Ok(Some(("已失效的选项", string(&field, "key"))));
                }
            }
            Ok(None)
        },
        move |res| match res {
            Ok(None) => c.load(0),
            Ok(Some((key, field))) => show_issue(&c, key, Some(&field)),
            Err(key) => show_issue(&c, key, None),
        },
    );
}

fn show_issue(c: &Rc<Catalog>, key: &str, field: Option<&str>) {
    let retry = Rc::downgrade(c);
    failure(&c.footer, &c.shell.app, key, move || {
        if let Some(c) = retry.upgrade() {
            c.reload();
        }
    });
    let Some(field) = field else { return };
    let source = if directory(c).is_some_and(|d| d.keys.contains(field)) {
        &c.directory_button
    } else {
        &c.filter_button
    };
    let origin = source.downgrade();
    let edit = button(&source.label().unwrap_or_default(), move || {
        if let Some(source) = origin.upgrade() {
            source.emit_clicked();
        }
    });
    edit.add_css_class("suggested-action");
    edit.set_halign(gtk::Align::Center);
    c.footer.append(&edit);
}

type Cache = RefCell<HashMap<String, (Instant, Vec<Value>)>>;
struct PendingField {
    area: gtk::Box,
    option: Value,
    request: Value,
}
type PendingFields = Rc<RefCell<Vec<PendingField>>>;
struct Editor {
    catalog: Rc<Catalog>,
    area: gtk::Box,
    scope: Scope,
    draft: RefCell<Value>,
    options: Vec<Value>,
    cache: Cache,
    directory: Option<directory::Directory>,
    blocked: RefCell<HashSet<String>>,
    apply: gtk::Button,
    clear_choices: Option<gtk::Button>,
    active_choices: glib::WeakRef<gtk::Expander>,
}

pub(super) fn open(c: Rc<Catalog>) {
    let dialog = gtk::Window::builder()
        .transient_for(&c.shell.window)
        .destroy_with_parent(true)
        .modal(true)
        .title(c.shell.tr("筛选"))
        .default_width(460)
        .default_height(540)
        .build();
    dialog.set_titlebar(Some(&gtk::HeaderBar::new()));
    let panel = column(8);
    margins(&panel, 12);
    let scroll = gtk::ScrolledWindow::builder()
        .vexpand(true)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .build();
    let body = column(10);
    scroll.set_child(Some(&body));
    panel.append(&scroll);
    dialog.set_child(Some(&panel));
    let local = local::fields(&c, &body);
    let area = column(6);
    let reset = gtk::Button::with_label(&c.shell.tr("清除本组"));
    let site_title = row(6);
    let caption = section_heading(&c.shell.tr("站点条件"));
    caption.set_hexpand(true);
    site_title.append(&caption);
    site_title.append(&reset);
    let caps = if c.searching() {
        &c.manifest["searchCommonFilters"]
    } else {
        &c.channel()["commonFilters"]
    };
    let catalog_directory = directory(&c);
    let remote = c.fields().iter().any(|item| {
        !catalog_directory
            .as_ref()
            .is_some_and(|d| d.keys.contains(&string(item, "key")))
    }) || caps.as_object().is_some_and(|o| !o.is_empty());
    if remote {
        body.append(&site_title);
    }
    body.append(&area);
    let apply = gtk::Button::with_label(&c.shell.tr("确定"));
    let editor = Rc::new(Editor {
        catalog: c.clone(),
        area,
        scope: Scope::default(),
        options: c.fields().to_vec(),
        draft: RefCell::new(c.options.borrow().clone()),
        cache: Cache::default(),
        directory: None,
        clear_choices: None,
        active_choices: glib::WeakRef::new(),
        blocked: RefCell::default(),
        apply: apply.clone(),
    });
    let weak = Rc::downgrade(&editor);
    reset.connect_clicked(move |_| {
        let Some(editor) = weak.upgrade() else {
            return;
        };
        if let Some(obj) = editor.draft.borrow_mut().as_object_mut() {
            obj.retain(|k, _| {
                catalog_directory
                    .as_ref()
                    .is_some_and(|d| d.keys.contains(k))
            });
        }
        editor.render();
    });
    let scope = editor.scope.clone();
    let area = editor.area.clone();
    dialog.connect_unrealize(move |_| {
        scope.cancel();
        clear(&area);
    });
    editor.render();
    let fields = common::fields(&c, &body, &reset);
    let remember = gtk::CheckButton::with_label(&c.shell.tr("记住筛选项"));
    remember.set_active(c.preset.borrow().is_object());
    if remote {
        body.append(&remember);
    }
    let weak = dialog.downgrade();
    let status = label("");
    panel.append(&status);
    let actions = row(6);
    actions.set_halign(gtk::Align::End);
    let close = dialog.downgrade();
    actions.append(&button(&c.shell.tr("取消"), move || {
        if let Some(w) = close.upgrade() {
            w.close();
        }
    }));
    apply.add_css_class("suggested-action");
    actions.append(&apply);
    panel.append(&actions);
    let key = gtk::EventControllerKey::new();
    let close = dialog.downgrade();
    key.connect_key_pressed(move |_, key, _, _| {
        if key == gdk::Key::Escape {
            if let Some(w) = close.upgrade().filter(|w| w.is_sensitive()) {
                w.close();
            }
            glib::Propagation::Stop
        } else {
            glib::Propagation::Proceed
        }
    });
    dialog.add_controller(key);
    let origin = gtk::prelude::GtkWindowExt::focus(&c.shell.window).map(|w| w.downgrade());
    dialog.connect_unrealize(move |_| {
        if let Some(w) = origin
            .as_ref()
            .and_then(|w| w.upgrade())
            .filter(|w| w.is_mapped())
        {
            w.grab_focus();
        }
    });
    // Keep the editor alive while the window is mapped without a button -> editor -> button cycle.
    let owner = editor.clone();
    dialog.connect_map(move |_| owner.sync());
    let editor = Rc::downgrade(&editor);
    apply.connect_clicked(move |_| {
        let Some(editor) = editor.upgrade() else {
            return;
        };
        if !editor.blocked.borrow().is_empty() {
            return;
        }
        let result_filters = local();
        let (filters, keep) = (editor.draft.borrow().clone(), remember.is_active());
        let common = match fields() {
            Ok(v) => v,
            Err(key) => {
                status.set_label(&c.shell.tr(key));
                return;
            }
        };
        let (s, name, file) = (
            c.shell.app.store.clone(),
            preset_name(&c),
            c.shell.app.data.join("park/settings.json"),
        );
        let mut preset = c.preset.borrow().clone();
        if !preset.is_object() {
            preset = json!({"common":{}});
        }
        preset["filters"] = filters.clone();
        preset["common"] = common.clone();
        let mut write = preset.clone();
        write["filters"] = preset_fields(&c, &filters);
        let (c, weak, status) = (c.clone(), weak.clone(), status.clone());
        if let Some(w) = weak.upgrade() {
            w.set_sensitive(false);
        }
        editor.scope.clone().run(
            move |_| {
                static LOCK: Mutex<()> = Mutex::new(());
                let _guard = LOCK.lock().map_err(|_| "操作失败，请重试")?;
                let mut prefs = read_presets(&file)?;
                let map = prefs.as_object_mut().ok_or("站点返回了无效结果")?;
                if keep {
                    map.insert(name, write);
                } else if map.remove(&name).is_none() {
                    return Ok(());
                }
                s.save_preference("rememberedFilters".into(), prefs.to_string())
                    .map_err(|_| "操作失败，请重试")
            },
            move |result| {
                if let Err(e) = result {
                    if let Some(w) = weak.upgrade() {
                        w.set_sensitive(true);
                    }
                    status.set_text(&c.shell.tr(e));
                    return;
                }
                let request_changed =
                    *c.options.borrow() != filters || *c.common.borrow() != common;
                let local_changed = *c.filters.borrow() != result_filters;
                *c.filters.borrow_mut() = result_filters;
                *c.options.borrow_mut() = filters;
                *c.common.borrow_mut() = common;
                *c.preset.borrow_mut() = if keep { preset } else { Value::Null };
                if let Some(w) = weak.upgrade() {
                    w.close();
                }
                c.update_controls();
                if request_changed || c.displayed.borrow().is_null() {
                    c.reload();
                } else if local_changed && !c.loaded.borrow().is_empty() {
                    c.refilter();
                }
            },
        );
    });
    dialog.present();
}

impl Editor {
    fn sync(&self) {
        self.apply.set_sensitive(self.blocked.borrow().is_empty());
        if let Some(d) = &self.directory {
            if d.multi {
                let count = rows(&self.selected(&d.item)).len();
                if let Some(clear) = &self.clear_choices {
                    clear.set_sensitive(count > 0);
                }
                let total = if count == 0 {
                    self.catalog.shell.tr("全部")
                } else {
                    count.to_string()
                };
                self.apply
                    .set_label(&format!("{} · {total}", self.catalog.shell.tr("查看结果")));
            }
        }
    }

    fn selected(&self, opt: &Value) -> Value {
        self.draft
            .borrow()
            .get(string(opt, "key"))
            .cloned()
            .unwrap_or_else(|| opt["default"].clone())
    }
    fn update_draft(&self, key: &str, value: Value) -> bool {
        let mut draft = self.draft.borrow_mut();
        if value.is_null() {
            if let Some(map) = draft.as_object_mut() {
                map.remove(key);
            }
        } else {
            draft[key] = value;
        }
        let mut changed = HashSet::from([key.to_string()]);
        loop {
            let len = changed.len();
            for opt in &self.options {
                if rows(&opt["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|d| changed.contains(d))
                {
                    let child = string(opt, "key");
                    draft.as_object_mut().unwrap().remove(&child);
                    changed.insert(child);
                }
            }
            if changed.len() == len {
                break;
            }
        }
        changed.len() > 1 || self.blocked.borrow().contains(key)
    }

    fn change(self: &Rc<Self>, key: &str, value: Value) {
        if self.update_draft(key, value) {
            self.render();
        } else {
            self.sync();
        }
    }
    fn render(self: &Rc<Self>) {
        self.scope.cancel();
        clear(&self.area);
        self.blocked.borrow_mut().clear();
        let c = &self.catalog;
        let declaration = directory(c);
        let pending = PendingFields::default();
        for opt in &self.options {
            let key = string(opt, "key");
            let part_of_directory = declaration.as_ref().is_some_and(|d| d.keys.contains(&key));
            if self.directory.is_some() != part_of_directory {
                continue;
            }
            let target = self.directory.as_ref().is_some_and(|d| d.key == key);
            let selected = self.selected(opt);
            let explicit = self.draft.borrow().get(&key).is_some();
            let has_value = present(&selected);
            let req = request_for(c, &self.draft.borrow(), opt);
            let group = column(6);
            self.area.append(&group);
            if !target {
                group.append(&label(&c.option_label(&string(opt, "label"))));
            }
            let Some(req) = req else {
                group.append(&dim_label(&c.shell.tr("请先选择上级条件或输入关键词")));
                if target || (has_value && explicit) {
                    self.blocked.borrow_mut().insert(key.clone());
                }
                if has_value && explicit {
                    let editor = self.clone();
                    group.append(&button(&c.shell.tr("移除"), move || {
                        editor.change(&key, Value::Null)
                    }));
                }
                continue;
            };
            let field = column(4);
            group.append(&field);
            if opt["dynamic"] != true {
                self.choices(&field, opt, rows(&opt["values"]));
                continue;
            }
            if target || has_value {
                self.blocked.borrow_mut().insert(key);
            }
            field.append(&dim_label(&c.shell.tr("请先选择上级条件或输入关键词")));
            pending.borrow_mut().push(PendingField {
                area: field,
                option: opt.clone(),
                request: req,
            });
        }
        self.load_ready(pending);
    }

    // Keep each field in its original position while its ancestors load.
    // Failed or obsolete parents must be fixed before querying their children.
    fn load_ready(self: &Rc<Self>, pending: PendingFields) {
        loop {
            let ready = pending.borrow().iter().position(|field| {
                !rows(&field.option["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|k| self.blocked.borrow().contains(k))
            });
            let Some(i) = ready else { break };
            let PendingField {
                area: field,
                option,
                request: req,
            } = pending.borrow_mut().remove(i);
            let key = string(&option, "key");
            let cache_key = req.to_string();
            clear(&field);
            if let Some((time, data)) = self.cache.borrow().get(&cache_key) {
                if time.elapsed() < Duration::from_secs(120) {
                    self.blocked.borrow_mut().remove(&key);
                    self.choices(&field, &option, data);
                    continue;
                }
            }
            inline_loading(&field, &self.catalog.shell.app);
            let service = self.catalog.shell.app.service.clone();
            let source = string(&self.catalog.manifest, "key");
            let editor = self.clone();
            let waiting = pending.clone();
            self.scope.run(
                move |r| {
                    let result = service
                        .browse(
                            source,
                            BrowseMethod::FilterOptions,
                            json!([req]).to_string(),
                            r,
                        )
                        .map_err(source_error)?;
                    let data = parse(&result.content.ok_or("站点验证暂未完成")?)?;
                    data.as_array().cloned().ok_or("站点返回了无效结果")
                },
                move |result| {
                    clear(&field);
                    match result {
                        Ok(values) => {
                            editor.blocked.borrow_mut().remove(&key);
                            editor.choices(&field, &option, &values);
                            editor
                                .cache
                                .borrow_mut()
                                .insert(cache_key, (Instant::now(), values));
                            editor.load_ready(waiting);
                        }
                        Err(key) => {
                            let retry = editor.clone();
                            failure(&field, &editor.catalog.shell.app, key, move || {
                                retry.render()
                            });
                        }
                    }
                },
            );
        }
        self.sync();
    }

    fn choices(self: &Rc<Self>, field: &gtk::Box, opt: &Value, values: &[Value]) {
        let current = self.selected(opt);
        let key = string(opt, "key");
        let target = self.directory.as_ref().is_some_and(|d| d.key == key);
        if opt["type"] == "select" || opt["type"] == "multi" || opt["type"].is_null() {
            let selected = if current.is_array() {
                rows(&current).to_vec()
            } else {
                vec![current.clone()]
            };
            let (stale, valid): (Vec<_>, Vec<_>) =
                selected.into_iter().partition(|x| unavailable(x, values));
            if !stale.is_empty() {
                self.blocked.borrow_mut().insert(key.clone());
                let names = stale
                    .iter()
                    .map(|v| {
                        v.as_str()
                            .map(String::from)
                            .unwrap_or_else(|| v.to_string())
                    })
                    .collect::<Vec<_>>()
                    .join(" · ");
                let warning = label(&format!(
                    "{} · {names}",
                    self.catalog.shell.tr("已失效的选项")
                ));
                warning.add_css_class("error");
                field.append(&warning);
                let editor = self.clone();
                let k = key.clone();
                let value = if current.is_array() {
                    json!(valid)
                } else if !present(&opt["default"]) {
                    Value::Null
                } else {
                    json!("")
                };
                field.append(&button(&self.catalog.shell.tr("移除"), move || {
                    editor.change(&k, value.clone())
                }));
            }
            if values.is_empty() {
                field.append(&dim_label(&self.catalog.shell.tr("暂无内容")));
                if target {
                    self.blocked.borrow_mut().insert(key.clone());
                }
                return;
            }
        }
        if target && opt["type"] != "multi" {
            self.single_directory(field, opt, values);
        } else if opt["type"] == "switch" {
            let toggle = gtk::CheckButton::new();
            toggle.set_active(current == true);
            let editor = self.clone();
            toggle.connect_toggled(move |v| editor.change(&key, json!(v.is_active())));
            field.append(&toggle);
        } else if opt["type"] == "text" || opt["type"] == "password" {
            let input = gtk::Entry::new();
            input.set_visibility(opt["type"] != "password" && opt["secret"] != true);
            input.set_text(current.as_str().unwrap_or_default());
            let editor = self.clone();
            input.connect_changed(move |v| editor.change(&key, json!(v.text().as_str())));
            field.append(&input);
        } else if opt["type"] == "number" {
            let min = opt["min"].as_f64().unwrap_or(-1e9);
            let max = opt["max"].as_f64().unwrap_or(1e9).max(min);
            let step = opt["step"].as_f64().filter(|x| *x > 0.).unwrap_or(1.);
            let input = gtk::SpinButton::with_range(min, max, step);
            input.set_value(current.as_f64().unwrap_or(0.));
            let editor = self.clone();
            input.connect_value_changed(move |v| editor.change(&key, json!(v.value())));
            field.append(&input);
        } else if opt["type"] == "multi" {
            let search = gtk::SearchEntry::new();
            let summary = self.catalog.shell.tr("已选 {count}");
            let body = column(4);
            let count_label = if !target && values.len() > 8 {
                // Replace the loading caption with one labelled, keyboard-operable disclosure.
                let name = self.catalog.option_label(&string(opt, "label"));
                if let Some(title) = field.prev_sibling().and_downcast::<gtk::Label>() {
                    title.set_visible(false);
                }
                let expander = gtk::Expander::new(None);
                let heading = row(8);
                let title = label(&name);
                title.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                title.set_hexpand(true);
                heading.append(&title);
                let count =
                    dim_label(&summary.replace("{count}", &rows(&current).len().to_string()));
                count.set_wrap(false);
                count.set_margin_end(8);
                heading.append(&count);
                heading.set_height_request(34);
                expander.set_label_widget(Some(&heading));
                expander.update_property(&[gtk::accessible::Property::Label(&name)]);
                body.set_margin_top(8);
                expander.set_child(Some(&body));
                let weak = Rc::downgrade(self);
                let entry = search.downgrade();
                expander.connect_expanded_notify(move |group| {
                    if group.is_expanded() {
                        let Some(editor) = weak.upgrade() else { return };
                        if let Some(previous) =
                            editor.active_choices.upgrade().filter(|prev| prev != group)
                        {
                            previous.set_expanded(false);
                        }
                        editor.active_choices.set(Some(group));
                        // GTK may initially scroll to the last row after resizing the list.
                        if let Some(input) = entry.upgrade() {
                            input.add_tick_callback(|input, _| {
                                if input.is_mapped() {
                                    input.grab_focus();
                                }
                                glib::ControlFlow::Break
                            });
                        }
                    } else if let Some(entry) = entry.upgrade() {
                        entry.set_text("");
                    }
                });
                field.append(&expander);
                Some(count)
            } else {
                field.append(&body);
                None
            };
            if values.len() > 8 {
                self.prepare_lookup(&search, opt);
                body.append(&search);
            }
            let mut choices = Vec::new();
            for v in values {
                let title = string(v, "label");
                let title = if opt["dynamic"] == true {
                    title
                } else {
                    self.catalog.option_label(&title)
                };
                let toggle = gtk::CheckButton::with_label(&title);
                choices.push((title.to_lowercase(), toggle.clone()));
                toggle.set_active(rows(&current).contains(&v["value"]));
                let (k, value, editor) = (key.clone(), v["value"].clone(), self.clone());
                let fallback = opt["default"].clone();
                let header = count_label.clone();
                let caption = summary.clone();
                toggle.connect_toggled(move |t| {
                    let mut items =
                        rows(editor.draft.borrow().get(&k).unwrap_or(&fallback)).to_vec();
                    items.retain(|i| i != &value);
                    if t.is_active() {
                        items.push(value.clone());
                    }
                    if let Some(count) = &header {
                        count.set_text(&caption.replace("{count}", &items.len().to_string()));
                    }
                    editor.change(&k, json!(items));
                });
                body.append(&toggle);
            }
            directory::attach_lookup(&self.catalog.shell, &search, &body, choices);
        } else {
            let mut items: Vec<_> = values
                .iter()
                .map(|v| {
                    let title = string(v, "label");
                    let label = if opt["dynamic"] == true {
                        title
                    } else {
                        self.catalog.option_label(&title)
                    };
                    (label, v["value"].clone())
                })
                .collect();
            // GtkDropDown selects the first row when it has no selection.
            // Reflect an unset or stale draft explicitly, even if the server
            // does not supply its own unfiltered option.
            if (!present(&opt["default"]) || !present(&current))
                && !items.iter().any(|(_, value)| !present(value))
            {
                let clear = if present(&opt["default"]) {
                    json!("")
                } else {
                    Value::Null
                };
                items.insert(0, (self.catalog.shell.tr("不限制"), clear));
            }
            let selected = items
                .iter()
                .position(|(_, value)| *value == current || (!present(value) && !present(&current)))
                .unwrap_or_else(|| {
                    items.insert(0, (self.catalog.shell.tr("已失效的选项"), current));
                    0
                });
            let choices = gtk::DropDown::from_strings(
                &items
                    .iter()
                    .map(|(label, _)| label.as_str())
                    .collect::<Vec<_>>(),
            );
            choices.set_enable_search(values.len() > 8);
            choices.update_property(&[gtk::accessible::Property::Label(
                &self.catalog.option_label(&string(opt, "label")),
            )]);
            choices.set_selected(selected as u32);
            let editor = self.clone();
            choices.connect_selected_notify(move |choice| {
                if let Some((_, value)) = items.get(choice.selected() as usize) {
                    editor.change(&key, value.clone());
                }
            });
            field.append(&choices);
        }
    }
}
