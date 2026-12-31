use super::*;
use park_ffi::FavoriteUndo;
use std::rc::Weak;

const GROUP_WINDOW: Duration = Duration::from_millis(3500);
const MAX_GROUP: usize = 8;

#[derive(Default)]
pub(super) struct Notices {
    epoch: Cell<u64>,
    batches: RefCell<Vec<Weak<UndoBatch>>>,
    recent: RefCell<Vec<Rc<Change>>>,
    menus: RefCell<Vec<glib::WeakRef<gtk::MenuButton>>>,
}

impl Notices {
    pub(super) fn epoch(&self) -> u64 {
        self.epoch.get()
    }
}

// The GTK row owns its callback. Only weak widget references go back into it.
struct Notice {
    host: glib::WeakRef<gtk::Box>,
    row: glib::WeakRef<gtk::Box>,
    text: glib::WeakRef<gtk::Label>,
    button: Option<glib::WeakRef<gtk::Button>>,
    remaining: Cell<Duration>,
    hovered: Cell<bool>,
}

impl Notice {
    fn show(host: &gtk::Box, message: &str, action: Option<&str>) -> Rc<Self> {
        let line = row(10);
        let text = gtk::Label::new(Some(message));
        text.set_wrap(true);
        text.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        if action.is_some() {
            text.set_lines(2);
            text.set_ellipsize(gtk::pango::EllipsizeMode::End);
        }
        text.set_max_width_chars(48);
        text.set_xalign(0.0);
        text.set_hexpand(true);
        text.set_accessible_role(gtk::AccessibleRole::Status);
        line.append(&text);
        let button = action.map(|caption| {
            let button = gtk::Button::with_label(caption);
            if let Some(label) = button.child().and_then(|c| c.downcast::<gtk::Label>().ok()) {
                label.set_wrap(true);
                label.set_max_width_chars(18);
            }
            line.append(&button);
            button.downgrade()
        });
        let item = Rc::new(Self {
            host: host.downgrade(),
            row: line.downgrade(),
            text: text.downgrade(),
            button,
            remaining: Cell::new(if action.is_some() {
                Duration::from_secs(8)
            } else {
                GROUP_WINDOW
            }),
            hovered: Cell::new(false),
        });
        let motion = gtk::EventControllerMotion::new();
        let enter = item.clone();
        motion.connect_enter(move |_, _, _| enter.hovered.set(true));
        let leave = item.clone();
        motion.connect_leave(move |_| leave.hovered.set(false));
        line.add_controller(motion);
        host.append(&line);
        host.set_visible(true);
        let tick = item.clone();
        let mut last = Instant::now();
        glib::timeout_add_local(Duration::from_millis(200), move || {
            let Some(_) = tick.row.upgrade().filter(|r| r.parent().is_some()) else {
                return glib::ControlFlow::Break;
            };
            let elapsed = last.elapsed();
            last = Instant::now();
            if tick.held() {
                return glib::ControlFlow::Continue;
            }
            let remaining = tick.remaining.get().saturating_sub(elapsed);
            tick.remaining.set(remaining);
            if !remaining.is_zero() {
                return glib::ControlFlow::Continue;
            }
            tick.dismiss();
            glib::ControlFlow::Break
        });
        item
    }

    fn on_click(self: &Rc<Self>, action: impl Fn() + 'static) {
        if let Some(button) = self.button.as_ref().and_then(|b| b.upgrade()) {
            let item = self.clone();
            button.connect_clicked(move |_| {
                if item.dismiss() {
                    action();
                }
            });
        }
    }

    fn held(&self) -> bool {
        self.hovered.get()
            || self
                .row
                .upgrade()
                .is_some_and(|line| line.focus_child().is_some())
    }

    fn dismiss(&self) -> bool {
        let (Some(host), Some(line)) = (self.host.upgrade(), self.row.upgrade()) else {
            return false;
        };
        if line.parent().is_none() {
            return false;
        }
        host.remove(&line);
        host.set_visible(host.first_child().is_some());
        true
    }
}

#[derive(Copy, Clone, PartialEq)]
enum Kind {
    Favorite(bool),
    Work,
    Author(bool),
}

