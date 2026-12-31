// 校验站点作者查询与主页响应。身份取自原站 ID，主页与分栏只允许声明域内的 HTTPS 地址。
use serde_json::Value;
use std::collections::HashSet;

/// 插件返回的作者信息或栏目无法安全展示时，沿用现有目录解析错误。
const INVALID: &str = "站点返回了无效结果";

/// 只检查站点所属域和传输边界，具体主页路径留给插件识别。
pub(crate) fn site_url(manifest: &Value, input: &str) -> bool {
    if !input.starts_with("https://") || input.contains(char::is_whitespace) {
        return false;
    }
    let Ok(url) = url::Url::parse(input) else {
        return false;
    };
    let Some(host) = url.domain() else {
        return false;
    };
    url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none()
        && manifest["domains"].as_array().is_some_and(|domains| {
            domains
                .iter()
                .filter_map(Value::as_str)
                .any(|domain| host == domain || host.ends_with(&format!(".{domain}")))
        })
}

/// 候选与主页使用相同的身份字段。校验整页后再去重，避免失败重试时漏掉前半页。
fn authors<'a>(manifest: &Value, data: &'a Value) -> Result<&'a [Value], &'static str> {
    let items = data["items"].as_array().ok_or(INVALID)?;
    if items.len() > 100
        || !data["hasNext"].is_boolean()
        || items.iter().any(|item| {
            !item["id"].as_str().is_some_and(|s| !s.trim().is_empty())
                || !item["name"].as_str().is_some_and(|s| !s.trim().is_empty())
                || !item["url"].as_str().is_some_and(|s| site_url(manifest, s))
        })
    {
        return Err(INVALID);
    }
    Ok(items)
}

/// 返回本页新增作者和是否可继续，重名用户保留，由调用方限制连续无新增的页数。
pub(super) fn candidates<'a>(
    manifest: &Value,
    data: &'a Value,
    seen: &mut HashSet<String>,
) -> Result<(Vec<&'a Value>, bool), &'static str> {
    let rows: Vec<_> = authors(manifest, data)?
        .iter()
        .filter(|item| seen.insert(item["id"].as_str().unwrap_or_default().to_owned()))
        .collect();
    let more = data["hasNext"] == true
        && data["total"]
            .as_u64()
            .is_none_or(|n| (seen.len() as u64) < n);
    Ok((rows, more))
}

/// 主页必须明确给出单个作者、可切换栏目，以及属于这些栏目的首选地址。
pub(super) fn profile<'a>(
    manifest: &Value,
    data: &'a Value,
) -> Result<(&'a Value, &'a [Value], &'a str), &'static str> {
    let [author] = authors(manifest, data)? else {
        return Err(INVALID);
    };
    let tabs = data["tabs"].as_array().ok_or(INVALID)?;
    let selected = data["selected"].as_str().ok_or(INVALID)?;
    if tabs.len() > 32
        || !tabs.iter().any(|tab| tab["url"] == selected)
        || tabs.iter().any(|tab| {
            !tab["label"].as_str().is_some_and(|s| !s.trim().is_empty())
                || !tab["url"].as_str().is_some_and(|s| site_url(manifest, s))
        })
    {
        return Err(INVALID);
    }
    Ok((author, tabs, selected))
}
