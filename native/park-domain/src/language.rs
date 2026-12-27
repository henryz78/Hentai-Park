use regex_lite::{Captures, Regex};
use serde_json::Value;
use std::{collections::HashMap, sync::LazyLock};

pub const PUBLIC_CONTRACT: &str = include_str!("../../../assets/public-contract.json");

fn dictionary(locale: &str) -> &'static HashMap<String, String> {
    macro_rules! vocabulary {
        ($filename:literal) => {{
            static WORDS: LazyLock<HashMap<String, String>> = LazyLock::new(|| {
                serde_json::from_str(include_str!(concat!(
                    "../../../assets/i18n/",
                    $filename,
                    ".json"
                )))
                .expect("invalid packaged vocabulary")
            });
            &WORDS
        }};
    }
    match locale {
        "zh-Hans" => vocabulary!("zh-Hans"),
        "zh-Hant" => vocabulary!("zh-Hant"),
        "ja" => vocabulary!("ja"),
        "ko" => vocabulary!("ko"),
        "es" => vocabulary!("es"),
        "ru" => vocabulary!("ru"),
        "ar" => vocabulary!("ar"),
        _ => vocabulary!("en"),
    }
}

pub struct LocalizedCopy {
    locale: String,
    plugin: Value,
}
impl LocalizedCopy {
    pub fn locale(&self) -> &str {
        &self.locale
    }
    pub fn new(tag: &str, plugin: Value) -> Self {
        let mut parts = tag.split(['_', '-']);
        let language = parts.next().unwrap_or("").to_ascii_lowercase();
        let rest: Vec<_> = parts.map(str::to_ascii_lowercase).collect();
        let tag = match language.as_str() {
            "zh" if rest.iter().any(|p| p == "hant")
                || (!rest.iter().any(|p| p.len() == 4)
                    && rest
                        .iter()
                        .any(|p| matches!(p.as_str(), "tw" | "hk" | "mo"))) =>
            {
                "zh-Hant"
            }
            "zh" => "zh-Hans",
            "ja" | "ko" | "en" | "es" | "ru" | "ar" => &language,
            _ => "en",
        };
        Self {
            locale: tag.to_owned(),
            plugin,
        }
    }
    pub fn text(&self, key: &str, params: &HashMap<String, String>) -> String {
        let plugin = |locale: &str| self.plugin.get(locale)?.get(key)?.as_str();
        let value = plugin(&self.locale)
            .or_else(|| {
                if self.locale == "zh-Hans" {
                    None
                } else {
                    plugin("en")
                }
            })
            .or_else(|| dictionary(&self.locale).get(key).map(String::as_str))
            .or_else(|| dictionary("en").get(key).map(String::as_str))
            .unwrap_or(key);
        if params.is_empty() {
            return value.to_owned();
        }
        static PLACEHOLDER: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\{([A-Za-z][A-Za-z0-9_]*)\}").unwrap());
        PLACEHOLDER
            .replace_all(value, |capture: &Captures<'_>| {
                params
                    .get(&capture[1])
                    .cloned()
                    .unwrap_or_else(|| capture[0].to_owned())
            })
            .into_owned()
    }
}

fn traditional_to_simplified_map() -> &'static HashMap<char, &'static str> {
    static CHARACTERS: LazyLock<HashMap<char, &'static str>> = LazyLock::new(|| {
        include_str!("../../../assets/search/TSCharacters.txt")
            .lines()
            .filter(|line| !line.starts_with('#'))
            .filter_map(|line| {
                let (key, variants) = line.split_once('\t')?;
                Some((
                    key.chars().next()?,
                    variants.split_ascii_whitespace().next()?,
                ))
            })
            .collect()
    });
    &CHARACTERS
}

pub fn traditional_to_simplified(text: &str) -> String {
    let characters = traditional_to_simplified_map();
    let mut value = String::with_capacity(text.len());
    for c in text.chars() {
        if let Some(replacement) = characters.get(&c) {
            value.push_str(replacement);
        } else {
            value.push(c);
        }
    }
    value
}