enum Undo {
    Favorite(FavoriteUndo),
    Rule(RuleChange),
}

struct RuleChange {
    field: &'static str,
    key: String,
    previous: Option<Value>,
    next: Option<Value>,
    update: Option<Rc<dyn Fn(bool)>>,
}

impl RuleChange {
    async fn write(&self, shell: &Shell, reverse: bool) -> Option<bool> {
        let (expected, value) = if reverse {
            (&self.next, &self.previous)
        } else {
            (&self.previous, &self.next)
        };
        let (field, key, before, after) = (
            self.field,
            self.key.clone(),
            expected.clone(),
            value.clone(),
        );
        let store = shell.app.store.clone();
        let applied = gio::spawn_blocking(move || {
            store.update_block_rule(field, &key, before.as_ref(), after.as_ref())
        })
        .await
        .ok()?
        .ok()?;
        if applied {
            let mut rules = shell.app.pref(field);
            if !rules.is_object() {
                rules = json!({});
            }
            if let Some(entry) = value {
                rules[&self.key] = entry.clone();
            } else if let Some(map) = rules.as_object_mut() {
                map.remove(&self.key);
            }
            shell.app.apply_preferences(vec![(field.into(), rules)]);
            if let Some(update) = &self.update {
                update(value.is_some());
            }
        }
        Some(applied)
    }
}

struct Change {
    undo: Undo,
    source: String,
    title: String,
    busy: Cell<bool>,
}

impl Change {
    fn kind(&self) -> Kind {
        match &self.undo {
            Undo::Favorite(f) => Kind::Favorite(f.favorite),
            Undo::Rule(r) if r.field == "blockedAuthors" => Kind::Author(r.next.is_some()),
            Undo::Rule(_) => Kind::Work,
        }
    }

    fn same_target(&self, other: &Self) -> bool {
        match (&self.undo, &other.undo) {
            (Undo::Favorite(a), Undo::Favorite(b)) => a.source == b.source && a.work == b.work,
            (Undo::Rule(a), Undo::Rule(b)) => a.field == b.field && a.key == b.key,
            _ => false,
        }
    }
}

struct UndoBatch {
    notice: Rc<Notice>,
    kind: Kind,
    changes: RefCell<Vec<Rc<Change>>>,
    updated: Cell<Instant>,
}

impl UndoBatch {
    fn refresh(&self, shell: &Shell) {
        let n = self.changes.borrow().len();
        if n == 0 {
            self.notice.dismiss();
            return;
        }
        let message = match (self.kind, n) {
            (Kind::Favorite(true), 1) => "加入本地收藏",
            (Kind::Favorite(false), 1) => "取消本地收藏",
            (Kind::Favorite(true), _) => "已收藏 {count} 项",
            (Kind::Favorite(false), _) => "已取消收藏 {count} 项",
            (Kind::Work, 1) => "已屏蔽作品",
            (Kind::Work, _) => "已屏蔽 {count} 部作品",
            (Kind::Author(true), 1) => "已屏蔽作者",
            (Kind::Author(true), _) => "已屏蔽 {count} 位作者",
            (Kind::Author(false), 1) => "已解除作者屏蔽",
            (Kind::Author(false), _) => "已解除 {count} 位作者的屏蔽",
        };
        let label = if n == 1 {
            "撤销"
        } else {
            "撤销这 {count} 项"
        };
        if let Some(text) = self.notice.text.upgrade() {
            text.set_label(&shell.tr(message).replace("{count}", &n.to_string()));
        }
        if let Some(button) = self.notice.button.as_ref().and_then(|b| b.upgrade()) {
            button.set_label(&shell.tr(label).replace("{count}", &n.to_string()));
        }
    }
}

impl Shell {
    pub(super) fn reset_notices(&self) {
        self.notices.epoch.set(self.notices.epoch().wrapping_add(1));
        self.notices.batches.borrow_mut().clear();
        self.notices.recent.borrow_mut().clear();
        self.sync_recent_menus();
        clear(&self.toast_box);
        self.toast_box.set_visible(false);
    }

    pub(super) fn toast(&self, message: &str) {
        if !self.locked.get() {
            Notice::show(&self.toast_box, message, None);
        }
    }

