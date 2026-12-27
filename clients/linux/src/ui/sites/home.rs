use super::*;
use std::time::{Duration, Instant};

mod snapshot;

fn member(app: &App, name: &str, key: &str) -> bool {
    rows(&app.pref(name)).iter().any(|v| v == key)
}

fn toggle(
    shell: &Rc<Shell>,
    page: &Page,
    field: &'static str,
    key: String,
    title: &str,
) -> gtk::Button {
    let btn = gtk::Button::with_label(title);
    let (s, p) = (shell.clone(), page.clone());
    btn.connect_clicked(move |btn| {
        btn.set_sensitive(false);
        let (s, key, btn) = (s.clone(), key.clone(), btn.clone());
        let store = s.app.store.clone();
        let enable = !member(&s.app, field, &key);
        p.scope.run(
            move |_| {
                store
                    .set_home_membership(field.into(), key, enable)
                    .map_err(|_| "操作失败，请重试")
            },
            move |result| {
                btn.set_sensitive(true);
                match result {
                    Ok(values) => {
                        s.app.apply_preferences(vec![(field.into(), json!(values))]);
                        if s.active_tab.get() == Tab::Discover {
                            discover(s);
                        }
                    }
                    Err(e) => s.toast(&s.tr(e)),
                }
            },
        );
    });
    btn
}