pub fn normalized_search_text(text: &str) -> String {
    let characters = traditional_to_simplified_map();
    let mut value = String::with_capacity(text.len());
    for c in text.to_lowercase().chars() {
        if let Some(replacement) = characters.get(&c) {
            value.push_str(replacement);
        } else {
            value.push(c);
        }
    }
    value
}

// Keyword routing and dictionary adapted from sucipnoto5-bit’s #204 (f40076dc).
/// 判定搜索词的主要书写系统；链接、番号等非自然语言检索词返回 None，不触发自动翻译。
pub fn search_keyword_script(keyword: &str) -> Option<&'static str> {
    let trimmed = keyword.trim();
    if trimmed.is_empty()
        || trimmed.contains("://")
        || trimmed.contains(['/', '@', '.'])
        || trimmed.chars().count() > 128
    {
        return None;
    }
    let has_cjk = trimmed.chars().any(|c| {
        matches!(c, '\u{3400}'..='\u{4DBF}' | '\u{4E00}'..='\u{9FFF}' | '\u{F900}'..='\u{FAFF}')
    });
    let has_kana = trimmed
        .chars()
        .any(|c| matches!(c, '\u{3040}'..='\u{30FF}'));
    if has_kana {
        return Some("ja");
    }
    let has_hangul = trimmed
        .chars()
        .any(|c| matches!(c, '\u{AC00}'..='\u{D7AF}' | '\u{1100}'..='\u{11FF}'));
    if has_hangul {
        return Some("ko");
    }
    if has_cjk {
        return Some("zh");
    }
    if trimmed
        .chars()
        .any(|c| matches!(c, '\u{0400}'..='\u{04ff}'))
    {
        return Some("ru");
    }
    if trimmed
        .chars()
        .any(|c| matches!(c, '\u{0600}'..='\u{06ff}'))
    {
        return Some("ar");
    }
    // 纯 ASCII 且包含至少一个字母、非番号样式（排除 ABP-123 / RJ123456 这类编号）
    let ascii_phrase = trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, ' ' | '\'' | '&' | '.' | '-' | '+'));
    let has_alpha = trimmed.chars().any(|c| c.is_ascii_alphabetic());
    let looks_like_code = !trimmed.contains(' ') && trimmed.chars().any(|c| c.is_ascii_digit());
    if ascii_phrase && has_alpha && !looks_like_code {
        Some("en")
    } else {
        None
    }
}

/// 把站点声明的 language 字段映射到搜索翻译目标语言列表。
pub fn site_search_targets(language: &str, query_script: &str) -> Vec<&'static str> {
    let raw = language.trim().to_ascii_lowercase();
    if raw.is_empty() {
        return Vec::new();
    }
    let base = raw.split(['-', '_']).next().unwrap_or("");
    let targets: Vec<&'static str> = match base {
        "zh" | "chinese" => {
            if ["hant", "tw", "hk", "mo"].iter().any(|p| raw.contains(p)) {
                vec!["zh-TW"]
            } else {
                vec!["zh-CN"]
            }
        }
        "multi" => vec!["en", "ja"],
        "ja" | "japanese" => vec!["ja"],
        "ko" | "korean" => vec!["ko"],
        "en" | "english" => vec!["en"],
        "es" | "spanish" => vec!["es"],
        "ru" | "russian" => vec!["ru"],
        "ar" | "arabic" => vec!["ar"],
        _ => vec![],
    };
    targets
        .into_iter()
        .filter(|target| *target != query_script && !(query_script == "zh" && *target == "zh-CN"))
        .collect()
}

