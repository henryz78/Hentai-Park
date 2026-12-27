use super::*;
use park_ffi::{BrowseMethod, CopyCatalog};

const SECTION_ORDER: [&str; 2] = ["market", "site"];
const KIND_ORDER: [&str; 4] = ["work", "actress", "genre", "seller"];

#[derive(Clone)]
struct BoardEntry {
    manifest: Arc<Value>,
    board: Value,
    source: String,
    key: String,
    id: String,
    label: String,
    metric: String,
    category: String,
    section: String,
    kind: String,
    opens_work: bool,
    copy: Arc<CopyCatalog>,
}

fn section_label(shell: &Shell, section: &str) -> String {
    shell.tr(if section == "market" {
        "市场排行榜"
    } else {
        "站点排行榜"
    })
}

fn kind_label(shell: &Shell, kind: &str) -> String {
    shell.tr(match kind {
        "actress" => "女优榜",
        "genre" => "分类榜",
        "seller" => "卖家榜",
        _ => "作品榜",
    })
}

fn normalize_identity(text: &str) -> String {
    text.to_lowercase()
        .chars()
        .filter(|c| {
            !c.is_whitespace()
                && !matches!(
                    c,
                    '_' | '-' | ':' | '：' | '/' | '\\' | '.' | ',' | '，' | '。' | '!' | '?'
                        | '！' | '？' | '(' | ')' | '（' | '）' | '[' | ']' | '【' | '】'
                )
        })
        .collect()
}

fn ranking_selection(app: &App) -> Value {
    let current = app.pref("rankingSelection");
    if current.is_object() {
        current
    } else {
        json!({})
    }
}

fn save_ranking_selection(app: &Rc<App>, mutate: impl FnOnce(&mut Value)) {
    let mut state = ranking_selection(app);
    mutate(&mut state);
    app.set_pref_in_memory("rankingSelection", state.clone());
    let store = app.store.clone();
    let encoded = state.to_string();
    glib::spawn_future_local(async move {
        let _ = gio::spawn_blocking(move || {
            store.save_preference("rankingSelection".into(), encoded)
        })
        .await;
    });
}

fn ensure_obj<'a>(root: &'a mut Value, key: &str) -> &'a mut Value {
    if !root[key].is_object() {
        root[key] = json!({});
    }
    &mut root[key]
}

fn remember_board(state: &mut Value, entry: &BoardEntry) {
    state["category"] = json!(entry.category);
    state["section"] = json!(entry.section);
    state["kind"] = json!(entry.kind);
    state["selected"] = json!(entry.id);
    let nav = ensure_obj(state, "navigation");
    nav[format!("section-{}", entry.category)] = json!(entry.section);
    nav[format!("kind-{}-{}", entry.category, entry.section)] = json!(entry.kind);
    nav[format!("board-{}-{}-{}", entry.category, entry.section, entry.kind)] = json!(entry.id);
}

fn choose_board(
    boards: &[BoardEntry],
    saved: &Value,
    category: &str,
    section: Option<&str>,
    kind: Option<&str>,
) -> Option<BoardEntry> {
    let nav = &saved["navigation"];
    let in_cat: Vec<_> = boards
        .iter()
        .filter(|b| b.category == category)
        .cloned()
        .collect();
    if in_cat.is_empty() {
        return boards.first().cloned();
    }
    let sections: Vec<&str> = SECTION_ORDER
        .into_iter()
        .filter(|s| in_cat.iter().any(|b| b.section == *s))
        .collect();
    let preferred_sec = section
        .or_else(|| nav[format!("section-{category}")].as_str())
        .or_else(|| saved["section"].as_str())
        .unwrap_or("market");
    let active_sec = if sections.contains(&preferred_sec) {
        preferred_sec
    } else {
        sections[0]
    };
    let in_sec: Vec<_> = in_cat
        .into_iter()
        .filter(|b| b.section == active_sec)
        .collect();
    let kinds: Vec<&str> = KIND_ORDER
        .into_iter()
        .filter(|k| in_sec.iter().any(|b| b.kind == *k))
        .collect();
    let preferred_kind = kind
        .or_else(|| nav[format!("kind-{category}-{active_sec}")].as_str())
        .or_else(|| saved["kind"].as_str())
        .unwrap_or("work");
    let active_kind = if kinds.contains(&preferred_kind) {
        preferred_kind
    } else {
        kinds[0]
    };
    let matching: Vec<_> = in_sec
        .into_iter()
        .filter(|b| b.kind == active_kind)
        .collect();
    let preferred_id = nav[format!("board-{category}-{active_sec}-{active_kind}")]
        .as_str()
        .or_else(|| saved["selected"].as_str());
    preferred_id
        .and_then(|id| matching.iter().find(|b| b.id == id).cloned())
        .or_else(|| matching.into_iter().next())
}

fn detail_sites_for(
    all_sites: &[Value],
    boards: &[BoardEntry],
    category: &str,
    origin: Option<&str>,
) -> Vec<Value> {
    all_sites
        .iter()
        .filter(|site| {
            let key = string(site, "key");
            site["enabled"] != false
                && (string(site, "category") == category
                    || boards
                        .iter()
                        .any(|b| b.source == key && b.category == category))
                && ((site["metadataDetail"] == true
                    && (site["metadataSearch"] == true || origin == Some(key.as_str())))
                    || (site["rankingOnly"] != true
                        && site["search"] == true
                        && site["detail"] == true))
        })
        .cloned()
        .collect()
}

fn search_sites_for(all_sites: &[Value], category: &str) -> Vec<Value> {
    all_sites
        .iter()
        .filter(|site| {
            site["enabled"] != false
                && string(site, "category") == category
                && collections::searchable(site)
        })
        .cloned()
        .collect()
}