pub(super) fn render(shell: &Rc<Shell>, page: &Page, sites: &[Value], body: &gtk::Box) {
    let app = &shell.app;
    let controls = row(8);
    let dim = gtk::ComboBoxText::new();
    let media = gtk::ComboBoxText::new();
    for (key, label) in [
        ("all", "全部内容"),
        ("twoD", "二次元"),
        ("threeD", "三次元"),
    ] {
        dim.append(Some(key), &shell.tr(label));
    }
    for (key, label) in [
        ("all", "全部类型"),
        ("image", "图片"),
        ("video", "视频"),
        ("voice", "音声"),
        ("other", "其他"),
    ] {
        media.append(Some(key), &shell.tr(label));
    }
    if !dim.set_active_id(Some(&app.pref_str("homeDimension"))) {
        dim.set_active(Some(0));
    }
    if !media.set_active_id(Some(&app.pref_str("homeMedia"))) {
        media.set_active(Some(0));
    }
    let save = {
        let (s, p, bar) = (shell.clone(), page.clone(), controls.downgrade());
        Rc::new(move |values: Vec<(String, Value)>| {
            let root = s.app.data.join("park");
            let disk = values.clone();
            let (s, bar) = (s.clone(), bar.clone());
            if let Some(b) = bar.upgrade() {
                b.set_sensitive(false);
            }
            p.scope.run(
                move |_| {
                    park_storage::backup::set_preferences(&root, disk.into_iter())
                        .map_err(|_| "保存失败，请重试")
                },
                move |result| {
                    if let Some(b) = bar.upgrade() {
                        b.set_sensitive(true);
                    }
                    if result.is_ok() {
                        s.app.apply_preferences(values);
                    } else {
                        s.toast(&s.tr("保存失败，请重试"));
                    }
                    if s.active_tab.get() == Tab::Discover {
                        discover(s);
                    }
                },
            );
        })
    };
    for (choice, key) in [(&dim, "homeDimension"), (&media, "homeMedia")] {
        controls.append(choice);
        let save = save.clone();
        choice.connect_changed(move |c| {
            if let Some(id) = c.active_id() {
                save(vec![(key.into(), json!(id.as_str()))]);
            }
        });
    }
    if dim.active() != Some(0) || media.active() != Some(0) {
        controls.append(&button(&shell.tr("重置"), move || {
            save(vec![
                ("homeMedia".into(), json!("all")),
                ("homeDimension".into(), json!("all")),
            ])
        }));
    }
    body.append(&controls);
    let titles = Rc::new(Titles::default());
    let order = serde_json::from_value(app.pref("domainOrder")).unwrap_or_default();
    let domains = park_ffi::discovery_domains(
        order,
        app.pref_str("homeDimension"),
        app.pref_str("homeMedia"),
    );
    // Android treats both saving levels as an explicit-entry home. Super mode
    // additionally turns a site's default page into search-only behavior.
    let saving = app.data_saver();
    let categories = app.pref("homeCategories");
    let mut shelves = Vec::new();
    let mut count = 0;
    for domain in domains {
        if !rows(&categories).is_empty() && !rows(&categories).contains(&json!(domain)) {
            continue;
        }
        let group: Vec<_> = sites
            .iter()
            .filter(|v| {
                v["enabled"] != false
                    && v["category"] == domain
                    && v["rankingOnly"] != true
                    && v["metadata"] != true
                    && v["reverseOnly"] != true
                    && v["unavailable"] != true
                    && (v["feed"] == true || v["subscription"] == true || saving)
            })
            .collect();
        let expanded = member(app, "homeExpandedDomains", &domain);
        for (index, &site) in group.iter().enumerate() {
            if index != 0 && !expanded {
                break;
            }
            count += 1;
            let source = string(site, "key");
            let name = site["name"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or(&source)
                .to_owned();
            let header = row(6);
            let (s, id) = (shell.clone(), source.clone());
            let open = button(&name.clone(), move || {
                browse::site(s.clone(), id.clone(), name.clone())
            });
            header.add_css_class("park-shelf-header");
            open.add_css_class("flat");
            open.add_css_class("park-shelf-title");
            if let Some(label) = open.child().and_then(|w| w.downcast::<gtk::Label>().ok()) {
                label.set_ellipsize(gtk::pango::EllipsizeMode::End);
                label.set_xalign(0.0);
            }
            header.append(&open);
            let spacer = gtk::Box::new(gtk::Orientation::Horizontal, 0);
            spacer.set_hexpand(true);
            header.append(&spacer);
            if index == 0 && group.len() > 1 {
                let expand = toggle(
                    shell,
                    page,
                    "homeExpandedDomains",
                    domain.clone(),
                    &shell.tr(if expanded { "收起" } else { "展开" }),
                );
                expand.add_css_class("flat");
                header.append(&expand);
            }
            body.append(&header);
            if saving || site["feed"] != true {
                continue;
            }
            let hidden = member(app, "homeHiddenSources", &source);
            let visibility = toggle(
                shell,
                page,
                "homeHiddenSources",
                source,
                &shell.tr(if hidden {
                    "显示作品"
                } else {
                    "隐藏作品"
                }),
            );
            visibility.add_css_class("flat");
            visibility.set_tooltip_text(Some(&shell.tr(if hidden {
                "显示该站点的作品并自动加载"
            } else {
                "隐藏该站点的作品并停止自动加载"
            })));
            header.append(&visibility);
            if hidden {
                continue;
            }
            let strip = row(12);
            strip.set_margin_bottom(8);
            let viewport = gtk::ScrolledWindow::builder()
                .child(&strip)
                .vscrollbar_policy(gtk::PolicyType::Never)
                .min_content_height(54)
                .build();
            body.append(&viewport);
            let status = row(6);
            body.append(&status);
            let shelf = Rc::new(Shelf {
                titles: titles.clone(),
                site: Rc::new(site.clone()),
                viewport,
                strip,
                status,
                scope: Scope::default(),
                cover_scope: Scope::default(),
                state: RefCell::new(State::default()),
            });
            shelves.push(shelf);
        }
    }
    if count == 0 {
        body.append(&dim_label(&shell.tr("暂无可浏览站点")));
    }
    if shelves.is_empty() {
        return;
    }
    let translate = gtk::ToggleButton::with_label(&shell.tr("翻译当前页面"));
    let (s, translator) = (shell.clone(), titles.clone());
    translate.connect_toggled(move |button| {
        let enabled = button.is_active();
        button.set_label(&s.tr(if enabled {
            "显示原文"
        } else {
            "翻译当前页面"
        }));
        translator.toggle(&s, enabled);
    });
    translate.set_active(shell.app.pref_bool("autoTranslateContent"));
    controls.append(&translate);
    let (s, p, token) = (shell.clone(), page.clone(), page.scope.token());
    let mut filter_revision = app.filter_revision();
    glib::timeout_add_local(Duration::from_millis(150), move || {
        if !p.scope.current(&token) {
            titles.scope.cancel();
            for shelf in &shelves {
                shelf.scope.cancel();
                shelf.cover_scope.cancel();
            }
            return glib::ControlFlow::Break;
        }
        let revision = s.app.filter_revision();
        if filter_revision != revision {
            filter_revision = revision;
            for shelf in &shelves {
                shelf.scope.cancel();
                shelf.cover_scope.cancel();
                let restore_x = shelf.viewport.hadjustment().value();
                clear(&shelf.strip);
                clear(&shelf.status);
                *shelf.state.borrow_mut() = State {
                    restore_x,
                    ..Default::default()
                };
            }
        }
        let mut busy = shelves
            .iter()
            .filter(|v| v.state.borrow().started.is_some())
            .count();
        let mut network_errors = HashSet::new();
        for shelf in &shelves {
            shelf.fit_cards(p.scroll.width(), p.scroll.height());
            let visible = s.window.is_active()
                && shelf.viewport.is_mapped()
                && shelf
                    .viewport
                    .compute_bounds(&p.scroll)
                    .is_some_and(|r| r.y() < p.scroll.height() as f32 && r.y() + r.height() > 0.);
            // Show a shared network error once per viewport, keeping every local retry.
            if let Some(reason) = shelf
                .status
                .first_child()
                .and_then(|w| w.downcast::<gtk::Label>().ok())
            {
                if reason.has_css_class("network-error") {
                    reason.set_visible(!visible || network_errors.insert(reason.text()));
                }
            }
            // Ignore quick passes and allow a brief viewport exit without restarting a read.
            let (started, settled, away) = {
                let mut st = shelf.state.borrow_mut();
                if visible {
                    st.hidden_since = None;
                    st.visible_since.get_or_insert_with(Instant::now);
                } else {
                    st.visible_since = None;
                    st.hidden_since.get_or_insert_with(Instant::now);
                }
                (st.started,
                 st.visible_since.is_some_and(|t| t.elapsed() >= Duration::from_millis(250)),
                 st.hidden_since.is_some_and(|t| t.elapsed() >= Duration::from_millis(600)))
            };
            if let Some(start) = started {
                if away || start.elapsed() >= Duration::from_secs(50) {
                    shelf.scope.cancel();
                    shelf.state.borrow_mut().started = None;
                    clear(&shelf.status);
                    if visible {
                        shelf.pause(&s, "请求超时");
                    }
                    busy -= 1;
                }
            } else if busy < 3 && settled && shelf.ready() {
                if shelf.state.borrow().snapshot_checked {
                    shelf.fetch(&s, &p);
                } else {
                    shelf.restore_snapshot(&s, &p);
                }
                busy += 1;
            }
        }
        glib::ControlFlow::Continue
    });
}

// Keep originals in the work model, snapshot, menus and tooltip. Only
// translated labels live here, scoped to this visit to Discover.
#[derive(Default)]
struct Titles {
    enabled: Cell<bool>,
    busy: Cell<bool>,
    warned: Cell<bool>,
    scope: Scope,
    labels: RefCell<HashMap<String, Vec<glib::WeakRef<gtk::Label>>>>,
    pending: RefCell<VecDeque<String>>,
    cache: RefCell<HashMap<String, String>>,
}

impl Titles {
    fn register(self: &Rc<Self>, shell: &Rc<Shell>, label: &gtk::Label, original: String) {
        if original.trim().is_empty() {
            return;
        }
        let first = {
            let mut labels = self.labels.borrow_mut();
            let group = labels.entry(original.clone()).or_default();
            group.push(label.downgrade());
            group.len() == 1
        };
        if self.enabled.get() {
            if let Some(text) = self.cache.borrow().get(&original) {
                label.set_text(text);
            } else if first {
                self.pending.borrow_mut().push_back(original);
                self.next(shell);
            }
        }
    }
    fn toggle(self: &Rc<Self>, shell: &Rc<Shell>, enabled: bool) {
        self.scope.cancel();
        self.busy.set(false);
        self.warned.set(false);
        self.enabled.set(enabled);
        self.pending.borrow_mut().clear();
        self.labels.borrow_mut().retain(|original, labels| {
            labels.retain(|l| l.upgrade().is_some_and(|label| label.parent().is_some()));
            if labels.is_empty() {
                return false;
            }
            let cache = self.cache.borrow();
            let translated = cache.get(original).filter(|_| enabled);
            for label in labels.iter().filter_map(|l| l.upgrade()) {
                label.set_text(translated.unwrap_or(original));
            }
            if enabled && translated.is_none() {
                self.pending.borrow_mut().push_back(original.clone());
            }
            true
        });
        self.next(shell);
    }
    fn next(self: &Rc<Self>, shell: &Rc<Shell>) {
        if self.busy.get() || !self.enabled.get() {
            return;
        }
        let Some(original) = self.pending.borrow_mut().pop_front() else {
            return;
        };
        self.busy.set(true);
        let target = match shell.app.locale().as_str() {
            "zh-Hans" => "zh-CN",
            "zh-Hant" => "zh-TW",
            other => other,
        }
        .to_owned();
        let (source, service, s, t) = (
            original.clone(),
            shell.app.service.clone(),
            shell.clone(),
            self.clone(),
        );
        self.scope.run(
            move |r| {
                service
                    .translate_text(source, target, r)
                    .map_err(source_error)
            },
            move |result| {
                t.busy.set(false);
                match result {
                    Ok(text) if !text.trim().is_empty() => {
                        if let Some(labels) = t.labels.borrow().get(&original) {
                            for label in labels.iter().filter_map(|l| l.upgrade()) {
                                label.set_text(&text);
                            }
                        }
                        t.cache.borrow_mut().insert(original, text);
                    }
                    _ => {
                        if !s.app.pref_bool("autoTranslateContent") && !t.warned.replace(true) {
                            s.toast(&s.tr("翻译失败，请重试"));
                        }
                    }
                }
                t.next(&s);
            },
        );
    }
}

struct Shelf {
    titles: Rc<Titles>,
    site: Rc<Value>,
    viewport: gtk::ScrolledWindow,
    strip: gtk::Box,
    status: gtk::Box,
    scope: Scope,
    cover_scope: Scope,
    state: RefCell<State>,
}

#[derive(Default)]
struct State {
    snapshot_checked: bool,
    partition: Option<String>,
    visible_since: Option<Instant>,
    hidden_since: Option<Instant>,
    restore_x: f64,
    seen: HashSet<String>,
    items: Vec<Value>,
    cursors: Vec<Value>,
    size: Option<(i32, i32)>,
    fitted: Option<(i32, i32)>,
    frames: Vec<browse::CardFrame>,
    empty: usize,
    paused: bool,
    finished: bool,
    started: Option<Instant>,
    failures: usize,
    retry: Option<Instant>,
}

fn visible_items<'a>(
    shell: &Shell,
    source: &str,
    items: impl Iterator<Item = &'a Value>,
    seen: &mut HashSet<String>,
) -> Vec<Value> {
    items
        .filter(|item| {
            let id = string(item, "id");
            !id.is_empty() && !browse::blocked(shell, source, item) && seen.insert(id)
        })
        .cloned()
        .collect()
}

