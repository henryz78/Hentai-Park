mod downloads;
mod live;
mod mpris;
mod player;
mod sequence;
pub use sequence::{author_list, episodes, paged_short_videos};
mod voice;

pub(crate) use downloads::{download_limits,downloads_changed};
pub use downloads::{enqueue, enqueue_game, mount_downloads, start_queue, stop_queue};
pub use player::open_video;
pub use voice::attachments;
pub use voice::open_voice;

use crate::app::App;
use gtk::prelude::*;
use std::path::Path;

pub(crate) fn comic_export_error(error: park_ffi::StorageError) -> &'static str {
    use park_ffi::StorageError;
    match error {
        StorageError::UnavailableDownload => "离线文件不可用，请检查存储位置后重试",
        StorageError::IoFailure => "导出失败，请检查存储空间和写入权限",
        StorageError::InvalidDownload => "下载内容无效或图片无法处理，请检查后重新下载",
        _ => "导出失败，请重试",
    }
}

fn settings(data: &Path) -> serde_json::Value {
    std::fs::read(data.join("park/settings.json"))
        .ok()
        .and_then(|raw| serde_json::from_slice(&raw).ok())
        .unwrap_or_default()
}

fn child(
    app: &std::rc::Rc<App>,
    parent: &gtk::ApplicationWindow,
    title: &str,
    width: i32,
    height: i32,
) -> gtk::ApplicationWindow {
    let window = gtk::ApplicationWindow::builder()
        .transient_for(parent)
        .destroy_with_parent(true)
        .title(title)
        .default_width(width)
        .default_height(height)
        .build();
    window.set_titlebar(Some(&gtk::HeaderBar::new()));
    window.set_application(parent.application().as_ref());
    // Window titles and replacement children can change during background autoplay.
    let original = std::rc::Rc::new(std::cell::RefCell::new(title.to_string()));
    let state = app.clone();
    let weak = window.downgrade();
    let protect: std::rc::Rc<dyn Fn()> = std::rc::Rc::new(move || {
        let Some(w) = weak.upgrade() else { return };
        let hidden = !w.is_active() && (state.pref_bool("secureScreen") || state.pref_bool("appLock"));
        if let Some(view) = w.child() {
            view.set_opacity(if hidden { 0.0 } else { 1.0 });
            view.update_state(&[gtk::accessible::State::Hidden(hidden)]);
        }
        let current = w.title().unwrap_or_default();
        let mask = state.tr("内容已隐藏");
        if current.as_str() != mask {
            original.replace(current.to_string());
        }
        let next = if hidden { mask } else { original.borrow().clone() };
        if current.as_str() != next { w.set_title(Some(&next)); }
    });
    {
        let mut windows = app.media_privacy.borrow_mut();
        windows.retain(|f| f.strong_count() > 0);
        windows.push(std::rc::Rc::downgrade(&protect));
    }
    let on_active = protect.clone();
    let on_child = protect.clone();
    window.connect_is_active_notify(move |_| on_active());
    window.connect_child_notify(move |_| on_child());
    window.connect_title_notify(move |_| protect());
    let child = window.downgrade();
    parent.connect_close_request(move |_| {
        if let Some(window) = child.upgrade() {
            window.close();
        }
        gtk::glib::Propagation::Proceed
    });
    window
}

fn notice(parent: &gtk::ApplicationWindow, app: &App, message: &str) {
    let dialog = gtk::MessageDialog::builder()
        .transient_for(parent)
        .modal(true)
        .destroy_with_parent(true)
        .text(app.tr(message))
        .buttons(gtk::ButtonsType::Ok)
        .build();
    dialog.connect_response(|dialog, _| dialog.close());
    dialog.present();
}

pub fn is_blocked(app: &App, source: &str, item: &serde_json::Value) -> bool {
    use serde_json::Value;
    let mut tags = Vec::new();
    for t in item["tags"].as_array().into_iter().flatten() {
        if let Some(tag) = t.as_str() {
            tags.push(tag.to_owned());
        }
        for tag in t["tags"].as_array().into_iter().flatten() {
            if let Some(name) = tag["name"].as_str() {
                tags.push(format!(
                    "{}:{name}",
                    t["namespace"].as_str().unwrap_or_default()
                ));
            }
        }
    }
    let string = |key: &str| item[key].as_str().unwrap_or_default().to_owned();
    app.filter()
        .work_match(
            source.into(),
            string("id"),
            string("title"),
            tags,
            item["authors"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect(),
        )
        .is_some()
}
