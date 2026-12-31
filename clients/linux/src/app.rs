use crate::{browser::Host, media, ui};
use gtk::{gio, glib, prelude::*};
use park_ffi::{BundledScripts, ContentFilter, CopyCatalog, ProgressStore, Request, SourceService};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    cell::RefCell,
    fs, io,
    io::Write,
    os::unix::fs::{DirBuilderExt, PermissionsExt},
    path::{Component, Path, PathBuf},
    rc::Rc,
    sync::Arc,
};

const FILTER_KEYS: [&str; 5] = [
    "blockedWorks",
    "blockedAuthors",
    "blockedTags",
    "blockedTagAliases",
    "blockPresets",
];

fn build_filter(
    settings: &Value,
) -> Result<(Arc<ContentFilter>, Rc<str>), park_ffi::PreferenceError> {
    let inputs: serde_json::Map<_, _> = FILTER_KEYS
        .iter()
        .filter_map(|&k| settings.get(k).map(|v| (k.to_owned(), v.clone())))
        .collect();
    let raw = Value::Object(inputs).to_string();
    let revision = Sha256::new()
        .chain_update(park_ffi::block_vocabulary())
        .chain_update(&raw)
        .finalize();
    Ok((ContentFilter::new(raw)?, format!("{revision:x}").into()))
}

fn lock_pin_path() -> std::path::PathBuf {
    glib::user_config_dir()
        .join("hentai-park")
        .join("app-lock.pin")
}

fn lock_pin_digest(pin: &str) -> io::Result<String> {
    let device_key = fs::read(glib::user_config_dir().join("hentai-park/device.key"))?;
    let mut digest = Sha256::new();
    digest.update(b"HentaiPark Linux app lock v1\0");
    digest.update(device_key);
    digest.update(pin.as_bytes());
    Ok(format!("{:x}", digest.finalize()))
}

pub fn has_lock_pin() -> bool {
    lock_pin_path().is_file()
}

pub fn verify_lock_pin(pin: &str) -> bool {
    lock_pin_digest(pin)
        .ok()
        .and_then(|expected| {
            fs::read_to_string(lock_pin_path())
                .ok()
                .map(|actual| (expected, actual))
        })
        .is_some_and(|(expected, actual)| {
            let actual = actual.trim().as_bytes();
            let expected = expected.as_bytes();
            if actual.len() != expected.len() {
                return false;
            }
            actual
                .iter()
                .zip(expected)
                .fold(0_u8, |difference, (left, right)| {
                    difference | (left ^ right)
                })
                == 0
        })
}

pub fn save_lock_pin(pin: &str) -> io::Result<()> {
    let folder = glib::user_config_dir().join("hentai-park");
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&folder)?;
    let digest = lock_pin_digest(pin)?;
    let mut file = tempfile::NamedTempFile::new_in(&folder)?;
    file.as_file_mut().write_all(digest.as_bytes())?;
    file.as_file().sync_all()?;
    let mut permissions = file.as_file().metadata()?.permissions();
    permissions.set_mode(0o600);
    file.as_file().set_permissions(permissions)?;
    file.persist(lock_pin_path())
        .map(|_| ())
        .map_err(|e| e.error)
}

