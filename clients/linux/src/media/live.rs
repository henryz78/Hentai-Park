use super::App;
use gtk::{gio, glib, prelude::*};
use park_ffi::{ChapterKey, ChatMessage, LiveChatOutput, Request};
use std::{
    cell::RefCell,
    rc::Rc,
    sync::{mpsc, Arc},
    time::Duration,
};

// Only the core sees the transport, subscription tokens and protocol state.
struct Output(mpsc::SyncSender<String>);

impl LiveChatOutput for Output {
    fn connected(&self) {
        let _ = self.0.try_send(String::new());
    }

    fn messages(&self, rows: Vec<ChatMessage>) {
        for row in rows {
            let line = if row.author.is_empty() {
                row.text
            } else {
                format!("{} · {}", row.author, row.text)
            };
            let _ = self.0.try_send(line);
        }
    }
}

pub(super) fn install(
    window: &gtk::ApplicationWindow,
    outer: &gtk::Box,
    app: &Rc<App>,
    key: &ChapterKey,
    title: &str,
    ready: impl FnOnce(bool, bool) + 'static,
) {
    let title = title.to_owned();
    let service = app.service.clone();
    let source = key.source.clone();
    let work = key.work_id.clone();
    let weak = window.downgrade();
    let root = outer.downgrade();
    let app = app.clone();
    let request = Request::new();
    let cancel = request.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    glib::spawn_future_local(async move {
        let lookup = service.clone();
        let site = source.clone();
        let available = gio::spawn_blocking(move || {
            let manifest = lookup.source_manifest(site, request).ok()?;
            let site: serde_json::Value = serde_json::from_str(&manifest).ok()?;
            Some((site["category"] == "live", site["capabilities"]["liveChat"] == true,
                site["capabilities"]["danmaku"] == true))
        })
        .await;
        let (live,chat,timed) = available.ok().flatten().unwrap_or_default();
        ready(live,!live && timed);
        if !live { return; }
        let (Some(window), Some(root)) = (weak.upgrade(), root.upgrade()) else {
            return;
        };
        if !window.is_visible() {
            return;
        }
        if !app.incognito() {
            record(&window, &root, &app, source.clone(), work.clone(), title);
        }
        if !chat {
            return;
        }
        let button = gtk::ToggleButton::with_label(&app.tr("直播弹幕"));
        let message = gtk::Label::new(None);
        message.set_ellipsize(gtk::pango::EllipsizeMode::End);
        message.set_hexpand(true);
        let bar = gtk::Box::new(gtk::Orientation::Horizontal, 6);
        bar.append(&button);
        bar.append(&message);
        root.append(&bar);
        let active = Rc::new(RefCell::new(None::<Arc<Request>>));
        let toggle = button.downgrade();
        window.connect_is_active_notify(move |w| {
            if !w.is_active() {
                if let Some(toggle) = toggle.upgrade() {
                    toggle.set_active(false);
                }
            }
        });
        let running = active.clone();
        window.connect_unrealize(move |_| {
            if let Some(request) = running.take() {
                request.cancel();
            }
        });
        button.connect_toggled(move |toggle| {
            if let Some(request) = active.take() {
                request.cancel();
            }
            message.set_label("");
            toggle.set_label(&app.tr("直播弹幕"));
            if !toggle.is_active() {
                return;
            }
            message.set_label(&app.tr("弹幕连接中"));
            let request = Request::new();
            active.replace(Some(request.clone()));
            let service = service.clone();
            let (source, work) = (source.clone(), work.clone());
            let (output, rx) = mpsc::sync_channel(32);
            let token = request.clone();
            gio::spawn_blocking(move || {
                let _ = service.listen_live_chat(source, work, token, Box::new(Output(output)));
            });
            let (active, message, weak, app) = (
                active.clone(),
                message.clone(),
                toggle.downgrade(),
                app.clone(),
            );
            glib::timeout_add_local(Duration::from_millis(150), move || {
                if !active
                    .borrow()
                    .as_ref()
                    .is_some_and(|current| Arc::ptr_eq(current, &request))
                {
                    return glib::ControlFlow::Break;
                }
                match rx.try_recv() {
                    Ok(value) => message.set_label(&value),
                    Err(mpsc::TryRecvError::Disconnected) => {
                        if let Some(toggle) = weak.upgrade() {
                            toggle.set_active(false);
                            toggle.set_label(&app.tr("重试弹幕"));
                            message.set_label(&app.tr("弹幕连接失败"));
                        }
                        return glib::ControlFlow::Break;
                    }
                    Err(mpsc::TryRecvError::Empty) => (),
                }
                glib::ControlFlow::Continue
            });
        });
    });
}

thread_local! {
    static ACTIVE:RefCell<std::collections::HashMap<String,Arc<Request>>>=RefCell::new(Default::default());
}

