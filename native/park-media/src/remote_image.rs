use crate::{
    BrowserFetcher, Error, ImageAsset, ImageKey, ImagePool, ImageTicket, PageFile, Priority, Route,
    prepare,
};
use http::{HeaderMap, Method, header};
use park_net::{Request, Session, Transport};
use std::collections::HashSet;
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio_util::sync::CancellationToken;
use url::Url;

/// URL 和回退地址由原样插件在任务真正取得额度后解析。域权限来自已安装源的声明。
pub struct ResolvedImage {
    pub urls: Vec<Url>,
    pub headers: HeaderMap,
}
impl ResolvedImage {
    pub fn from_page(
        page: &serde_json::Value,
        headers: &[&serde_json::Value],
    ) -> Result<Self, Error> {
        let mut urls = vec![
            Url::parse(page["url"].as_str().ok_or(Error::Unavailable)?)
                .map_err(|_| Error::Unavailable)?,
        ];
        if let Some(fallbacks) = page["fallbacks"].as_array() {
            for value in fallbacks {
                urls.push(
                    Url::parse(value.as_str().ok_or(Error::Unavailable)?)
                        .map_err(|_| Error::Unavailable)?,
                );
            }
        }
        let mut result = HeaderMap::new();
        for map in headers.iter().filter_map(|v| v.as_object()) {
            for (name, value) in map {
                if let (Ok(name), Some(v)) = (header::HeaderName::try_from(name), value.as_str()) {
                    result.insert(name, v.parse().map_err(|_| Error::Unavailable)?);
                }
            }
        }
        Ok(Self {
            urls,
            headers: result,
        })
    }
}
enum ImageCipher {
    AesCbc { key: Vec<u8>, iv: Vec<u8> },
    AesCbcFile { padding: bool },
    AesEcb { key: Vec<u8>, padding: bool },
    Xor { key: Vec<u8>, bytes: Option<usize> },
    BaseEnvelope,
}
impl ImageCipher {
    fn parse(value: &serde_json::Value) -> Result<Option<Self>, Error> {
        if value.is_null() || value.as_object().is_some_and(|v| v.is_empty()) {
            return Ok(None);
        }
        let padding = match value.get("padding") {
            None => true,
            Some(v) if v == "pkcs7" => true,
            Some(v) if v == "none" => false,
            _ => return Err(Error::Unavailable),
        };
        match value["type"].as_str() {
            Some("aes-cbc") => {
                let key = value["key"].as_str().ok_or(Error::Unavailable)?.as_bytes();
                let iv = value["iv"].as_str().ok_or(Error::Unavailable)?.as_bytes();
                if !matches!(key.len(), 16 | 24 | 32) || iv.len() != 16 {
                    return Err(Error::Unavailable);
                }
                Ok(Some(Self::AesCbc {
                    key: key.to_vec(),
                    iv: iv.to_vec(),
                }))
            }
            Some("aes-cbc-file") => Ok(Some(Self::AesCbcFile { padding })),
            Some("aes-ecb") => {
                let key = value["key"].as_str().ok_or(Error::Unavailable)?.as_bytes();
                if !matches!(key.len(), 16 | 24 | 32) {
                    return Err(Error::Unavailable);
                }
                Ok(Some(Self::AesEcb {
                    key: key.to_vec(),
                    padding,
                }))
            }
            Some("xor") => {
                let key = value["key"].as_str().ok_or(Error::Unavailable)?.as_bytes();
                if key.is_empty() || key.len() > 256 {
                    return Err(Error::Unavailable);
                }
                let bytes = match value.get("bytes") {
                    None => None,
                    Some(item) => {
                        let count = item.as_u64().ok_or(Error::Unavailable)?;
                        if count == 0 || count > 20 * 1024 * 1024 {
                            return Err(Error::Unavailable);
                        }
                        Some(count as usize)
                    }
                };
                Ok(Some(Self::Xor {
                    key: key.to_vec(),
                    bytes,
                }))
            }
            Some("base-envelope") => Ok(Some(Self::BaseEnvelope)),
            _ => Err(Error::Unavailable),
        }
    }
    fn filename_md5(url: Option<&Url>) -> Result<Vec<u8>, Error> {
        use md5::{Digest as _, Md5};
        let url = url.ok_or(Error::InvalidImage)?;
        let name = url
            .path_segments()
            .and_then(|mut segments| segments.next_back())
            .unwrap_or("");
        let stem = name.split('.').next().unwrap_or(name);
        if stem.is_empty() {
            return Err(Error::InvalidImage);
        }
        Ok(Md5::digest(stem.as_bytes()).to_vec())
    }