pub fn clear_lock_pin() -> io::Result<()> {
    match fs::remove_file(lock_pin_path()) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

pub struct App {
    pub service: Arc<SourceService>,
    pub store: Arc<ProgressStore>,
    pub browser: Host,
    pub data: PathBuf,
    pub cache: PathBuf,
    filter: RefCell<Arc<ContentFilter>>,
    filter_revision: RefCell<Rc<str>>,
    preferences: RefCell<Value>,
    pub media_privacy: RefCell<Vec<std::rc::Weak<dyn Fn()>>>,
    pub playback_writes: RefCell<Arc<park_ffi::Request>>,
    pub exclusions: Rc<RefCell<Vec<Value>>>,
    pub geometry: Value,
    pub polyfills: String,
    copy: Arc<CopyCatalog>,
}

impl App {
    pub fn locale(&self) -> String {
        self.copy.locale()
    }
    pub fn tr(&self, key: &str) -> String {
        self.copy.text(key.into(), Default::default())
    }
    pub fn pref(&self, key: &str) -> Value {
        self.preferences.borrow()[key].clone()
    }
    pub fn pref_str(&self, key: &str) -> String {
        self.preferences.borrow()[key]
            .as_str()
            .unwrap_or_default()
            .to_owned()
    }
    pub fn pref_bool(&self, key: &str) -> bool {
        self.preferences.borrow()[key] == true
    }
    pub fn pref_i64(&self, key: &str) -> Option<i64> {
        self.preferences.borrow()[key].as_i64()
    }
    pub fn pref_u64(&self, key: &str) -> Option<u64> {
        self.preferences.borrow()[key].as_u64()
    }
    pub fn pref_f64(&self, key: &str) -> Option<f64> {
        self.preferences.borrow()[key].as_f64()
    }
    pub fn incognito(&self) -> bool {
        self.pref_bool("incognito")
    }
    pub fn data_saving(&self) -> bool {
        self.pref_str("dataSavingMode") == "super"
    }
    /// Any Android-compatible data-saver mode suppresses automatic home-feed
    /// work requests. The stricter `data_saving` check is reserved for the
    /// super mode's site-page search-only behavior.
    pub fn data_saver(&self) -> bool {
        matches!(
            self.pref_str("dataSavingMode").as_str(),
            "standard" | "super"
        )
    }
    pub fn download_dir(&self) -> PathBuf {
        let dir = self.pref_str("downloadDirectory");
        if dir.is_empty() {
            self.data.join("downloads")
        } else {
            PathBuf::from(dir)
        }
    }
    pub fn filter(&self) -> Arc<ContentFilter> {
        self.filter.borrow().clone()
    }
    pub fn filter_revision(&self) -> Rc<str> {
        self.filter_revision.borrow().clone()
    }
    pub fn set_pref_in_memory(&self, key: &str, value: Value) {
        let mut prefs = self.preferences.borrow_mut();
        if !prefs.is_object() {
            *prefs = serde_json::json!({});
        }
        prefs[key] = value;
    }
    pub fn apply_preferences(&self, updates: Vec<(String, Value)>) {
        let update_windows = updates
            .iter()
            .any(|(k, _)| matches!(k.as_str(), "appLock" | "secureScreen" | "incognito"));
        {
            let mut prefs = self.preferences.borrow_mut();
            if !prefs.is_object() {
                *prefs = serde_json::json!({});
            }
            let mut dirty = false;
            for (k, v) in updates {
                if k == "incognito" && (prefs[&k] == true) != (v == true) {
                    self.playback_writes
                        .replace(park_ffi::Request::new())
                        .cancel();
                    self.store.detach_saved_chats();
                }
                dirty |= FILTER_KEYS.contains(&k.as_str()) && prefs[&k] != v;
                prefs[k] = v;
            }
            if dirty {
                if let Ok((next, revision)) = build_filter(&prefs) {
                    *self.filter.borrow_mut() = next;
                    *self.filter_revision.borrow_mut() = revision;
                }
            }
        }
        if update_windows {
            let callbacks: Vec<_> = self
                .media_privacy
                .borrow()
                .iter()
                .filter_map(|f| f.upgrade())
                .collect();
            for refresh in callbacks {
                refresh();
            }
        }
        self.service
            .set_site_dns_fallback(self.pref_bool("siteDnsFallback"));
        let mode = self.pref_i64("themeMode").unwrap_or(0);
        crate::ui::theme::apply(mode);
    }
}

struct Scripts(PathBuf);

impl BundledScripts for Scripts {
    fn asset(&self, name: String) -> Option<Vec<u8>> {
        let path = Path::new(&name);
        if !matches!(
            path.components().collect::<Vec<_>>().as_slice(),
            [Component::Normal(_)]
        ) || path.extension()? != "js"
        {
            return None;
        }
        fs::read(self.0.join(path)).ok()
    }
}

fn read_preferences(data: &Path) -> Result<Value, ()> {
    match fs::read(data.join("park/settings.json")) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|_| ()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(serde_json::json!({})),
        Err(_) => Err(()),
    }
}

pub(crate) fn assets() -> Result<PathBuf, ()> {
    let exe = std::env::current_exe().map_err(|_| ())?;
    let prefix = exe.parent().and_then(Path::parent).ok_or(())?;
    Ok(prefix.join("share/hentai-park"))
}

