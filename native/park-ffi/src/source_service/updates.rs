use super::*;
use park_domain::updates::Release;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{Read, Seek, Write},
    path::Path,
    time::Instant,
};

const LATEST: &str = "https://api.github.com/repos/twobirdsfly/Hentai-Park/releases/latest";
const RELEASES: &str = "https://api.github.com/repos/twobirdsfly/Hentai-Park/releases?per_page=100";
#[derive(Object)]
pub struct AppRelease {
    release: Release,
    latest: Option<Release>,
    host: Arc<RouteHost>,
}
#[uniffi::export(callback_interface)]
pub trait UpdateProgress: Send + Sync {
    fn received(&self, bytes: u64, total: u64);
}
fn request(url: Url, redirect: bool) -> park_net::Request {
    let mut req = park_net::Request {
        url,
        method: "GET".parse().unwrap(),
        headers: Default::default(),
        body: None,
        connect_address: None,
        follow_redirects: redirect,
    };
    req.headers
        .insert("user-agent", "HentaiPark".parse().unwrap());
    req
}
fn net(error: park_net::Error) -> SourceFailure {
    if error == park_net::Error::Cancelled {
        SourceFailure::Cancelled
    } else {
        SourceFailure::Unavailable
    }
}
#[uniffi::export]
impl SourceService {
    pub fn check_app_release(
        &self,
        current: String,
        manual: bool,
        call: Arc<Request>,
    ) -> Result<Option<Arc<AppRelease>>> {
        let session = self
            .routes
            .sessions
            .partition("_updates", Purpose::Repository)
            .map_err(net)?;
        let fetch = |url: &str| -> Result<Value> {
            let mut req = request(
                Url::parse(url).map_err(|_| SourceFailure::Unsupported)?,
                false,
            );
            req.headers
                .insert("accept", "application/vnd.github+json".parse().unwrap());
            let response = self
                .routes
                .runtime
                .block_on(self.routes.transport.execute(
                    &session,
                    &["api.github.com".into()],
                    req,
                    8 * 1024 * 1024,
                    Duration::from_secs(15),
                    &call.cancelled,
                ))
                .map_err(net)?;
            if response.status.as_u16() == 404 {
                return Ok(Value::Null);
            }
            if response.status.as_u16() != 200 {
                return Err(SourceFailure::Unavailable);
            }
            serde_json::from_slice(&response.body).map_err(|_| SourceFailure::Unsupported)
        };
        let latest_doc = fetch(LATEST)?;
        if !manual {
            let Some(release) =
                Release::parse(&latest_doc, &current).map_err(|_| SourceFailure::Unsupported)?
            else {
                return Ok(None);
            };
            return Ok(Some(Arc::new(AppRelease {
                release,
                latest: None,
                host: self.routes.clone(),
            })));
        }
        let releases_doc = fetch(RELEASES)?;
        let latest =
            Release::parse_any(&latest_doc, &current).map_err(|_| SourceFailure::Unsupported)?;
        let mut highest = None;
        let rows = releases_doc.as_array().ok_or(SourceFailure::Unsupported)?;
        for row in rows {
            if let Some(candidate) =
                Release::parse_any(row, &current).map_err(|_| SourceFailure::Unsupported)?
            {
                if highest
                    .as_ref()
                    .is_none_or(|old: &Release| candidate.compare_version(old).is_gt())
                {
                    highest = Some(candidate);
                }
            }
        }
        let current_version = current.split('+').next().unwrap_or(&current);
        // Android pre-release builds carry a build suffix (for example
        // `0.17.3+94`) even when the Git tag itself is stable.
        let current_pre = current_version.contains('-') || current.contains('+');
        let is_candidate = |candidate: &Release| {
            candidate.version != current_version && (!candidate.downgrade || current_pre)
        };
        let highest = highest.filter(is_candidate);
        let latest = latest.filter(is_candidate);
        let Some(primary) = [highest, latest.clone()]
            .into_iter()
            .flatten()
            .max_by(|a, b| a.compare_version(b))
        else {
            return Ok(None);
        };
        let alternate = latest.filter(|candidate| candidate.version != primary.version);
        Ok(Some(Arc::new(AppRelease {
            release: primary,
            latest: alternate,
            host: self.routes.clone(),
        })))
    }
}

