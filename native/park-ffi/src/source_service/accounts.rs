use super::*;
use serde_json::{json, Value};
use std::collections::HashMap;

fn source_option_value(json_value: &str) -> Result<Value> {
    if json_value.len() > 524288 {
        return Err(SourceFailure::Unsupported);
    }
    serde_json::from_str(json_value).map_err(|_| SourceFailure::Unsupported)
}

#[derive(uniffi::Record)]
pub struct SiteAccount {
    pub logged_in: bool,
    pub name: String,
    pub configured: bool,
}

#[derive(Object)]
pub struct SiteDocumentSession {
    window: park_net::SiteWindow,
    login: Option<WebLogin>,
    confirmation: Value,
}

struct WebLogin {
    catalog: Arc<SourceCatalog>,
    source: String,
    digest: String,
    origin: url::Url,
    keys: Vec<String>,
    required: Vec<String>,
}

fn login_keys(value: &Value) -> Result<Vec<String>> {
    let keys: Vec<String> =
        serde_json::from_value(value.clone()).map_err(|_| SourceFailure::Unsupported)?;
    if keys.len() > 32 || keys.iter().any(|key| key.is_empty() || key.len() > 256) {
        return Err(SourceFailure::Unsupported);
    }
    Ok(keys)
}

impl SiteDocumentSession {
    pub(super) fn verification(window: park_net::SiteWindow, confirmation: &Value) -> Self {
        Self {
            window,
            login: None,
            confirmation: confirmation.clone(),
        }
    }

    fn required_cookies(&self) -> Result<Vec<String>> {
        match &self.confirmation["requiredCookies"] {
            Value::Null => Ok(Vec::new()),
            names => {
                serde_json::from_value(names.clone()).map_err(|_| SourceFailure::Configuration)
            }
        }
    }

    fn web_login(&self, address: &str) -> Result<&WebLogin> {
        let url = url::Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
        self.login
            .as_ref()
            .filter(|login| self.window.allowed(&url) && url.origin() == login.origin.origin())
            .ok_or(SourceFailure::Unsupported)
    }
}

#[derive(uniffi::Record)]
pub struct SiteCookie {
    pub address: String,
    pub header: String,
}
#[uniffi::export]
impl SiteDocumentSession {
    /// 仅读取当前文档的就绪状态，不向页面传递会话、请求参数或操作规则。
    pub fn verification_ready_script(&self) -> String {
        let selectors = json!({
            "gate": self.confirmation["selector"].as_str(),
            "ready": self.confirmation["readySelector"].as_str(),
        });
        format!(
            "({})({selectors})",
            include_str!("../verification-ready.js")
        )
    }

    pub fn login_storage_keys(&self, address: String) -> Result<Vec<String>> {
        if self.login.is_none() {
            return Ok(Vec::new());
        }
        Ok(self.web_login(&address)?.keys.clone())
    }

    /// 仅用于用户确认的同源网页登录。普通验证窗口没有账号授权。
    pub fn confirm_web_login(
        &self,
        address: String,
        mut values: HashMap<String, String>,
        request: Arc<Request>,
    ) -> Result<bool> {
        let login = self.web_login(&address)?;
        if values.is_empty() {
            return Ok(false);
        }
        if values
            .iter()
            .any(|(k, v)| !login.keys.contains(k) || v.trim().is_empty() || v.len() > 262144)
        {
            return Err(SourceFailure::Unsupported);
        }
        let cookies = self
            .window
            .login_cookies(&login.origin)
            .map_err(|_| SourceFailure::Unavailable)?;
        for key in &login.required {
            if !values.contains_key(key) {
                let Some(value) = cookies.get(key).filter(|v| !v.trim().is_empty()) else {
                    return Ok(false);
                };
                values.insert(key.clone(), value.clone());
            }
        }
        let call = plugins::budget(&request);
        let invoke = |method: &str, args: &[Value]| -> Result<Value> {
            let (_, raw) = login.catalog.invoke_installed(
                &login.source,
                method,
                args,
                call.clone(),
                Some(&login.digest),
            )?;
            downloads::checked(raw)
        };
        if !self.window.active() {
            return Err(SourceFailure::Cancelled);
        }
        invoke("account.login", &[json!(values)])?;
        // 成功登录会使原窗口失效。只在同一版本插件中查询新会话的状态。
        Ok(invoke("account.status", &[])?["loggedIn"] == true)
    }

    pub fn request_headers(&self) -> Result<HashMap<String, String>> {
        self.window
            .request_headers()
            .map_err(|_| SourceFailure::Unavailable)
    }
    pub fn user_agent(&self) -> Option<String> {
        self.window.user_agent()
    }
    pub fn active(&self) -> bool {
        self.window.active()
    }
    pub fn allows(&self, address: String) -> bool {
        url::Url::parse(&address).is_ok_and(|u| self.window.allowed(&u))
    }
    pub fn for_webview(&self) -> Result<Vec<SiteCookie>> {
        Ok(self
            .window
            .seed()
            .map_err(|_| SourceFailure::Unavailable)?
            .into_iter()
            .map(|(address, header)| SiteCookie { address, header })
            .collect())
    }
    // 仅检查当前文档可见的条目，不改变分区。实际写入时在锁内再次校验。
    pub fn verification_cookies_ready(&self, address: String, cookies: Vec<String>) -> bool {
        let (Ok(url), Ok(required)) = (url::Url::parse(&address), self.required_cookies()) else {
            return false;
        };
        self.window
            .verification_cookies_ready(&url, &cookies, &required)
    }