impl Shelf {
    fn fit_cards(&self, width: i32, height: i32) {
        let mut st = self.state.borrow_mut();
        let Some((w, h)) = st.size else { return };
        if st.restore_x > 0. {
            let scroll = self.viewport.hadjustment();
            if scroll.upper() > scroll.page_size() {
                scroll.set_value(std::mem::take(&mut st.restore_x));
            } else if st.finished {
                st.restore_x = 0.;
            }
        }
        let fitted = if width > height && height > 0 {
            let caption = match self.site["type"].as_str() {
                _ if self.site["category"] == "live" => 0,
                Some("game") => 116,
                Some("novel" | "voice") => 96,
                _ => 64,
            };
            let minimum = if w > h {
                156
            } else if self.site["type"] == "novel" {
                124
            } else {
                104
            };
            let target = ((height - 84 - caption).max(0) * w / h).clamp(minimum, w);
            (target, (h * target + w / 2) / w)
        } else {
            (w, h)
        };
        if st.fitted != Some(fitted) {
            for card in &st.frames {
                card.resize(fitted);
            }
            st.fitted = Some(fitted);
        }
    }

    fn restore_snapshot(self: &Rc<Self>, shell: &Rc<Shell>, page: &Page) {
        self.state.borrow_mut().started = Some(Instant::now());
        let source = string(&self.site, "key");
        let read = snapshot::reader(&shell.app, &source);
        let (service, store) = (shell.app.service.clone(), shell.app.store.clone());
        let private = shell.app.incognito();
        let key = source.clone();
        let revision = shell.app.filter_revision();
        let (parent, token) = (page.scope.clone(), page.scope.token());
        let (shelf, shell) = (self.clone(), shell.clone());
        self.scope.run(
            move |request| {
                let partition = if private {
                    None
                } else {
                    service.home_feed_identity(store, key, request).ok().flatten()
                };
                let data = partition.as_deref().and_then(read);
                Ok((partition, data))
            },
            move |result| {
                if !parent.current(&token) || revision != shell.app.filter_revision() {
                    return;
                }
                {
                    let mut st = shelf.state.borrow_mut();
                    st.snapshot_checked = true;
                    st.started = None;
                }
                if let Ok((partition, data)) = result {
                    shelf.state.borrow_mut().partition = partition;
                    if let Some(data) = data {
                        shelf.show_snapshot(&shell, source, data);
                    }
                }
            },
        );
    }