// 同一时间只有一个下载者操作更新缓存，取消等待时不碰已有文件。
static PACKAGE_DOWNLOAD: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

fn prune_stale_updates(directory: &Path, keep: &str) {
    let Ok(entries) = fs::read_dir(directory) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if name == keep {
            continue;
        }
        // tempfile 生成的旧安装包和本应用按摘要保存的分片。不要递归清理目录。
        let Some(id) = name.strip_prefix("update-") else {
            continue;
        };
        let package = [".apk", ".ipa", ".deb", ".zip", ".exe", ".pkg"]
            .iter()
            .any(|suffix| {
                id.strip_suffix(suffix)
                    .is_some_and(|s| s.len() == 6 && s.bytes().all(|b| b.is_ascii_alphanumeric()))
            });
        let part = id
            .strip_suffix(".part")
            .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()));
        if !(package || part) {
            continue;
        }
        let Ok(meta) = entry.metadata() else { continue };
        if meta.is_file()
            && meta
                .modified()
                .ok()
                .and_then(|t| t.elapsed().ok())
                .is_some_and(|age| age >= Duration::from_secs(7 * 24 * 3600))
        {
            let _ = fs::remove_file(entry.path());
        }
    }
}

fn download_error(error: park_net::Error) -> SourceFailure {
    use park_net::Error;
    match error {
        Error::Network => SourceFailure::Network,
        Error::Connection => SourceFailure::Connection,
        Error::Timeout => SourceFailure::Timeout,
        Error::Dns => SourceFailure::Dns,
        Error::FirewallBlocked => SourceFailure::FirewallBlocked,
        Error::Cancelled => SourceFailure::Cancelled,
        Error::Storage => SourceFailure::Storage,
        _ => SourceFailure::AccessDenied,
    }
}

fn check_cancelled(call: &Request) -> Result<()> {
    if call.cancelled.is_cancelled() {
        Err(SourceFailure::Cancelled)
    } else {
        Ok(())
    }
}

fn valid_length(headers: &http::HeaderMap, expected: u64) -> bool {
    headers
        .get_all(http::header::CONTENT_LENGTH)
        .iter()
        .all(|v| v.to_str().ok().and_then(|s| s.parse::<u64>().ok()) == Some(expected))
}

fn valid_range(headers: &http::HeaderMap, offset: u64, size: u64) -> bool {
    let mut values = headers.get_all(http::header::CONTENT_RANGE).iter();
    let Some(value) = values.next().and_then(|v| v.to_str().ok()) else {
        return false;
    };
    values.next().is_none()
        && offset > 0
        && offset < size
        && value.eq_ignore_ascii_case(&format!("bytes {offset}-{}/{size}", size - 1))
        && valid_length(headers, size - offset)
}

struct PackageDownload<'a> {
    file: fs::File,
    written: u64,
    size: u64,
    progress: &'a dyn UpdateProgress,
    reported: Instant,
}