fn record(
    w: &gtk::ApplicationWindow,
    root: &gtk::Box,
    app: &Rc<App>,
    source: String,
    work: String,
    title: String,
) {
    let b = gtk::Button::with_label(&app.tr("开始录制"));
    root.append(&b);
    let current = Rc::new(RefCell::new(None::<Arc<Request>>));
    let cancel = current.clone();
    w.connect_unrealize(move |_| {
        if let Some(r) = cancel.take() {
            r.cancel()
        }
    });
    let app = app.clone();
    let window = w.downgrade();
    b.connect_clicked(move |b| {
        if let Some(r) = current.borrow().as_ref() {
            b.set_sensitive(false);
            b.set_label(&app.tr("正在结束录制"));
            r.cancel();
            return;
        }
        if app.incognito() {
            return;
        }
        let request = Request::new();
        current.replace(Some(request.clone()));
        b.set_label(&app.tr("停止录制"));
        let (source, work, title, app, b, current, w) = (
            source.clone(),
            work.clone(),
            title.clone(),
            app.clone(),
            b.downgrade(),
            current.clone(),
            window.clone(),
        );
        glib::spawn_future_local(async move {
            let (service, store, dir, r) = (
                app.service.clone(),
                app.store.clone(),
                app.download_dir().to_string_lossy().to_string(),
                request.clone(),
            );
            let created = gio::spawn_blocking(move || {
                service.create_recording(store, source, work, title, dir, r)
            })
            .await;
            let ok = if let Ok(Ok(rec)) = created {
                let id = rec.id();
                ACTIVE.with_borrow_mut(|map| map.insert(id.clone(), request.clone()));
                let service = app.service.clone();
                let captured = gio::spawn_blocking(move || rec.capture(service, request)).await;
                ACTIVE.with_borrow_mut(|map| map.remove(&id));
                matches!(captured, Ok(Ok(())))
            } else {
                false
            };
            current.take();
            if let Some(b) = b.upgrade() {
                b.set_sensitive(true);
                b.set_label(&app.tr("开始录制"));
                if let Some(w) = w.upgrade().filter(|w| w.is_visible()) {
                    super::notice(
                        &w,
                        &app,
                        if ok {
                            "录制已完成"
                        } else {
                            "录制失败，已保存已有内容"
                        },
                    );
                }
            }
        });
    });
}

pub(super) fn library(w: &gtk::ApplicationWindow, app: &Rc<App>, root: &gtk::Box) {
    let exp = gtk::Expander::new(Some(&app.tr("录制分卷")));
    let list = gtk::Box::new(gtk::Orientation::Vertical, 6);
    exp.set_child(Some(
        &gtk::ScrolledWindow::builder()
            .child(&list)
            .max_content_height(200)
            .propagate_natural_height(true)
            .build(),
    ));
    root.append(&exp);
    let (w, a) = (w.downgrade(), app.clone());
    exp.connect_expanded_notify(move |e| {
        if !e.is_expanded() {
            return;
        }
        let (w, a, list, store) = (w.clone(), a.clone(), list.clone(), a.store.clone());
        glib::spawn_future_local(async move {
            let rows = gio::spawn_blocking(move || {
                serde_json::from_str::<Vec<serde_json::Value>>(&store.live_recordings().ok()?).ok()
            })
            .await;
            while let Some(child) = list.first_child() {
                list.remove(&child)
            }
            let Ok(Some(rows)) = rows else {
                list.append(&gtk::Label::new(Some(&a.tr("无法读取录制文件"))));
                return;
            };
            if rows.is_empty() {
                list.append(&gtk::Label::new(Some(&a.tr("没有找到"))))
            }
            for row in rows {
                let field = |key: &str| row[key].as_str().unwrap_or_default().to_owned();
                let (id, title) = (field("id"), field("title"));
                let group = gtk::Box::new(gtk::Orientation::Vertical, 4);
                list.append(&group);
                group.append(&gtk::Label::new(Some(&title)));
                for volume in row["volumes"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|v| u32::try_from(v.as_u64()?).ok())
                {
                    let b = gtk::Button::with_label(&format!("{} · {}", a.tr("播放"), volume));
                    let key = ChapterKey {
                        source: field("source"),
                        work_id: field("work"),
                        chapter_id: format!("recording:{id}:{volume}"),
                    };
                    let (w, a, id, title) = (w.clone(), a.clone(), id.clone(), title.clone());
                    let resume = Arc::new(std::sync::atomic::AtomicU64::new(0));
                    b.connect_clicked(move |_| {
                        if let Some(w) = w.upgrade() {
                            super::player::open(
                                &w,
                                a.clone(),
                                key.clone(),
                                title.clone(),
                                super::player::Origin::Recording(
                                    id.clone(),
                                    volume,
                                    resume.clone(),
                                ),
                                vec![],
                            );
                        }
                    });
                    group.append(&b);
                }
                let active = ACTIVE.with_borrow(|map| map.get(&id).cloned());
                let b = gtk::Button::with_label(&a.tr(if active.is_some() {
                    "停止录制"
                } else {
                    "删除录制"
                }));
                group.append(&b);
                let (w, a, group) = (w.clone(), a.clone(), group.downgrade());
                b.connect_clicked(move |b| {
                    if let Some(r) = &active {
                        r.cancel();
                        b.set_sensitive(false);
                        return;
                    }
                    let (Some(w), Some(group)) = (w.upgrade(), group.upgrade()) else {
                        return;
                    };
                    let (id, a) = (id.clone(), a.clone());
                    glib::spawn_future_local(async move {
                        let dialog = gtk::AlertDialog::builder()
                            .message(a.tr("删除这次录制及其全部文件？"))
                            .buttons([a.tr("取消"), a.tr("删除")])
                            .default_button(0)
                            .cancel_button(0)
                            .build();
                        if dialog.choose_future(Some(&w)).await != Ok(1) {
                            return;
                        }
                        let store = a.store.clone();
                        if matches!(
                            gio::spawn_blocking(move || store.delete_recording(id)).await,
                            Ok(Ok(()))
                        ) {
                            group.set_visible(false)
                        } else {
                            super::notice(&w, &a, "操作失败，请重试")
                        }
                    });
                });
            }
        });
    });
}
