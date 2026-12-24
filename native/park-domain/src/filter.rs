use regress::Regex;
use serde::Deserialize;
use serde_json::Value;
use std::{
    collections::{HashMap, HashSet},
    sync::LazyLock,
};

#[derive(Deserialize)]
struct Vocabulary {
    presets: Vec<Preset>,
    aliases: Vec<Vec<String>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Preset {
    id: String,
    name: String,
    entries: Vec<String>,
    strong_entries: Vec<String>,
}

pub const BLOCK_VOCABULARY: &str = include_str!("../../../assets/block-vocabulary.json");
static VOCABULARY: LazyLock<Vocabulary> = LazyLock::new(|| {
    serde_json::from_str(BLOCK_VOCABULARY).expect("invalid packaged block vocabulary")
});

static ALIASES: LazyLock<HashMap<String, Vec<String>>> = LazyLock::new(|| {
    let mut aliases = HashMap::new();
    for group in &VOCABULARY.aliases {
        for name in group {
            let key = name.to_lowercase();
            aliases.entry(key.clone()).or_insert_with(|| {
                group
                    .iter()
                    .filter(|other| other.to_lowercase() != key)
                    .cloned()
                    .collect()
            });
        }
    }
    aliases
});

// Match the original case-insensitive UCS-2 regex for ASCII and uncased
// East Asian scripts. Keep other alphabets on the regex path (e.g. ı and ſ).
fn literal_key(text: &str) -> Option<String> {
    text.chars()
        .all(|c| {
            c.is_ascii()
                || matches!(c,
        '\u{3000}'..='\u{30ff}' | '\u{3400}'..='\u{4dbf}' |
        '\u{4e00}'..='\u{9fff}' | '\u{ac00}'..='\u{d7a3}')
        })
        .then(|| text.to_ascii_lowercase())
}

fn strings(value: &Value) -> Option<Vec<String>> {
    Some(
        value
            .as_array()?
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect(),
    )
}

pub(crate) fn alias_text(s: &str) -> bool {
    let rule = Rule::new(s);
    s.encode_utf16().count() <= 256
        && rule.scope.is_empty()
        && !rule.text.is_empty()
        && !rule.regex
        && !rule.glob
}
struct Rule<'a> {
    scope: String,
    text: &'a str,
    regex: bool,
    glob: bool,
}
impl<'a> Rule<'a> {
    fn new(raw: &'a str) -> Self {
        let raw = raw.trim();
        let (scope, value) = match raw.split_once(':') {
            Some((s, v)) if !s.eq_ignore_ascii_case("regex") => (s.trim().to_lowercase(), v.trim()),
            _ => (String::new(), raw),
        };
        let regex = value
            .get(..6)
            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("regex:"));
        let text = if regex { &value[6..] } else { value };
        Self {
            scope,
            text,
            regex,
            glob: !regex && text.contains(['*', '?']),
        }
    }
    fn compile(&self, title: bool, preset: bool) -> Option<Regex> {
        if self.text.is_empty() || title && self.scope == "tag" {
            return None;
        }
        let literal = regex_lite::escape(self.text);
        let exp = if self.regex
            || title
                && preset
                && self
                    .text
                    .contains(['[', ']', '(', ')', '+', '|', '\\', '^', '$'])
        {
            self.text.to_owned()
        } else if self.glob {
            let mut glob = String::new();
            for ch in self.text.chars() {
                match ch {
                    '*' => glob.push_str(r"[\s\S]*"),
                    '?' => glob.push_str(r"[\s\S]"),
                    _ => glob.push_str(&regex_lite::escape(&ch.to_string())),
                }
            }
            if title {
                glob
            } else {
                format!("^{glob}$")
            }
        } else if title
            && self
                .text
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b' ')
        {
            format!("(?<![A-Za-z0-9]){literal}(?![A-Za-z0-9])")
        } else if title && preset {
            self.text.to_owned()
        } else if title {
            literal.clone()
        } else {
            format!("^{literal}$")
        };
        let compile = |s: &str| Regex::from_unicode(s.encode_utf16().map(u32::from), "i").ok();
        compile(&exp).or_else(|| if self.regex { None } else { compile(&literal) })
    }
}

