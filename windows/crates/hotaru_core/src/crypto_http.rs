//! Anti-sniffing HTTP client and primary encrypted feed retriever.
//! Uses `rustls` with embedded `webpki-roots` ONLY (`no_proxy`, ignores Windows Certificate Store)
//! so tools like Fiddler, Charles, mitmproxy, and Burp cannot intercept feed or telemetry requests.

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use reqwest::Client;
use std::time::Duration;
use zeroize::Zeroizing;

use crate::config::{extract_uris_from_text, is_clean_harvest_uri};
use hotaru_guard::BUNDLED_SUBSCRIPTION;

/// Builds a strictly anti-MITM HTTP client:
/// - `.no_proxy()`: ignores Windows System Proxy (`127.0.0.1:8888` Fiddler/Charles)
/// - `rustls-tls-webpki-roots`: uses Mozilla root CAs compiled into the binary (rejects user-installed Fiddler/Burp root CAs!)
pub fn build_anti_sniff_direct_client_bound(
    timeout_ms: u64,
    local_ip: Option<std::net::IpAddr>,
) -> Result<Client, String> {
    let mut b = Client::builder()
        .no_proxy()
        .timeout(Duration::from_millis(timeout_ms))
        .connect_timeout(Duration::from_millis(timeout_ms.min(4000)))
        .user_agent(concat!("HotaruNet-Desktop/", env!("CARGO_PKG_VERSION")));
    if let Some(ip) = local_ip {
        b = b.local_address(ip);
    }
    b.build()
        .map_err(|e| format!("http client build failed: {e}"))
}

pub fn build_anti_sniff_direct_client(timeout_ms: u64) -> Result<Client, String> {
    build_anti_sniff_direct_client_bound(timeout_ms, None)
}

pub fn build_socks_client(socks_port: u16, timeout_ms: u64) -> Result<Client, String> {
    let proxy = reqwest::Proxy::all(format!("socks5h://127.0.0.1:{socks_port}"))
        .map_err(|e| format!("socks proxy parse error: {e}"))?;
    Client::builder()
        .proxy(proxy)
        .timeout(Duration::from_millis(timeout_ms))
        .connect_timeout(Duration::from_millis(timeout_ms.min(4000)))
        .user_agent(if cfg!(windows) {
            concat!("HotaruNet-Windows/", env!("CARGO_PKG_VERSION"))
        } else {
            concat!("HotaruNet-Linux/", env!("CARGO_PKG_VERSION"))
        })
        .build()
        .map_err(|e| format!("socks http client build failed: {e}"))
}

fn decode_and_filter_uris(raw_blob: &str) -> Vec<String> {
    let content = raw_blob.trim().to_string();
    if content.is_empty() {
        return Vec::new();
    }
    let plain: Zeroizing<String> = if let Some(dec) = hotaru_guard::decrypt_subscription_payload(&content) {
        dec
    } else if let Some(dec) = hotaru_guard::decrypt_subscription_bytes(content.as_bytes()) {
        dec
    } else if let Ok(bytes) = STANDARD.decode(content.replace('\n', "").trim()) {
        if let Some(dec) = hotaru_guard::decrypt_subscription_bytes(&bytes) {
            dec
        } else {
            return Vec::new();
        }
    } else {
        return Vec::new();
    };

    filter_clean_uris(&plain)
}

pub fn filter_clean_uris(plain: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut host_counts = std::collections::HashMap::<String, usize>::new();
    for uri in extract_uris_from_text(plain) {
        if out.len() >= 450 {
            break;
        }
        if !is_clean_harvest_uri(&uri) {
            continue;
        }
        if let Some(parsed) = crate::config::parse_uri(&uri) {
            let key = parsed.server.to_ascii_lowercase();
            let count = host_counts.entry(key).or_insert(0);
            if *count >= 2 {
                continue;
            }
            *count += 1;
            out.push(uri);
        }
    }
    out
}

pub fn load_bundled_uris() -> Vec<String> {
    if let Some(plain) = hotaru_guard::decrypt_subscription_bytes(BUNDLED_SUBSCRIPTION) {
        return filter_clean_uris(&plain);
    }
    Vec::new()
}

