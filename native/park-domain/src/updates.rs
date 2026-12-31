use semver::Version;
use serde_json::Value;

const GITHUB: &str = "https://github.com/twobirdsfly/Hentai-Park/releases";
#[derive(Debug)]
pub struct InvalidRelease;
#[derive(Clone)]
pub struct ReleaseAsset {
    pub name: String,
    pub url: String,
    pub size: u64,
    pub sha256: String,
}
#[derive(Clone)]
pub struct Release {
    pub version: String,
    pub url: String,
    pub notes: String,
    pub downgrade: bool,
    pub prerelease: bool,
    assets: Vec<ReleaseAsset>,
}
impl Release {
    pub fn parse_any(payload: &Value, current: &str) -> Result<Option<Self>, InvalidRelease> {
        let current = Version::parse(current).map_err(|_| InvalidRelease)?;
        if payload.is_null() || payload.as_object().is_some_and(|o| o.is_empty()) {
            return Ok(None);
        }
        if payload["draft"].as_bool().ok_or(InvalidRelease)? {
            return Ok(None);
        }
        let payload_prerelease = payload["prerelease"].as_bool().ok_or(InvalidRelease)?;
        let tag = payload["tag_name"].as_str().ok_or(InvalidRelease)?;
        let text = tag.strip_prefix('v').unwrap_or(tag);
        let mut version = Version::parse(text).map_err(|_| InvalidRelease)?;
        let prerelease = payload_prerelease || !version.pre.is_empty();
        let url = format!("{GITHUB}/tag/{tag}");
        if payload["html_url"] != url {
            return Err(InvalidRelease);
        }
        let notes = match &payload["body"] {
            Value::Null => "",
            Value::String(s) => s,
            _ => return Err(InvalidRelease),
        };
        let mut current = current;
        current.build = semver::BuildMetadata::EMPTY;
        version.build = semver::BuildMetadata::EMPTY;
        let assets = payload["assets"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|row| ReleaseAsset::parse(row, tag, text))
            .collect();
        Ok(Some(Self {
            version: text.into(),
            url,
            notes: notes.into(),
            downgrade: version < current,
            prerelease,
            assets,
        }))
    }
    pub fn parse(payload: &Value, current: &str) -> Result<Option<Self>, InvalidRelease> {
        let Some(release) = Self::parse_any(payload, current)? else {
            return Ok(None);
        };
        let mut version = Version::parse(&release.version).map_err(|_| InvalidRelease)?;
        let mut current = Version::parse(current).map_err(|_| InvalidRelease)?;
        version.build = semver::BuildMetadata::EMPTY;
        current.build = semver::BuildMetadata::EMPTY;
        if release.prerelease || version == current {
            return Ok(None);
        }
        Ok(Some(release))
    }
    pub fn compare_version(&self, other: &Self) -> std::cmp::Ordering {
        Version::parse(&self.version)
            .unwrap()
            .cmp(&Version::parse(&other.version).unwrap())
    }
    pub fn apk(&self, abis: &[String]) -> Option<&ReleaseAsset> {
        abis.iter()
            .map(String::as_str)
            .chain(std::iter::once("universal"))
            .filter(|abi| matches!(*abi, "arm64-v8a" | "armeabi-v7a" | "x86_64" | "universal"))
            .find_map(|abi| {
                self.assets
                    .iter()
                    .find(|a| a.name.ends_with(&format!("-{abi}.apk")))
            })
    }
    pub fn package(&self, platform: &str) -> Option<&ReleaseAsset> {
        let mut matches = self.assets.iter().filter(|asset| match platform {
            "macos-installer" => asset.name.ends_with("-macos-universal-unsigned.pkg"),
            "macos" => asset.name.ends_with("-macos-universal-adhoc.zip"),
            "ios" => asset.name.ends_with("-ios-arm64-unsigned.ipa"),
            "windows-x64-setup" => {
                asset.name.ends_with("-windows-x64-setup.exe")
                    || asset.name.ends_with("-windows-x64-setup-unsigned.exe")
            }
            "windows-x64-portable" => {
                asset.name.ends_with("-windows-x64-portable.zip")
                    || asset.name.ends_with("-windows-x64-portable-unsigned.zip")
            }
            "windows-arm64-setup" => {
                asset.name.ends_with("-windows-arm64-setup.exe")
                    || asset.name.ends_with("-windows-arm64-setup-unsigned.exe")
            }
            "windows-arm64-portable" => {
                asset.name.ends_with("-windows-arm64-portable.zip")
                    || asset.name.ends_with("-windows-arm64-portable-unsigned.zip")
            }
            "linux-amd64" => asset.name.ends_with("_amd64.deb"),
            _ => false,
        });
        let asset = matches.next()?;
        matches.next().is_none().then_some(asset)
    }
    pub fn localized_notes(&self, chinese: bool) -> String {
        let text = self.notes.replace("\r\n", "\n");
        let section = |name: &str| -> Option<Vec<&str>> {
            let mut lines = text.lines();
            lines.find(|l| {
                l.strip_prefix("##")
                    .is_some_and(|s| s.starts_with(char::is_whitespace) && s.trim() == name)
            })?;
            Some(lines.take_while(|l| !l.starts_with("## ")).collect())
        };
        let first = if chinese { "中文" } else { "English" };
        section(first)
            .or_else(|| section(if chinese { "English" } else { "中文" }))
            .unwrap_or_else(|| text.lines().collect())
            .join("\n")
            .trim()
            .to_owned()
    }
}
impl ReleaseAsset {
    fn parse(row: &Value, tag: &str, version: &str) -> Option<Self> {
        let name = row["name"].as_str()?;
        let build = if let Some(tail) = name.strip_prefix(&format!("HentaiPark-{version}-")) {
            let (build, package) = tail.split_once('-')?;
            if !matches!(
                package,
                "android-arm64-v8a.apk"
                    | "android-armeabi-v7a.apk"
                    | "android-x86_64.apk"
                    | "android-universal.apk"
                    | "windows-x64-setup.exe"
                    | "windows-x64-setup-unsigned.exe"
                    | "windows-x64-portable.zip"
                    | "windows-x64-portable-unsigned.zip"
                    | "windows-arm64-setup.exe"
                    | "windows-arm64-setup-unsigned.exe"
                    | "windows-arm64-portable.zip"
                    | "windows-arm64-portable-unsigned.zip"
                    | "ios-arm64-unsigned.ipa"
                    | "macos-universal-unsigned.pkg"
                    | "macos-universal-adhoc.zip"
            ) {
                return None;
            }
            build
        } else {
            name.strip_prefix(&format!("hentai-park_{version}-"))?
                .strip_suffix("_amd64.deb")?
        };
        if build.is_empty() || !build.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let url = format!("{GITHUB}/download/{tag}/{name}");
        let size = row["size"]
            .as_u64()
            .filter(|v| (1..=2_147_483_648).contains(v))?;
        let sha256 = row["digest"].as_str()?.strip_prefix("sha256:")?;
        if row["browser_download_url"] != url
            || sha256.len() != 64
            || !sha256.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return None;
        }
        Some(Self {
            name: name.into(),
            url,
            size,
            sha256: sha256.to_ascii_lowercase(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn release(tag: &str, prerelease: bool) -> Value {
        json!({
            "draft": false,
            "prerelease": prerelease,
            "tag_name": tag,
            "html_url": format!("https://github.com/twobirdsfly/Hentai-Park/releases/tag/{tag}"),
            "body": "## 中文\n\n### 改进\n\n- test",
            "assets": []
        })
    }

    #[test]
    fn ignores_prerelease_for_stable_update_checks() {
        assert!(Release::parse(&release("v0.17.3", true), "0.15.6")
            .unwrap()
            .is_none());
    }

    #[test]
    fn reports_a_lower_stable_release_for_a_prerelease_install() {
        let found = Release::parse(&release("v0.15.6", false), "0.17.3+94")
            .unwrap()
            .expect("stable release should be reported");
        assert!(found.downgrade);
        assert_eq!(found.version, "0.15.6");
    }

    #[test]
    fn ignores_build_metadata_when_versions_match() {
        assert!(Release::parse(&release("v0.17.3", false), "0.17.3+94")
            .unwrap()
            .is_none());
    }

    #[test]
    fn parses_prerelease_candidates_for_manual_comparison() {
        let found = Release::parse_any(&release("v0.18.0-rc.1", true), "0.17.3")
            .unwrap()
            .expect("pre-release candidate");
        assert!(found.prerelease);
        assert!(!found.downgrade);
    }
}
