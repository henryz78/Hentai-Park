use super::*;
use park_ffi::OfflineChapter;

type Work = (String, String);
struct Chapter {
    key: ChapterKey,
    title: String,
    check: glib::WeakRef<gtk::CheckButton>,
    read: glib::WeakRef<gtk::Label>,
}

pub(super) struct Selection {
    shell: Rc<Shell>,
    scope: Scope,
    single: Option<Work>,
    chapters: RefCell<Vec<Chapter>>,
    count: Cell<usize>,
    busy: Cell<bool>,
    bar: glib::WeakRef<gtk::Box>,
    actions: glib::WeakRef<gtk::Box>,
    all: glib::WeakRef<gtk::Button>,
    previous: glib::WeakRef<gtk::Button>,
    number: glib::WeakRef<gtk::Label>,
    scan: Cell<u64>,
}

impl Selection {
    pub(super) fn new(
        shell: &Rc<Shell>,
        scope: &Scope,
        parent: &gtk::Box,
        single: Option<Work>,
    ) -> Rc<Self> {
        let bar = row(6);
        let actions = row(6);
        let all = gtk::Button::with_label(&shell.tr("全选"));
        let number = dim_label("");
        number.set_wrap(false);
        let previous = gtk::Button::with_label(&shell.tr("之前的章节标为已读"));
        let group = Rc::new(Self {
            shell: shell.clone(),
            scope: scope.clone(),
            single,
            chapters: Default::default(),
            count: Cell::new(0),
            busy: Cell::new(false),
            bar: bar.downgrade(),
            actions: actions.downgrade(),
            all: all.downgrade(),
            previous: previous.downgrade(),
            number: number.downgrade(),
            scan: Cell::new(0),
        });
        bar.append(&all);
        bar.append(&number);
        bar.append(&actions);
        let strip = gtk::ScrolledWindow::builder()
            .child(&bar)
            .vscrollbar_policy(gtk::PolicyType::Never)
            .hscrollbar_policy(gtk::PolicyType::Automatic)
            .build();
        parent.append(&strip);
        let selection = group.clone();
        all.connect_clicked(move |_| {
            let active = selection.count.get() != selection.chapters.borrow().len();
            for row in selection.chapters.borrow().iter() {
                if let Some(check) = row.check.upgrade() {
                    check.set_active(active);
                }
            }
        });
        for read in [true, false] {
            let selection = group.clone();
            actions.append(&button(
                &shell.tr(if read { "标为已读" } else { "标为未读" }),
                move || selection.mark(read, false),
            ));
        }
        if group.single.is_some() {
            let selection = group.clone();
            previous.connect_clicked(move |_| selection.mark(true, true));
            actions.append(&previous);
            let weak = Rc::downgrade(&group);
            let handler = shell.window.connect_is_active_notify(move |w| {
                if let Some(group) = weak.upgrade().filter(|_| w.is_active()) {
                    group.refresh();
                }
            });
            let window = shell.window.downgrade();
            let disconnect = RefCell::new(Some(handler));
            bar.connect_destroy(move |_| {
                if let (Some(window), Some(id)) = (window.upgrade(), disconnect.take()) {
                    window.disconnect(id);
                }
            });
        }
        group.sync();
        group
    }

    pub(super) fn add(
        self: &Rc<Self>,
        line: &gtk::Box,
        key: ChapterKey,
        title: String,
        seen: bool,
    ) {
        let check = gtk::CheckButton::new();
        check.set_tooltip_text(Some(&title));
        let read = dim_label(&self.shell.tr("已读"));
        read.set_wrap(false);
        read.set_visible(seen);
        line.append(&check);
        line.append(&read);
        self.chapters.borrow_mut().push(Chapter {
            key,
            title,
            check: check.downgrade(),
            read: read.downgrade(),
        });
        let weak = Rc::downgrade(self);
        check.connect_toggled(move |b| {
            let Some(group) = weak.upgrade() else { return };
            let count = group.count.get();
            group.count.set(if b.is_active() {
                count + 1
            } else {
                count.saturating_sub(1)
            });
            group.sync();
        });
    }

