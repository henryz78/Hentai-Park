use super::*;

/// Suggestions have a separate lifetime from submitted searches and the catalog.
pub(in crate::ui) fn attach(
    shell: &Rc<Shell>,
    body: &gtk::Box,
    input: &gtk::SearchEntry,
    site: Option<String>,
) {
    let panel = column(2);
    let viewport = gtk::ScrolledWindow::builder()
        .child(&panel)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .visible(false)
        .propagate_natural_height(true)
        .max_content_height(180)
        .build();
    body.append(&viewport);
    let state = Rc::new(Suggestions {
        app: shell.app.clone(),
        input: input.downgrade(),
        site,
        scope: Scope::default(),
        composing: Cell::new(false),
        panel,
        viewport,
        seen: RefCell::default(),
        focus: gtk::EventControllerFocus::new(),
        panel_focus: gtk::EventControllerFocus::new(),
    });
    for controller in [&state.focus, &state.panel_focus] {
        let weak = Rc::downgrade(&state);
        controller.connect_leave(move |_| {
            let weak = weak.clone();
            glib::idle_add_local_once(move || {
                if let Some(s) = weak.upgrade() {
                    if !s.focus.contains_focus() && !s.panel_focus.contains_focus() { s.reset(); }
                }
            });
        });
    }
    for widget in [input.upcast_ref::<gtk::Widget>(), state.viewport.upcast_ref::<gtk::Widget>()] {
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let weak = Rc::downgrade(&state);
        keys.connect_key_pressed(move |_, key, _, modifiers| {
            use gtk::gdk::Key;
            let Some(s) = weak.upgrade() else { return glib::Propagation::Proceed; };
            if !s.viewport.is_visible() || s.composing.get()
                || modifiers.intersects(gtk::gdk::ModifierType::CONTROL_MASK
                    | gtk::gdk::ModifierType::ALT_MASK | gtk::gdk::ModifierType::SHIFT_MASK) {
                return glib::Propagation::Proceed;
            }
            let Some(field) = s.input.upgrade() else { return glib::Propagation::Proceed; };
            let current = s.panel.focus_child();
            match key {
                Key::Escape => {
                    field.grab_focus();
                    s.reset();
                }
                Key::Down | Key::Up => {
                    let next = match (key, current) {
                        (Key::Down, Some(button)) => button.next_sibling(),
                        (Key::Down, None) => s.panel.first_child(),
                        (_, Some(button)) => button.prev_sibling(),
                        (_, None) => s.panel.last_child(),
                    };
                    if let Some(button) = next { button.grab_focus(); } else { field.grab_focus(); }
                }
                Key::Return | Key::KP_Enter if s.panel_focus.contains_focus() => {
                    let Some(button) = current.and_downcast::<gtk::Button>() else {
                        return glib::Propagation::Proceed;
                    };
                    button.emit_clicked();
                }
                _ => return glib::Propagation::Proceed,
            }
            glib::Propagation::Stop
        });
        widget.add_controller(keys);
    }
    state.viewport.add_controller(state.panel_focus.clone());
    input.add_controller(state.focus.clone());
    if let Some(text) = input.delegate().and_downcast::<gtk::Text>() {
        let s = state.clone();
        text.connect_preedit_changed(move |_, preedit| {
            s.composing.set(!preedit.is_empty());
            s.reset();
        });
    }
    let s = state.clone();
    input.connect_unmap(move |_| s.reset());
    let s = state.clone();
    input.connect_activate(move |_| s.reset());
    input.connect_changed(move |entry| {
        state.reset();
        let text = entry.text();
        if !state.enabled() || text.trim().is_empty() || text.ends_with(char::is_whitespace) {
            return;
        }
        let word = text.trim().to_owned();
        let s = state.clone();
        let token = s.scope.token();
        glib::timeout_add_local_once(Duration::from_millis(300), move || {
            if s.scope.current(&token) && s.enabled() {
                s.lookup(word);
            }
        });
    });
}