struct Pattern {
    scope: String,
    label: String,
    pattern: Regex,
}

impl Pattern {
    fn accepts(&self, namespace: &str) -> bool {
        self.scope != "title"
            && (self.scope.is_empty() || self.scope == "tag" || self.scope == namespace)
    }
}

pub struct BlockFilter {
    titles: Vec<Pattern>,
    rules: Vec<Pattern>,
    // Values are positions in rules, so a prior glob or regex still wins.
    exact: HashMap<String, HashMap<String, usize>>,
    complex: Vec<usize>,
    works: HashSet<String>,
    authors: HashSet<String>,
    author_works: HashSet<String>,
}
impl BlockFilter {
    pub fn rule_error(raw: &str) -> Option<&'static str> {
        let raw = raw.trim();
        let rule = Rule::new(raw);
        if rule.text.trim().is_empty() {
            return Some("请输入有效的屏蔽词");
        }
        if raw.encode_utf16().count() > 256 {
            return Some("屏蔽规则不能超过 256 个字符");
        }
        if rule.regex && rule.compile(false, false).is_none() {
            return Some("正则表达式无效");
        }
        if rule.glob
            && rule
                .text
                .chars()
                .all(|c| c == '*' || c == '?' || c.is_whitespace())
        {
            return Some("通配符规则必须包含具体文字");
        }
        None
    }
    pub fn from_settings(settings: &Value) -> Self {
        let mut filter = Self {
            titles: vec![],
            rules: vec![],
            exact: HashMap::new(),
            complex: vec![],
            works: settings["blockedWorks"]
                .as_object()
                .into_iter()
                .flat_map(|v| v.keys().cloned())
                .collect(),
            authors: HashSet::new(),
            author_works: HashSet::new(),
        };
        if let Some(authors) = settings["blockedAuthors"].as_object() {
            for (id, rule) in authors {
                filter.authors.insert(id.clone());
                filter
                    .author_works
                    .extend(strings(&rule["works"]).unwrap_or_default());
            }
        }
        for raw in strings(&settings["blockedTags"]).unwrap_or_default() {
            let rule = Rule::new(&raw);
            let aliases = if !rule.regex && !rule.glob && !rule.text.is_empty() {
                strings(&settings["blockedTagAliases"][&raw]).unwrap_or_else(|| {
                    ALIASES
                        .get(&rule.text.to_lowercase())
                        .cloned()
                        .unwrap_or_default()
                })
            } else {
                vec![]
            };
            filter.add(&raw, &aliases, None);
        }
        for preset in &VOCABULARY.presets {
            let config = &settings["blockPresets"][&preset.id];
            if config["on"] != true {
                continue;
            }
            let strong = strings(&config["strongEntries"]);
            let mut entries = strings(&config["entries"]).unwrap_or_else(|| preset.entries.clone());
            if strong.is_none() {
                entries.retain(|e| !preset.strong_entries.contains(e));
            }
            if config["strong"] == true {
                entries.extend(strong.unwrap_or_else(|| preset.strong_entries.clone()));
            }
            let mut seen = HashSet::new();
            for raw in entries.into_iter().filter(|e| seen.insert(e.clone())) {
                if Rule::new(&raw).scope == "title" && config["title"] != true {
                    continue;
                }
                let aliases = strings(&config["aliases"][&raw]).unwrap_or_default();
                filter.add(
                    &raw,
                    &aliases,
                    Some((&preset.name, config["title"] == true)),
                );
            }
        }
        filter
    }

    fn add(&mut self, raw: &str, aliases: &[String], preset: Option<(&str, bool)>) {
        let scope = Rule::new(raw).scope;
        let expanded = std::iter::once(raw.trim().to_owned()).chain(aliases.iter().map(|alias| {
            if scope.is_empty() {
                alias.clone()
            } else {
                format!("{scope}:{alias}")
            }
        }));
        for entry in expanded {
            let rule = Rule::new(&entry);
            if let Some((name, true)) = preset {
                if let Some(pattern) = rule.compile(true, true) {
                    self.titles.push(Pattern {
                        scope: "title".into(),
                        label: format!("{name}：{entry}"),
                        pattern,
                    });
                }
            }
            if preset.is_some() && rule.scope == "title" {
                continue;
            }
            if let Some(pattern) = rule.compile(rule.scope == "title", false) {
                let label = if rule.regex {
                    entry.clone()
                } else {
                    entry.to_lowercase()
                };
                let index = self.rules.len();
                let literal = !rule.regex && !rule.glob && rule.scope != "title";
                if let Some(key) = literal.then(|| literal_key(rule.text)).flatten() {
                    let scope = if rule.scope == "tag" { "" } else { &rule.scope };
                    self.exact
                        .entry(key)
                        .or_default()
                        .entry(scope.to_owned())
                        .or_insert(index);
                } else {
                    self.complex.push(index);
                }
                self.rules.push(Pattern {
                    scope: rule.scope,
                    label,
                    pattern,
                });
            }
        }
    }

    pub fn work_match(
        &self,
        source: &str,
        id: &str,
        title: &str,
        tags: &[String],
        authors: &[String],
    ) -> Option<String> {
        let uid = format!("{source}:{id}");
        if self.works.contains(&uid) {
            return Some("已屏蔽作品".into());
        }
        if self.author_works.contains(&uid)
            || authors.iter().any(|a| {
                self.authors
                    .contains(&format!("{source}:{}", a.trim().to_lowercase()))
            })
        {
            return Some("已屏蔽作者".into());
        }
        self.first_match(title, tags)
    }

    pub fn first_match(&self, title: &str, tags: &[String]) -> Option<String> {
        if self.rules.is_empty() && self.titles.is_empty() {
            return None;
        }
        let matches =
            |item: &Pattern, value: &[u16]| item.pattern.find_from_ucs2(value, 0).next().is_some();
        let title: Vec<_> = title.encode_utf16().collect();
        if let Some(hit) = self.titles.iter().find(|item| matches(item, &title)) {
            return Some(hit.label.clone());
        }
        let mut first = self.rules.len();
        let mut values = Vec::new();
        for tag in tags {
            let (scope, text) = tag.trim().split_once(':').unwrap_or(("", tag));
            let scope = scope.trim().to_lowercase();
            let text = text.trim();
            if !self.exact.is_empty() {
                if let Some(key) = literal_key(text) {
                    if let Some(scoped) = self.exact.get(&key) {
                        for ns in ["", scope.as_str()] {
                            if let Some(&index) = scoped.get(ns) {
                                first = first.min(index);
                            }
                        }
                    }
                } else {
                    // Non-ASCII case folding may cross into the indexed alphabet.
                    // Check this tag only, without penalizing the remaining tags.
                    let units: Vec<_> = text.encode_utf16().collect();
                    if let Some(index) = self.rules[..first]
                        .iter()
                        .position(|item| item.accepts(&scope) && matches(item, &units))
                    {
                        first = index;
                    }
                    continue;
                }
            }
            if !self.complex.is_empty() {
                values.push((scope, text.encode_utf16().collect::<Vec<_>>()));
            }
        }
        for &index in &self.complex {
            if index >= first {
                break;
            }
            let item = &self.rules[index];
            let hit = if item.scope == "title" {
                matches(item, &title)
            } else {
                values
                    .iter()
                    .any(|(ns, value)| item.accepts(ns) && matches(item, value))
            };
            if hit {
                first = index;
                break;
            }
        }
        self.rules.get(first).map(|hit| hit.label.clone())
    }
}