    pub(super) fn toast_undo(
        &self,
        message: &str,
        action_label: &str,
        action: impl Fn() + 'static,
    ) {
        if !self.locked.get() {
            Notice::show(&self.toast_box, message, Some(action_label)).on_click(action);
        }
    }

    fn sync_recent_menus(&self) {
        let show =
            !self.notices.recent.borrow().is_empty() && !self.locked.get() && !self.app.incognito();
        self.notices.menus.borrow_mut().retain(|weak| {
            let Some(menu) = weak.upgrade() else {
                return false;
            };
            let focused = menu.has_focus() || menu.focus_child().is_some();
            if let Some(popover) = menu.popover() {
                popover.popdown();
                popover.set_child(gtk::Widget::NONE);
            }
            if focused && !self.locked.get() {
                if show {
                    menu.grab_focus();
                } else if let Some(search) = menu.prev_sibling() {
                    // Removing the last command also removes its menu button.
                    search.grab_focus();
                }
            }
            menu.set_visible(show);
            true
        });
    }

    pub(super) fn recent_changes_menu(self: &Rc<Self>) -> gtk::MenuButton {
        let popover = gtk::Popover::new();
        let label = self.tr("近期收藏与屏蔽操作");
        let menu = gtk::MenuButton::builder()
            .icon_name("document-open-recent-symbolic")
            .tooltip_text(&label)
            .popover(&popover)
            .build();
        menu.update_property(&[gtk::accessible::Property::Label(&label)]);
        let weak = Rc::downgrade(self);
        popover.connect_show(move |popover| {
            let Some(shell) = weak.upgrade() else { return };
            if shell.locked.get() || shell.app.incognito() {
                popover.popdown();
                return;
            }
            let list = gtk::Box::new(gtk::Orientation::Vertical, 4);
            let heading = gtk::Label::new(Some(&shell.tr("近期收藏与屏蔽操作")));
            heading.set_wrap(true);
            heading.add_css_class("heading");
            list.append(&heading);
            for entry in shell.notices.recent.borrow().iter() {
                let command = match entry.kind() {
                    Kind::Favorite(true) => "撤销收藏「{title}」",
                    Kind::Favorite(false) => "将「{title}」恢复到收藏",
                    Kind::Work => "撤销屏蔽作品「{title}」",
                    Kind::Author(true) => "撤销屏蔽作者「{title}」",
                    Kind::Author(false) => "重新屏蔽作者「{title}」",
                };
                let text = shell.tr(command).replace("{title}", &entry.title);
                let text = format!("{text} · \u{2068}{}\u{2069}", entry.source);
                let button = gtk::Button::new();
                let title = gtk::Label::new(Some(&text));
                title.set_wrap(true);
                title.set_wrap_mode(gtk::pango::WrapMode::WordChar);
                title.set_xalign(0.);
                title.set_max_width_chars(30);
                button.set_child(Some(&title));
                button.set_height_request(44);
                button.update_property(&[gtk::accessible::Property::Label(&text)]);
                button.set_sensitive(!entry.busy.get());
                let (weak, item, pop) = (weak.clone(), Rc::downgrade(entry), popover.downgrade());
                button.connect_clicked(move |_| {
                    let (Some(shell), Some(entry)) = (weak.upgrade(), item.upgrade()) else {
                        return;
                    };
                    if shell.locked.get()
                        || shell.app.incognito()
                        || entry.busy.get()
                        || !shell
                            .notices
                            .recent
                            .borrow()
                            .iter()
                            .any(|e| Rc::ptr_eq(&entry, e))
                    {
                        return;
                    }
                    if let Some(pop) = pop.upgrade() {
                        pop.popdown();
                    }
                    let epoch = shell.notices.epoch();
                    glib::spawn_future_local(async move {
                        let result = shell.undo_change(&entry, epoch).await;
                        if shell.notices.epoch() == epoch {
                            shell.toast(&shell.tr(match result {
                                Some(true) => "已恢复",
                                Some(false) => "内容已更改，无法撤销",
                                None => "操作失败，请重试",
                            }));
                        }
                    });
                });
                list.append(&button);
            }
            let scroll = gtk::ScrolledWindow::builder()
                .hscrollbar_policy(gtk::PolicyType::Never)
                .min_content_width(220)
                .max_content_width(300)
                .max_content_height(320)
                .propagate_natural_width(true)
                .propagate_natural_height(true)
                .child(&list)
                .build();
            popover.set_child(Some(&scroll));
        });
        self.notices.menus.borrow_mut().push(menu.downgrade());
        self.sync_recent_menus();
        menu
    }

