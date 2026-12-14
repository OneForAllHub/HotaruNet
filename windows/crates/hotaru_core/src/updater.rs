//! Silent GitHub Release Update Checker (`UpdateCheckerManager.kt` port).
//! Uses anti-sniffing `rustls + webpki-roots` HTTP clients and `hotaru_guard::get_app_api_url()`.

use serde::{Deserialize, Serialize};
use std::time::Duration;

use crate::crypto_http::{build_anti_sniff_direct_client_bound, build_socks_client};
use crate::network::detect_physical_network;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct UpdateCheckResult {
    pub has_update: bool,
    pub latest_version: String,
    pub release_page_url: String,
    pub release_notes: String,
    pub checked_ok: bool,
}

#[derive(Deserialize)]
struct GithubRelease {
    tag_name: Option<String>,
    html_url: Option<String>,
    body: Option<String>,
}

pub fn normalize_version_tag(raw: &str) -> String {
    let stripped = raw.trim().trim_start_matches(['v', 'V']);
    let mut digits = String::new();
    for ch in stripped.chars() {
        if ch.is_ascii_digit() || ch == '.' {
            digits.push(ch);
        } else if !digits.is_empty() {
            break;
        }
    }
    if digits.is_empty() {
        stripped.to_string()
    } else {
        digits.trim_end_matches('.').to_string()
    }
}

pub fn compare_versions(v1: &str, v2: &str) -> std::cmp::Ordering {
    let p1: Vec<u64> = normalize_version_tag(v1)
        .split('.')
        .filter_map(|s| s.parse().ok())
        .collect();
    let p2: Vec<u64> = normalize_version_tag(v2)
        .split('.')
        .filter_map(|s| s.parse().ok())
        .collect();
    let len = p1.len().max(p2.len());
    for i in 0..len {
        let a = *p1.get(i).unwrap_or(&0);
        let b = *p2.get(i).unwrap_or(&0);
        if a != b {
            return a.cmp(&b);
        }
    }
    std::cmp::Ordering::Equal
}

pub fn is_permitted_release_page_url(raw_url: &str, repo_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if trimmed.is_empty()
        || trimmed.chars().any(|c| c.is_whitespace() || c.is_control())
        || trimmed.contains('@')
        || trimmed.contains("..")
        || trimmed.contains('\\')
    {
        return false;
    }
    let repo_base = repo_url.trim_end_matches('/');
    trimmed == repo_base || trimmed.starts_with(&format!("{repo_base}/"))
}

pub fn parse_release_response(body: &str, current_version: &str) -> UpdateCheckResult {
    let Ok(rel) = serde_json::from_str::<GithubRelease>(body) else {
        return UpdateCheckResult {
            has_update: false,
            checked_ok: false,
            ..Default::default()
        };
    };
    let Some(tag) = rel.tag_name.as_deref().map(str::trim).filter(|s| !s.is_empty()) else {
        return UpdateCheckResult {
            has_update: false,
            checked_ok: true,
            ..Default::default()
        };
    };
    let latest = normalize_version_tag(tag);
    let repo_url = hotaru_guard::get_app_repo_url();
    let release_page = rel
        .html_url
        .filter(|s| is_permitted_release_page_url(s, &repo_url))
        .unwrap_or_else(|| format!("{}/releases/latest", repo_url.trim_end_matches('/')));
    let release_notes = rel.body.unwrap_or_default();

    let newer = compare_versions(&latest, current_version) == std::cmp::Ordering::Greater;
    UpdateCheckResult {
        has_update: newer,
        latest_version: latest,
        release_page_url: release_page,
        release_notes,
        checked_ok: true,
    }
}

pub async fn check_for_update_silently(socks_port: Option<u16>) -> UpdateCheckResult {
    if hotaru_guard::is_environment_compromised() {
        return UpdateCheckResult::default();
    }
    let Some(api_base) = hotaru_guard::get_app_api_url() else {
        return UpdateCheckResult::default();
    };
    let url = format!("{}/latest", api_base.trim_end_matches('/'));
    let local_ip = detect_physical_network()
        .local_ipv4
        .map(std::net::IpAddr::V4);

    let mut clients = Vec::new();
    if let Ok(c) = build_anti_sniff_direct_client_bound(5000, local_ip) {
        clients.push(c);
    }
    if let Some(port) = socks_port.filter(|p| *p > 0) {
        if let Ok(c) = build_socks_client(port, 5000) {
            clients.push(c);
        }
    }

    for client in clients {
        if let Ok(Ok(resp)) = tokio::time::timeout(
            Duration::from_secs(6),
            client
                .get(&url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", format!("HotaruNet/{}", env!("CARGO_PKG_VERSION")))
                .send(),
        )
        .await
        {
            if resp.status().is_success() {
                if let Ok(body) = resp.text().await {
                    let parsed = parse_release_response(&body, env!("CARGO_PKG_VERSION"));
                    if parsed.checked_ok {
                        return parsed;
                    }
                }
            }
        }
    }
    UpdateCheckResult::default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_release_versions_accurately() {
        assert_eq!(
            compare_versions("v2.4.0", "2.3.44"),
            std::cmp::Ordering::Greater
        );
        assert_eq!(
            compare_versions("v2.3.44", "2.3.43"),
            std::cmp::Ordering::Greater
        );
        assert_eq!(
            compare_versions("v2.3.44", "2.3.44"),
            std::cmp::Ordering::Equal
        );
        assert_eq!(
            compare_versions("2.3.40", "2.3.44"),
            std::cmp::Ordering::Less
        );
    }

    #[test]
    fn parses_github_release_json() {
        let json = r#"{"tag_name":"v2.3.44","html_url":"https://github.com/OneForAllHub/HotaruNet/releases/tag/v2.3.44","body":"Autonomous improvements"}"#;
        let res = parse_release_response(json, "2.3.43");
        assert!(res.checked_ok);
        assert!(res.has_update);
        assert_eq!(res.latest_version, "2.3.44");
        assert_eq!(res.release_notes, "Autonomous improvements");
        assert_eq!(
            res.release_page_url,
            "https://github.com/OneForAllHub/HotaruNet/releases/tag/v2.3.44"
        );
    }

    #[test]
    fn rejects_spoofed_release_page_prefix_urls() {
        let repo = "https://github.com/OneForAllHub/HotaruNet";
        assert!(!is_permitted_release_page_url(
            "https://github.com/OneForAllHub/HotaruNet.evil.com/releases/tag/v9.9.9",
            repo
        ));
        assert!(!is_permitted_release_page_url(
            "https://github.com/OneForAllHub/HotaruNetFake",
            repo
        ));
        assert!(!is_permitted_release_page_url(
            "https://github.com/OneForAllHub/HotaruNet/../../evil",
            repo
        ));
        let spoofed_json = r#"{"tag_name":"v2.9.0","html_url":"https://github.com/OneForAllHub/HotaruNet.evil.com/phish","body":"fake"}"#;
        let res = parse_release_response(spoofed_json, "2.3.48");
        assert!(res.has_update);
        assert_eq!(
            res.release_page_url,
            "https://github.com/OneForAllHub/HotaruNet/releases/latest"
        );
    }
}