pub(super) fn open(shell: Rc<Shell>, all_sites: &[Value]) {
    let page = shell.page(&shell.tr("排行榜"), false);
    loading(&page.body, &shell.app);
    let catalog: Vec<Value> = all_sites.to_vec();
    let ranking_keys: Vec<String> = catalog
        .iter()
        .filter(|site| site["enabled"] != false && site["rankings"] == true)
        .map(|site| string(site, "key"))
        .collect();
    let service = shell.app.service.clone();
    let locale = shell.app.locale();
    page.scope.clone().run(
        move |request| {
            let mut commercial = Vec::new();
            let mut community = Vec::new();
            for key in ranking_keys {
                let raw = match service.source_manifest(key, request.clone()) {
                    Ok(raw) => raw,
                    Err(_) => continue,
                };
                let Ok(manifest) = parse(&raw) else {
                    continue;
                };
                let Ok(copy) = CopyCatalog::new(locale.clone(), Some(manifest["i18n"].to_string()))
                else {
                    continue;
                };
                let manifest = Arc::new(manifest);
                let source = string(&manifest, "key");
                let default_cat = string(&manifest, "category");
                let ranking_only = manifest["rankingOnly"] == true;
                for board in rows(&manifest["rankings"]) {
                    let bkey = string(board, "key");
                    if bkey.is_empty() {
                        continue;
                    }
                    let category = board["category"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(|| default_cat.clone());
                    let section = board["section"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(|| {
                            if ranking_only { "market" } else { "site" }.to_owned()
                        });
                    let kind = board["kind"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .unwrap_or("work")
                        .to_owned();
                    if !SECTION_ORDER.contains(&section.as_str())
                        || !KIND_ORDER.contains(&kind.as_str())
                    {
                        continue;
                    }
                    let label = copy.text(
                        board["label"].as_str().unwrap_or(&bkey).to_owned(),
                        Default::default(),
                    );
                    let metric = copy.text(string(board, "metric"), Default::default());
                    let opens_work =
                        kind == "work" && !string(board, "feed").is_empty();
                    let entry = BoardEntry {
                        manifest: manifest.clone(),
                        board: board.clone(),
                        id: format!("{source}:{bkey}"),
                        source: source.clone(),
                        key: bkey,
                        label,
                        metric,
                        category,
                        section: section.clone(),
                        kind,
                        opens_work,
                        copy: copy.clone(),
                    };
                    if section == "market" {
                        commercial.push(entry);
                    } else {
                        community.push(entry);
                    }
                }
            }
            commercial.extend(community);
            Ok(commercial)
        },
        move |res| {
            clear(&page.body);
            let boards = match res {
                Ok(v) => v,
                Err(e) => {
                    let (s, sites) = (shell.clone(), catalog.clone());
                    failure(&page.body, &shell.app, e, move || {
                        open(s.clone(), &sites);
                    });
                    return;
                }
            };
            if boards.is_empty() {
                let empty = column(10);
                empty.set_halign(gtk::Align::Center);
                empty.set_margin_top(36);
                let title = section_heading(&shell.tr("暂无可用排行榜"));
                title.set_halign(gtk::Align::Center);
                empty.append(&title);
                let sub = dim_label(&shell.tr("在站点管理中启用或安装站点"));
                sub.set_halign(gtk::Align::Center);
                empty.append(&sub);
                let s = shell.clone();
                let manage = pill_button(&shell.tr("查看全部"), move || sites::manage(s.clone()));
                manage.set_halign(gtk::Align::Center);
                empty.append(&manage);
                page.body.append(&empty);
                return;
            }
            let order =
                serde_json::from_value(shell.app.pref("domainOrder")).unwrap_or_default();
            let domains = park_ffi::discovery_domains(order, "all".into(), "all".into());
            let mut categories = Vec::new();
            for cat in domains.into_iter().chain(boards.iter().map(|b| b.category.clone())) {
                if boards.iter().any(|b| b.category == cat) && !categories.contains(&cat) {
                    categories.push(cat);
                }
            }
            let saved = ranking_selection(&shell.app);
            let initial_cat = saved["category"]
                .as_str()
                .filter(|c| categories.iter().any(|x| x == c))
                .unwrap_or(&categories[0]);
            let Some(initial) = choose_board(&boards, &saved, initial_cat, None, None) else {
                page.body.append(&label(&shell.tr("暂无可用排行榜")));
                return;
            };
            let state = Rc::new(RankingsState {
                shell: shell.clone(),
                page: page.clone(),
                boards,
                categories,
                catalog,
                active: RefCell::new(initial),
                options: RefCell::new(json!({})),
                option_defs: RefCell::new(Vec::new()),
                items: RefCell::new(Vec::new()),
                seen: RefCell::new(HashSet::new()),
                cursors: RefCell::new(HashSet::new()),
                page_num: Cell::new(1),
                offset: Cell::new(0),
                cursor: RefCell::new(Value::Null),
                has_next: Cell::new(true),
                show_blocked: Cell::new(false),
                generation: Cell::new(0),
                selector_box: column(8),
                option_box: column(8),
                metric_label: dim_label(""),
                hidden_label: dim_label(""),
                list_box: column(0),
                footer_box: column(8),
                blocked_btn: gtk::Button::from_icon_name("view-conceal-symbolic"),
            });
            state.mount();
        },
    );
}

struct RankingsState {
    shell: Rc<Shell>,
    page: Page,
    boards: Vec<BoardEntry>,
    categories: Vec<String>,
    catalog: Vec<Value>,
    active: RefCell<BoardEntry>,
    options: RefCell<Value>,
    option_defs: RefCell<Vec<Value>>,
    items: RefCell<Vec<Value>>,
    seen: RefCell<HashSet<String>>,
    cursors: RefCell<HashSet<String>>,
    page_num: Cell<usize>,
    offset: Cell<usize>,
    cursor: RefCell<Value>,
    has_next: Cell<bool>,
    show_blocked: Cell<bool>,
    generation: Cell<u64>,
    selector_box: gtk::Box,
    option_box: gtk::Box,
    metric_label: gtk::Label,
    hidden_label: gtk::Label,
    list_box: gtk::Box,
    footer_box: gtk::Box,
    blocked_btn: gtk::Button,
}

impl RankingsState {
    fn mount(self: &Rc<Self>) {
        let top = row(8);
        let heading = section_heading(&self.shell.tr("排行榜"));
        heading.set_hexpand(true);
        top.append(&heading);

        self.blocked_btn
            .set_tooltip_text(Some(&self.shell.tr("显示已屏蔽内容")));
        self.blocked_btn.add_css_class("flat");
        let st = self.clone();
        self.blocked_btn.connect_clicked(move |_| st.toggle_blocked());
        top.append(&self.blocked_btn);

        let refresh_btn = gtk::Button::from_icon_name("view-refresh-symbolic");
        refresh_btn.set_tooltip_text(Some(&self.shell.tr("刷新")));
        refresh_btn.add_css_class("flat");
        let st = self.clone();
        refresh_btn.connect_clicked(move |_| st.load_page(true));
        top.append(&refresh_btn);

        let cfg_btn = gtk::Button::from_icon_name("preferences-system-symbolic");
        cfg_btn.set_tooltip_text(Some(&self.shell.tr("排行榜配置")));
        cfg_btn.add_css_class("flat");
        let st = self.clone();
        cfg_btn.connect_clicked(move |_| st.open_configuration());
        top.append(&cfg_btn);

        self.page.body.append(&top);

        let panel = column(10);
        panel.add_css_class("park-section");
        panel.append(&self.selector_box);
        panel.append(&self.option_box);
        panel.append(&self.metric_label);
        self.page.body.append(&panel);

        self.hidden_label.set_halign(gtk::Align::Center);
        self.hidden_label.set_visible(false);
        self.page.body.append(&self.hidden_label);
        self.page.body.append(&self.list_box);
        self.page.body.append(&self.footer_box);

        let st = self.clone();
        self.page.set_refresh(move || st.load_page(true));

        self.rebuild_selectors();
        self.load_board_options();
    }

    fn toggle_blocked(self: &Rc<Self>) {
        let next = !self.show_blocked.get();
        self.show_blocked.set(next);
        self.blocked_btn.set_icon_name(if next {
            "view-reveal-symbolic"
        } else {
            "view-conceal-symbolic"
        });
        self.blocked_btn.set_tooltip_text(Some(&self.shell.tr(if next {
            "隐藏已屏蔽内容"
        } else {
            "显示已屏蔽内容"
        })));
        if next {
            self.blocked_btn.add_css_class("park-tab-active");
        } else {
            self.blocked_btn.remove_css_class("park-tab-active");
        }
        show_toast(
            &self.shell.window,
            &self.shell.tr(if next {
                "已显示屏蔽内容"
            } else {
                "已隐藏屏蔽内容"
            }),
        );
        self.render_items();
    }

    fn select_board(self: &Rc<Self>, next: BoardEntry) {
        if self.active.borrow().id == next.id {
            return;
        }
        save_ranking_selection(&self.shell.app, |state| remember_board(state, &next));
        *self.active.borrow_mut() = next;
        self.rebuild_selectors();
        self.load_board_options();
    }

    fn rebuild_selectors(self: &Rc<Self>) {
        clear(&self.selector_box);
        let board = self.active.borrow().clone();
        let grid_row1 = row(10);
        grid_row1.set_homogeneous(true);
        let grid_row2 = row(10);
        grid_row2.set_homogeneous(true);

        let cat_labels: Vec<String> = self
            .categories
            .iter()
            .map(|c| self.shell.tr(crate::app::category_name(c)))
            .collect();
        let cat_refs: Vec<&str> = cat_labels.iter().map(String::as_str).collect();
        let cat_dd = gtk::DropDown::from_strings(&cat_refs);
        let cat_idx = self
            .categories
            .iter()
            .position(|c| c == &board.category)
            .unwrap_or(0);
        cat_dd.set_selected(cat_idx as u32);
        let st = self.clone();
        cat_dd.connect_selected_notify(move |dd| {
            let idx = dd.selected() as usize;
            if let Some(cat) = st.categories.get(idx) {
                if cat != &st.active.borrow().category {
                    let saved = ranking_selection(&st.shell.app);
                    if let Some(next) = choose_board(&st.boards, &saved, cat, None, None) {
                        st.select_board(next);
                    }
                }
            }
        });
        grid_row1.append(&labeled_field(&self.shell.tr("分类"), &cat_dd));

        let in_cat: Vec<BoardEntry> = self
            .boards
            .iter()
            .filter(|b| b.category == board.category)
            .cloned()
            .collect();
        let sections: Vec<&str> = SECTION_ORDER
            .into_iter()
            .filter(|s| in_cat.iter().any(|b| b.section == *s))
            .collect();
        let sec_labels: Vec<String> = sections
            .iter()
            .map(|s| section_label(&self.shell, s))
            .collect();
        let sec_refs: Vec<&str> = sec_labels.iter().map(String::as_str).collect();
        let sec_dd = gtk::DropDown::from_strings(&sec_refs);
        let sec_idx = sections
            .iter()
            .position(|s| *s == board.section)
            .unwrap_or(0);
        sec_dd.set_selected(sec_idx as u32);
        let st = self.clone();
        let sections_owned: Vec<String> = sections.iter().map(|s| (*s).to_owned()).collect();
        sec_dd.connect_selected_notify(move |dd| {
            let idx = dd.selected() as usize;
            if let Some(sec) = sections_owned.get(idx) {
                let current_cat = st.active.borrow().category.clone();
                if sec != &st.active.borrow().section {
                    let saved = ranking_selection(&st.shell.app);
                    if let Some(next) =
                        choose_board(&st.boards, &saved, &current_cat, Some(sec), None)
                    {
                        st.select_board(next);
                    }
                }
            }
        });
        grid_row1.append(&labeled_field(&self.shell.tr("来源"), &sec_dd));

        let in_sec: Vec<BoardEntry> = in_cat
            .into_iter()
            .filter(|b| b.section == board.section)
            .collect();
        let kinds: Vec<&str> = KIND_ORDER
            .into_iter()
            .filter(|k| in_sec.iter().any(|b| b.kind == *k))
            .collect();
        let kind_labels: Vec<String> = kinds.iter().map(|k| kind_label(&self.shell, k)).collect();
        let kind_refs: Vec<&str> = kind_labels.iter().map(String::as_str).collect();
        let kind_dd = gtk::DropDown::from_strings(&kind_refs);
        let kind_idx = kinds.iter().position(|k| *k == board.kind).unwrap_or(0);
        kind_dd.set_selected(kind_idx as u32);
        let st = self.clone();
        let kinds_owned: Vec<String> = kinds.iter().map(|k| (*k).to_owned()).collect();
        kind_dd.connect_selected_notify(move |dd| {
            let idx = dd.selected() as usize;
            if let Some(kind) = kinds_owned.get(idx) {
                let (cat, sec) = {
                    let b = st.active.borrow();
                    (b.category.clone(), b.section.clone())
                };
                if kind != &st.active.borrow().kind {
                    let saved = ranking_selection(&st.shell.app);
                    if let Some(next) =
                        choose_board(&st.boards, &saved, &cat, Some(&sec), Some(kind))
                    {
                        st.select_board(next);
                    }
                }
            }
        });
        grid_row2.append(&labeled_field(&self.shell.tr("类型"), &kind_dd));

        let matching: Vec<BoardEntry> = in_sec
            .into_iter()
            .filter(|b| b.kind == board.kind)
            .collect();
        let board_labels: Vec<String> = matching
            .iter()
            .map(|b| format!("{} · {}", string(&b.manifest, "name"), b.label))
            .collect();
        let board_refs: Vec<&str> = board_labels.iter().map(String::as_str).collect();
        let board_dd = gtk::DropDown::from_strings(&board_refs);
        let board_idx = matching.iter().position(|b| b.id == board.id).unwrap_or(0);
        board_dd.set_selected(board_idx as u32);
        let st = self.clone();
        board_dd.connect_selected_notify(move |dd| {
            let idx = dd.selected() as usize;
            if let Some(next) = matching.get(idx) {
                if next.id != st.active.borrow().id {
                    st.select_board(next.clone());
                }
            }
        });
        grid_row2.append(&labeled_field(&self.shell.tr("榜单"), &board_dd));

        self.selector_box.append(&grid_row1);
        self.selector_box.append(&grid_row2);

        self.metric_label.set_text(&board.metric);
        self.metric_label.set_visible(!board.metric.is_empty());
    }

    fn load_board_options(self: &Rc<Self>) {
        self.page.scope.cancel();
        let gen = self.generation.get() + 1;
        self.generation.set(gen);
        clear(&self.option_box);
        clear(&self.list_box);
        self.hidden_label.set_visible(false);
        loading(&self.footer_box, &self.shell.app);

        let board = self.active.borrow().clone();
        let declared = rows(&board.board["options"]).to_vec();
        if declared.iter().any(|o| o["dynamic"] == true) {
            let st = self.clone();
            browse::read(
                self.shell.clone(),
                self.page.clone(),
                board.source.clone(),
                BrowseMethod::RankingOptions,
                json!([board.key]),
                move |result| {
                    if st.generation.get() != gen {
                        return;
                    }
                    match result {
                        Ok(v) => st.apply_option_defs(rows(&v).to_vec()),
                        Err(e) => {
                            let retry = st.clone();
                            failure(&st.footer_box, &st.shell.app, e, move || {
                                retry.load_board_options()
                            });
                        }
                    }
                },
            );
        } else {
            self.apply_option_defs(declared);
        }
    }

    fn apply_option_defs(self: &Rc<Self>, defs: Vec<Value>) {
        if !defs.iter().any(|o| matches!(o["key"].as_str(), Some("genre" | "category" | "categories" | "tag" | "tags"))) {
            self.render_options(defs, None);
            return;
        }
        let source = self.active.borrow().source.clone();
        let locale = self.shell.app.locale();
        let store = self.shell.app.store.clone();
        let state = self.clone();
        let generation = self.generation.get();
        self.page.scope.run(
            move |_| Ok(store.installed_dictionary(source.clone(), locale.clone())
                .ok().flatten()
                .and_then(|bytes| park_ffi::SearchDictionary::new(bytes, source, locale).ok())),
            move |result| {
                if generation == state.generation.get() {
                    state.render_options(defs, result.ok().flatten());
                }
            },
        );
    }

    fn render_options(self: &Rc<Self>, defs: Vec<Value>, dictionary: Option<Arc<park_ffi::SearchDictionary>>) {
        clear(&self.option_box);
        *self.option_defs.borrow_mut() = defs.clone();
        let board = self.active.borrow().clone();
        let saved = ranking_selection(&self.shell.app);
        let saved_opts = &saved["options"][&board.id];
        let mut initial = json!({});
        let row_wrap = gtk::FlowBox::builder()
            .selection_mode(gtk::SelectionMode::None)
            .row_spacing(8)
            .column_spacing(10)
            .min_children_per_line(1)
            .max_children_per_line(4)
            .build();
        let mut has_select = false;

        for opt in &defs {
            let values = rows(&opt["values"]).to_vec();
            if values.is_empty() {
                continue;
            }
            let key = string(opt, "key");
            let opt_label = board.copy.text(
                opt["label"].as_str().unwrap_or(&key).to_owned(),
                Default::default(),
            );
            let choice_label = |choice: &Value| {
                let name = string(choice, "label");
                if matches!(key.as_str(), "genre" | "category" | "categories" | "tag" | "tags") {
                    if let Some(text) = dictionary.as_ref().and_then(|pack| pack.translation(name.clone(), key.clone())) {
                        return text;
                    }
                }
                board.copy.text(name, Default::default())
            };
            if opt["type"] == "multi" {
                let prior = rows(&saved_opts[&key]);
                let defaults: Vec<Value> = if !prior.is_empty()
                    && prior
                        .iter()
                        .all(|p| values.iter().any(|v| &v["value"] == p))
                {
                    prior.to_vec()
                } else {
                    rows(&opt["default"]).to_vec()
                };
                initial[&key] = Value::Array(defaults.clone());
                let box_wrap = column(4);
                if defs.len() > 1 {
                    box_wrap.append(&dim_label(&opt_label));
                }
                let pills = gtk::FlowBox::builder()
                    .selection_mode(gtk::SelectionMode::None)
                    .row_spacing(6)
                    .column_spacing(6)
                    .build();
                pills.add_css_class("park-tags");
                for choice in &values {
                    let lbl = choice_label(choice);
                    let btn = gtk::ToggleButton::with_label(&lbl);
                    btn.add_css_class("park-action-tag");
                    let value = choice["value"].clone();
                    btn.set_active(defaults.contains(&value));
                    let (st, key) = (self.clone(), key.clone());
                    btn.connect_toggled(move |b| {
                        let mut cur = rows(&st.options.borrow()[&key]).to_vec();
                        cur.retain(|v| v != &value);
                        if b.is_active() {
                            cur.push(value.clone());
                        }
                        st.options.borrow_mut()[&key] = Value::Array(cur);
                        st.persist_options();
                        st.load_page(true);
                    });
                    pills.insert(&btn, -1);
                }
                box_wrap.append(&pills);
                self.option_box.append(&box_wrap);
                continue;
            }
            let prior = &saved_opts[&key];
            let chosen_idx = values
                .iter()
                .position(|v| &v["value"] == prior)
                .or_else(|| values.iter().position(|v| v["value"] == opt["default"]))
                .unwrap_or(0);
            initial[&key] = values[chosen_idx]["value"].clone();
            let labels: Vec<String> = values
                .iter()
                .map(choice_label)
                .collect();
            let refs: Vec<&str> = labels.iter().map(String::as_str).collect();
            let dd = gtk::DropDown::from_strings(&refs);
            dd.set_selected(chosen_idx as u32);
            let (st, key) = (self.clone(), key.clone());
            dd.connect_selected_notify(move |choice| {
                if let Some(v) = values.get(choice.selected() as usize) {
                    st.options.borrow_mut()[&key] = v["value"].clone();
                    st.persist_options();
                    st.load_page(true);
                }
            });
            row_wrap.insert(&labeled_field(&opt_label, &dd), -1);
            has_select = true;
        }
        if has_select {
            self.option_box.prepend(&row_wrap);
        }
        self.option_box.set_visible(self.option_box.first_child().is_some());
        *self.options.borrow_mut() = initial;
        self.persist_options();
        self.load_page(true);
    }

    fn persist_options(&self) {
        let board = self.active.borrow().clone();
        let opts = self.options.borrow().clone();
        save_ranking_selection(&self.shell.app, |state| {
            remember_board(state, &board);
            ensure_obj(state, "options")[&board.id] = opts;
        });
    }

    fn load_page(self: &Rc<Self>, reset: bool) {
        if reset {
            self.page.scope.cancel();
            let gen = self.generation.get() + 1;
            self.generation.set(gen);
            self.items.borrow_mut().clear();
            self.seen.borrow_mut().clear();
            self.cursors.borrow_mut().clear();
            self.page_num.set(1);
            self.offset.set(0);
            *self.cursor.borrow_mut() = Value::Null;
            self.has_next.set(true);
            clear(&self.list_box);
            self.hidden_label.set_visible(false);
        }
        if !self.has_next.get() {
            return;
        }
        let gen = self.generation.get();
        loading(&self.footer_box, &self.shell.app);
        let board = self.active.borrow().clone();
        let page_num = self.page_num.get();
        let offset = self.offset.get();
        let cursor = self.cursor.borrow().clone();
        let args = json!([
            board.key,
            {
                "page": page_num,
                "offset": offset,
                "cursor": cursor,
                "options": *self.options.borrow(),
            }
        ]);
        let st = self.clone();
        browse::read(
            self.shell.clone(),
            self.page.clone(),
            board.source.clone(),
            BrowseMethod::Ranking,
            args,
            move |result| {
                if st.generation.get() != gen {
                    return;
                }
                let data = match result {
                    Ok(v) => v,
                    Err(e) => {
                        let retry = st.clone();
                        failure(&st.footer_box, &st.shell.app, e, move || {
                            retry.load_page(false)
                        });
                        return;
                    }
                };
                let raw_items = rows(&data["items"]);
                let mut loaded = st.items.borrow_mut();
                let mut seen = st.seen.borrow_mut();
                for (i, item) in raw_items.iter().enumerate() {
                    let mut entry = item.clone();
                    if entry["rank"].is_null() {
                        entry["rank"] = json!(offset + i + 1);
                    }
                    let uid = format!(
                        "{}:{}:{}",
                        board.source,
                        entry["kind"].as_str().unwrap_or(&board.kind),
                        string(&entry, "id")
                    );
                    if seen.insert(uid) {
                        loaded.push(entry);
                    }
                }
                drop(loaded);
                drop(seen);

                st.offset.set(offset + raw_items.len());
                st.page_num.set(page_num + 1);
                let next_cursor = data["cursor"].clone();
                let valid_next = data["hasNext"] == true
                    && (next_cursor.is_null()
                        || st.cursors.borrow_mut().insert(next_cursor.to_string()));
                *st.cursor.borrow_mut() = next_cursor;
                st.has_next.set(valid_next);

                st.render_items();
                clear(&st.footer_box);
                if st.list_box.first_child().is_none() && !valid_next {
                    let empty = dim_label(&st.shell.tr("暂无可用排行榜"));
                    empty.set_halign(gtk::Align::Center);
                    empty.set_margin_top(24);
                    st.footer_box.append(&empty);
                } else if valid_next {
                    let more_st = st.clone();
                    let more_btn = pill_button(&st.shell.tr("加载更多"), move || {
                        more_st.load_page(false)
                    });
                    more_btn.set_halign(gtk::Align::Center);
                    st.footer_box.append(&more_btn);
                }
            },
        );
    }

    fn render_items(self: &Rc<Self>) {
        clear(&self.list_box);
        let board = self.active.borrow().clone();
        let show_blocked = self.show_blocked.get();
        let all = self.items.borrow();
        let mut hidden = 0usize;
        let covers: browse::Covers = Default::default();

        for item in all.iter() {
            if !show_blocked && browse::blocked(&self.shell, &board.source, item) {
                hidden += 1;
                continue;
            }
            self.append_row(&board, item, &covers);
        }
        if hidden > 0 {
            self.hidden_label.set_text(
                &self
                    .shell
                    .tr("（已屏蔽 {value0} 部）")
                    .replace("{value0}", &hidden.to_string()),
            );
            self.hidden_label.set_visible(true);
        } else {
            self.hidden_label.set_visible(false);
        }
        if !covers.borrow().is_empty() {
            browse::load_source_covers(
                &self.shell.app,
                &self.page.scope,
                board.source.clone(),
                covers,
                Default::default(),
            );
        }
    }

    fn append_row(self: &Rc<Self>, board: &BoardEntry, item: &Value, covers: &browse::Covers) {
        let rank_text = item["rank"]
            .as_u64()
            .map(|n| n.to_string())
            .or_else(|| item["rank"].as_str().map(str::to_owned))
            .unwrap_or_default();
        let title = string(item, "title");
        let subtitle = item["subtitle"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| item["description"].as_str().filter(|s| !s.is_empty()))
            .unwrap_or_default()
            .to_owned();
        let work_count = item["workCount"]
            .as_u64()
            .map(|n| n.to_string())
            .or_else(|| item["workCount"].as_str().map(str::to_owned))
            .unwrap_or_default();
        let cover_url = string(item, "cover");
        let item_kind = item["kind"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or(&board.kind);
        let has_detail = item_kind == "work";
        let has_search = board.kind != "seller" && !board.opens_work;

        let line = row(12);
        line.add_css_class("park-ranking-row");

        let rank_lbl = gtk::Label::builder()
            .label(&rank_text)
            .xalign(0.0)
            .valign(gtk::Align::Start)
            .width_request(40)
            .build();
        rank_lbl.add_css_class("park-ranking-rank");
        if !rank_text.is_empty() {
            rank_lbl.set_tooltip_text(Some(
                &self.shell.tr("第 {rank} 名").replace("{rank}", &rank_text),
            ));
        }
        line.append(&rank_lbl);

        if cover_url.starts_with("https://") && !self.shell.app.data_saving() {
            let width = if board.category == "jav" { 120 } else { 76 };
            let height = 104;
            let picture = gtk::Picture::new();
            if item["coverBlurred"] == true {
                picture.add_css_class("park-source-blurred");
            }
            picture.set_content_fit(gtk::ContentFit::Contain);
            picture.set_can_shrink(true);
            let frame = gtk::Overlay::new();
            frame.set_size_request(width, height);
            frame.set_valign(gtk::Align::Start);
            frame.add_css_class("park-cover-frame");
            frame.add_overlay(&picture);
            covers.borrow_mut().push_back((picture, cover_url, None));
            if has_detail {
                let (st, b, row_val) = (self.clone(), board.clone(), item.clone());
                let cover_btn = gtk::Button::new();
                cover_btn.add_css_class("flat");
                cover_btn.set_valign(gtk::Align::Start);
                cover_btn.set_tooltip_text(Some(&title));
                cover_btn.set_child(Some(&frame));
                cover_btn.connect_clicked(move |_| st.open_detail(&b, &row_val));
                line.append(&cover_btn);
            } else {
                line.append(&frame);
            }
        }

        let info = column(8);
        info.set_hexpand(true);

        let top_info = row(8);
        let text_col = column(3);
        text_col.set_hexpand(true);

        let title_lbl = gtk::Label::builder()
            .label(&title)
            .wrap(true)
            .xalign(0.0)
            .lines(3)
            .ellipsize(gtk::pango::EllipsizeMode::End)
            .build();
        title_lbl.add_css_class("park-ranking-title");
        if matches!(item_kind, "work" | "genre") {
            browse::translate_visible(&self.shell, &title_lbl);
        }
        text_col.append(&title_lbl);

        let sub_lbl = if !subtitle.is_empty() {
            let l = gtk::Label::builder()
                .label(&subtitle)
                .wrap(true)
                .xalign(0.0)
                .lines(2)
                .ellipsize(gtk::pango::EllipsizeMode::End)
                .build();
            l.add_css_class("dim-label");
            text_col.append(&l);
            Some(l)
        } else {
            None
        };

        if !work_count.is_empty() {
            let wc = dim_label(
                &self
                    .shell
                    .tr("作品数：{count}")
                    .replace("{count}", &work_count),
            );
            text_col.append(&wc);
        }

        let expanded = Cell::new(false);
        let expand_click = gtk::GestureClick::new();
        expand_click.connect_released(move |_, _, _, _| {
            let next = !expanded.get();
            expanded.set(next);
            title_lbl.set_lines(if next { -1 } else { 3 });
            title_lbl.set_ellipsize(if next {
                gtk::pango::EllipsizeMode::None
            } else {
                gtk::pango::EllipsizeMode::End
            });
            if let Some(sub) = &sub_lbl {
                sub.set_lines(if next { -1 } else { 2 });
                sub.set_ellipsize(if next {
                    gtk::pango::EllipsizeMode::None
                } else {
                    gtk::pango::EllipsizeMode::End
                });
            }
        });
        text_col.add_controller(expand_click);
        top_info.append(&text_col);

        if let Some(url) = item["url"]
            .as_str()
            .filter(|s| url::Url::parse(s).is_ok_and(|u| park_net::public_https(&u)))
        {
            let domains: Vec<String> = rows(&board.manifest["domains"])
                .iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect();
            let ext_btn = gtk::Button::from_icon_name("go-jump-symbolic");
            ext_btn.add_css_class("flat");
            ext_btn.set_valign(gtk::Align::Start);
            ext_btn.set_tooltip_text(Some(&self.shell.tr("打开原站")));
            let in_domains = url::Url::parse(url)
                .is_ok_and(|address| park_net::authorize(&address, &domains).is_ok());
            if !in_domains {
                let (parent, address) = (self.shell.window.clone(), url.to_owned());
                ext_btn.connect_clicked(move |_| {
                    gtk::UriLauncher::new(&address).launch(
                        Some(&parent),
                        gio::Cancellable::NONE,
                        |_| {},
                    );
                });
            } else {
                let (s, page, key, address) = (
                    self.shell.clone(),
                    self.page.clone(),
                    board.source.clone(),
                    url.to_owned(),
                );
                ext_btn.connect_clicked(move |_| {
                    let (service, key, address, s, page) = (
                        s.app.service.clone(),
                        key.clone(),
                        address.clone(),
                        s.clone(),
                        page.clone(),
                    );
                    let (site, uri) = (key.clone(), address.clone());
                    page.scope.clone().run(
                        move |r| {
                            service
                                .site_document(site, uri, false, r)
                                .map_err(source_error)
                        },
                        move |result| match result {
                            Ok(session) => crate::browser::open_site(
                                &s.window,
                                &s.app.browser,
                                &key,
                                session,
                                &address,
                                false,
                                &s.tr("完成"),
                                |_| {},
                            ),
                            Err(e) => show_toast(&s.window, &s.tr(e)),
                        },
                    );
                });
            }
            top_info.append(&ext_btn);
        }

        info.append(&top_info);

        if has_detail || has_search {
            let actions = row(8);
            actions.set_homogeneous(true);
            actions.set_halign(gtk::Align::Start);
            actions.add_css_class("park-ranking-actions");
            if has_detail {
                let (st, b, row_val) = (self.clone(), board.clone(), item.clone());
                let btn = pill_button(&self.shell.tr("详情"), move || {
                    st.open_detail(&b, &row_val)
                });
                btn.set_width_request(96);
                actions.append(&btn);
            }
            if has_search {
                let (st, b, row_val) = (self.clone(), board.clone(), item.clone());
                let btn = pill_button(&self.shell.tr("搜索"), move || {
                    st.open_search(&b, &row_val)
                });
                btn.set_width_request(96);
                actions.append(&btn);
            }
            info.append(&actions);
        }

        line.append(&info);
        self.list_box.append(&line);
        self.list_box
            .append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    }

    fn open_search(&self, board: &BoardEntry, item: &Value) {
        let title = string(item, "title");
        let word = item["keyword"]
            .as_str()
            .map(str::trim)
            .filter(|w| !w.is_empty())
            .unwrap_or(&title)
            .to_owned();
        let saved = ranking_selection(&self.shell.app);
        let pref = saved["searchSources"][&board.category]
            .as_str()
            .unwrap_or_default();
        let sites = search_sites_for(&self.catalog, &board.category);
        let chosen = if pref == "preferred" {
            sites.first().cloned()
        } else if !pref.is_empty() {
            sites.into_iter().find(|s| string(s, "key") == pref)
        } else {
            None
        };
        if let Some(site) = chosen {
            let page = self.shell.page(&word, false);
            let queue = Rc::new(RefCell::new(std::collections::VecDeque::from([site])));
            collections::search_next(
                self.shell.clone(),
                page.clone(),
                page.body.clone(),
                word,
                queue,
            );
        } else {
            resources(self.shell.clone(), word, board.category.clone());
        }
    }

    fn open_detail(&self, board: &BoardEntry, item: &Value) {
        let saved = ranking_selection(&self.shell.app);
        let pref = saved["detailSources"][&board.category]
            .as_str()
            .unwrap_or_default()
            .to_owned();
        let mut candidates =
            detail_sites_for(&self.catalog, &self.boards, &board.category, Some(&board.source));
        candidates.sort_by_key(|s| if string(s, "key") == board.source { 0 } else { 1 });
        let pinned = (!pref.is_empty() && candidates.iter().any(|s| string(s, "key") == pref))
            .then_some(pref);

        if (pinned.is_none() || pinned.as_deref() == Some(board.source.as_str()))
            && (board.opens_work || board.manifest["capabilities"]["metadataDetail"] == true)
        {
            let mut work = item.clone();
            if board.opens_work {
                if let Some(id) = item["workId"].as_str().filter(|s| !s.is_empty()) {
                    work["id"] = json!(id);
                }
            }
            work["board"] = board.board["key"].clone();
            browse::detail(self.shell.clone(), Rc::new((*board.manifest).clone()), work);
            return;
        }
        open_detail_resolver(
            self.shell.clone(),
            board.clone(),
            item.clone(),
            candidates,
            pinned,
        );
    }

    fn open_configuration(self: &Rc<Self>) {
        let page = self.shell.page(&self.shell.tr("排行榜配置"), false);
        let saved = ranking_selection(&self.shell.app);
        let origin = self.active.borrow().source.clone();

        for category in &self.categories {
            let cat_name = self.shell.tr(crate::app::category_name(category));
            let card = column(10);
            card.add_css_class("park-section");
            card.append(&section_heading(&cat_name));

            let origin_for_cat = self
                .boards
                .iter()
                .any(|b| b.source == origin && b.category == *category)
                .then_some(origin.as_str());
            let detail_sites = detail_sites_for(&self.catalog, &self.boards, category, origin_for_cat);
            let mut detail_keys = vec![String::new()];
            let mut detail_labels = vec![self.shell.tr("源站优先")];
            for s in &detail_sites {
                detail_keys.push(string(s, "key"));
                let name = string(s, "name");
                detail_labels.push(if name.is_empty() { string(s, "key") } else { name });
            }
            let detail_refs: Vec<&str> = detail_labels.iter().map(String::as_str).collect();
            let detail_dd = gtk::DropDown::from_strings(&detail_refs);
            let cur_detail = saved["detailSources"][category].as_str().unwrap_or_default();
            let detail_idx = detail_keys
                .iter()
                .position(|k| k == cur_detail)
                .unwrap_or(0);
            detail_dd.set_selected(detail_idx as u32);
            let (app, cat) = (self.shell.app.clone(), category.clone());
            detail_dd.connect_selected_notify(move |dd| {
                if let Some(val) = detail_keys.get(dd.selected() as usize) {
                    save_ranking_selection(&app, |state| {
                        let map = ensure_obj(state, "detailSources");
                        if val.is_empty() {
                            if let Some(obj) = map.as_object_mut() {
                                obj.remove(&cat);
                            }
                        } else {
                            map[&cat] = json!(val);
                        }
                    });
                }
            });
            card.append(&setting_row(&self.shell.tr("详情站点"), &detail_dd));

            let search_sites = search_sites_for(&self.catalog, category);
            let mut search_keys = vec![String::new(), "preferred".to_owned()];
            let mut search_labels = vec![self.shell.tr("全部"), self.shell.tr("域首选项")];
            for s in &search_sites {
                search_keys.push(string(s, "key"));
                let name = string(s, "name");
                search_labels.push(if name.is_empty() { string(s, "key") } else { name });
            }
            let search_refs: Vec<&str> = search_labels.iter().map(String::as_str).collect();
            let search_dd = gtk::DropDown::from_strings(&search_refs);
            let cur_search = saved["searchSources"][category].as_str().unwrap_or_default();
            let search_idx = search_keys
                .iter()
                .position(|k| k == cur_search)
                .unwrap_or(0);
            search_dd.set_selected(search_idx as u32);
            let (app, cat) = (self.shell.app.clone(), category.clone());
            search_dd.connect_selected_notify(move |dd| {
                if let Some(val) = search_keys.get(dd.selected() as usize) {
                    save_ranking_selection(&app, |state| {
                        ensure_obj(state, "searchSources")[&cat] = json!(val);
                    });
                }
            });
            card.append(&setting_row(&self.shell.tr("搜索站点"), &search_dd));

            page.body.append(&card);
        }
    }
}

fn labeled_field(title: &str, widget: &impl IsA<gtk::Widget>) -> gtk::Box {
    let box_col = column(4);
    box_col.set_hexpand(true);
    box_col.append(&dim_label(title));
    widget.set_hexpand(true);
    box_col.append(widget);
    box_col
}

fn setting_row(title: &str, control: &impl IsA<gtk::Widget>) -> gtk::Box {
    let line = row(12);
    let lbl = label(title);
    lbl.set_hexpand(true);
    lbl.set_valign(gtk::Align::Center);
    line.append(&lbl);
    line.append(control);
    line
}

fn open_detail_resolver(
    shell: Rc<Shell>,
    board: BoardEntry,
    item: Value,
    candidates: Vec<Value>,
    pinned: Option<String>,
) {
    let page = shell.page(&shell.tr("作品资料"), false);
    let title = string(&item, "title");
    let query = item["keyword"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(&title)
        .to_owned();
    let start_key = pinned
        .clone()
        .or_else(|| candidates.first().map(|s| string(s, "key")));
    resolve_detail_from(shell, page, board, item, query, candidates, pinned, start_key);
}

#[allow(clippy::too_many_arguments)]
fn resolve_detail_from(
    shell: Rc<Shell>,
    page: Page,
    board: BoardEntry,
    item: Value,
    query: String,
    candidates: Vec<Value>,
    pinned: Option<String>,
    source_key: Option<String>,
) {
    page.scope.cancel();
    clear(&page.body);
    let Some(source_key) = source_key else {
        page.body.append(&dim_label(&shell.tr("未找到作品资料")));
        return;
    };
    let Some(site) = candidates.iter().find(|s| string(s, "key") == source_key).cloned() else {
        page.body.append(&dim_label(&shell.tr("未找到作品资料")));
        return;
    };
    let own = source_key == board.source;
    if own && (board.opens_work || site["metadataDetail"] == true) {
        let mut work = item.clone();
        if board.opens_work {
            if let Some(id) = item["workId"].as_str().filter(|s| !s.is_empty()) {
                work["id"] = json!(id);
            }
        }
        work["board"] = board.board["key"].clone();
        browse::detail(shell, Rc::new(Arc::unwrap_or_clone(board.manifest)), work);
        return;
    }

    let heading = section_heading(&string(&item, "title"));
    page.body.append(&heading);
    let body = column(10);
    loading(&body, &shell.app);
    page.body.append(&body);

    let is_meta = site["metadataDetail"] == true && site["metadataSearch"] == true;
    let method = if is_meta {
        BrowseMethod::MetadataSearch
    } else {
        BrowseMethod::Search
    };
    let args = if is_meta {
        json!([query, { "category": board.category }])
    } else {
        json!([{ "keyword": query, "page": 1 }])
    };
    let (s, p, b, it, q, cands, pin, sk, b_out) = (
        shell.clone(),
        page.clone(),
        board,
        item,
        query,
        candidates,
        pinned,
        source_key.clone(),
        body.clone(),
    );
    browse::read(shell, page, source_key, method, args, move |result| {
        clear(&b_out);
        let results = match result {
            Ok(v) => {
                if is_meta {
                    rows(&v).to_vec()
                } else {
                    rows(&v["items"]).to_vec()
                }
            }
            Err(e) => {
                let (rs, rp, rb, rit, rq, rc, rpin, rsk) = (
                    s.clone(),
                    p.clone(),
                    b.clone(),
                    it.clone(),
                    q.clone(),
                    cands.clone(),
                    pin.clone(),
                    sk.clone(),
                );
                failure(&b_out, &s.app, e, move || {
                    resolve_detail_from(
                        rs.clone(),
                        rp.clone(),
                        rb.clone(),
                        rit.clone(),
                        rq.clone(),
                        rc.clone(),
                        rpin.clone(),
                        Some(rsk.clone()),
                    )
                });
                append_alt_sources(&b_out, &s, &p, &b, &it, &q, &cands, &pin, &sk);
                return;
            }
        };
        let title_key = normalize_identity(&string(&it, "title"));
        let query_key = normalize_identity(&q);
        let exact: Vec<&Value> = results
            .iter()
            .filter(|row| {
                (!title_key.is_empty() && normalize_identity(&string(row, "title")) == title_key)
                    || (!query_key.is_empty()
                        && (normalize_identity(&string(row, "code")) == query_key
                            || (!is_meta && normalize_identity(&string(row, "id")) == query_key)))
            })
            .collect();
        if exact.len() == 1 {
            browse::detail(s.clone(), Rc::new(site.clone()), exact[0].clone());
            return;
        }
        if results.is_empty() && pin.is_none() {
            if let Some(pos) = cands.iter().position(|c| string(c, "key") == sk) {
                if let Some(next) = cands.get(pos + 1) {
                    resolve_detail_from(
                        s,
                        p,
                        b,
                        it,
                        q,
                        cands.clone(),
                        pin,
                        Some(string(next, "key")),
                    );
                    return;
                }
            }
        }
        if results.is_empty() {
            b_out.append(&dim_label(&s.tr("未找到作品资料")));
        } else {
            b_out.append(&section_heading(&s.tr("选择作品")));
            for cand in results {
                let caption = string(&cand, "title");
                let sub = cand["code"]
                    .as_str()
                    .filter(|v| !v.is_empty())
                    .or_else(|| cand["id"].as_str())
                    .unwrap_or_default();
                let line_label = if sub.is_empty() {
                    caption
                } else {
                    format!("{caption}  ·  {sub}")
                };
                let (ds, dm, dw) = (s.clone(), Rc::new(site.clone()), cand);
                let btn = button(&line_label, move || {
                    browse::detail(ds.clone(), dm.clone(), dw.clone())
                });
                btn.add_css_class("park-list-row");
                btn.set_halign(gtk::Align::Fill);
                b_out.append(&btn);
            }
        }
        append_alt_sources(&b_out, &s, &p, &b, &it, &q, &cands, &pin, &sk);
    });
}

#[allow(clippy::too_many_arguments)]
fn append_alt_sources(
    out: &gtk::Box,
    shell: &Rc<Shell>,
    page: &Page,
    board: &BoardEntry,
    item: &Value,
    query: &str,
    candidates: &[Value],
    pinned: &Option<String>,
    current: &str,
) {
    if pinned.is_some() {
        return;
    }
    let others = row(8);
    for other in candidates.iter().filter(|c| string(c, "key") != current) {
        let name = string(other, "name");
        let key = string(other, "key");
        let label_text = if name.is_empty() { key.clone() } else { name };
        let (s, p, b, it, q, cs) = (
            shell.clone(),
            page.clone(),
            board.clone(),
            item.clone(),
            query.to_owned(),
            candidates.to_vec(),
        );
        others.append(&pill_button(&label_text, move || {
            resolve_detail_from(
                s.clone(),
                p.clone(),
                b.clone(),
                it.clone(),
                q.clone(),
                cs.clone(),
                None,
                Some(key.clone()),
            )
        }));
    }
    if others.first_child().is_some() {
        out.append(&others);
    }
}

pub(super) fn resources(shell: Rc<Shell>, word: String, category: String) {
    let page = shell.page(&word, false);
    let service = shell.app.service.clone();
    loading(&page.body, &shell.app);
    page.scope.clone().run(
        move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
        move |result| {
            clear(&page.body);
            let sites = match result {
                Ok(v) => v,
                Err(e) => return page.body.append(&label(&shell.tr(e))),
            };
            let excluded = shell.app.exclusions.borrow();
            let selected = rows(&sites)
                .iter()
                .filter(|site| {
                    collections::searchable(site)
                        && !excluded.contains(&site["key"])
                        && (category.is_empty() || site["category"] == category)
                })
                .cloned()
                .collect::<std::collections::VecDeque<_>>();
            page.body.append(&label(&format!(
                "{} · {}",
                shell.tr("参与搜索的站点"),
                selected.len()
            )));
            if selected.is_empty() {
                page.body.append(&label(
                    &shell.tr("没有可参与本次聚合搜索的站点，请重新选择范围。"),
                ));
                let s = shell.clone();
                return page
                    .body
                    .append(&button(&shell.tr("参与搜索的站点"), move || {
                        s.switch_tab(Tab::More)
                    }));
            }
            let queue = Rc::new(RefCell::new(selected));
            for _ in 0..3 {
                collections::search_next(
                    shell.clone(),
                    page.clone(),
                    page.body.clone(),
                    word.clone(),
                    queue.clone(),
                );
            }
        },
    );
}