fn catalog(prefs: &Value) -> Arc<CopyCatalog> {
    let system = glib::language_names();
    let language = prefs["language"]
        .as_str()
        .filter(|v| !v.is_empty())
        .or_else(|| system.first().map(|s| s.split('.').next().unwrap_or("en")))
        .unwrap_or("en");
    CopyCatalog::new(language.into(), None).expect("built-in languages")
}

// Keep the device key outside the library and backup directories. Publish it atomically.
fn install_device_key() -> io::Result<()> {
    use std::io::{Read, Write};
    use std::os::unix::fs::PermissionsExt;
    let dir = glib::user_config_dir().join("hentai-park");
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&dir)?;
    let path = dir.join("device.key");
    if !path.try_exists()? {
        let mut key = [0u8; 32];
        fs::File::open("/dev/urandom")?.read_exact(&mut key)?;
        let mut temp = tempfile::NamedTempFile::new_in(&dir)?;
        temp.write_all(&key)?;
        temp.as_file().sync_all()?;
        if let Err(error) = temp.persist_noclobber(&path) {
            if error.error.kind() != io::ErrorKind::AlreadyExists {
                return Err(error.error);
            }
        }
        fs::File::open(&dir)?.sync_all()?;
    }
    let info = fs::symlink_metadata(&path)?;
    if !info.is_file() || info.len() != 32 || info.permissions().mode() & 0o077 != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    park_ffi::set_private_storage_key(fs::read(path)?)
        .map_err(|_| io::ErrorKind::InvalidData.into())
}

async fn initialize() -> Result<App, &'static str> {
    const DATA: &str = "无法打开本地数据。请检查磁盘空间和数据目录的读写权限，再重试。";
    const COMPONENTS: &str = "无法加载应用组件。请检查安装文件是否完整，修复安装后重试。";
    let data = glib::user_data_dir().join("hentai-park");
    let cache = glib::user_cache_dir().join("hentai-park");
    let root = data.clone();
    let tmp = cache.clone();
    gio::spawn_blocking(move || {
        install_device_key()?;
        std::sync::LazyLock::force(&ACTIVE_PROXY);
        for dir in [root, tmp] {
            fs::DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(dir)?;
        }
        io::Result::Ok(())
    })
    .await
    .map_err(|_| DATA)?
    .map_err(|_| DATA)?;
    // Recover any interrupted database and cookie transaction before consuming preferences.
    let recovery = Host::new(data.clone(), cache.clone(), false);
    let support = data.clone();
    let (store, preferences, geometry) = gio::spawn_blocking(move || {
        crate::diagnostics::initialize(&support);
        let store = ProgressStore::open_library_with_browser(
            support.to_str().ok_or(())?.into(),
            Box::new(recovery),
        )
        .map_err(|_| ())?;
        let geometry = fs::read(glib::user_config_dir().join("hentai-park/window.json"))
            .ok()
            .and_then(|v| serde_json::from_slice(&v).ok())
            .unwrap_or(Value::Null);
        Ok((store, read_preferences(&support)?, geometry))
    })
    .await
    .map_err(|_| DATA)?
    .map_err(|_: ()| DATA)?;
    let browser = Host::new(
        data.clone(),
        cache.clone(),
        preferences["incognito"] == true,
    );
    let bridge = browser.clone();
    let root = data.clone();
    let tmp = cache.clone();
    let (service, polyfills) = gio::spawn_blocking(move || {
        let assets = assets()?;
        let sources = assets.join("sources");
        let script =
            fs::read_to_string(assets.join("runtime/park_polyfills.js")).map_err(|_| ())?;
        let index = fs::read_to_string(sources.join("index.json")).map_err(|_| ())?;
        let service = SourceService::new_with_browser(
            root.to_str().ok_or(())?.into(),
            tmp.to_str().ok_or(())?.into(),
            script.clone(),
            Box::new(SystemProxy),
            Vec::new(),
            Box::new(bridge),
        )
        .map_err(|_| ())?;
        service
            .set_app_version(env!("CARGO_PKG_VERSION").to_owned())
            .map_err(|_| ())?;
        service
            .load_bundled_plugins(index, Box::new(Scripts(sources)), Request::new())
            .map_err(|_| ())?;
        Ok((service, script))
    })
    .await
    .map_err(|_| COMPONENTS)?
    .map_err(|_: ()| COMPONENTS)?;
    park_ffi::configure_site_doh(saved_doh());
    service.set_site_dns_fallback(preferences["siteDnsFallback"] == true);
    let (filter, filter_revision) = build_filter(&preferences).map_err(|_| DATA)?;
    let copy = catalog(&preferences);
    let exclusions = Rc::new(RefCell::new(
        preferences["aggregateExcluded"]
            .as_array()
            .cloned()
            .unwrap_or_default(),
    ));
    Ok(App {
        service,
        store,
        browser,
        data,
        cache,
        filter: RefCell::new(filter),
        filter_revision: RefCell::new(filter_revision),
        preferences: RefCell::new(preferences),
        media_privacy: RefCell::default(),
        playback_writes: RefCell::new(park_ffi::Request::new()),
        exclusions,
        geometry,
        polyfills,
        copy,
    })
}