    #[cfg(test)]
    fn decode(&self, bytes: &[u8]) -> Result<Vec<u8>, Error> {
        self.decode_with_url(bytes, None)
    }

    fn decode_with_url(&self, bytes: &[u8], url: Option<&Url>) -> Result<Vec<u8>, Error> {
        use base64::{
            Engine,
            engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
        };
        use cbc::cipher::{
            BlockDecrypt, BlockDecryptMut, KeyInit, KeyIvInit,
            block_padding::{NoPadding, Pkcs7},
        };
        use sha2::{Digest, Sha256};

        if bytes.is_empty() {
            return Err(Error::InvalidImage);
        }
        if image::guess_format(bytes).is_ok() {
            return Ok(bytes.to_vec());
        }
        match self {
            Self::AesCbc { key, iv } => {
                let mut buf = bytes.to_vec();
                macro_rules! decrypt {
                    ($aes:ty) => {
                        cbc::Decryptor::<$aes>::new_from_slices(key, iv)
                            .map_err(|_| Error::InvalidImage)?
                            .decrypt_padded_mut::<Pkcs7>(&mut buf)
                            .map_err(|_| Error::InvalidImage)
                    };
                }
                let plain_len = match key.len() {
                    16 => decrypt!(aes::Aes128)?.len(),
                    24 => decrypt!(aes::Aes192)?.len(),
                    32 => decrypt!(aes::Aes256)?.len(),
                    _ => return Err(Error::InvalidImage),
                };
                buf.truncate(plain_len);
                Ok(buf)
            }
            Self::AesCbcFile { padding } => {
                let key = Self::filename_md5(url)?;
                let mut buf = bytes.to_vec();
                macro_rules! decrypt {
                    ($padding:ty) => {
                        cbc::Decryptor::<aes::Aes128>::new_from_slices(&key, &key)
                            .map_err(|_| Error::InvalidImage)?
                            .decrypt_padded_mut::<$padding>(&mut buf)
                            .map_err(|_| Error::InvalidImage)
                    };
                }
                let plain_len = if *padding {
                    decrypt!(Pkcs7)?.len()
                } else {
                    decrypt!(NoPadding)?.len()
                };
                buf.truncate(plain_len);
                Ok(buf)
            }
            Self::AesEcb { key, padding } => {
                if bytes.len() % 16 != 0 {
                    return Err(Error::InvalidImage);
                }
                let mut buf = bytes.to_vec();
                macro_rules! decrypt {
                    ($aes:ty) => {{
                        let cipher = <$aes as KeyInit>::new_from_slice(key)
                            .map_err(|_| Error::InvalidImage)?;
                        for block in buf.chunks_exact_mut(16) {
                            cipher.decrypt_block(block.into());
                        }
                    }};
                }
                match key.len() {
                    16 => decrypt!(aes::Aes128),
                    24 => decrypt!(aes::Aes192),
                    32 => decrypt!(aes::Aes256),
                    _ => return Err(Error::InvalidImage),
                }
                if *padding {
                    let len = buf.len();
                    let pad = buf[len - 1] as usize;
                    if pad == 0 || pad > 16 || pad > len {
                        return Err(Error::InvalidImage);
                    }
                    if buf[len - pad..].iter().any(|&b| b as usize != pad) {
                        return Err(Error::InvalidImage);
                    }
                    buf.truncate(len - pad);
                }
                Ok(buf)
            }
            Self::Xor { key, bytes: limit } => {
                if let Some(limit) = limit {
                    let mut out = bytes.to_vec();
                    let length = (*limit).min(out.len());
                    for (index, item) in out[..length].iter_mut().enumerate() {
                        *item ^= key[index % key.len()];
                    }
                    return Ok(out);
                }
                let text = std::str::from_utf8(bytes).map_err(|_| Error::InvalidImage)?;
                let clean: String = text.chars().filter(|c| !c.is_ascii_whitespace()).collect();
                if clean.is_empty() {
                    return Err(Error::InvalidImage);
                }
                let mut out = STANDARD.decode(clean).map_err(|_| Error::InvalidImage)?;
                for (i, b) in out.iter_mut().enumerate() {
                    *b ^= key[i % key.len()];
                }
                Ok(out)
            }
            Self::BaseEnvelope => {
                let text = std::str::from_utf8(bytes)
                    .map_err(|_| Error::InvalidImage)?
                    .trim_ascii();
                let mut parts = text.split(':');
                let (Some("base"), Some(key_text), Some(_mime), Some(ct_text), None) = (
                    parts.next(),
                    parts.next(),
                    parts.next(),
                    parts.next(),
                    parts.next(),
                ) else {
                    return Err(Error::InvalidImage);
                };
                if key_text.is_empty() || ct_text.is_empty() {
                    return Err(Error::InvalidImage);
                }
                let digest = Sha256::digest(key_text.as_bytes());
                let mut out = URL_SAFE_NO_PAD
                    .decode(ct_text.trim_end_matches('='))
                    .map_err(|_| Error::InvalidImage)?;
                if out.is_empty() || !out.len().is_multiple_of(16) {
                    return Err(Error::InvalidImage);
                }
                let cipher =
                    aes::Aes256::new_from_slice(&digest).map_err(|_| Error::InvalidImage)?;
                for block in out.chunks_exact_mut(16) {
                    cipher.decrypt_block(block.into());
                }
                let len = out.len();
                let pad = out[len - 1] as usize;
                if pad == 0 || pad > 16 || pad > len {
                    return Err(Error::InvalidImage);
                }
                if out[len - pad..].iter().any(|&b| b as usize != pad) {
                    return Err(Error::InvalidImage);
                }
                out.truncate(len - pad);
                Ok(out)
            }
        }
    }
}
#[derive(Clone)]
struct ImageNetworkSpec {
    origin: Url,
    domains: Vec<String>,
    include_credentials: bool,
}

