use super::*;
use std::sync::atomic::{AtomicU64, Ordering};

#[derive(Clone)]
pub(super) struct Draft {
    chat: Arc<TavernChat>,
    epoch: Arc<AtomicU64>,
    barrier: Arc<Mutex<()>>,
    pending: Rc<RefCell<Option<glib::SourceId>>>,
    owner: std::rc::Weak<Shell>,
}

impl Draft {
    pub(super) fn attach(shell: &Rc<Shell>, entry: &gtk::TextView, chat: &Arc<TavernChat>) -> Self {
        let draft = Self {
            chat: chat.clone(),
            epoch: Default::default(),
            barrier: Default::default(),
            pending: Default::default(),
            owner: Rc::downgrade(shell),
        };
        let d = draft.clone();
        let editor = entry.downgrade();
        entry.buffer().connect_changed(move |_| {
            let Some(entry) = editor.upgrade() else { return; };
            if !entry.is_editable() {
                return;
            }
            d.invalidate();
            let weak = entry.downgrade();
            let next = d.clone();
            *d.pending.borrow_mut() = Some(glib::timeout_add_local_once(
                Duration::from_millis(400),
                move || {
                    next.pending.borrow_mut().take();
                    if let Some(entry) = weak.upgrade() {
                        next.save(&entry);
                    }
                },
            ));
        });
        let d = draft.clone();
        entry.connect_unmap(move |entry| {
            if entry.is_editable() {
                d.invalidate();
                d.save(entry);
            }
        });
        draft
    }

    fn invalidate(&self) {
        self.epoch.fetch_add(1, Ordering::SeqCst);
        if let Some(id) = self.pending.borrow_mut().take() {
            id.remove();
        }
    }

    pub(super) fn before_generation(&self) -> Arc<Mutex<()>> {
        self.invalidate();
        self.barrier.clone()
    }

    pub(super) fn persist(chat: &TavernChat, text: &str) -> UiResult<()> {
        let data = parse(&chat.document().map_err(|_| "草稿保存不可用")?)?;
        let previous = string(&data, "inputDraft");
        if previous != text {
            chat.change(json!({"action":"input","expected":previous,"text":text}).to_string())
                .map_err(|_| "草稿保存不可用")?;
        }
        Ok(())
    }

    fn save(&self, entry: &gtk::TextView) {
        let Some(owner) = self.owner.upgrade() else {
            return;
        };
        let text = message_text(entry);
        let (epoch, chat, barrier) = (self.epoch.clone(), self.chat.clone(), self.barrier.clone());
        let serial = epoch.load(Ordering::SeqCst);
        // Leaving a tab invalidates page requests, but must not cancel an accepted draft.
        let hold = owner.window.application().map(|app| app.hold());
        let job = gio::spawn_blocking(move || -> UiResult<()> {
            let _lock = barrier.lock().map_err(|_| "草稿保存不可用")?;
            if serial != epoch.load(Ordering::SeqCst) {
                return Ok(());
            }
            Self::persist(&chat, &text)
        });
        glib::spawn_future_local(async move {
            let _hold = hold;
            if !matches!(job.await, Ok(Ok(()))) {
                owner.toast(&owner.tr("草稿保存不可用"));
            }
        });
    }
}