    async fn undo_change(&self, entry: &Rc<Change>, epoch: u64) -> Option<bool> {
        if self.locked.get() || self.notices.epoch() != epoch || entry.busy.replace(true) {
            return None;
        }
        let result = match &entry.undo {
            Undo::Favorite(change) => {
                let store = self.app.store.clone();
                let change = change.clone();
                gio::spawn_blocking(move || store.undo_favorite(change))
                    .await
                    .ok()
                    .and_then(Result::ok)
            }
            Undo::Rule(change) => change.write(self, true).await,
        };
        entry.busy.set(false);
        if self.notices.epoch() != epoch || self.locked.get() {
            return None;
        }
        // Keep write errors retryable, but discard stale versions and completed commands.
        if let Some(applied) = result {
            self.notices
                .recent
                .borrow_mut()
                .retain(|e| !Rc::ptr_eq(e, entry));
            for batch in self
                .notices
                .batches
                .borrow()
                .iter()
                .filter_map(Weak::upgrade)
            {
                let len = batch.changes.borrow().len();
                batch.changes.borrow_mut().retain(|e| !Rc::ptr_eq(e, entry));
                if batch.changes.borrow().len() != len {
                    batch.refresh(self);
                }
            }
            self.sync_recent_menus();
            if let (true, Undo::Favorite(change)) = (applied, &entry.undo) {
                self.favorite_changed(&change.source, &change.work, change.was_favorite);
            }
            Some(applied)
        } else {
            self.sync_recent_menus();
            None
        }
    }

    pub(super) fn offer_favorite_undo(self: &Rc<Self>, undo: FavoriteUndo, title: String) {
        let change = &undo;
        if self.locked.get() || change.favorite == change.was_favorite {
            return;
        }
        let title = if title.is_empty() {
            change.work.clone()
        } else {
            title
        };
        self.offer_change(undo.source.clone(), title, Undo::Favorite(undo));
    }

    pub(super) fn block_work(
        self: &Rc<Self>,
        source: String,
        id: &str,
        title: String,
        visible: Option<Rc<dyn Fn(bool)>>,
    ) {
        let key = format!("{source}:{id}");
        if self.app.pref("blockedWorks").get(&key).is_some() {
            self.toast(&self.tr("已屏蔽作品"));
            return;
        }
        let change = RuleChange {
            field: "blockedWorks",
            key,
            previous: None,
            next: Some(json!(title)),
            update: visible
                .map(|show| Rc::new(move |blocked: bool| show(!blocked)) as Rc<dyn Fn(bool)>),
        };
        let title = if title.is_empty() {
            id.to_owned()
        } else {
            title
        };
        self.apply_block(source, title, change, None);
    }

    pub(super) fn toggle_author_block(
        self: &Rc<Self>,
        source: String,
        name: String,
        id: &str,
        button: &gtk::Button,
        refresh: Rc<dyn Fn(bool)>,
    ) {
        let key = format!("{source}:{}", name.to_lowercase());
        let previous = self.app.pref("blockedAuthors").get(&key).cloned();
        let next = previous
            .is_none()
            .then(|| json!({"name":name,"works":[format!("{source}:{id}")]}));
        let add = format!("{} · {name}", self.tr("屏蔽作者"));
        let remove = format!("{} · {name}", self.tr("取消屏蔽"));
        let weak = button.downgrade();
        let change = RuleChange {
            field: "blockedAuthors",
            key,
            previous,
            next,
            update: Some(Rc::new(move |blocked| {
                if let Some(b) = weak.upgrade() {
                    b.set_label(if blocked { &remove } else { &add });
                }
                refresh(blocked);
            })),
        };
        button.set_sensitive(false);
        self.apply_block(source, name, change, Some(button.downgrade()));
    }