    pub fn finish_verification(
        &self,
        address: String,
        cookies: Vec<String>,
        user_agent: String,
    ) -> Result<()> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        let required = self.required_cookies()?;
        self.window
            .finish_checked_verification(&url, &cookies, &user_agent, &required)
            .map_err(|_| SourceFailure::Unavailable)
    }
    pub fn finish_login(&self, address: String, cookies: Vec<String>) -> Result<()> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        self.window
            .finish_login(&url, &cookies)
            .map_err(|_| SourceFailure::Unavailable)
    }
}
#[uniffi::export]
impl SourceService {
    pub fn site_document(
        &self,
        source: String,
        address: String,
        login: bool,
        request: Arc<Request>,
    ) -> Result<Arc<SiteDocumentSession>> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        let (window, account, digest) =
            self.catalog
                .site_window(&source, &url, login, plugins::budget(&request))?;
        let login = if login
            && account["localStorageKeys"]
                .as_array()
                .is_some_and(|v| !v.is_empty())
        {
            let origin = account["cookieUrl"]
                .as_str()
                .and_then(|s| url::Url::parse(s).ok())
                .filter(|url| window.allowed(url) && url.fragment().is_none())
                .ok_or(SourceFailure::Unsupported)?;
            Some(WebLogin {
                catalog: self.catalog.clone(),
                source,
                digest,
                origin,
                keys: login_keys(&account["localStorageKeys"])?,
                required: login_keys(&account["requiredCookies"])?,
            })
        } else {
            None
        };
        Ok(Arc::new(SiteDocumentSession {
            window,
            login,
            confirmation: Value::Null,
        }))
    }
    pub fn source_options(&self, source: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .source_options(&source, None, false, plugins::budget(&request))?
            .to_string())
    }

    pub fn set_source_option(
        &self,
        source: String,
        name: String,
        json_value: String,
        request: Arc<Request>,
    ) -> Result<String> {
        let value = source_option_value(&json_value)?;
        Ok(self
            .catalog
            .source_options(
                &source,
                Some((&name, value)),
                false,
                plugins::budget(&request),
            )?
            .to_string())
    }

    pub fn plugin_options(&self, source: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .source_options(&source, None, true, plugins::budget(&request))?
            .to_string())
    }

    pub fn set_plugin_option(
        &self,
        source: String,
        name: String,
        json_value: String,
        request: Arc<Request>,
    ) -> Result<String> {
        let value = source_option_value(&json_value)?;
        Ok(self
            .catalog
            .source_options(
                &source,
                Some((&name, value)),
                true,
                plugins::budget(&request),
            )?
            .to_string())
    }

    pub fn site_account(&self, source: String, request: Arc<Request>) -> Result<SiteAccount> {
        let (_, raw) =
            self.catalog
                .invoke(&source, "account.status", &[], plugins::budget(&request))?;
        let status = downloads::checked(raw)?;
        let logged_in = status["loggedIn"]
            .as_bool()
            .ok_or(SourceFailure::Unsupported)?;
        Ok(SiteAccount {
            logged_in,
            name: status["name"].as_str().unwrap_or_default().into(),
            configured: status["configured"].as_bool().unwrap_or(logged_in),
        })
    }

    pub fn set_managed_account(
        &self,
        source: String,
        enabled: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        downloads::checked(self.catalog.set_managed_account(
            &source,
            enabled,
            plugins::budget(&request),
        )?)?;
        Ok(())
    }

    /// 调用方显式提交后才执行一次。凭据只交给该源声明的表单，返回值只包含用户可见状态。
    pub fn sign_in(
        &self,
        source: String,
        values: HashMap<String, String>,
        request: Arc<Request>,
    ) -> Result<SiteAccount> {
        let call = plugins::budget(&request);
        let manifest = self.catalog.manifest(&source, call.clone())?;
        let fields = manifest["account"]["fields"]
            .as_array()
            .ok_or(SourceFailure::Unsupported)?;
        if values.is_empty()
            || values.len() > 32
            || fields.iter().any(|field| {
                field["optional"].as_bool() != Some(true)
                    && field["key"]
                        .as_str()
                        .and_then(|key| values.get(key))
                        .is_none_or(|value| value.trim().is_empty())
            })
            || values.iter().any(|(key, v)| {
                v.len() > 262144 || !fields.iter().any(|f| f["key"] == key.as_str())
            })
        {
            return Err(SourceFailure::Unsupported);
        }
        let (_, raw) = self
            .catalog
            .invoke(&source, "account.login", &[json!(values)], call)?;
        let result = downloads::checked(raw)?;
        if manifest["capabilities"]["status"] == true {
            let status = self.site_account(source, request)?;
            if !status.logged_in {
                return Err(SourceFailure::LoginRequired);
            }
            return Ok(status);
        }
        let name = result
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or_default();
        Ok(SiteAccount {
            logged_in: true,
            configured: true,
            name: name.into(),
        })
    }

    pub fn sign_out(&self, source: String, request: Arc<Request>) -> Result<()> {
        let (_, raw) =
            self.catalog
                .invoke(&source, "account.logout", &[], plugins::budget(&request))?;
        downloads::checked(raw)?;
        Ok(())
    }
}