    fn show_snapshot(&self, shell: &Rc<Shell>, source: String, data: Value) {
        let items = rows(&data["items"]);
        let mut st = self.state.borrow_mut();
        let visible = visible_items(shell, &source, items.iter(), &mut st.seen);
        if visible.is_empty() {
            return;
        }
        st.items = visible;
        st.finished = data["finished"] == true;
        st.cursors = rows(&data["cursors"]).to_vec();
        if st.cursors.is_empty() {
            st.cursors.push(Value::Null);
        }
        let restored_items = st.items.clone();
        let (w, h) = *st
            .size
            .get_or_insert_with(|| browse::card_dimensions(&self.site, items));
        let covers = browse::Covers::default();
        for item in &restored_items {
            self.append_card(shell, item, w, h, &covers, &mut st);
        }
        drop(st);
        browse::load_source_covers(&shell.app, &self.cover_scope, source, covers, Default::default());
    }

    fn append_card(
        &self,
        shell: &Rc<Shell>,
        item: &Value,
        w: i32,
        h: i32,
        covers: &browse::Covers,
        state: &mut State,
    ) {
        let (w, h) = state.fitted.unwrap_or((w, h));
        let (card, label, frame) =
            browse::work_card_with_title(shell, &self.site, item, w, h, false, covers);
        if let Some(frame) = frame {
            state.frames.push(frame);
        }
        self.strip.append(&card);
        if label.parent().is_some() {
            self.titles.register(shell, &label, string(item, "title"));
        }
    }