/// 常见高频搜片/搜漫热词的精确词典映射，弥补机器翻译在站点标签上的偏差（如「抖音」->「tiktok」）。
pub fn curated_search_translation(keyword: &str, target: &str) -> Option<&'static str> {
    let normalized = normalized_search_text(keyword.trim());
    match (normalized.as_str(), target) {
        ("抖音", "en") => Some("tiktok"),
        ("抖音", "ja") => Some("ティックトック"),
        ("抖音", "ko") => Some("틱톡"),
        ("原神", "en") => Some("genshin impact"),
        ("原神", "ja") => Some("原神"),
        ("原神", "ko") => Some("원신"),
        ("牛头人", "en") => Some("ntr"),
        ("牛头人", "ja") => Some("寝取り"),
        ("黑丝", "en") => Some("black stockings"),
        ("黑丝", "ja") => Some("黒スト"),
        ("白丝", "en") => Some("white stockings"),
        ("白丝", "ja") => Some("白スト"),
        ("丝袜", "en") => Some("stockings"),
        ("丝袜", "ja") => Some("ストッキング"),
        ("女仆", "en") => Some("maid"),
        ("女仆", "ja") => Some("メイド"),
        ("人妻", "en") => Some("milf"),
        ("人妻", "ja") => Some("人妻"),
        ("无码", "en") | ("步兵", "en") => Some("uncensored"),
        ("无码", "ja") | ("步兵", "ja") => Some("無修正"),
        ("有码", "en") | ("骑兵", "en") => Some("censored"),
        ("里番", "en") => Some("hentai"),
        ("本子", "en") => Some("doujinshi"),
        ("巨乳", "en") => Some("big breasts"),
        ("百合", "en") => Some("yuri"),
        ("耽美", "en") => Some("yaoi"),
        ("中文字幕", "en") => Some("chinese subtitle"),
        _ => None,
    }
}

/// 清洗机器翻译结果，避免多词品牌被拆开导致站内标签检索失效。
pub fn normalize_search_translation(original: &str, target: &str, translated: &str) -> String {
    let trimmed = translated.trim();
    if target == "en" && trimmed.eq_ignore_ascii_case("tik tok") {
        return "tiktok".to_owned();
    }
    if let Some(curated) = curated_search_translation(original, target) {
        return curated.to_owned();
    }
    trimmed.to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn search_script_skips_links_and_work_codes() {
        assert_eq!(search_keyword_script("日本語の本"), Some("ja"));
        assert_eq!(search_keyword_script("FC2-PPV-123456"), None);
        assert_eq!(search_keyword_script("抖音"), Some("zh"));
        assert_eq!(search_keyword_script("tiktok"), Some("en"));
        assert_eq!(search_keyword_script("メイド"), Some("ja"));
        assert_eq!(search_keyword_script("RJ123456"), None);
        assert_eq!(search_keyword_script("ABP-123"), None);
        assert_eq!(search_keyword_script("https://example.com/g/123"), None);
    }

    #[test]
    fn site_targets_route_per_site_language() {
        assert_eq!(site_search_targets("en", "zh"), vec!["en"]);
        assert_eq!(site_search_targets("zh", "zh"), Vec::<&str>::new());
        assert_eq!(site_search_targets("zh-Hant", "zh"), vec!["zh-TW"]);
        assert_eq!(site_search_targets("ja", "zh"), vec!["ja"]);
        assert_eq!(site_search_targets("pt", "zh"), Vec::<&str>::new());
        assert_eq!(site_search_targets("multi", "zh"), vec!["en", "ja"]);
        assert_eq!(site_search_targets("zh", "en"), vec!["zh-CN"]);
    }

    #[test]
    fn curated_and_normalized_search_terms_handle_douyin() {
        assert_eq!(curated_search_translation("抖音", "en"), Some("tiktok"));
        assert_eq!(
            normalize_search_translation("抖音", "en", "Tik Tok"),
            "tiktok"
        );
        assert_eq!(
            normalize_search_translation("任意测试词", "en", "Tik Tok"),
            "tiktok"
        );
    }
}
