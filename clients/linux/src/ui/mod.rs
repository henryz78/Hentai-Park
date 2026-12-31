mod author_lists;
mod browse;
mod categories;
mod collections;
pub(crate) use collections::download_imports;
mod extras;
mod folders;
mod library;
mod read_marks;
mod reader;
mod site_settings;
mod sites;
mod tavern;
mod notices;
pub(crate) mod updates;
pub mod theme;

use crate::app::App;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{ChapterKey, Request, SourceFailure};
use serde_json::{json, Value};
use std::{
    cell::{Cell, RefCell},
    collections::{HashMap, HashSet, VecDeque},
    rc::Rc,
    sync::Arc,
    time::{Duration, Instant},
};

pub(crate) use collections::searchable;
pub use reader::{open_book, offline_reader};

type UiResult<T> = Result<T, &'static str>;

thread_local! {
    static TOASTS: RefCell<Vec<(glib::WeakRef<gtk::ApplicationWindow>, Rc<dyn Fn(&str)>)>> =
        const { RefCell::new(Vec::new()) };
}

pub fn show_toast(window: &gtk::ApplicationWindow, text: &str) {
    let handler = TOASTS.with(|list| {
        let mut list = list.borrow_mut();
        list.retain(|(w, _)| w.upgrade().is_some());
        list.iter()
            .find(|(w, _)| w.upgrade().as_ref() == Some(window))
            .map(|(_, f)| f.clone())
            .or_else(|| {
                let parent = window
                    .transient_for()
                    .and_then(|w| w.downcast::<gtk::ApplicationWindow>().ok());
                parent.and_then(|p| {
                    list.iter()
                        .find(|(w, _)| w.upgrade().as_ref() == Some(&p))
                        .map(|(_, f)| f.clone())
                })
            })
            .or_else(|| list.first().map(|(_, f)| f.clone()))
    });
    if let Some(show) = handler {
        show(text);
    }
}

/// Send a desktop notification only for an explicit user action.  Automatic
/// background checks must not reveal titles or source names through the shell.
pub fn show_system_notification(window: &gtk::ApplicationWindow, title: &str, body: &str) {
    let Some(application) = window.application() else {
        return;
    };
    let notification = gio::Notification::new(title);
    notification.set_body(Some(body));
    application.send_notification(Some("subscription-check"), &notification);
}

fn register_toast(window: &gtk::ApplicationWindow, show: Rc<dyn Fn(&str)>) {
    TOASTS.with(|list| {
        let mut list = list.borrow_mut();
        list.retain(|(w, _)| w.upgrade().is_some());
        list.push((window.downgrade(), show));
    });
}

fn source_error(error: SourceFailure) -> &'static str {
    crate::diagnostics::record(&error);
    match error {
        SourceFailure::LoginRequired => "需要登录",
        SourceFailure::ConfirmationRequired | SourceFailure::FirewallBlocked => "站点验证暂未完成",
        SourceFailure::AddressRejected => "解析地址被安全策略拒绝，请检查 DNS 或代理",
        SourceFailure::Proxy => "代理连接失败，请检查代理设置",
        SourceFailure::AccessDenied => "访问受限，请在原站检查权限",
        SourceFailure::Network | SourceFailure::Dns | SourceFailure::Connection => "网络连接失败",
        SourceFailure::ReceiveTimeout | SourceFailure::Timeout => "请求超时",
        SourceFailure::Parse => "站点返回了无效结果",
        _ => "加载失败",
    }
}

fn parse(raw: &str) -> UiResult<Value> {
    serde_json::from_str(raw).map_err(|_| "站点返回了无效结果")
}

fn string(value: &Value, key: &str) -> String {
    value[key].as_str().unwrap_or_default().to_owned()
}

fn rows(value: &Value) -> &[Value] {
    value.as_array().map(Vec::as_slice).unwrap_or_default()
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Vertical, spacing)
}

fn row(spacing: i32) -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Horizontal, spacing)
}

fn margins(widget: &impl IsA<gtk::Widget>, n: i32) {
    widget.set_margin_start(n);
    widget.set_margin_end(n);
    widget.set_margin_top(n);
    widget.set_margin_bottom(n);
}

fn clear(widget: &gtk::Box) {
    while let Some(child) = widget.first_child() {
        widget.remove(&child);
    }
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .wrap(true)
        .xalign(0.0)
        .build()
}

fn dim_label(text: &str) -> gtk::Label {
    let l = label(text);
    l.add_css_class("dim-label");
    l
}

fn section_heading(text: &str) -> gtk::Label {
    let l = label(text);
    l.add_css_class("park-section-title");
    l
}

fn more_menu(bar: &gtk::Box, title: &str) -> gtk::MenuButton {
    let popover = gtk::Popover::new();
    let mut child = bar.first_child();
    while let Some(widget) = child {
        child = widget.next_sibling();
        if let Ok(action) = widget.downcast::<gtk::Button>() {
            action.add_css_class("flat");
            let weak = popover.downgrade();
            action.connect_clicked(move |_| {
                if let Some(menu) = weak.upgrade() {
                    menu.popdown();
                }
            });
        }
    }
    popover.set_child(Some(bar));
    let menu = gtk::MenuButton::builder()
        .icon_name("view-more-symbolic")
        .tooltip_text(title)
        .popover(&popover)
        .build();
    menu.update_property(&[gtk::accessible::Property::Label(title)]);
    menu
}

fn button(text: &str, action: impl Fn() + 'static) -> gtk::Button {
    let btn = gtk::Button::with_label(text);
    btn.connect_clicked(move |_| action());
    btn
}

fn append_chip(flow: &gtk::FlowBox, chip: &impl IsA<gtk::Widget>) {
    flow.insert(chip, -1);
    // The flow has no selection action. Only its interactive descendants belong in the tab order.
    if let Some(wrapper) = chip.parent().and_downcast::<gtk::FlowBoxChild>() {
        wrapper.set_focusable(false);
    }
}