impl PackageDownload<'_> {
    fn reset(&mut self) -> Result<()> {
        self.file.set_len(0).map_err(|_| SourceFailure::Storage)?;
        self.file.rewind().map_err(|_| SourceFailure::Storage)?;
        self.written = 0;
        self.progress.received(0, self.size);
        Ok(())
    }

    async fn transfer(
        &mut self,
        host: &RouteHost,
        session: &park_net::Session,
        url: Url,
        call: &Request,
    ) -> Result<()> {
        let domains = [
            "github.com".into(),
            "release-assets.githubusercontent.com".into(),
            "objects.githubusercontent.com".into(),
        ];
        let mut retries = 0;
        let mut restarted = false;
        while self.written < self.size {
            check_cancelled(call)?;
            let mut req = request(url.clone(), true);
            let offset = self.written;
            if offset > 0 {
                req.headers.insert(
                    http::header::RANGE,
                    http::HeaderValue::from_str(&format!("bytes={offset}-"))
                        .map_err(|_| SourceFailure::Unsupported)?,
                );
            }
            let response = host
                .transport
                .open(
                    session,
                    &domains,
                    req,
                    Duration::from_secs(1800),
                    &call.cancelled,
                )
                .await;
            let result = match response {
                Err(e) => Err(download_error(e)),
                Ok(response) => match response.status.as_u16() {
                    200 => {
                        if !valid_length(&response.headers, self.size) {
                            return Err(SourceFailure::Unsupported);
                        }
                        if offset != 0 {
                            self.reset()?;
                        }
                        self.receive(response).await
                    }
                    206 if valid_range(&response.headers, offset, self.size) => {
                        self.receive(response).await
                    }
                    // 续传范围失效时只允许一次无 Range 的请求，避免反复请求同一错误范围。
                    206 | 416 if offset > 0 && !restarted => {
                        restarted = true;
                        self.reset()?;
                        continue;
                    }
                    206 | 416 => return Err(SourceFailure::Unsupported),
                    408 | 500 | 502 | 503 | 504 => Err(SourceFailure::Unavailable),
                    _ => return Err(SourceFailure::Unavailable),
                },
            };
            match result {
                Ok(()) => break,
                Err(
                    SourceFailure::Network
                    | SourceFailure::Connection
                    | SourceFailure::Timeout
                    | SourceFailure::Unavailable,
                ) if retries < 2 => {
                    if self.written == self.size {
                        break;
                    }
                    let delay = Duration::from_secs(2 << retries);
                    retries += 1;
                    tokio::select! {
                        _ = call.cancelled.cancelled() => return Err(SourceFailure::Cancelled),
                        _ = tokio::time::sleep(delay) => (),
                    }
                }
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }

    async fn receive(&mut self, mut response: park_net::WireResponse) -> Result<()> {
        while let Some(chunk) = response.next_chunk().await.map_err(download_error)? {
            if chunk.len() as u64 > self.size - self.written {
                return Err(SourceFailure::Unsupported);
            }
            self.file
                .write_all(&chunk)
                .map_err(|_| SourceFailure::Storage)?;
            self.written += chunk.len() as u64;
            if self.reported.elapsed() >= Duration::from_millis(180) || self.written == self.size {
                self.progress.received(self.written, self.size);
                self.reported = Instant::now();
            }
        }
        if self.written < self.size {
            return Err(SourceFailure::Network);
        }
        Ok(())
    }

    // 最终从磁盘校验完整文件，包含之前中断的部分和本次所有重试写入的字节。
    fn verify(&mut self, sha256: &str, call: &Request) -> Result<()> {
        self.file.rewind().map_err(|_| SourceFailure::Storage)?;
        let mut digest = Sha256::new();
        let mut buffer = vec![0; 128 * 1024];
        let mut total = 0;
        loop {
            check_cancelled(call)?;
            let n = self
                .file
                .read(&mut buffer)
                .map_err(|_| SourceFailure::Storage)?;
            if n == 0 {
                break;
            }
            total += n as u64;
            if total > self.size {
                return Err(SourceFailure::Unsupported);
            }
            digest.update(&buffer[..n]);
        }
        if total != self.size || format!("{:x}", digest.finalize()) != sha256 {
            return Err(SourceFailure::Unsupported);
        }
        self.file.sync_all().map_err(|_| SourceFailure::Storage)
    }
}

#[uniffi::export]
impl AppRelease {
    pub fn description(&self, chinese: bool, abis: Vec<String>) -> String {
        let release = &self.release;
        let describe = |release: &Release| {
            json!({"version":release.version,"url":release.url,
            "notes":release.localized_notes(chinese),"downgrade":release.downgrade,
            "prerelease":release.prerelease,"size":release.apk(&abis).map(|a|a.size)})
        };
        json!({"version":release.version,"url":release.url,"notes":release.localized_notes(chinese),"downgrade":release.downgrade,
            "prerelease":release.prerelease,"size":release.apk(&abis).map(|a|a.size),
            "latest":self.latest.as_ref().map(describe)}).to_string()
    }
    pub fn latest(&self) -> Option<Arc<AppRelease>> {
        self.latest.clone().map(|release| {
            Arc::new(AppRelease {
                release,
                latest: Some(self.release.clone()),
                host: self.host.clone(),
            })
        })
    }
    pub fn prepare_apk(
        &self,
        abis: Vec<String>,
        progress: Box<dyn UpdateProgress>,
        call: Arc<Request>,
    ) -> Result<String> {
        let apk = self.release.apk(&abis).ok_or(SourceFailure::Unsupported)?;
        self.download_package(apk, ".apk", progress, call)
    }

    pub fn package_name(&self, platform: String) -> Option<String> {
        self.release.package(&platform).map(|a| a.name.clone())
    }

    pub fn prepare_package(
        &self,
        platform: String,
        progress: Box<dyn UpdateProgress>,
        call: Arc<Request>,
    ) -> Result<String> {
        let asset = self
            .release
            .package(&platform)
            .ok_or(SourceFailure::Unsupported)?;
        let suffix = match platform.as_str() {
            "ios" => ".ipa",
            "macos" => ".zip",
            "macos-installer" => ".pkg",
            "linux-amd64" => ".deb",
            "windows-arm64-setup" | "windows-x64-setup" => ".exe",
            "windows-arm64-portable" | "windows-x64-portable" => ".zip",
            _ => return Err(SourceFailure::Unsupported),
        };
        self.download_package(asset, suffix, progress, call)
    }
}

impl AppRelease {
    fn download_package(
        &self,
        asset: &park_domain::updates::ReleaseAsset,
        suffix: &str,
        progress: Box<dyn UpdateProgress>,
        call: Arc<Request>,
    ) -> Result<String> {
        let session = self
            .host
            .sessions
            .partition("_updates", Purpose::Repository)
            .map_err(net)?;
        let directory = self.host.cache.join("app_updates");
        match fs::symlink_metadata(&directory) {
            Ok(m) if m.is_dir() => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                fs::create_dir_all(&directory).map_err(|_| SourceFailure::Storage)?;
            }
            _ => return Err(SourceFailure::Storage),
        }
        let _guard = self.host.runtime.block_on(async {
            tokio::select! {
                _ = call.cancelled.cancelled() => Err(SourceFailure::Cancelled),
                guard = PACKAGE_DOWNLOAD.lock() => Ok(guard),
            }
        })?;
        check_cancelled(&call)?;
        let name = format!("update-{}.part", asset.sha256);
        prune_stale_updates(&directory, &name);
        let path = directory.join(name);
        let mut options = fs::OpenOptions::new();
        options.read(true).write(true);
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.is_file() => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                options.create_new(true);
            }
            _ => return Err(SourceFailure::Storage),
        }
        let mut file = options.open(&path).map_err(|_| SourceFailure::Storage)?;
        let written = file
            .seek(std::io::SeekFrom::End(0))
            .map_err(|_| SourceFailure::Storage)?;
        let mut download = PackageDownload {
            file,
            written,
            size: asset.size,
            progress: progress.as_ref(),
            reported: Instant::now(),
        };
        if written > asset.size {
            download.reset()?;
        } else {
            progress.received(written, asset.size);
        }
        let url = Url::parse(&asset.url).map_err(|_| SourceFailure::Unsupported)?;
        let result = self
            .host
            .runtime
            .block_on(download.transfer(&self.host, &session, url, &call))
            .and_then(|()| download.verify(&asset.sha256, &call));
        drop(download);
        if matches!(result, Err(SourceFailure::Unsupported)) {
            let _ = fs::remove_file(&path);
        }
        result?;
        check_cancelled(&call)?;
        // 安装器可能仍在读取上一次的文件，沿用原有的独立文件名。
        let target = tempfile::Builder::new()
            .prefix("update-")
            .suffix(suffix)
            .tempfile_in(&directory)
            .map_err(|_| SourceFailure::Storage)?
            .into_temp_path();
        fs::rename(&path, &target).map_err(|_| SourceFailure::Storage)?;
        target
            .keep()
            .map_err(|_| SourceFailure::Storage)?
            .into_os_string()
            .into_string()
            .map_err(|_| SourceFailure::Storage)
    }
}
