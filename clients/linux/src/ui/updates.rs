use super::*;
use park_ffi::{AppRelease, UpdateProgress};
use std::sync::atomic::{AtomicU64, Ordering};

const VERSION: &str = env!("CARGO_PKG_VERSION");
const PLATFORM: &str = "linux-amd64";

struct Progress(Arc<AtomicU64>);
impl UpdateProgress for Progress {
    fn received(&self, bytes: u64, total: u64) {
        self.0.store(bytes * 100 / total.max(1), Ordering::Relaxed);
    }
}

pub(crate) fn controls(group: &gtk::Box, window: &gtk::Window, app: &Rc<App>) {
    let check = gtk::Button::with_label(&app.tr("检查软件更新"));
    let (parent, app) = (window.downgrade(), app.clone());
    check.connect_clicked(move |b| {
        let Some(parent) = parent.upgrade() else {
            return;
        };
        let (app, b) = (app.clone(), b.clone());
        b.set_sensitive(false);
        b.set_label(&app.tr("正在检查软件更新…"));
        glib::spawn_future_local(async move {
            check_app(&parent, &app, true).await;
            b.set_sensitive(true);
            b.set_label(&app.tr("检查软件更新"));
        });
    });
    group.append(&check);
}

fn dialog(parent: &gtk::Window, title: &str) -> gtk::Dialog {
    let d = gtk::Dialog::builder()
        .title(title)
        .transient_for(parent)
        .modal(true)
        .destroy_with_parent(true)
        .use_header_bar(1)
        .build();
    margins(&d.content_area(), 18);
    d.content_area().set_spacing(12);
    d
}

async fn message(parent: &gtk::Window, app: &App, key: &str) {
    let d = dialog(parent, &app.tr("软件更新"));
    d.content_area().append(&label(&app.tr(key)));
    d.add_button(&app.tr("确定"), gtk::ResponseType::Close);
    d.run_future().await;
    d.close();
}

pub(super) fn startup(shell: Rc<Shell>) {
    glib::spawn_future_local(async move {
        glib::timeout_future(Duration::from_secs(1)).await;
        while shell.locked.get() && shell.window.is_visible() {
            glib::timeout_future(Duration::from_secs(1)).await;
        }
        let active = || shell.window.is_visible() && !shell.locked.get() && !shell.app.incognito();
        if !active() {
            return;
        }
        let parent = shell.window.upcast_ref::<gtk::Window>();
        if shell.app.pref("autoAppUpdates") != false {
            check_app(parent, &shell.app, false).await;
        }
        if !active() || shell.app.pref("autoSourceUpdates") == false {
            return;
        }
        let service = shell.app.service.clone();
        let Ok(Ok(changes)) = gio::spawn_blocking(move || {
            service.check_plugin_updates(Request::new())
        })
        .await
        else {
            return;
        };
        let ignored = shell.app.pref("ignoredSourceUpdates");
        let mut versions = ignored.as_object().cloned().unwrap_or_default();
        let mut count = 0;
        for change in changes.items() {
            let Ok(info) = parse(&change.description()) else {
                continue;
            };
            let key = string(&info["entry"], "key");
            let version = string(&info["entry"], "version");
            if key.is_empty() || version.is_empty() || ignored[&key] == version {
                continue;
            }
            versions.insert(key, json!(version));
            count += 1;
        }
        if count == 0 || !active() || shell.app.pref("autoSourceUpdates") == false {
            return;
        }
        let d = dialog(parent, &shell.tr("站点管理"));
        d.content_area().append(&label(
            &shell
                .tr("发现 {count} 个插件更新")
                .replace("{count}", &count.to_string()),
        ));
        d.add_button(&shell.tr("稍后"), gtk::ResponseType::Cancel);
        d.add_button(&shell.tr("不再提醒"), gtk::ResponseType::Reject);
        d.add_button(&shell.tr("查看"), gtk::ResponseType::Accept);
        let action = d.run_future().await;
        d.close();
        if action == gtk::ResponseType::Reject && active() {
            save_ignore(
                parent,
                &shell.app,
                "ignoredSourceUpdates",
                Value::Object(versions),
            )
            .await;
        }
        if action == gtk::ResponseType::Accept && active() {
            shell.switch_tab(Tab::Sites);
            sites::updates(shell.clone());
        }
    });
}

async fn save_ignore(parent: &gtk::Window, app: &App, key: &'static str, value: Value) {
    let root = app.data.join("park");
    let saved = value.clone();
    if matches!(
        gio::spawn_blocking(move || park_storage::backup::set_preferences(
            &root,
            [(key.into(), saved)].into_iter()
        ))
        .await,
        Ok(Ok(()))
    ) {
        app.set_pref_in_memory(key, value);
    } else {
        message(parent, app, "保存失败，请重试").await;
    }
}