struct Suggestions {
    app: Rc<App>,
    scope: Scope,
    input: glib::WeakRef<gtk::SearchEntry>,
    site: Option<String>,
    composing: Cell<bool>,
    focus: gtk::EventControllerFocus,
    panel_focus: gtk::EventControllerFocus,
    viewport: gtk::ScrolledWindow,
    panel: gtk::Box,
    seen: RefCell<HashSet<(String, String)>>,
}
impl Suggestions {
    fn reset(&self) {
        self.scope.cancel();
        self.seen.borrow_mut().clear();
        clear(&self.panel);
        self.viewport.set_visible(false);
    }
    fn enabled(&self) -> bool {
        self.app.pref_bool("onlineSearchSuggestions")
            && !self.app.incognito()
            && !self.composing.get()
            && (self.focus.contains_focus() || self.panel_focus.contains_focus())
            && self.input.upgrade().is_some_and(|entry| entry.is_mapped())
    }
    fn lookup(self: &Rc<Self>, word: String) {
        let service = self.app.service.clone();
        let excluded = self.app.exclusions.borrow().clone();
        let single = self.site.clone();
        let s = self.clone();
        self.scope.run(
            move |r| {
                if let Some(source) = single {
                    return Ok(VecDeque::from([(source, String::new())]));
                }
                let sites = parse(&service.discovery_sources(r).map_err(source_error)?)?;
                Ok(rows(&sites)
                    .iter()
                    .filter(|v| {
                        searchable(v)
                            && v["searchSuggestions"] == true
                            && !excluded.contains(&v["key"])
                    })
                    .map(|site| (string(site, "key"), string(site, "name")))
                    .collect())
            },
            move |result| {
                if let Ok(sites) = result {
                    let queue = Rc::new(RefCell::new(sites));
                    for _ in 0..4 {
                        s.next(queue.clone(), word.clone());
                    }
                }
            },
        );
    }
    fn next(self: &Rc<Self>, queue: Rc<RefCell<VecDeque<(String, String)>>>, word: String) {
        if !self.enabled() || self.seen.borrow().len() >= 24 {
            return;
        }
        let Some((source, name)) = queue.borrow_mut().pop_front() else {
            return;
        };
        let (service, store, locale, site) = (
            self.app.service.clone(),
            self.app.store.clone(),
            self.app.locale(),
            source.clone(),
        );
        let query = word.clone();
        let s = self.clone();
        self.scope.run(
            move |r| {
                let dictionary = store
                    .installed_dictionary(site.clone(), locale.clone())
                    .ok()
                    .flatten()
                    .and_then(|bytes| {
                        park_ffi::SearchDictionary::new(bytes, site.clone(), locale).ok()
                    })
                    .and_then(|d| serde_json::from_str(&d.suggestions(query.clone())).ok())
                    .unwrap_or(json!([]));
                let result = service
                    .browse(
                        site,
                        BrowseMethod::SearchSuggestions,
                        json!([query,{"dictionary":dictionary}]).to_string(),
                        r,
                    )
                    .map_err(source_error)?;
                parse(&result.content.ok_or("加载失败")?)
            },
            move |result| {
                if !s.enabled() {
                    return;
                }
                if let Ok(data) = result {
                    for row in rows(&data).iter().take(20) {
                        if s.seen.borrow().len() >= 24 {
                            break;
                        }
                        let keyword = string(row, "keyword");
                        if keyword.trim().is_empty()
                            || !s
                                .seen
                                .borrow_mut()
                                .insert((source.clone(), keyword.clone()))
                        {
                            continue;
                        }
                        let label = string(row, "label");
                        let mut parts = vec![if label.is_empty() {
                            keyword.clone()
                        } else {
                            label
                        }];
                        parts.extend(
                            [name.clone(), string(row, "subtitle")]
                                .into_iter()
                                .filter(|v| !v.is_empty()),
                        );
                        let field = s.input.clone();
                        let candidate = button(&parts.join(" · "), move || {
                            if let Some(field) = field.upgrade() {
                                field.grab_focus();
                                field.set_text(&keyword);
                                field.set_position(-1);
                                field.emit_activate();
                            }
                        });
                        candidate.set_focus_on_click(false);
                        candidate.add_css_class("flat");
                        if let Some(label) = candidate.child().and_downcast::<gtk::Label>() {
                            label.set_ellipsize(gtk::pango::EllipsizeMode::End);
                            label.set_xalign(0.);
                        }
                        s.panel.append(&candidate);
                        s.viewport.set_visible(true);
                    }
                }
                s.next(queue, word);
            },
        );
    }
}