pub fn save_window(window: &gtk::ApplicationWindow) {
    let (width, height) = window.default_size();
    let value =
        serde_json::json!({"width":width,"height":height,"maximized":window.is_maximized()});
    let hold = window.application().map(|app| app.hold());
    glib::spawn_future_local(async move {
        let _guard = hold;
        let _ = gio::spawn_blocking(move || -> io::Result<()> {
            let folder = glib::user_config_dir().join("hentai-park");
            fs::DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(&folder)?;
            let mut file = tempfile::NamedTempFile::new_in(&folder)?;
            serde_json::to_writer(&mut file, &value)?;
            file.persist(folder.join("window.json"))?;
            Ok(())
        })
        .await;
    });
}

pub fn backup_if_due(app: &Rc<App>) {
    let store = app.store.clone();
    let path = app.data.join("backups");
    let data = app.data.clone();
    let app = app.clone();
    let guard = gio::Application::default().map(|application| application.hold());
    glib::spawn_future_local(async move {
        let _guard = guard;
        let timestamp = gio::spawn_blocking(move || {
            let stamp = glib::DateTime::now_local()
                .and_then(|d| d.format("%Y%m%d_%H%M%S"))
                .ok()?;
            store
                .automatic_backup_if_due(path.to_str()?.into(), stamp.into(), Request::new())
                .ok()??;
            read_preferences(&data).ok()?["lastAutoBackup"].as_i64()
        })
        .await;
        if let Ok(Some(time)) = timestamp {
            app.set_pref_in_memory("lastAutoBackup", time.into());
        }
    });
}

fn enter(application: &gtk::Application, window: &gtk::ApplicationWindow, state: Rc<App>) {
    // The POSIX C locale is not a valid BCP 47 tag for a web application's Intl APIs.
    if let Some(context) = webkit6::WebContext::default() {
        context.set_preferred_languages(&[state.locale().as_str()]);
    }
    ui::theme::install(state.pref_i64("themeMode").unwrap_or(0));
    if state.copy.locale() == "ar" {
        gtk::Widget::set_default_direction(gtk::TextDirection::Rtl);
    }
    media::start_queue(&state);
    ui::open(application, state);
    window.close();
}

pub(crate) fn category_name(id: &str) -> &str {
    match id {
        "feed" => "吃瓜",
        "gallery" => "三次元美图",
        "illustration" => "二次元美图",
        "doujin" => "本子",
        "anime" => "里番",
        "jav" => "JAV",
        "adult" => "成人视频",
        "shortvideo" => "短视频",
        "aiDrama" => "AI短剧",
        "recording" => "录播",
        "live" => "直播",
        "asmr" => "音声",
        "novel" => "小说",
        "tavern" => "酒馆",
        "onlineGame" => "在线游戏",
        "game" => "游戏资源",
        "other" => "创作社区",
        _ => id,
    }
}

mod onboarding;