async fn check_app(parent: &gtk::Window, app: &Rc<App>, manual: bool) {
    let service = app.service.clone();
    let result = gio::spawn_blocking(move || {
        service.check_app_release(VERSION.into(), manual, Request::new())
    })
    .await;
    if !parent.is_visible()
        || (!manual
            && (app.incognito() || app.pref("autoAppUpdates") == false || !parent.is_active()))
    {
        return;
    }
    let mut release = match result {
        Ok(Ok(Some(r))) => r,
        other => {
            if manual {
                message(
                    parent,
                    app,
                    if matches!(other, Ok(Ok(None))) {
                        "软件已是最新版本"
                    } else {
                        "无法检查软件更新，请检查网络后重试"
                    },
                )
                .await;
            }
            return;
        }
    };
    loop {
        let Ok(info) =
            parse(&release.description(app.pref_str("language").starts_with("zh"), vec![]))
        else {
            return;
        };
        let version = string(&info, "version");
        if !manual && app.pref_str("ignoredAppUpdate") == version {
            return;
        }
        let d = dialog(parent, &app.tr("发现软件新版本"));
        let body = d.content_area();
        body.append(&label(&format!("{VERSION} → {version}")));
        if info["downgrade"] == true {
            body.append(&label(&app.tr(
                "官方最新版本的版本号低于当前已安装版本。继续将回退版本号，请确认后再安装。",
            )));
        }
        let notes = label(&string(&info, "notes"));
        notes.set_max_width_chars(60);
        let scroll = gtk::ScrolledWindow::builder()
            .min_content_width(380)
            .min_content_height(220)
            .child(&notes)
            .build();
        body.append(&scroll);
        body.append(&gtk::LinkButton::with_label(
            &string(&info, "url"),
            &app.tr("官方发布页"),
        ));
        d.add_button(&app.tr("稍后"), gtk::ResponseType::Cancel);
        d.add_button(&app.tr("不再提醒"), gtk::ResponseType::Reject);
        if release.latest().is_some() {
            d.add_button(&app.tr("切换版本"), gtk::ResponseType::Apply);
        }
        if cfg!(target_arch = "x86_64") && release.package_name(PLATFORM.into()).is_some() {
            d.add_button(&app.tr("下载并安装"), gtk::ResponseType::Accept);
        } else {
            body.append(&label(
                &app.tr("没有适合此设备的安装包，请前往官方发布页下载"),
            ));
        }
        let response = d.run_future().await;
        d.close();
        match response {
            gtk::ResponseType::Apply => {
                if let Some(other) = release.latest() {
                    release = other;
                    continue;
                }
            }
            gtk::ResponseType::Reject => {
                save_ignore(parent, app, "ignoredAppUpdate", json!(version)).await;
            }
            gtk::ResponseType::Accept => {
                if !install(parent, app, release.clone()).await {
                    continue;
                }
            }
            _ => (),
        }
        break;
    }
}

async fn install(parent: &gtk::Window, app: &App, release: Arc<AppRelease>) -> bool {
    let d = dialog(parent, &app.tr("正在下载并校验安装包…"));
    let bar = gtk::ProgressBar::new();
    d.content_area().append(&bar);
    d.add_button(&app.tr("取消"), gtk::ResponseType::Cancel);
    let request = Request::new();
    let call = request.clone();
    let percent = Arc::new(AtomicU64::new(0));
    let progress = Box::new(Progress(percent.clone()));
    let timer = glib::timeout_add_local(Duration::from_millis(200), move || {
        bar.set_fraction(percent.load(Ordering::Relaxed) as f64 / 100.);
        glib::ControlFlow::Continue
    });
    let worker =
        gio::spawn_blocking(move || release.prepare_package(PLATFORM.into(), progress, call));
    let result = futures_util::future::select(worker, Box::pin(d.run_future())).await;
    timer.remove();
    d.close();
    match result {
        futures_util::future::Either::Left((Ok(Ok(path)), _)) => {
            let file = gio::File::for_path(path);
            if gio::AppInfo::launch_default_for_uri(&file.uri(), gio::AppLaunchContext::NONE)
                .is_ok()
            {
                return true;
            }
            message(parent, app, "无法打开安装程序，请重试或前往官方发布页下载").await;
        }
        futures_util::future::Either::Right(_) => {
            request.cancel();
            return true;
        }
        _ => message(parent, app, "无法下载或安装更新，请重试或前往官方发布页").await,
    }
    false
}