impl ImageNetworkSpec {
    fn parse(value: &serde_json::Value, site_domains: &[String]) -> Option<Self> {
        if value["mode"].as_str() != Some("browser") {
            return None;
        }
        let mut origin = Url::parse(value["origin"].as_str()?).ok()?;
        if !park_net::public_https(&origin)
            || origin.path() != "/"
            || origin.query().is_some()
            || origin.fragment().is_some()
        {
            return None;
        }
        origin.set_fragment(None);
        let mut domains = Vec::new();
        for item in value["domains"].as_array()? {
            let domain = item
                .as_str()?
                .trim()
                .trim_start_matches('.')
                .to_ascii_lowercase();
            let probe = Url::parse(&format!("https://{domain}/")).ok()?;
            if domain.is_empty()
                || domain.chars().any(|c| c.is_control() || c.is_whitespace())
                || park_net::is_public_suffix(&domain)
                || !park_net::public_https(&probe)
            {
                return None;
            }
            if !domains.contains(&domain) {
                domains.push(domain);
            }
        }
        if domains.is_empty() {
            return None;
        }
        let include_credentials = park_net::authorize(&origin, site_domains).is_ok();
        if !include_credentials && park_net::authorize(&origin, &domains).is_err() {
            return None;
        }
        Some(Self {
            origin,
            domains,
            include_credentials,
        })
    }
}