pub fn run() -> glib::ExitCode {
    if std::env::args_os().nth(1).as_deref() == Some(std::ffi::OsStr::new("--version")) {
        println!("HentaiPark {}", env!("CARGO_PKG_VERSION"));
        return glib::ExitCode::SUCCESS;
    }
    let application = gtk::Application::builder()
        .application_id("io.github.twobirdsfly.HentaiPark")
        .build();
    application.connect_shutdown(|_| media::stop_queue());
    application.connect_activate(|application| {
        if let Some(window) = application.active_window() {
            window.present();
            return;
        }
        let window = gtk::ApplicationWindow::builder()
            .application(application)
            .title("HentaiPark")
            .default_width(650)
            .default_height(450)
            .build();
        window.set_titlebar(Some(&gtk::HeaderBar::new()));
        window.set_icon_name(Some("io.github.twobirdsfly.HentaiPark"));
        let spinner = gtk::Spinner::new();
        spinner.set_halign(gtk::Align::Center);
        spinner.set_valign(gtk::Align::Center);
        spinner.start();
        window.set_child(Some(&spinner));
        window.present();
        let app = application.clone();
        glib::spawn_future_local(async move {
            let result = initialize().await;
            if !window.is_visible() {
                return;
            }
            match result.map(Rc::new) {
                Ok(state) if state.pref_bool("adultConfirmed") => enter(&app, &window, state),
                Ok(state) => onboarding::show(app, window, state),
                Err(reason) => {
                    let copy = catalog(&Value::Null);
                    let panel = gtk::Box::new(gtk::Orientation::Vertical, 16);
                    panel.set_valign(gtk::Align::Center);
                    panel.set_halign(gtk::Align::Center);
                    let label = copy.text("启动失败".into(), Default::default());
                    panel.append(&gtk::Label::new(Some(&label)));
                    let help = gtk::Label::new(Some(&copy.text(reason.into(), Default::default())));
                    help.set_wrap(true);
                    help.set_max_width_chars(48);
                    help.set_justify(gtk::Justification::Center);
                    panel.append(&help);
                    let retry =
                        gtk::Button::with_label(&copy.text("重试".into(), Default::default()));
                    let weak = window.downgrade();
                    retry.connect_clicked(move |button| {
                        button.set_sensitive(false);
                        if let Some(window) = weak.upgrade() {
                            let _hold = app.hold();
                            window.close();
                            app.activate();
                        }
                    });
                    let exit =
                        gtk::Button::with_label(&copy.text("退出".into(), Default::default()));
                    let weak = window.downgrade();
                    exit.connect_clicked(move |_| {
                        if let Some(window) = weak.upgrade() {
                            window.close();
                        }
                    });
                    let actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
                    actions.set_halign(gtk::Align::Center);
                    actions.append(&exit);
                    actions.append(&retry);
                    panel.append(&actions);
                    window.set_child(Some(&panel));
                }
            }
        });
    });
    let result = application.run();
    crate::diagnostics::shutdown();
    result
}

// Keep the route fixed for the lifetime of WebKit sessions and the native pool.
pub(crate) static ACTIVE_PROXY: std::sync::LazyLock<Option<String>> =
    std::sync::LazyLock::new(|| parse_proxy(&saved_proxy()).ok().flatten());

fn proxy_path() -> PathBuf {
    glib::user_config_dir().join("hentai-park/site-proxy")
}

pub(crate) fn saved_proxy() -> String {
    fs::read_to_string(proxy_path()).unwrap_or_default()
}

pub(crate) fn parse_proxy(raw: &str) -> Result<Option<String>, ()> {
    if raw.is_empty() {
        return Ok(None);
    }
    let full = if raw.contains("://") {
        raw.to_owned()
    } else {
        format!("http://{raw}")
    };
    let (_, authority) = full.split_once("://").ok_or(())?;
    let authority = authority.strip_suffix('/').unwrap_or(authority);
    let (host, port) = authority.rsplit_once(':').ok_or(())?;
    if host.is_empty()
        || host.contains(['/', '\\', '@', '?', '#', '%'])
        || raw.chars().any(|c| c.is_control() || c.is_whitespace())
        || !port.bytes().all(|b| b.is_ascii_digit())
        || port.parse::<u16>().unwrap_or_default() == 0
    {
        return Err(());
    }
    let url = url::Url::parse(&full).map_err(|_| ())?;
    if !matches!(url.scheme(), "http" | "https") || !url.has_host() {
        return Err(());
    }
    Ok(Some(full))
}