    fn apply_block(
        self: &Rc<Self>,
        source: String,
        title: String,
        change: RuleChange,
        button: Option<glib::WeakRef<gtk::Button>>,
    ) {
        let shell = self.clone();
        let epoch = self.notices.epoch();
        glib::spawn_future_local(async move {
            let result = if shell.notices.epoch() == epoch && !shell.locked.get() {
                change.write(&shell, false).await
            } else {
                None
            };
            if let Some(b) = button.and_then(|b| b.upgrade()) {
                b.set_sensitive(true);
            }
            if shell.notices.epoch() != epoch || shell.locked.get() {
                return;
            }
            match result {
                Some(true) => shell.offer_change(source, title, Undo::Rule(change)),
                Some(false) => shell.toast(&shell.tr("选择已变化，请重新确认。")),
                None => shell.toast(&shell.tr("操作失败，请重试")),
            }
        });
    }

    fn offer_change(self: &Rc<Self>, source: String, title: String, undo: Undo) {
        let entry = Rc::new(Change {
            undo,
            source,
            title,
            busy: Cell::new(false),
        });
        let kind = entry.kind();
        if !self.app.incognito() {
            let mut recent = self.notices.recent.borrow_mut();
            recent.retain(|e| !e.same_target(&entry));
            recent.insert(0, entry.clone());
            // A burst of blocks must never displace the last eight favorite changes.
            let mut counts = [0, 0];
            recent.retain(|row| {
                let idx = usize::from(matches!(row.kind(), Kind::Favorite(_)));
                counts[idx] += 1;
                counts[idx] <= MAX_GROUP
            });
            drop(recent);
            self.sync_recent_menus();
        }
        let mut groups = self.notices.batches.borrow_mut();
        // An opposite operation supersedes the old undo for this work only.
        groups.retain(|group| {
            let Some(group) = group.upgrade() else {
                return false;
            };
            if !group
                .notice
                .row
                .upgrade()
                .is_some_and(|r| r.parent().is_some())
            {
                return false;
            }
            let before = group.changes.borrow().len();
            group
                .changes
                .borrow_mut()
                .retain(|u| !u.same_target(&entry));
            let count = group.changes.borrow().len();
            if before != count {
                group.refresh(self);
            }
            count > 0
        });
        if let Some(group) = groups.last().and_then(Weak::upgrade) {
            if group.kind == kind
                && !group.notice.held()
                && group.updated.get().elapsed() <= GROUP_WINDOW
                && group.changes.borrow().len() < MAX_GROUP
            {
                group.changes.borrow_mut().push(entry);
                group.updated.set(Instant::now());
                group.notice.remaining.set(Duration::from_secs(8));
                group.refresh(self);
                return;
            }
        }

        let notice = Notice::show(&self.toast_box, "", Some(&self.tr("撤销")));
        let batch = Rc::new(UndoBatch {
            notice: notice.clone(),
            kind,
            changes: RefCell::new(vec![entry]),
            updated: Cell::new(Instant::now()),
        });
        batch.refresh(self);
        groups.push(Rc::downgrade(&batch));
        let weak = Rc::downgrade(self);
        let epoch = self.notices.epoch();
        notice.on_click(move || {
            let Some(shell) = weak.upgrade() else { return };
            let changes = batch.changes.take();
            glib::spawn_future_local(async move {
                let mut failed = 0;
                for change in changes {
                    if shell.locked.get() || shell.notices.epoch() != epoch {
                        return;
                    }
                    if shell.undo_change(&change, epoch).await != Some(true) {
                        failed += 1;
                    }
                }
                if shell.notices.epoch() == epoch {
                    let message = if failed == 0 {
                        shell.tr("已恢复")
                    } else {
                        shell
                            .tr(if matches!(kind, Kind::Favorite(_)) {
                                "有 {count} 项未能撤销，请核对收藏。"
                            } else {
                                "有 {count} 项未能撤销，请核对屏蔽规则。"
                            })
                            .replace("{count}", &failed.to_string())
                    };
                    shell.toast(&message);
                }
            });
        });
    }
}