fn choice_button(text: &str) -> gtk::ToggleButton {
    let button = gtk::ToggleButton::new();
    button.add_css_class("park-service");
    let body = row(6);
    let check = gtk::Image::from_icon_name("object-select-symbolic");
    check.set_opacity(0.);
    let label = gtk::Label::new(Some(text));
    label.set_wrap(true);
    label.set_max_width_chars(24);
    label.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    body.append(&check);
    body.append(&label);
    button.set_child(Some(&body));
    button.update_property(&[gtk::accessible::Property::Label(text)]);
    button.connect_toggled(move |b| check.set_opacity(if b.is_active() { 1. } else { 0. }));
    button
}

fn wrap_chip(widget: &impl IsA<gtk::Widget>) {
    if let Some(text) = widget.first_child().and_downcast::<gtk::Label>() {
        text.set_wrap(true);
        text.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        text.set_max_width_chars(24);
    }
}

fn pill_button(text: &str, action: impl Fn() + 'static) -> gtk::Button {
    let btn = button(text, action);
    btn.add_css_class("park-pill");
    btn
}

fn semantic_icon(domain: &str, media_kind: &str) -> &'static str {
    match domain {
        "asmr" => "audio-headphones-symbolic",
        "novel" | "doujin" | "gallery" | "illustration" => "accessories-dictionary-symbolic",
        "game" | "onlineGame" => "input-gaming-symbolic",
        "anime" | "jav" | "adult" | "shortvideo" | "aiDrama" | "recording" | "live" => {
            "video-x-generic-symbolic"
        }
        "feed" => "text-x-generic-symbolic",
        _ => match media_kind {
            "voice" => "audio-headphones-symbolic",
            "novel" | "comic" => "accessories-dictionary-symbolic",
            "game" => "input-gaming-symbolic",
            "video" => "video-x-generic-symbolic",
            "article" => "text-x-generic-symbolic",
            _ => "accessories-dictionary-symbolic",
        },
    }
}

fn make_cover_placeholder(width: i32, height: i32, domain: &str, media_kind: &str) -> gtk::Box {
    let container = gtk::Box::new(gtk::Orientation::Vertical, 0);
    container.set_size_request(width, height);
    container.set_halign(gtk::Align::Center);
    container.set_valign(gtk::Align::Center);
    container.add_css_class("park-placeholder");
    let icon = gtk::Image::from_icon_name(semantic_icon(domain, media_kind));
    icon.set_pixel_size((width.min(height) / 3).clamp(20, 42));
    icon.set_hexpand(true);
    icon.set_vexpand(true);
    icon.set_halign(gtk::Align::Center);
    icon.set_valign(gtk::Align::Center);
    container.append(&icon);
    container
}

fn grid_columns(app: &App, automatic: u32) -> u32 {
    app.pref_i64("gridColumns").filter(|n| (2..=4).contains(n)).map_or(automatic, |n| n as u32)
}
// Replacing the request invalidates queued completions, including those that
// already returned from Rust while the GTK main context was busy.
#[derive(Clone, Default)]
struct Scope(Rc<RefCell<Option<Arc<Request>>>>);