    fn ready(&self) -> bool {
        let st = self.state.borrow();
        let a = self.viewport.hadjustment();
        !st.finished
            && !st.paused
            && !st.retry.is_some_and(|at| at > Instant::now())
            && (st.seen.is_empty()
                || (a.page_size() > 0. && a.value() + a.page_size() >= a.upper() - 2.))
    }

    fn pause(self: &Rc<Self>, shell: &Shell, error: &str) {
        self.state.borrow_mut().paused = true;
        clear(&self.status);
        if !error.is_empty() {
            let reason = dim_label(&shell.tr(error));
            if matches!(error, "网络连接失败" | "请求超时" | "无法解析站点域名") {
                reason.add_css_class("network-error");
            }
            self.status.append(&reason);
        }
        let weak = Rc::downgrade(self);
        self.status.append(&button(
            &shell.tr(if error.is_empty() {
                "加载更多预览"
            } else {
                "重试"
            }),
            move || {
                if let Some(shelf) = weak.upgrade() {
                    let mut st = shelf.state.borrow_mut();
                    st.empty = 0;
                    st.paused = false;
                    st.failures = 0;
                    clear(&shelf.status);
                }
            },
        ));
    }

    fn fetch(self: &Rc<Self>, shell: &Rc<Shell>, page: &Page) {
        let source = string(&self.site, "key");
        let args = {
            let mut st = self.state.borrow_mut();
            st.started = Some(Instant::now());
            let entry = if shell.app.pref("homePreferLatest") == true && self.site["latestFeed"].is_object() {
                &self.site["latestFeed"]
            } else {
                &self.site["entryFeed"]
            };
            let options: serde_json::Map<String, Value> = rows(&entry["options"]).iter()
                .filter_map(|v| Some((v["key"].as_str()?.to_owned(), v.get("default")?.clone()))).collect();
            json!([entry["key"], {"page": st.cursors.len()+1,
                "cursor":st.cursors.last(), "options":options, "common":{}}])
        };
        inline_loading(&self.status, &shell.app);
        let (s, shelf) = (shell.clone(), self.clone());
        let mut child = page.clone();
        child.scope = self.scope.clone();
        let parent = page.scope.clone();
        let revision = shell.app.filter_revision();
        let token = parent.token();
        browse::read_mode(
            shell.clone(),
            child,
            source.clone(),
            park_ffi::BrowseMethod::Feed,
            args,
            false,
            move |response| {
                if !parent.current(&token) || revision != s.app.filter_revision() {
                    return;
                }
                clear(&shelf.status);
                let mut st = shelf.state.borrow_mut();
                st.started = None;
                let data = match response {
                    Ok(data) => data,
                    Err(e) => {
                        if matches!(e, "网络连接失败" | "请求超时") && st.failures < 2 {
                            st.retry = Some(
                                Instant::now() + Duration::from_millis([1500, 4000][st.failures]),
                            );
                            st.failures += 1;
                            return;
                        }
                        if matches!(
                            e,
                            "需要登录" | "访问受限，请在原站检查权限" | "站点验证暂未完成"
                        ) {
                            shelf.cover_scope.cancel();
                            clear(&shelf.strip);
                            snapshot::discard(&s.app, &source);
                            *st = State {
                                snapshot_checked: true,
                                ..Default::default()
                            };
                        }
                        drop(st);
                        shelf.pause(&s, e);
                        return;
                    }
                };
                st.failures = 0;
                st.retry = None;
                if data["hasNext"] == true
                    && !data["cursor"].is_null()
                    && st.cursors.contains(&data["cursor"])
                {
                    drop(st);
                    shelf.pause(&s, "分页链接重复，请重试重新加载。");
                    return;
                }
                st.finished = data["hasNext"] != true;
                st.cursors.push(data["cursor"].clone());
                let entries = rows(&data["sections"])
                    .iter()
                    .flat_map(|v| rows(&v["items"]))
                    .chain(rows(&data["items"]));
                let items = visible_items(&s, &source, entries, &mut st.seen);
                st.items.extend(items.iter().cloned());
                snapshot::publish(&s.app, &source, &st);
                if items.is_empty() {
                    st.empty += 1;
                    if st.finished && st.seen.is_empty() {
                        shelf.status.append(&dim_label(&s.tr("暂无内容")));
                    } else if !st.finished && st.empty >= 3 {
                        drop(st);
                        shelf.pause(&s, "");
                    }
                    return;
                }
                st.empty = 0;
                let (w, h) = *st
                    .size
                    .get_or_insert_with(|| browse::card_dimensions(&shelf.site, &items));
                let covers = browse::Covers::default();
                for item in items {
                    shelf.append_card(&s, &item, w, h, &covers, &mut st);
                }
                browse::load_source_covers(
                    &s.app,
                    &shelf.cover_scope,
                    source,
                    covers,
                    Default::default(),
                );
            },
        );
    }
}