    fn sync(&self) {
        let n = self.count.get();
        if let Some(a) = self.actions.upgrade() {
            a.set_visible(n != 0);
        }
        if let Some(prev) = self.previous.upgrade() {
            prev.set_visible(
                n == 1
                    && !self
                        .chapters
                        .borrow()
                        .first()
                        .and_then(|r| r.check.upgrade())
                        .is_some_and(|b| b.is_active()),
            );
        }
        if let Some(b) = self.all.upgrade() {
            b.set_label(
                &self
                    .shell
                    .tr(if n > 0 && n == self.chapters.borrow().len() {
                        "取消全选"
                    } else {
                        "全选"
                    }),
            );
        }
        if let Some(label) = self.number.upgrade() {
            label.set_visible(n != 0);
            label.set_text(
                &self
                    .shell
                    .tr("已选 {count}")
                    .replace("{count}", &n.to_string()),
            );
        }
    }

    pub(super) fn refresh(self: &Rc<Self>) {
        let Some((source, work)) = self.single.clone() else {
            return;
        };
        if self.busy.get() {
            return;
        }
        let store = self.shell.app.store.clone();
        let group = self.clone();
        let scan = self.scan.get() + 1;
        self.scan.set(scan);
        self.scope.run(
            move |_| store.read_chapter_ids(source, work).map_err(|_| "加载失败"),
            move |result| {
                if group.scan.get() != scan {
                    return;
                }
                let Ok(ids) = result else {
                    group.shell.toast(&group.shell.tr("加载失败"));
                    return;
                };
                let ids: HashSet<_> = ids.into_iter().collect();
                for row in group.chapters.borrow().iter() {
                    if let Some(label) = row.read.upgrade() {
                        label.set_visible(ids.contains(&row.key.chapter_id));
                    }
                }
            },
        );
    }

    fn mark(self: &Rc<Self>, read: bool, previous: bool) {
        if self.busy.get() || self.shell.app.incognito() {
            return;
        }
        let mut pending: HashMap<Work, Vec<(usize, OfflineChapter)>> = HashMap::new();
        for (index, row) in self.chapters.borrow().iter().enumerate() {
            let selected = row.check.upgrade().is_some_and(|b| b.is_active());
            if previous && selected {
                break;
            }
            if previous || selected {
                pending
                    .entry((row.key.source.clone(), row.key.work_id.clone()))
                    .or_default()
                    .push((
                        index,
                        OfflineChapter {
                            id: row.key.chapter_id.clone(),
                            title: row.title.clone(),
                        },
                    ));
            }
        }
        if pending.is_empty() {
            return;
        }
        let group = self.clone();
        let store = self.shell.app.store.clone();
        let cleanup = read && self.shell.app.pref_bool("deleteAfterRead");
        self.scan.set(self.scan.get() + 1);
        self.busy.set(true);
        self.set_enabled(false);
        self.scope.run(
            move |_| {
                let mut saved = HashSet::new();
                let mut failed = false;
                for ((source, id), rows) in pending {
                    let (indexes, chapters): (Vec<_>, Vec<_>) = rows.into_iter().unzip();
                    let ids = chapters.iter().map(|c| c.id.clone()).collect();
                    if store
                        .mark_chapters_read(source.clone(), id.clone(), chapters, read)
                        .is_err()
                    {
                        failed = true;
                        continue;
                    }
                    saved.extend(indexes);
                    if cleanup && store.delete_finished_downloads(source, id, ids).is_err() {
                        failed = true;
                    }
                }
                Ok((saved, failed))
            },
            move |result| {
                group.busy.set(false);
                group.set_enabled(true);
                let (saved, failed) = result.unwrap_or_else(|_| (HashSet::new(), true));
                for (index, row) in group.chapters.borrow().iter().enumerate() {
                    if saved.contains(&index) {
                        if let Some(label) = row.read.upgrade() {
                            label.set_visible(read);
                        }
                    }
                    if !failed || saved.contains(&index) {
                        if let Some(check) = row.check.upgrade() {
                            check.set_active(false);
                        }
                    }
                }
                if cleanup {
                    crate::media::downloads_changed();
                }
                group.shell.toast(&group.shell.tr(if failed {
                    "操作失败，请重试"
                } else {
                    "已保存"
                }));
            },
        );
    }
    fn set_enabled(&self, enabled: bool) {
        if let Some(bar) = self.bar.upgrade() {
            bar.set_sensitive(enabled);
        }
        for row in self.chapters.borrow().iter() {
            if let Some(check) = row.check.upgrade() {
                check.set_sensitive(enabled);
            }
        }
    }
}