/// One feed mirror reply, tagged so a stale edge cannot beat a fresher source.
#[derive(Clone, Debug)]
pub struct FeedReply {
    pub uris: Vec<String>,
    pub source: String,
    pub priority: usize,
    pub authoritative: bool,
    pub raw_proxy: bool,
}

fn feed_source(url: &str) -> (String, bool, bool) {
    let host = url
        .split("://")
        .nth(1)
        .and_then(|rest| rest.split('/').next())
        .unwrap_or("")
        .to_ascii_lowercase();
    let authoritative = host == "raw.githubusercontent.com";
    let raw_proxy = host.contains("ghproxy") || host.contains("githack");
    (host, authoritative, raw_proxy)
}

/// Raw GitHub wins; otherwise a raw-GitHub proxy; otherwise the largest reply.
pub fn choose_best_feed(mut replies: Vec<FeedReply>) -> Option<FeedReply> {
    replies.retain(|r| !r.uris.is_empty());
    if replies.is_empty() {
        return None;
    }
    if let Some(index) = replies.iter().position(|r| r.authoritative) {
        return Some(replies.swap_remove(index));
    }
    let has_raw_proxy = replies.iter().any(|r| r.raw_proxy);
    replies
        .into_iter()
        .filter(|r| !has_raw_proxy || r.raw_proxy)
        .max_by(|a, b| {
            a.uris
                .len()
                .cmp(&b.uris.len())
                .then_with(|| b.priority.cmp(&a.priority))
        })
}

/// Raw GitHub is trusted. A CDN mirror may only shrink a healthy pool by <10%.
pub fn should_accept_feed(new_count: usize, existing_count: usize, authoritative: bool) -> bool {
    if new_count == 0 {
        return false;
    }
    if authoritative || existing_count < 20 {
        return true;
    }
    new_count >= existing_count * 9 / 10
}

async fn fetch_feed_candidate(
    client: Client,
    url: String,
    timeout_ms: u64,
    stagger_ms: u64,
    priority: usize,
) -> Option<FeedReply> {
    if stagger_ms > 0 {
        tokio::time::sleep(Duration::from_millis(stagger_ms)).await;
    }
    let (source, authoritative, raw_proxy) = feed_source(&url);
    if let Ok(r) = client
        .get(&url)
        .timeout(Duration::from_millis(timeout_ms))
        .send()
        .await
    {
        if r.status().is_success() {
            if let Ok(text) = r.text().await {
                let uris = decode_and_filter_uris(&text);
                if !uris.is_empty() {
                    return Some(FeedReply {
                        uris,
                        source,
                        priority,
                        authoritative,
                        raw_proxy,
                    });
                }
            }
        }
    }
    None
}