pub struct RemoteImages {
    pool: Arc<ImagePool>,
    transport: Arc<Transport>,
    session: Session,
    domains: Vec<String>,
    cache: PathBuf,
    source: String,
    generation: u64,
    cipher: Option<ImageCipher>,
    browser: Option<Arc<dyn BrowserFetcher>>,
    image_network: Option<ImageNetworkSpec>,
    browser_routes: Arc<Mutex<HashSet<(String, String)>>>,
}
impl RemoteImages {
    pub fn new(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
    ) -> Result<Arc<Self>, Error> {
        Self::new_with_user_agent(
            pool, transport, sessions, source, domains, cache, decryption, None,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new_with_user_agent(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
        user_agent: Option<&str>,
    ) -> Result<Arc<Self>, Error> {
        Self::new_with_browser(
            pool,
            transport,
            sessions,
            source,
            domains,
            cache,
            decryption,
            user_agent,
            None,
            &serde_json::Value::Null,
            Arc::new(Mutex::new(HashSet::new())),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new_with_browser(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
        user_agent: Option<&str>,
        browser: Option<Arc<dyn BrowserFetcher>>,
        image_network: &serde_json::Value,
        browser_routes: Arc<Mutex<HashSet<(String, String)>>>,
    ) -> Result<Arc<Self>, Error> {
        use std::sync::atomic::{AtomicU64, Ordering};
        static NEXT: AtomicU64 = AtomicU64::new(1);
        let mut session = sessions
            .partition(source, park_net::Purpose::ExternalImage)
            .map_err(|_| Error::Storage)?;
        if let Some(ua) = user_agent.map(str::trim).filter(|s| !s.is_empty()) {
            if let Ok(value) = http::HeaderValue::from_str(ua) {
                session = session.with_user_agent(value);
            }
        }
        Ok(Arc::new(Self {
            pool,
            transport,
            session,
            image_network: ImageNetworkSpec::parse(image_network, &domains),
            domains,
            cache,
            source: source.into(),
            generation: NEXT.fetch_add(1, Ordering::Relaxed),
            cipher: ImageCipher::parse(decryption)?,
            browser,
            browser_routes,
        }))
    }

    pub fn browser_session_for(&self, address: &str) -> Option<String> {
        self.browser.as_ref()?;
        let url = Url::parse(address).ok()?;
        let host = url.host_str()?;
        let remembered = self
            .browser_routes
            .lock()
            .is_ok_and(|routes| routes.contains(&(self.source.clone(), host.to_owned())));
        remembered.then(|| self.source.clone())
    }
    pub fn load(
        self: &Arc<Self>,
        identity: &str,
        strips: u32,
        crop: bool,
        route: Route,
        priority: Priority,
        resolve: impl Fn(u8, &CancellationToken) -> Result<ResolvedImage, Error> + Send + 'static,
    ) -> ImageTicket {
        self.schedule(identity, strips, crop, route, priority, None, resolve)
    }
    pub fn load_url(
        self: &Arc<Self>,
        address: &str,
        headers: serde_json::Value,
        entry: crate::image_disk::ImageCacheEntry,
    ) -> Result<ImageTicket, Error> {
        let url = Url::parse(address).map_err(|_| Error::Unavailable)?;
        if !park_net::public_image_https(&url) {
            return Err(Error::Unavailable);
        }
        let host = url.host_str().ok_or(Error::Unavailable)?.to_owned();
        let browser_session = self.browser_session_for(address);
        let asset = serde_json::json!({"url":address});
        Ok(self.schedule(
            address,
            0,
            false,
            Route {
                host,
                browser_session,
            },
            Priority::Visible,
            Some(entry),
            move |_, _| ResolvedImage::from_page(&asset, &[&headers]),
        ))
    }
    fn schedule(
        self: &Arc<Self>,
        identity: &str,
        strips: u32,
        crop: bool,
        route: Route,
        priority: Priority,
        disk: Option<crate::image_disk::ImageCacheEntry>,
        resolve: impl Fn(u8, &CancellationToken) -> Result<ResolvedImage, Error> + Send + 'static,
    ) -> ImageTicket {
        let loader = self.clone();
        let key = ImageKey {
            source: self.source.clone(),
            identity: format!("{}:{identity}", self.generation),
            strips,
            crop,
        };
        self.pool.request(key, route, priority, move |token| {
            if let Some(ref disk) = disk {
                if let Some(asset) = disk.read(&loader.cache, token)? {
                    return Ok(asset);
                }
            }
            let io = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .map_err(|_| Error::Unavailable)?;
            let mut last = Error::Unavailable;
            for retry in 0..3 {
                if token.is_cancelled() {
                    return Err(Error::Cancelled);
                }
                let resolved = match resolve(retry, token) {
                    Ok(v) => v,
                    Err(
                        e @ (Error::Cancelled
                        | Error::AccessDenied
                        | Error::ConfirmationRequired
                        | Error::FirewallBlocked
                        | Error::Limit
                        | Error::Storage),
                    ) => return Err(e),
                    Err(e) => {
                        last = e;
                        continue;
                    }
                };
                let mut headers = HeaderMap::new();
                for name in [
                    header::ACCEPT,
                    header::ACCEPT_LANGUAGE,
                    header::USER_AGENT,
                    header::REFERER,
                    header::ORIGIN,
                ] {
                    if let Some(value) = resolved.headers.get(&name) {
                        if name == header::REFERER || name == header::ORIGIN {
                            let url = value
                                .to_str()
                                .ok()
                                .and_then(|v| Url::parse(v).ok())
                                .ok_or(Error::Unavailable)?;
                            if url.scheme() != "https"
                                || url.port_or_known_default() != Some(443)
                                || !url.username().is_empty()
                                || url.password().is_some()
                                || url.fragment().is_some()
                                || (park_net::authorize(&url, &loader.domains).is_err()
                                    && !loader.image_network.as_ref().is_some_and(|spec| {
                                        park_net::authorize(&url, &spec.domains).is_ok()
                                    }))
                            {
                                return Err(Error::Unavailable);
                            }
                        }
                        headers.insert(name, value.clone());
                    }
                }
                for url in resolved.urls {
                    if !park_net::public_image_https(&url) {
                        last = Error::Unavailable;
                        continue;
                    }
                    let host = url.host_str().unwrap_or_default().to_owned();
                    let browser_spec = loader
                        .image_network
                        .as_ref()
                        .filter(|spec| park_net::authorize(&url, &spec.domains).is_ok());
                    let can_browser = loader.browser.is_some() && browser_spec.is_some();
                    let prefer_browser = can_browser
                        && loader.browser_routes.lock().is_ok_and(|routes| {
                            routes.contains(&(loader.source.clone(), host.clone()))
                        });
                    if !prefer_browser {
                        match Self::fetch_native(
                            &loader,
                            &io,
                            &url,
                            &headers,
                            strips,
                            crop,
                            disk.as_ref(),
                            token,
                        ) {
                            Ok(asset) => return Ok(asset),
                            Err(Error::Cancelled) => return Err(Error::Cancelled),
                            Err(Error::Storage) => return Err(Error::Storage),
                            Err(err) => last = err,
                        }
                    }
                    if let (Some(browser), Some(spec)) = (&loader.browser, browser_spec) {
                        if token.is_cancelled() {
                            return Err(Error::Cancelled);
                        }
                        match Self::fetch_browser(
                            &loader,
                            browser,
                            spec,
                            &url,
                            &headers,
                            strips,
                            crop,
                            disk.as_ref(),
                            token,
                        ) {
                            Ok(asset) => {
                                if let Ok(mut routes) = loader.browser_routes.lock() {
                                    routes.insert((loader.source.clone(), host));
                                }
                                return Ok(asset);
                            }
                            Err(Error::Cancelled) => return Err(Error::Cancelled),
                            Err(Error::Storage) => return Err(Error::Storage),
                            Err(err) => last = err,
                        }
                    }
                }
            }
            Err(last)
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn fetch_native(
        loader: &RemoteImages,
        io: &tokio::runtime::Runtime,
        url: &Url,
        headers: &HeaderMap,
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
    ) -> Result<ImageAsset, Error> {
        let req = Request {
            url: url.clone(),
            method: Method::GET,
            headers: headers.clone(),
            body: None,
            connect_address: None,
            follow_redirects: true,
        };
        let result = io.block_on(loader.transport.execute(
            &loader.session,
            &loader.domains,
            req,
            20 * 1024 * 1024,
            Duration::from_secs(30),
            token,
        ));
        let response = match result {
            Ok(r) if r.status.is_success() => r,
            Ok(r) if matches!(r.status.as_u16(), 401 | 403 | 404 | 410 | 509) => {
                return Err(Error::AccessDenied);
            }
            Ok(r) if r.status.as_u16() == 429 => return Err(Error::Limit),
            Err(park_net::Error::Cancelled) => return Err(Error::Cancelled),
            _ => return Err(Error::Unavailable),
        };
        Self::prepare_bytes(
            loader,
            response.body.as_ref(),
            strips,
            crop,
            disk,
            token,
            url,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn fetch_browser(
        loader: &RemoteImages,
        browser: &Arc<dyn BrowserFetcher>,
        spec: &ImageNetworkSpec,
        url: &Url,
        headers: &HeaderMap,
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
    ) -> Result<ImageAsset, Error> {
        let header_pairs: Vec<(String, String)> = headers
            .iter()
            .filter_map(|(k, v)| {
                v.to_str()
                    .ok()
                    .map(|s| (k.as_str().to_owned(), s.to_owned()))
            })
            .collect();
        let response = match browser.fetch_image(
            &loader.source,
            &spec.origin,
            &loader.domains,
            &spec.domains,
            url,
            &header_pairs,
            20 * 1024 * 1024,
            spec.include_credentials,
            token,
        ) {
            Ok(r) if (200..300).contains(&r.status) => r,
            Err(park_net::Error::Cancelled) => return Err(Error::Cancelled),
            _ => return Err(Error::Unavailable),
        };
        Self::prepare_bytes(loader, &response.body, strips, crop, disk, token, url)
    }

    fn prepare_bytes(
        loader: &RemoteImages,
        raw: &[u8],
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
        url: &Url,
    ) -> Result<ImageAsset, Error> {
        let mut file =
            tempfile::NamedTempFile::new_in(&loader.cache).map_err(|_| Error::Storage)?;
        let decrypted;
        let data = if let Some(cipher) = &loader.cipher {
            decrypted = cipher.decode_with_url(raw, Some(url))?;
            decrypted.as_slice()
        } else {
            raw
        };
        file.write_all(data).map_err(|_| Error::Storage)?;
        let asset = prepare(
            PageFile::Temporary(file),
            strips,
            crop,
            &loader.cache,
            token,
        )?;
        if let Some(disk) = disk {
            disk.store(data, token);
        }
        Ok(asset)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct StubImageBrowser {
        calls: AtomicUsize,
        last_credentials: Mutex<Option<bool>>,
    }

    impl BrowserFetcher for StubImageBrowser {
        fn fetch(
            &self,
            _: &str,
            _: &Url,
            _: &[String],
            _: &Url,
            _: &[(String, String)],
            _: usize,
            _: &CancellationToken,
        ) -> std::result::Result<crate::BrowserResponse, park_net::Error> {
            Err(park_net::Error::Blocked)
        }

        fn fetch_image(
            &self,
            _: &str,
            _: &Url,
            _: &[String],
            _: &[String],
            url: &Url,
            _: &[(String, String)],
            _: usize,
            include_credentials: bool,
            _: &CancellationToken,
        ) -> std::result::Result<crate::BrowserResponse, park_net::Error> {
            self.calls.fetch_add(1, Ordering::Relaxed);
            *self.last_credentials.lock().unwrap() = Some(include_credentials);
            let mut png = Vec::new();
            let img = image::DynamicImage::new_rgba8(2, 2);
            img.write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
                .unwrap();
            Ok(crate::BrowserResponse {
                status: 200,
                url: url.clone(),
                body: png,
            })
        }
    }

    #[test]
    fn image_network_spec_distinguishes_site_vs_external_origin_credentials() {
        let same_site = ImageNetworkSpec::parse(
            &serde_json::json!({"mode":"browser","origin":"https://rou.video","domains":["v.rn252.xyz"]}),
            &["rou.video".to_owned()],
        )
        .unwrap();
        assert!(same_site.include_credentials);

        let external = ImageNetworkSpec::parse(
            &serde_json::json!({"mode":"browser","origin":"https://cdn.example-cdn.net","domains":["cdn.example-cdn.net"]}),
            &["tik.porn".to_owned()],
        )
        .unwrap();
        assert!(!external.include_credentials);
    }

    #[test]
    fn browser_routes_memorize_working_host_and_skip_repeating_native_on_unreachable_url() {
        let dir = tempfile::tempdir().unwrap();
        let sessions = Arc::new(park_net::Sessions::new(dir.path()));
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(StubImageBrowser {
            calls: AtomicUsize::new(0),
            last_credentials: Mutex::new(None),
        });
        let pool = ImagePool::new(4, 4);
        let routes = Arc::new(Mutex::new(HashSet::new()));
        let loader = RemoteImages::new_with_browser(
            pool,
            transport,
            &sessions,
            "tikporn",
            vec!["tik.porn".into()],
            dir.path().to_path_buf(),
            &serde_json::Value::Null,
            None,
            Some(browser.clone()),
            &serde_json::json!({
                "mode": "browser",
                "origin": "https://image-cdn.tik.porn",
                "domains": ["image-cdn.tik.porn"],
            }),
            routes.clone(),
        )
        .unwrap();
        let asset = loader
            .pool
            .request(
                ImageKey {
                    source: "tikporn".into(),
                    identity: "test:a".into(),
                    strips: 0,
                    crop: false,
                },
                Route {
                    host: "image-cdn.tik.porn".into(),
                    browser_session: Some("tikporn".into()),
                },
                Priority::Visible,
                {
                    let loader = loader.clone();
                    let url = Url::parse("https://image-cdn.tik.porn/a.png").unwrap();
                    let spec = loader.image_network.as_ref().unwrap().clone();
                    move |token| {
                        RemoteImages::fetch_browser(
                            &loader,
                            loader.browser.as_ref().unwrap(),
                            &spec,
                            &url,
                            &HeaderMap::new(),
                            0,
                            false,
                            None,
                            token,
                        )
                    }
                },
            )
            .wait(|| false)
            .unwrap();
        assert_eq!(asset.width, 2);
        assert_eq!(browser.calls.load(Ordering::Relaxed), 1);
        assert_eq!(*browser.last_credentials.lock().unwrap(), Some(true));
        routes
            .lock()
            .unwrap()
            .insert(("tikporn".into(), "image-cdn.tik.porn".into()));
        assert_eq!(
            loader.browser_session_for("https://image-cdn.tik.porn/a.png"),
            Some("tikporn".into())
        );

        let external_loader = RemoteImages::new_with_browser(
            ImagePool::new(4, 4),
            Transport::new(None, Transport::public_roots())
                .unwrap()
                .into(),
            &sessions,
            "risu",
            vec!["risu.example".into()],
            dir.path().to_path_buf(),
            &serde_json::Value::Null,
            None,
            Some(browser.clone()),
            &serde_json::json!({
                "mode": "browser",
                "origin": "https://cdn.example-cdn.net",
                "domains": ["cdn.example-cdn.net"],
            }),
            routes.clone(),
        )
        .unwrap();
        let ext_spec = external_loader.image_network.as_ref().unwrap().clone();
        let ext_url = Url::parse("https://cdn.example-cdn.net/a.png").unwrap();
        let token = CancellationToken::new();
        RemoteImages::fetch_browser(
            &external_loader,
            external_loader.browser.as_ref().unwrap(),
            &ext_spec,
            &ext_url,
            &HeaderMap::new(),
            0,
            false,
            None,
            &token,
        )
        .unwrap();
        assert_eq!(*browser.last_credentials.lock().unwrap(), Some(false));
    }

    #[test]
    fn image_cipher_decodes_xor_and_base_envelope() {
        use base64::{
            Engine,
            engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
        };
        use cbc::cipher::{
            BlockEncrypt, BlockEncryptMut, KeyInit, KeyIvInit, block_padding::Pkcs7,
        };
        use sha2::{Digest, Sha256};

        let sample = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x02\x03\x04\x05\x06\x07";
        // XOR round-trip with cyclic key and whitespace tolerance.
        let xor_key = b"site-xor-key";
        let xored: Vec<u8> = sample
            .iter()
            .enumerate()
            .map(|(i, b)| b ^ xor_key[i % xor_key.len()])
            .collect();
        let xor_payload = format!(" {}\n ", STANDARD.encode(xored));
        let xor_cipher = ImageCipher::parse(&serde_json::json!({
            "type": "xor",
            "key": "site-xor-key"
        }))
        .unwrap()
        .unwrap();
        assert_eq!(xor_cipher.decode(xor_payload.as_bytes()).unwrap(), sample);
        assert!(ImageCipher::parse(&serde_json::json!({"type": "xor", "key": ""})).is_err());

        // base: envelope with SHA-256 derived AES-256-ECB + PKCS7.
        let env_key = "5y61x9w7c5ufwiqe";
        let digest = Sha256::digest(env_key.as_bytes());
        let aes = aes::Aes256::new_from_slice(&digest).unwrap();
        let pad = 16 - (sample.len() % 16);
        let mut plain = sample.to_vec();
        plain.extend(std::iter::repeat(pad as u8).take(pad));
        for block in plain.chunks_exact_mut(16) {
            aes.encrypt_block(block.into());
        }
        let envelope = format!("base:{env_key}::{}", URL_SAFE_NO_PAD.encode(&plain));
        let env_cipher = ImageCipher::parse(&serde_json::json!({"type": "base-envelope"}))
            .unwrap()
            .unwrap();
        assert_eq!(env_cipher.decode(envelope.as_bytes()).unwrap(), sample);
        assert!(env_cipher.decode(b"base:k:jpg:not-valid:extra").is_err());
        assert!(env_cipher.decode(b"other:k:jpg:AAAA").is_err());
        assert!(env_cipher.decode(b"base::jpg:AAAA").is_err());
        // AES-ECB with no padding (fixed key).
        let sixteen = &sample[..16];
        let ecb_key = b"0123456789abcdef";
        let ecb_cipher = aes::Aes128::new_from_slice(ecb_key).unwrap();
        let mut ecb_payload = sixteen.to_vec();
        ecb_cipher.encrypt_block(ecb_payload.as_mut_slice().into());
        let ecb = ImageCipher::parse(&serde_json::json!({
            "type": "aes-ecb", "key": "0123456789abcdef", "padding": "none"
        }))
        .unwrap()
        .unwrap();
        assert_eq!(ecb.decode(&ecb_payload).unwrap(), sixteen);

        // AES-128-CBC with key/IV derived from the filename stem.
        let file_key = md5::Md5::digest(b"photo");
        let mut cbc_buf = vec![0u8; sample.len() + 16];
        cbc_buf[..sample.len()].copy_from_slice(sample);
        let cbc_payload = cbc::Encryptor::<aes::Aes128>::new_from_slices(&file_key, &file_key)
            .unwrap()
            .encrypt_padded_mut::<Pkcs7>(&mut cbc_buf, sample.len())
            .unwrap()
            .to_vec();
        let cbc = ImageCipher::parse(&serde_json::json!({"type": "aes-cbc-file"}))
            .unwrap()
            .unwrap();
        let url = Url::parse("https://img.example/photo.jpg").unwrap();
        assert_eq!(
            cbc.decode_with_url(&cbc_payload, Some(&url)).unwrap(),
            sample
        );
        assert!(cbc.decode(&cbc_payload).is_err());
        assert!(ecb.decode(&[]).is_err());
        assert!(
            ImageCipher::parse(&serde_json::json!({"type":"aes-cbc-file","padding":"bad"}))
                .is_err()
        );
    }

    #[test]
    fn image_cipher_xor_bytes_matrix() {
        let spec = |bytes: Option<serde_json::Value>| {
            let mut map = serde_json::Map::new();
            map.insert("type".into(), "xor".into());
            map.insert("key".into(), "example-key".into());
            if let Some(value) = bytes {
                map.insert("bytes".into(), value);
            }
            serde_json::Value::Object(map)
        };
        assert!(matches!(
            ImageCipher::parse(&spec(None)).unwrap(),
            Some(ImageCipher::Xor { bytes: None, .. })
        ));
        for valid in [
            serde_json::json!(1),
            serde_json::json!(100),
            serde_json::json!(20 * 1024 * 1024),
        ] {
            assert!(matches!(
                ImageCipher::parse(&spec(Some(valid))).unwrap(),
                Some(ImageCipher::Xor { bytes: Some(_), .. })
            ));
        }
        for invalid in [
            serde_json::json!(null),
            serde_json::json!(0),
            serde_json::json!(-1),
            serde_json::json!(1.5),
            serde_json::json!(20 * 1024 * 1024 + 1),
            serde_json::json!("100"),
            serde_json::json!(true),
            serde_json::json!([]),
            serde_json::json!({}),
        ] {
            assert!(ImageCipher::parse(&spec(Some(invalid))).is_err());
        }
        assert!(
            ImageCipher::parse(&serde_json::json!({"type": "xor", "key": "a".repeat(256)})).is_ok()
        );
        assert!(
            ImageCipher::parse(&serde_json::json!({"type": "xor", "key": "a".repeat(257)}))
                .is_err()
        );
    }

    #[test]
    fn image_cipher_decodes_raw_xor_prefix() {
        let cipher =
            ImageCipher::parse(&serde_json::json!({"type": "xor", "key": "k1", "bytes": 8}))
                .unwrap()
                .unwrap();
        let key = b"k1";
        let mut plain = vec![0u8; 16];
        plain[..8].copy_from_slice(&[0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
        let mut data = plain.clone();
        for (index, item) in data[..8].iter_mut().enumerate() {
            *item ^= key[index % key.len()];
        }
        assert!(image::guess_format(&data).is_err());
        assert_eq!(cipher.decode(&data).unwrap(), plain);
    }
}