pub(crate) fn save_proxy(value: &str) -> io::Result<()> {
    save_route(proxy_path(), value)
}

pub(crate) fn saved_doh() -> String {
    fs::read_to_string(proxy_path().with_file_name("site-doh")).unwrap_or_default()
}
pub(crate) fn save_doh(value: &str) -> io::Result<()> {
    save_route(proxy_path().with_file_name("site-doh"), value)
}

fn save_route(path: PathBuf, value: &str) -> io::Result<()> {
    let folder = path.parent().unwrap();
    fs::create_dir_all(folder)?;
    let mut file = tempfile::NamedTempFile::new_in(folder)?;
    file.write_all(value.as_bytes())?;
    file.persist(path)?;
    Ok(())
}

// Caller holds the recovery gate. Write the preference snapshot last and restore
// previous per-device values on failure, including the exact previous PIN digest.
pub(crate) fn save_settings_bundle(
    root: &Path,
    prefs: Vec<(String, Value)>,
    locked: bool,
    pin: &str,
    endpoint: &str,
    proxy: Option<&str>,
) -> Result<(), &'static str> {
    use std::os::unix::fs::MetadataExt;
    const FAILURE: &str = "保存失败，仍使用原来的设置。请重试。";
    const UNCERTAIN: &str = "无法确认所有设置是否已还原。请重启应用并核对设置。";
    if locked && pin.is_empty() && !has_lock_pin() {
        return Err("应用锁需要设置 PIN");
    }
    // The store publishes settings by rename. If syncing the directory then
    // fails, a write error alone cannot tell us which version is on disk.
    let identity = |path: &Path| -> Result<_, &'static str> {
        match fs::symlink_metadata(path) {
            Ok(m) if m.is_file() => Ok(Some((m.dev(), m.ino()))),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            _ => Err(FAILURE),
        }
    };
    let primary = root.join("settings.json");
    let before = identity(&primary)?;
    let change_doh = endpoint != saved_doh();
    let change_pin = !locked || !pin.is_empty();
    let mut saved = Vec::new();
    // Capture every affected file before the first write, without following
    // symlinks or rewriting a file whose atomic replacement itself failed.
    for (path, change) in [
        (proxy_path().with_file_name("site-doh"), change_doh),
        (proxy_path(), proxy.is_some()),
        (lock_pin_path(), change_pin),
    ] {
        if !change { continue; }
        let old = identity(&path)?.map(|_| fs::read_to_string(&path))
            .transpose().map_err(|_| FAILURE)?;
        saved.push((path, old));
    }
    let mut applied = 0;
    let result = (|| {
        if change_doh {
            save_doh(endpoint).map_err(|_| FAILURE)?;
            applied += 1;
        }
        if let Some(address) = proxy {
            save_proxy(address).map_err(|_| FAILURE)?;
            applied += 1;
        }
        if change_pin {
            if locked { save_lock_pin(pin) } else { clear_lock_pin() }.map_err(|_| FAILURE)?;
            applied += 1;
        }
        park_storage::backup::set_preferences(root, prefs).map_err(|_| FAILURE)
    })();
    if result.is_err() {
        let mut incomplete = identity(&primary) != Ok(before);
        for (path, old) in saved.into_iter().take(applied).rev() {
            let restore = match old {
                Some(value) => save_route(path, &value),
                None => match fs::remove_file(path) {
                    Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
                    other => other,
                },
            };
            incomplete |= restore.is_err();
        }
        if incomplete { return Err(UNCERTAIN); }
    }
    result
}

struct SystemProxy;

impl park_ffi::SystemProxyResolver for SystemProxy {
    fn resolve(&self, origin: String) -> Option<String> {
        use gtk::gio::prelude::ProxyResolverExt;
        if let Some(proxy) = ACTIVE_PROXY.as_ref() {
            return Some(proxy.clone());
        }
        // Use the same desktop resolver (including bypass rules) as WebKitGTK.
        let routes = gio::ProxyResolver::default()
            .lookup(&origin, None::<&gio::Cancellable>)
            .ok()?;
        match routes.first()?.as_str() {
            "direct://" => Some(String::new()),
            address => Some(address.to_owned()),
        }
    }
}