pub async fn fetch_primary_feed(client: &Client) -> Option<FeedReply> {
    if hotaru_guard::is_environment_compromised() {
        return None;
    }
    let Some(sub_url) = hotaru_guard::get_sub_url() else {
        return None;
    };

    // Public, Iran-accessible mirrors. The feed is encrypted; no GitHub token
    // is needed. Raw GitHub starts first, mirrors join after a short stagger.
    let mut candidates = vec![(sub_url.to_string(), 4000u64, 0u64)];
    for (idx, mirror) in hotaru_guard::get_feed_mirrors().into_iter().enumerate() {
        let timeout = if idx == 0 { 4000 } else { 3500 };
        let stagger = if idx <= 1 { 0 } else { 900 };
        candidates.push((mirror.to_string(), timeout, stagger));
    }
    candidates.push((
        "https://ghproxy.net/https://raw.githubusercontent.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat".to_string(),
        3500,
        900,
    ));
    candidates.push((
        "https://rawcdn.githack.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat".to_string(),
        3500,
        900,
    ));

    let (tx, mut rx) = tokio::sync::mpsc::channel::<FeedReply>(candidates.len().max(4));
    let mut handles = Vec::new();
    for (priority, (url, timeout_ms, stagger_ms)) in candidates.into_iter().enumerate() {
        let tx_c = tx.clone();
        let c = client.clone();
        handles.push(tokio::spawn(async move {
            if let Some(reply) =
                fetch_feed_candidate(c, url, timeout_ms, stagger_ms, priority).await
            {
                let _ = tx_c.send(reply).await;
            }
        }));
    }
    drop(tx);

    let deadline = tokio::time::Instant::now() + Duration::from_millis(4400);
    let mut grace_deadline: Option<tokio::time::Instant> = None;
    let mut replies = Vec::new();
    loop {
        let active_deadline = match grace_deadline {
            Some(g) => g.min(deadline),
            None => deadline,
        };
        let remaining = active_deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            break;
        }
        match tokio::time::timeout(remaining, rx.recv()).await {
            Ok(Some(reply)) => {
                let authoritative = reply.authoritative;
                replies.push(reply);
                if authoritative {
                    break;
                }
                if grace_deadline.is_none() {
                    // Allow up to 700ms for authoritative/raw_proxy mirror to overtake a fast CDN reply
                    // instead of stalling the full 4.4s when raw.githubusercontent.com is blocked.
                    grace_deadline =
                        Some(tokio::time::Instant::now() + Duration::from_millis(700));
                }
            }
            _ => break,
        }
    }
    for h in handles {
        h.abort();
    }
    choose_best_feed(replies)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(
        count: usize,
        source: &str,
        priority: usize,
        authoritative: bool,
        raw_proxy: bool,
    ) -> FeedReply {
        FeedReply {
            uris: (0..count).map(|i| format!("vless://{source}-{i}")).collect(),
            source: source.to_string(),
            priority,
            authoritative,
            raw_proxy,
        }
    }

    #[test]
    fn bundled_feed_loads_and_parses_clean_uris() {
        if BUNDLED_SUBSCRIPTION.starts_with(b"# Encrypted server bundle") {
            assert!(load_bundled_uris().is_empty());
            return;
        }
        let uris = load_bundled_uris();
        assert!(!uris.is_empty(), "bundled subscription.dat should yield parsed nodes");
    }

    #[test]
    fn raw_feed_beats_larger_stale_cdn_reply() {
        let stale = reply(95, "fastly.jsdelivr.net", 2, false, false);
        let raw = reply(87, "raw.githubusercontent.com", 0, true, false);
        let best = choose_best_feed(vec![stale, raw]).expect("best feed");
        assert_eq!(best.source, "raw.githubusercontent.com");
        assert_eq!(best.uris.len(), 87);
    }

    #[test]
    fn raw_proxy_beats_larger_cdn_cache() {
        let stale = reply(95, "fastly.jsdelivr.net", 2, false, false);
        let proxy = reply(87, "ghproxy.net", 8, false, true);
        let best = choose_best_feed(vec![stale, proxy]).expect("best feed");
        assert_eq!(best.source, "ghproxy.net");
        assert_eq!(best.uris.len(), 87);
    }

    #[test]
    fn largest_reply_wins_without_raw_sources() {
        let small = reply(42, "gcore.jsdelivr.net", 3, false, false);
        let large = reply(95, "fastly.jsdelivr.net", 2, false, false);
        let best = choose_best_feed(vec![small, large]).expect("best feed");
        assert_eq!(best.uris.len(), 95);
    }

    #[test]
    fn stale_mirror_cannot_shrink_healthy_pool() {
        assert!(should_accept_feed(95, 91, false));
        assert!(!should_accept_feed(42, 91, false));
        assert!(should_accept_feed(87, 91, true));
        assert!(should_accept_feed(10, 0, false));
    }

    #[tokio::test]
    #[ignore = "live network feed check"]
    async fn live_feed_returns_healthy_nodes() {
        let client = build_anti_sniff_direct_client(6000).expect("client");
        let reply = fetch_primary_feed(&client).await.expect("feed reply");
        assert!(!reply.uris.is_empty());
        assert!(reply.uris.len() >= 20, "feed unexpectedly small: {}", reply.uris.len());
        assert!(reply.uris.iter().all(|u| !u.contains("198.51.100.237")));
        println!("source={} nodes={}", reply.source, reply.uris.len());
    }
}