impl Scope {
    fn cancel(&self) {
        if let Some(request) = self.0.borrow_mut().take() {
            request.cancel();
        }
    }
    fn token(&self) -> Arc<Request> {
        self.0.borrow_mut().get_or_insert_with(Request::new).clone()
    }
    fn current(&self, request: &Arc<Request>) -> bool {
        self.0
            .borrow()
            .as_ref()
            .is_some_and(|r| Arc::ptr_eq(r, request))
    }
    // Keep focus while a preference is written. Rapid changes to the same control
    // need only the latest value, and a rollback must not start another write.
    fn choice<T: Copy + Eq + Send + 'static>(
        &self,
        initial: T,
        write: impl Fn(T, Arc<Request>) -> UiResult<()> + Send + Sync + 'static,
        settled: impl Fn(T, UiResult<()>) + 'static,
    ) -> impl Fn(T) + 'static {
        let scope = self.clone();
        let saved = Rc::new(Cell::new(initial));
        let pending = Rc::new(Cell::new(None));
        let (write, settled) = (Arc::new(write), Rc::new(settled));
        move |value| {
            if pending.get().is_none() && value == saved.get() {
                return;
            }
            if pending.replace(Some(value)).is_some() {
                return;
            }
            let (scope, saved, pending) = (scope.clone(), saved.clone(), pending.clone());
            let (write, settled) = (write.clone(), settled.clone());
            let token = scope.token();
            glib::spawn_future_local(async move {
                while let Some(next) = pending.get() {
                    if next == saved.get() {
                        pending.set(None);
                        return;
                    }
                    let (store, request) = (write.clone(), token.clone());
                    let result = gio::spawn_blocking(move || store(next, request))
                        .await
                        .unwrap_or(Err("保存失败，请重试"));
                    if !scope.current(&token) {
                        pending.set(None);
                        return;
                    }
                    if result.is_ok() {
                        saved.set(next);
                    }
                    if pending.get() == Some(next) || pending.get() == Some(saved.get()) {
                        settled(saved.get(), result);
                        pending.set(None);
                    }
                }
            });
        }
    }
    fn run<T: Send + 'static>(
        &self,
        worker: impl FnOnce(Arc<Request>) -> UiResult<T> + Send + 'static,
        complete: impl FnOnce(UiResult<T>) + 'static,
    ) {
        let scope = self.clone();
        let token = self.token();
        let request = token.clone();
        glib::spawn_future_local(async move {
            let started = std::time::Instant::now();
            let result = gio::spawn_blocking(move || worker(request))
                .await
                .unwrap_or(Err("加载失败"));
            crate::diagnostics::timing(started.elapsed(), scope.current(&token), result.is_ok());
            if scope.current(&token) {
                complete(result);
            }
        });
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
enum Tab {
    Discover,
    Library,
    Downloads,
    Sites,
    More,
}

#[derive(Clone)]
struct Page {
    body: gtk::Box,
    scroll: gtk::ScrolledWindow,
    title: String,
    scope: Scope,
    focus_search: Rc<RefCell<Option<Rc<dyn Fn()>>>>,
    global_search: Rc<Cell<bool>>,
    refresh_action: Rc<RefCell<Option<Rc<dyn Fn()>>>>,
    return_focus: Option<glib::WeakRef<gtk::Widget>>,
}

impl Page {
    fn set_search_focus(&self, action: impl Fn() + 'static) {
        *self.focus_search.borrow_mut() = Some(Rc::new(action));
    }
    fn set_refresh(&self, action: impl Fn() + 'static) {
        *self.refresh_action.borrow_mut() = Some(Rc::new(action));
    }
    fn clear_hooks(&self) {
        *self.focus_search.borrow_mut() = None;
        *self.refresh_action.borrow_mut() = None;
    }
    fn attach_auto_paginate(&self, on_edge: impl Fn() + 'static) {
        let scroll = self.scroll.downgrade();
        let trigger = Rc::new(move || {
            let Some(view) = scroll.upgrade() else { return };
            let a = view.vadjustment();
            if view.is_mapped()
                && a.page_size() > 0.
                && a.value() + a.page_size() >= a.upper() - 240.
            {
                on_edge();
            }
        });
        let adj = self.scroll.vadjustment();
        let f = trigger.clone();
        adj.connect_value_changed(move |_| f());
        let f = trigger.clone();
        adj.connect_changed(move |_| f());
        self.scroll.connect_map(move |_| trigger());
    }
}

struct Shell {
    app: Rc<App>,
    window: gtk::ApplicationWindow,
    stack: gtk::Stack,
    back: gtk::Button,
    active_tab: Cell<Tab>,
    tabs: RefCell<HashMap<Tab, Vec<Page>>>,
    tab_buttons: RefCell<HashMap<Tab, gtk::Button>>,
    toast_box: gtk::Box,
    notices: notices::Notices,
    locked: Rc<Cell<bool>>,
    library: RefCell<std::rc::Weak<library::Shelf>>,
}

impl Shell {
    fn sync_tab_styles(&self) {
        let current = self.active_tab.get();
        for (&tab, btn) in self.tab_buttons.borrow().iter() {
            btn.update_state(&[gtk::accessible::State::Selected(Some(tab == current))]);
            if tab == current {
                btn.add_css_class("park-sidebar-active");
            } else {
                btn.remove_css_class("park-sidebar-active");
            }
        }
    }

    fn sync_header(&self) {
        let tab = self.active_tab.get();
        let tabs = self.tabs.borrow();
        let pages = tabs.get(&tab);
        if let Some(top) = pages.and_then(|v| v.last()) {
            self.stack.set_visible_child(&top.scroll);
            if !self.locked.get() { self.window.set_title(Some(&top.title)); }
        }
        self.back.set_visible(!self.locked.get() && pages.is_some_and(|v| v.len() > 1));
    }

    fn current_page(&self) -> Option<Page> {
        let tab = self.active_tab.get();
        self.tabs.borrow().get(&tab).and_then(|v| v.last()).cloned()
    }

    fn page(&self, title: &str, root: bool) -> Page {
        let tab = self.active_tab.get();
        if root {
            self.reset_tab(tab);
        }
        // Do NOT cancel parent page's scope when pushing a child page so
        // Aggregate Search / Reverse Search / Browse keep their state intact.
        let body = column(14);
        margins(&body, 18);
        let scroll = gtk::ScrolledWindow::builder()
            .child(&body)
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .build();
        scroll.add_css_class("park-workspace");
        let page = Page {
            body,
            scroll,
            scope: Scope::default(),
            title: title.to_owned(),
            focus_search: Rc::new(RefCell::new(None)),
            global_search: Rc::new(Cell::new(false)),
            refresh_action: Rc::new(RefCell::new(None)),
            return_focus: gtk::prelude::GtkWindowExt::focus(&self.window).map(|w| w.downgrade()),
        };
        self.stack.add_child(&page.scroll);
        self.stack.set_visible_child(&page.scroll);
        if !self.locked.get() { self.window.set_title(Some(title)); }
        self.tabs
            .borrow_mut()
            .entry(tab)
            .or_default()
            .push(page.clone());
        self.sync_header();
        self.sync_tab_styles();
        page
    }

    fn reset_tab(&self, tab: Tab) {
        let drained: Vec<Page> = self
            .tabs
            .borrow_mut()
            .get_mut(&tab)
            .map(|v| v.drain(..).collect())
            .unwrap_or_default();
        for page in drained {
            page.scope.cancel();
            page.clear_hooks();
            self.stack.remove(&page.scroll);
            clear(&page.body);
        }
    }

    fn reset_all(&self) {
        let all_tabs: Vec<Tab> = self.tabs.borrow().keys().copied().collect();
        for tab in all_tabs {
            self.reset_tab(tab);
        }
    }

    fn pop(&self) {
        let tab = self.active_tab.get();
        let popped = {
            let mut tabs = self.tabs.borrow_mut();
            let Some(pages) = tabs.get_mut(&tab) else {
                return;
            };
            if pages.len() <= 1 {
                return;
            }
            pages.pop()
        };
        if let Some(page) = popped {
            page.scope.cancel();
            page.clear_hooks();
            self.stack.remove(&page.scroll);
            clear(&page.body);
            self.sync_header();
            if let Some(widget) = page
                .return_focus
                .and_then(|w| w.upgrade())
                .filter(|w| w.is_mapped() && w.is_sensitive())
            {
                widget.grab_focus();
            }
        }
    }

    fn search(self: &Rc<Self>, global: bool) {
        if let Some(page) = self.current_page() {
            if !global || page.global_search.get() {
                if let Some(focus) = page.focus_search.borrow().clone() {
                    focus();
                    return;
                }
            }
        }
        // Push a search page so Back restores the exact view, including nested More pages.
        collections::open_search(self.clone());
        if let Some(page) = self.current_page() {
            if let Some(focus) = page.focus_search.borrow().clone() { focus(); }
        }
    }

    fn switch_tab(self: &Rc<Self>, tab: Tab) {
        let already = self.active_tab.get() == tab;
        self.active_tab.set(tab);
        self.sync_tab_styles();
        let depth = self.tabs.borrow().get(&tab).map_or(0, Vec::len);
        if depth > 0 {
            if already && depth > 1 {
                while self.tabs.borrow().get(&tab).map_or(0, Vec::len) > 1 {
                    self.pop();
                }
            } else {
                self.sync_header();
            }
            return;
        }
        match tab {
            Tab::Discover => sites::discover(self.clone()),
            Tab::Library => library::open(self.clone()),
            Tab::Downloads => {
                let page = self.page(&self.tr("下载"), true);
                page.scroll.set_vscrollbar_policy(gtk::PolicyType::Never);
                crate::media::mount_downloads(&self.window, self.app.clone(), &page.body);
            }
            Tab::Sites => sites::manage(self.clone()),
            Tab::More => collections::open(self.clone()),
        }
    }

    fn favorite_changed(&self, source: &str, id: &str, added: bool) {
        if let Some(library) = self.library.borrow().upgrade() {
            library.changed(source, id, added);
        }
    }

    fn tr(&self, key: &str) -> String {
        self.app.tr(key)
    }
}

fn loading(target: &gtk::Box, app: &App) {
    clear(target);
    let spinner = gtk::Spinner::new();
    spinner.update_property(&[gtk::accessible::Property::Label(&app.tr("加载中…"))]);
    spinner.set_size_request(32, 32);
    spinner.set_halign(gtk::Align::Center);
    spinner.set_valign(gtk::Align::Center);
    // Expand only the temporary child so the next contents keep their own layout.
    spinner.set_vexpand(true);
    spinner.start();
    target.append(&spinner);
}

fn inline_loading(target: &gtk::Box, app: &App) {
    clear(target);
    let line = row(8);
    line.set_halign(gtk::Align::Center);
    line.set_margin_top(24);
    line.set_margin_bottom(24);
    let spinner = gtk::Spinner::new();
    spinner.start();
    line.append(&spinner);
    line.append(&dim_label(&app.tr("加载中…")));
    target.append(&line);
}

fn page_message(icon: &str, text: &str) -> gtk::Box {
    let group = column(12);
    group.set_halign(gtk::Align::Center);
    group.set_margin_top(40);
    group.set_margin_bottom(8);
    let mark = gtk::Image::from_icon_name(icon);
    mark.set_pixel_size(40);
    mark.add_css_class("park-message-icon");
    group.append(&mark);
    let title = section_heading(text);
    title.set_max_width_chars(42);
    title.set_justify(gtk::Justification::Center);
    title.set_halign(gtk::Align::Center);
    group.append(&title);
    group
}

fn failure(target: &gtk::Box, app: &App, key: &str, retry: impl Fn() + 'static) {
    clear(target);
    let box_ = page_message("dialog-warning-symbolic", &app.tr(key));
    box_.set_margin_bottom(24);
    let retry = button(&app.tr("重试"), retry);
    retry.add_css_class("park-pill");
    retry.set_halign(gtk::Align::Center);
    box_.append(&retry);
    target.append(&box_);
}

fn load_multi_source_covers(
    app: &Rc<App>,
    scope: &Scope,
    entries: Vec<(String, gtk::Picture, String)>,
) {
    if entries.is_empty() || app.data_saving() {
        return;
    }
    let mut by_source: HashMap<String, VecDeque<(gtk::Picture, String, Option<[u32; 4]>)>> =
        HashMap::new();
    for (source, picture, url) in entries {
        if !source.is_empty() && !url.is_empty() {
            by_source
                .entry(source)
                .or_default()
                .push_back((picture, url, None));
        }
    }
    let blur = app.pref_bool("blurCovers");
    for (source, queue) in by_source {
        let covers = Rc::new(RefCell::new(queue));
        let failed = Rc::new(RefCell::new(HashSet::new()));
        let (service, store, scope) = (app.service.clone(), app.store.clone(), scope.clone());
        scope.clone().run(
            move |r| {
                service
                    .source_images(source, store, r)
                    .map_err(source_error)
            },
            move |images| {
                if let Ok(images) = images {
                    for _ in 0..3 {
                        browse::next_cover_tracked(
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
}

fn attach_work_menu(
    target: &impl IsA<gtk::Widget>,
    shell: Rc<Shell>,
    source: String,
    item: Value,
    on_open: Rc<dyn Fn()>,
    on_hidden: Option<Rc<dyn Fn(bool)>>,
) {
    let show = Rc::new(move |widget: gtk::Widget, x: i32, y: i32, keyboard: bool| {
        if shell.locked.get() {
            return;
        }
        let popover = gtk::Popover::new();
        popover.set_parent(&widget);
        popover.set_has_arrow(false);
        popover.set_autohide(true);
        popover.set_pointing_to(Some(&gdk::Rectangle::new(x, y, 1, 1)));
        popover.connect_closed(|p| p.unparent());

        let menu = column(2);
        margins(&menu, 4);

        let add_item = |caption: &str, danger: bool, action: Box<dyn Fn()>| {
            let pop = popover.downgrade();
            let b = gtk::Button::with_label(caption);
            b.add_css_class("flat");
            b.add_css_class("park-menu-btn");
            if danger {
                b.add_css_class("park-danger");
            }
            if let Some(lbl) = b.child().and_then(|c| c.downcast::<gtk::Label>().ok()) {
                lbl.set_xalign(0.0);
            }
            b.connect_clicked(move |_| {
                if let Some(p) = pop.upgrade() {
                    p.popdown();
                }
                action();
            });
            menu.append(&b);
        };

        let open_cb = on_open.clone();
        add_item(&shell.tr("打开详情"), false, Box::new(move || open_cb()));

        let work_id = string(&item, "id");
        let work_title = string(&item, "title");
        if !source.is_empty() && !work_id.is_empty() && source != "local" {
            let is_fav = shell
                .app
                .store
                .is_favorite(source.clone(), work_id.clone())
                .unwrap_or(false);
            let fav_label = shell.tr(if is_fav {
                "取消本地收藏"
            } else {
                "加入本地收藏"
            });
            let (s, src, mut summary) = (shell.clone(), source.clone(), item.clone());
            summary["source"] = json!(src);
            let desired = !is_fav;
            add_item(
                &fav_label,
                false,
                Box::new(move || {
                    let (store, s, src, raw) = (
                        s.app.store.clone(),
                        s.clone(),
                        src.clone(),
                        summary.to_string(),
                    );
                    let epoch = s.notices.epoch();
                    let title = string(&summary, "title");
                    glib::spawn_future_local(async move {
                        let res = gio::spawn_blocking(move || {
                            store.change_favorite_with_undo(src, raw, desired, None)
                        })
                        .await;
                        match res {
                            Ok(Ok(undo)) => {
                                s.favorite_changed(&undo.source, &undo.work, desired);
                                if s.notices.epoch() == epoch {
                                    s.offer_favorite_undo(undo, title);
                                }
                            }
                            _ => s.toast(&s.tr("操作失败，请重试")),
                        }
                    });
                }),
            );

            let (s, src, wid, wtitle, hide_cb) = (
                shell.clone(),
                source.clone(),
                work_id.clone(),
                work_title.clone(),
                on_hidden.clone(),
            );
            add_item(
                &shell.tr("屏蔽作品"),
                true,
                Box::new(move || {
                    s.block_work(src.clone(), &wid, wtitle.clone(), hide_cb.clone());
                }),
            );
        }

        let copy_val = item["url"]
            .as_str()
            .filter(|u| !u.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| {
                if !work_title.is_empty() {
                    work_title.clone()
                } else {
                    work_id.clone()
                }
            });
        if !copy_val.is_empty() {
            let s = shell.clone();
            let caption = if item["url"].as_str().is_some_and(|u| !u.is_empty()) {
                shell.tr("复制链接")
            } else {
                shell.tr("复制标题")
            };
            add_item(
                &caption,
                false,
                Box::new(move || {
                    s.window.clipboard().set_text(&copy_val);
                    s.toast(&s.tr("已复制"));
                }),
            );
        }

        popover.set_child(Some(&menu));
        popover.popup();
        if keyboard {
            if let Some(first) = menu.first_child() {
                first.grab_focus();
            }
        }
    });
    let popup = show.clone();
    let gesture = gtk::GestureClick::new();
    gesture.set_button(3);
    gesture.connect_pressed(move |g, _, x, y| {
        if let Some(widget) = g.widget() {
            g.set_state(gtk::EventSequenceState::Claimed);
            popup(widget, x as i32, y as i32, false);
        }
    });
    target.add_controller(gesture);

    let popup = show.clone();
    let hold = gtk::GestureLongPress::new();
    hold.set_touch_only(true);
    hold.connect_pressed(move |g, x, y| {
        if let Some(widget) = g.widget() {
            g.set_state(gtk::EventSequenceState::Claimed);
            popup(widget, x as i32, y as i32, false);
        }
    });
    target.add_controller(hold);

    let keys = gtk::EventControllerKey::new();
    keys.connect_key_pressed(move |controller, key, _, modifiers| {
        use gdk::{Key, ModifierType};
        if key == Key::Menu || (key == Key::F10 && modifiers.contains(ModifierType::SHIFT_MASK)) {
            if let Some(widget) = controller.widget() {
                let (x, y) = (widget.width() / 2, widget.height() / 2);
                show(widget, x, y, true);
                return glib::Propagation::Stop;
            }
        }
        glib::Propagation::Proceed
    });
    target.add_controller(keys);
}

pub fn open(application: &gtk::Application, state: Rc<App>) {
    let window = gtk::ApplicationWindow::builder()
        .application(application)
        .default_width(
            state.geometry["width"]
                .as_i64()
                .unwrap_or(1140)
                .clamp(360, 7680) as i32,
        )
        .default_height(
            state.geometry["height"]
                .as_i64()
                .unwrap_or(780)
                .clamp(300, 4320) as i32,
        )
        .title("HentaiPark")
        .build();
    if state.geometry["maximized"] == true {
        window.maximize();
    }
    window.set_icon_name(Some("io.github.twobirdsfly.HentaiPark"));

    let overlay = gtk::Overlay::new();
    let layout = row(0);
    let bar = gtk::HeaderBar::new();
    let sidebar_toggle = gtk::ToggleButton::builder()
        .icon_name("sidebar-show-symbolic")
        .active(true)
        .tooltip_text(&state.tr("导航"))
        .build();
    bar.pack_start(&sidebar_toggle);
    window.set_titlebar(Some(&bar));

    let sidebar = column(4);
    sidebar.add_css_class("park-sidebar");
    sidebar.set_width_request(200);
    sidebar.set_hexpand_set(true);
    sidebar.set_hexpand(false);
    sidebar.set_vexpand(true);
    let sidebar_sep = gtk::Separator::new(gtk::Orientation::Vertical);
    {
        let sb = sidebar.clone();
        let sep = sidebar_sep.clone();
        sidebar_toggle.connect_toggled(move |btn| {
            let visible = btn.is_active();
            sb.set_visible(visible);
            sep.set_visible(visible);
        });
    }
    // Keep manual toggles until the window crosses the breakpoint again.
    let compact = Cell::new(window.default_width() < 760);
    sidebar_toggle.set_active(!compact.get());
    window.connect_default_width_notify({
        let toggle = sidebar_toggle.clone();
        move |window| {
            let width = window.default_width();
            if width <= 0 { return; }
            let narrow = width < 760;
            if compact.replace(narrow) != narrow { toggle.set_active(!narrow); }
        }
    });
    layout.append(&sidebar);
    layout.append(&sidebar_sep);

    let workspace = column(0);
    let back = gtk::Button::new();
    back.add_css_class("flat");
    back.set_halign(gtk::Align::Start);
    back.set_margin_start(12);
    back.set_margin_top(8);
    back.set_visible(false);
    let back_label = row(6);
    back_label.append(&gtk::Image::from_icon_name("go-previous-symbolic"));
    back_label.append(&gtk::Label::new(Some(&state.tr("返回"))));
    back.set_child(Some(&back_label));
    back.update_property(&[gtk::accessible::Property::Label(&state.tr("返回"))]);
    workspace.append(&back);
    let stack = gtk::Stack::new();
    stack.set_hexpand(true);
    stack.set_vexpand(true);
    stack.set_transition_type(gtk::StackTransitionType::Crossfade);
    stack.set_transition_duration(120);
    workspace.append(&stack);
    layout.append(&workspace);

    overlay.set_child(Some(&layout));

    let browser_step = gtk::Label::new(None);
    browser_step.set_halign(gtk::Align::Center);
    browser_step.set_valign(gtk::Align::End);
    browser_step.set_margin_bottom(80);
    browser_step.set_can_target(false);
    browser_step.add_css_class("card");
    browser_step.set_visible(false);
    overlay.add_overlay(&browser_step);

    let toast_box = column(6);
    toast_box.add_css_class("park-toast");
    toast_box.set_halign(gtk::Align::Center);
    toast_box.set_valign(gtk::Align::End);
    toast_box.set_margin_bottom(22);
    toast_box.set_visible(false);
    overlay.add_overlay(&toast_box);

    // Keep the window usable while preventing an unfocused desktop window
    // from exposing titles and covers in screen previews. This is an explicit
    // Linux privacy control because GTK has no portable capture exclusion API.
    let privacy_overlay = gtk::Label::new(Some(&state.tr("内容已隐藏")));
    privacy_overlay.set_hexpand(true);
    privacy_overlay.set_vexpand(true);
    privacy_overlay.set_halign(gtk::Align::Fill);
    privacy_overlay.set_valign(gtk::Align::Fill);
    privacy_overlay.set_xalign(0.5);
    privacy_overlay.set_yalign(0.5);
    privacy_overlay.add_css_class("park-privacy-overlay");
    privacy_overlay.set_visible(false);
    overlay.add_overlay(&privacy_overlay);
    {
        let app = state.clone();
        let privacy = privacy_overlay.clone();
        window.connect_is_active_notify(move |window| {
            privacy.set_visible(!window.is_active() && app.pref_bool("secureScreen"));
        });
        privacy_overlay.set_visible(!window.is_active() && state.pref_bool("secureScreen"));
    }

    let lock_overlay = gtk::Box::new(gtk::Orientation::Vertical, 16);
    lock_overlay.set_halign(gtk::Align::Fill);
    lock_overlay.set_valign(gtk::Align::Fill);
    lock_overlay.set_hexpand(true);
    lock_overlay.set_vexpand(true);
    lock_overlay.add_css_class("park-lock-overlay");
    let lock_title = gtk::Label::new(Some(&state.tr("HentaiPark 已锁定")));
    lock_title.add_css_class("title-2");
    let unlock_button = gtk::Button::with_label(&state.tr("解锁"));
    unlock_button.add_css_class("suggested-action");
    let lock_controls = column(16);
    lock_controls.set_halign(gtk::Align::Center);
    lock_controls.set_valign(gtk::Align::Center);
    lock_controls.set_vexpand(true);
    lock_controls.append(&lock_title);
    lock_controls.append(&unlock_button);
    lock_overlay.append(&lock_controls);
    let initially_locked = state.pref_bool("appLock") && crate::app::has_lock_pin();
    lock_overlay.set_visible(initially_locked);
    overlay.add_overlay(&lock_overlay);
    let lock_state = Rc::new(Cell::new(initially_locked));
    let last_active = Rc::new(Cell::new(Instant::now()));
    {
        let app = state.clone();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        let parent = window.clone();
        unlock_button.connect_clicked(move |_| {
            let dialog = gtk::Window::builder()
                .transient_for(&parent)
                .modal(true)
                .destroy_with_parent(true)
                .title(app.tr("解锁"))
                .default_width(360)
                .build();
            dialog.set_titlebar(Some(&gtk::HeaderBar::new()));
            let body = gtk::Box::new(gtk::Orientation::Vertical, 12);
            body.set_margin_start(24);
            body.set_margin_end(24);
            body.set_margin_top(24);
            body.set_margin_bottom(24);
            let entry = gtk::PasswordEntry::new();
            entry.set_show_peek_icon(true);
            entry.set_placeholder_text(Some(&app.tr("应用锁 PIN")));
            let error = gtk::Label::new(None);
            error.add_css_class("error");
            error.set_wrap(true);
            error.set_accessible_role(gtk::AccessibleRole::Alert);
            let submit = gtk::Button::with_label(&app.tr("解锁"));
            submit.add_css_class("suggested-action");
            submit.set_sensitive(false);
            let button = submit.downgrade();
            let feedback = error.clone();
            entry.connect_changed(move |entry| {
                feedback.set_text("");
                if let Some(button) = button.upgrade() {
                    button.set_sensitive(!entry.text().is_empty());
                }
            });
            let button = submit.downgrade();
            entry.connect_activate(move |_| {
                if let Some(button) = button.upgrade().filter(|b| b.is_sensitive()) {
                    button.emit_clicked();
                }
            });
            let field = entry.clone();
            dialog.connect_hide(move |_| field.set_text(""));
            let cancel = gtk::EventControllerKey::new();
            let target = dialog.downgrade();
            cancel.connect_key_pressed(move |_, key, _, _| {
                if key == gdk::Key::Escape {
                    if let Some(dialog) = target.upgrade() { dialog.close(); }
                    return glib::Propagation::Stop;
                }
                glib::Propagation::Proceed
            });
            dialog.add_controller(cancel);
            body.append(&entry);
            body.append(&error);
            body.append(&submit);
            dialog.set_child(Some(&body));
            let weak_dialog = dialog.downgrade();
            let app_ref = app.clone();
            let overlay_ref = overlay.clone();
            let locked_ref = locked.clone();
            let last_ref = last.clone();
            let field = entry.clone();
            submit.connect_clicked(move |button| {
                let entry = field.clone();
                let pin = entry.text().as_str().to_owned();
                let Some(dialog) = weak_dialog.upgrade() else {
                    return;
                };
                let error = error.clone();
                let submit = button.clone();
                let app_ref = app_ref.clone();
                let overlay_ref = overlay_ref.clone();
                let locked_ref = locked_ref.clone();
                let last_ref = last_ref.clone();
                submit.set_sensitive(false);
                entry.set_sensitive(false);
                glib::spawn_future_local(async move {
                    let valid = gio::spawn_blocking(move || crate::app::verify_lock_pin(&pin))
                        .await
                        .unwrap_or(false);
                    if !dialog.is_mapped() { return; }
                    if valid {
                        locked_ref.set(false);
                        overlay_ref.set_visible(false);
                        last_ref.set(Instant::now());
                        dialog.close();
                    } else {
                        entry.set_sensitive(true);
                        submit.set_sensitive(true);
                        entry.grab_focus();
                        entry.select_region(0, -1);
                        error.set_text(&app_ref.tr("PIN 不正确"));
                    }
                });
            });
            dialog.present();
            entry.grab_focus();
        });
    }
    {
        let app = state.clone();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        window.connect_is_active_notify(move |window| {
            if window.is_active() {
                last.set(Instant::now());
            } else if app.pref_bool("appLock")
                && app.pref_i64("appLockAfter").unwrap_or(0) == 0
                && crate::app::has_lock_pin()
            {
                locked.set(true);
                overlay.set_visible(true);
            }
        });
    }
    {
        let app = state.clone();
        let weak_window = window.downgrade();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        glib::timeout_add_local(Duration::from_secs(1), move || {
            let Some(window) = weak_window.upgrade() else {
                return glib::ControlFlow::Break;
            };
            let stage = app.browser.progress();
            if let Some(message) = stage {
                browser_step.set_label(&app.tr(message));
            }
            browser_step.set_visible(stage.is_some());
            let delay = app.pref_i64("appLockAfter").unwrap_or(0);
            if !locked.get()
                && !window.is_active()
                && app.pref_bool("appLock")
                && delay > 0
                && crate::app::has_lock_pin()
                && last.get().elapsed() >= Duration::from_secs(delay as u64)
            {
                locked.set(true);
                overlay.set_visible(true);
            }
            glib::ControlFlow::Continue
        });
    }

    window.set_child(Some(&overlay));

    let shell = Rc::new(Shell {
        app: state,
        window: window.clone(),
        stack,
        back: back.clone(),
        active_tab: Cell::new(Tab::Discover),
        tabs: RefCell::new(HashMap::new()),
        tab_buttons: RefCell::new(HashMap::new()),
        toast_box,
        notices: notices::Notices::default(),
        locked: lock_state.clone(),
        library: RefCell::default(),
    });

    {
        let s = Rc::downgrade(&shell);
        register_toast(
            &window,
            Rc::new(move |text| {
                if let Some(sh) = s.upgrade() {
                    sh.toast(text);
                }
            }),
        );
    }

    let s = shell.clone();
    back.connect_clicked(move |_| s.pop());

    for (tab, key, icon) in [
        (Tab::Discover, "发现", "view-grid-symbolic"),
        (Tab::Library, "书库", "starred-symbolic"),
        (Tab::Downloads, "下载", "folder-download-symbolic"),
        (Tab::Sites, "站点管理", "preferences-system-network-symbolic"),
        (Tab::More, "更多", "view-more-symbolic"),
    ] {
        let s = shell.clone();
        let item = row(10);
        let img = gtk::Image::from_icon_name(icon);
        img.set_pixel_size(16);
        let text = gtk::Label::new(Some(&shell.tr(key)));
        text.set_xalign(0.0);
        item.append(&img);
        item.append(&text);
        let btn = gtk::Button::builder().child(&item).build();
        btn.set_hexpand(false);
        btn.add_css_class("flat");
        btn.add_css_class("park-sidebar-row");
        btn.connect_clicked(move |_| s.switch_tab(tab));
        shell.tab_buttons.borrow_mut().insert(tab, btn.clone());
        sidebar.append(&btn);
    }

    let sidebar_spacer = gtk::Box::new(gtk::Orientation::Vertical, 0);
    sidebar_spacer.set_vexpand(true);
    sidebar.append(&sidebar_spacer);
    sidebar.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    {
        let s = shell.clone();
        let item = row(10);
        let img = gtk::Image::from_icon_name("preferences-system-symbolic");
        img.set_pixel_size(16);
        let text = gtk::Label::new(Some(&shell.tr("设置")));
        text.set_xalign(0.0);
        item.append(&img);
        item.append(&text);
        let settings_side = gtk::Button::builder()
            .child(&item)
            .tooltip_text(&format!("{} (Ctrl+,)", shell.tr("设置")))
            .build();
        settings_side.set_hexpand(false);
        settings_side.add_css_class("flat");
        settings_side.add_css_class("park-sidebar-row");
        settings_side.connect_clicked(move |_| {
            crate::settings::open(&s.window, s.app.clone());
        });
        sidebar.append(&settings_side);
    }

    let s = shell.clone();
    let search_quick = gtk::Button::from_icon_name("system-search-symbolic");
    search_quick.set_tooltip_text(Some(&format!(
        "{} (Ctrl+F)\n{} (Ctrl+K)", shell.tr("搜索"), shell.tr("在所有站点搜索标题")
    )));
    search_quick.connect_clicked(move |_| s.search(false));
    bar.pack_end(&search_quick);

    {
        let weak = Rc::downgrade(&shell);
        let root = layout.downgrade();
        let controls = [sidebar_toggle.clone().upcast::<gtk::Button>().downgrade(), search_quick.downgrade()];
        let unlock = unlock_button.downgrade();
        let update = move |_: &gtk::Box| {
            let Some(shell) = weak.upgrade() else { return };
            let locked = shell.locked.get();
            if let Some(root) = root.upgrade() {
                root.set_sensitive(!locked);
                root.update_state(&[gtk::accessible::State::Hidden(locked)]);
            }
            for control in controls.iter().filter_map(|c| c.upgrade()) {
                control.set_visible(!locked);
            }
            if locked {
                shell.reset_notices();
                shell.window.set_title(Some("HentaiPark"));
                if let Some(button) = unlock.upgrade() { button.grab_focus(); }
            } else {
                shell.sync_header();
            }
        };
        update(&lock_overlay);
        lock_overlay.connect_visible_notify(update);

        let private = Cell::new(shell.app.incognito());
        let weak = Rc::downgrade(&shell);
        let refresh: Rc<dyn Fn()> = Rc::new(move || {
            if let Some(shell) = weak.upgrade() {
                let value = shell.app.incognito();
                if private.replace(value) != value {
                    shell.reset_notices();
                }
            }
        });
        shell.app.media_privacy.borrow_mut().push(Rc::downgrade(&refresh));
        // Keep the weak preference listener alive for this window's lifetime.
        window.connect_is_active_notify(move |_| refresh());
    }

    // Mouse Back button (button 8)
    let mouse_back = gtk::GestureClick::new();
    mouse_back.set_button(8);
    mouse_back.set_propagation_phase(gtk::PropagationPhase::Capture);
    let s = shell.clone();
    mouse_back.connect_pressed(move |g, _, _, _| {
        if s.locked.get() { return; }
        s.pop();
        g.set_state(gtk::EventSequenceState::Claimed);
    });
    window.add_controller(mouse_back);

    // Global keyboard shortcuts
    let controller = gtk::EventControllerKey::new();
    let s = shell.clone();
    controller.connect_key_pressed(move |_, key, _, flags| {
        if s.locked.get() { return glib::Propagation::Proceed; }
        let mods = flags
            & (gdk::ModifierType::CONTROL_MASK
                | gdk::ModifierType::ALT_MASK
                | gdk::ModifierType::SUPER_MASK);
        let ctrl = mods == gdk::ModifierType::CONTROL_MASK;
        let alt = mods == gdk::ModifierType::ALT_MASK;
        let none = mods.is_empty();

        if alt && key == gdk::Key::Left {
            s.pop();
            return glib::Propagation::Stop;
        }
        if none && key == gdk::Key::F11 {
            if s.window.is_fullscreen() {
                s.window.unfullscreen();
            } else {
                s.window.fullscreen();
            }
            return glib::Propagation::Stop;
        }
        if none && key == gdk::Key::Escape {
            if s.window.is_fullscreen() {
                s.window.unfullscreen();
                return glib::Propagation::Stop;
            }
            return glib::Propagation::Proceed;
        }
        if none && key == gdk::Key::F5 {
            if let Some(page) = s.current_page() {
                if let Some(f) = page.refresh_action.borrow().clone() {
                    f();
                    return glib::Propagation::Stop;
                }
            }
        }
        if ctrl {
            match key.to_unicode() {
                Some('f' | 'F' | 'k' | 'K') => {
                    s.search(matches!(key.to_unicode(), Some('k' | 'K')));
                    return glib::Propagation::Stop;
                }
                Some('r' | 'R') => {
                    if let Some(page) = s.current_page() {
                        if let Some(f) = page.refresh_action.borrow().clone() {
                            f();
                            return glib::Propagation::Stop;
                        }
                    }
                }
                Some(',') => {
                    crate::settings::open(&s.window, s.app.clone());
                    return glib::Propagation::Stop;
                }
                Some('1') => {
                    s.switch_tab(Tab::Discover);
                    return glib::Propagation::Stop;
                }
                Some('2') => {
                    s.switch_tab(Tab::Library);
                    return glib::Propagation::Stop;
                }
                Some('3') => {
                    s.switch_tab(Tab::Downloads);
                    return glib::Propagation::Stop;
                }
                Some('4') => {
                    s.switch_tab(Tab::Sites);
                    return glib::Propagation::Stop;
                }
                Some('5') => {
                    s.switch_tab(Tab::More);
                    return glib::Propagation::Stop;
                }
                _ => {}
            }
        }
        glib::Propagation::Proceed
    });
    window.add_controller(controller);

    let app = shell.app.clone();
    // A single in-flight check per window. The store owns due dates and leases.
    let checks = Scope::default();
    let close = checks.clone();
    window.connect_unrealize(move |_| close.cancel());
    let weak = window.downgrade();
    let state = app.clone();
    let running = Rc::new(Cell::new(false));
    glib::timeout_add_local(Duration::from_secs(60), move || {
        let Some(w) = weak.upgrade().filter(|w| w.is_realized()) else {
            return glib::ControlFlow::Break;
        };
        if !lock_state.get()
            && !state.incognito()
            && state.pref_i64("subscriptionUpdateHours") != Some(0)
            && !running.replace(true)
        {
            let (service, store, busy) =
                (state.service.clone(), state.store.clone(), running.clone());
            let target = w.downgrade();
            let a = state.clone();
            checks.run(
                move |request| {
                    service
                        .check_subscriptions(store.clone(), false, request)
                        .map_err(source_error)?;
                    Ok(store)
                },
                move |result| {
                    busy.set(false);
                    if let (Ok(store), Some(window)) = (result, target.upgrade()) {
                        if !a.incognito() && a.pref_bool("subscriptionNotifications") {
                            let title = a.tr("订阅内容有更新");
                            let body = a.tr("打开应用查看更新");
                            let target = window.downgrade();
                            glib::spawn_future_local(async move {
                                let db = store.clone();
                                let Ok(Ok(Some(msg))) = gio::spawn_blocking(move || {
                                    db.claim_subscription_notification()
                                })
                                .await
                                else {
                                    return;
                                };
                                let Ok(event) = parse(&msg) else { return };
                                let (Some(id), Some(at)) =
                                    (event["key"].as_str(), event["claim"].as_i64())
                                else {
                                    return;
                                };
                                let delivered = if let Some(win) = target.upgrade().filter(|_| {
                                    !a.incognito() && a.pref_bool("subscriptionNotifications")
                                }) {
                                    show_system_notification(&win, &title, &body);
                                    true
                                } else {
                                    false
                                };
                                let id = id.to_owned();
                                let _ = gio::spawn_blocking(move || {
                                    store.finish_subscription_notification(id, at, delivered)
                                })
                                .await;
                            });
                        }
                    }
                },
            );
        }
        glib::ControlFlow::Continue
    });
    let previous = Cell::new(None::<std::time::Instant>);
    window.connect_is_active_notify(move |w| {
        if w.is_active()
            && previous
                .get()
                .is_none_or(|last| last.elapsed().as_secs() >= 60)
        {
            previous.set(Some(std::time::Instant::now()));
            crate::app::backup_if_due(&app);
        }
    });

    let s = shell.clone();
    window.connect_close_request(move |w| {
        crate::media::stop_queue();
        crate::app::save_window(w);
        s.reset_all();
        w.set_child(gtk::Widget::NONE);
        glib::Propagation::Proceed
    });

    updates::startup(shell.clone());
    sites::discover(shell);
    window.present();
}
