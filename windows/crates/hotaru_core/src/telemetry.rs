//! Privacy-preserving live presence & delta-byte telemetry client (`HotaruCommunityCounter` port).
//! Uses HMAC-SHA256 via `hotaru_guard` and anti-sniffing `rustls + webpki-roots` HTTP clients.

use hmac::{Hmac, Mac};
use serde::Deserialize;
use sha2::Sha256;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::crypto_http::{build_anti_sniff_direct_client_bound, build_socks_client};
use crate::network::detect_physical_network;
use crate::storage::{mutate_state, with_state};

type HmacSha256 = Hmac<Sha256>;

const MAX_SINGLE_DELTA_BYTES: u64 = 20 * 1024 * 1024 * 1024;

/// A server observation older than this is still shown, but the UI labels it as
/// last-known instead of live. Supabase is often unreachable from an unconnected
/// Iranian ISP, so a cached value must never masquerade as a live figure.
pub const COUNT_FRESH_WINDOW_MS: u64 = 180_000;

static SELF_CONNECTED: AtomicBool = AtomicBool::new(false);
static SERVER_ONLINE: AtomicU64 = AtomicU64::new(0);
static SERVER_ONLINE_AT_MS: AtomicU64 = AtomicU64::new(0);
static LAST_ACCOUNTED_BYTES: AtomicU64 = AtomicU64::new(0);
static TELEMETRY_BACKOFF_UNTIL_MS: AtomicU64 = AtomicU64::new(0);
static BATCH_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

fn is_in_backoff() -> bool {
    now_ms() < TELEMETRY_BACKOFF_UNTIL_MS.load(Ordering::Relaxed)
}

fn parse_retry_after_ms(header: Option<&str>) -> u64 {
    let sec = header
        .and_then(|s| s.trim().parse::<u64>().ok())
        .filter(|&s| s > 0)
        .unwrap_or(300);
    (sec.saturating_mul(1000)).clamp(60_000, 900_000)
}

fn record_server_http_status(status: u16, retry_after: Option<&str>) {
    if matches!(status, 402 | 429 | 503) {
        let wait_ms = parse_retry_after_ms(retry_after);
        TELEMETRY_BACKOFF_UNTIL_MS.store(now_ms().saturating_add(wait_ms), Ordering::Relaxed);
    }
}

#[derive(Deserialize)]
struct StatsResp {
    #[serde(rename = "onlineUsers")]
    online_users: Option<u64>,
    value: Option<u64>,
}

pub fn sign_payload(secret: &str, message: &str) -> String {
    let mut mac = HmacSha256::new_from_slice(secret.as_bytes()).expect("HMAC accepts any key length");
    mac.update(message.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

pub fn calculate_effective_count(self_connected: bool, server_total: u64) -> u64 {
    if self_connected {
        server_total.max(1)
    } else {
        server_total
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn is_online_count_fresh(updated_at_ms: u64, now_ms: u64) -> bool {
    updated_at_ms > 0 && now_ms >= updated_at_ms && now_ms - updated_at_ms <= COUNT_FRESH_WINDOW_MS
}

pub fn current_online_updated_at_ms() -> u64 {
    let mem = SERVER_ONLINE_AT_MS.load(Ordering::Relaxed);
    if mem > 0 {
        mem
    } else {
        with_state(|s| s.live_online_updated_at_ms)
    }
}

fn should_keep_previous_online(online: u64, self_connected: bool, previous: u64) -> bool {
    online == 0 && self_connected && previous > 0
}

fn apply_server_online(online: u64) {
    let observed_at = now_ms();
    // A connected client is always part of the server total, so a lone zero is an
    // incomplete observation (cold DB / race), not "everyone else vanished".
    let keep_previous = should_keep_previous_online(
        online,
        SELF_CONNECTED.load(Ordering::Relaxed),
        SERVER_ONLINE.load(Ordering::Relaxed),
    );
    SERVER_ONLINE_AT_MS.store(observed_at, Ordering::Relaxed);
    mutate_state(|s| {
        s.live_online_updated_at_ms = observed_at;
        if !keep_previous {
            s.live_online = online;
        }
    });
    if !keep_previous {
        SERVER_ONLINE.store(online, Ordering::Relaxed);
    }
}

pub fn current_effective_count() -> u64 {
    let cached = SERVER_ONLINE.load(Ordering::Relaxed);
    let effective_server = if cached > 0 {
        cached
    } else {
        with_state(|s| s.live_online)
    };
    calculate_effective_count(SELF_CONNECTED.load(Ordering::Relaxed), effective_server)
}

pub fn set_self_connected(connected: bool) {
    SELF_CONNECTED.store(connected, Ordering::Relaxed);
    if !connected {
        LAST_ACCOUNTED_BYTES.store(0, Ordering::Relaxed);
    }
}

fn consume_session_delta(current_session_total: u64) -> u64 {
    let _guard = BATCH_LOCK.get_or_init(|| Mutex::new(())).lock().unwrap();
    let prev = LAST_ACCOUNTED_BYTES.load(Ordering::Relaxed);
    if current_session_total > prev {
        LAST_ACCOUNTED_BYTES.store(current_session_total, Ordering::Relaxed);
        current_session_total - prev
    } else {
        0
    }
}

fn prepare_inflight_batch(additional_delta: u64) -> (String, u64, u64) {
    let _guard = BATCH_LOCK.get_or_init(|| Mutex::new(())).lock().unwrap();
    mutate_state(|s| {
        let pending = s.pending_bytes.saturating_add(additional_delta);
        if s.inflight_seq > 0 && s.inflight_bytes > 0 {
            s.pending_bytes = pending;
            return (s.client_id.clone(), s.inflight_seq, s.inflight_bytes);
        }
        let send_bytes = pending.min(MAX_SINGLE_DELTA_BYTES);
        s.telemetry_seq = s.telemetry_seq.saturating_add(1);
        let next_seq = s.telemetry_seq;
        if send_bytes > 0 {
            s.pending_bytes = pending - send_bytes;
            s.inflight_seq = next_seq;
            s.inflight_bytes = send_bytes;
        } else {
            s.pending_bytes = pending;
            s.inflight_seq = 0;
            s.inflight_bytes = 0;
        }
        (s.client_id.clone(), next_seq, send_bytes)
    })
}

fn ack_inflight_batch(seq: u64, online: u64) {
    let _guard = BATCH_LOCK.get_or_init(|| Mutex::new(())).lock().unwrap();
    apply_server_online(online);
    mutate_state(|s| {
        if s.inflight_seq == seq {
            s.inflight_seq = 0;
            s.inflight_bytes = 0;
        }
    });
}

fn parse_online(body: &str) -> Option<u64> {
    let parsed: StatsResp = serde_json::from_str(body).ok()?;
    parsed.online_users.or(parsed.value)
}

fn build_telemetry_clients(socks_port: Option<u16>, timeout_ms: u64) -> Vec<reqwest::Client> {
    let mut clients = Vec::new();
    if let Some(port) = socks_port.filter(|p| *p > 0) {
        if let Ok(c) = build_socks_client(port, timeout_ms) {
            clients.push(c);
        }
    }
    let local_ip = detect_physical_network()
        .local_ipv4
        .map(std::net::IpAddr::V4);
    if let Ok(c) = build_anti_sniff_direct_client_bound(timeout_ms, local_ip) {
        clients.push(c);
    }
    clients
}

pub async fn send_beat(session_total_bytes: u64, socks_port: Option<u16>) -> Option<u64> {
    if is_in_backoff() || hotaru_guard::is_environment_compromised() {
        return None;
    }
    let base_url = hotaru_guard::get_telemetry_url()?;
    let secret = hotaru_guard::get_telemetry_secret()?;
    let url = format!("{}/v1/beat", base_url.trim_end_matches('/'));

    let delta = consume_session_delta(session_total_bytes);
    let (cid, seq, send_bytes) = prepare_inflight_batch(delta);
    let sig = sign_payload(&secret, &format!("beat:{cid}:{seq}:{send_bytes}"));
    let payload = serde_json::json!({
        "cid": cid,
        "seq": seq,
        "delta": send_bytes,
        "platform": if cfg!(windows) { "windows" } else { "linux" },
        "ver": env!("CARGO_PKG_VERSION"),
    });

    for client in build_telemetry_clients(socks_port, 5000) {
        if let Ok(resp) = client
            .post(&url)
            .header("User-Agent", "HotaruNet/2.3")
            .header("X-Hotaru-Sig", &sig)
            .json(&payload)
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(text) = resp.text().await {
                    if let Some(online) = parse_online(&text) {
                        ack_inflight_batch(seq, online);
                        return Some(online);
                    }
                }
            } else {
                let st = resp.status().as_u16();
                let ra = resp
                    .headers()
                    .get("retry-after")
                    .and_then(|v| v.to_str().ok())
                    .map(str::to_string);
                record_server_http_status(st, ra.as_deref());
                if st >= 400 {
                    break;
                }
            }
        }
    }
    None
}

pub async fn send_leave(final_session_bytes: u64, socks_port: Option<u16>) {
    set_self_connected(false);
    let Some(base_url) = hotaru_guard::get_telemetry_url() else {
        return;
    };
    let Some(secret) = hotaru_guard::get_telemetry_secret() else {
        return;
    };
    let url = format!("{}/v1/leave", base_url.trim_end_matches('/'));
    let delta = consume_session_delta(final_session_bytes);
    let (cid, seq, send_bytes) = prepare_inflight_batch(delta);
    let sig = sign_payload(&secret, &format!("leave:{cid}:{seq}:{send_bytes}"));
    let payload = serde_json::json!({
        "cid": cid,
        "seq": seq,
        "delta": send_bytes,
        "platform": if cfg!(windows) { "windows" } else { "linux" },
        "ver": env!("CARGO_PKG_VERSION"),
    });

    for client in build_telemetry_clients(socks_port, 3000) {
        if let Ok(resp) = client
            .post(&url)
            .header("User-Agent", "HotaruNet/2.3")
            .header("X-Hotaru-Sig", &sig)
            .json(&payload)
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(text) = resp.text().await {
                    if let Some(online) = parse_online(&text) {
                        ack_inflight_batch(seq, online);
                        return;
                    }
                }
            } else if resp.status().as_u16() >= 400 {
                break;
            }
        }
    }
}

pub fn adopt_client_identity(cid: Option<String>, seq: Option<u64>) {
    let clean_cid = cid.map(|c| c.trim().to_string()).filter(|c| c.len() >= 8 && c.len() <= 64);
    let min_seq = seq.unwrap_or(0);
    if clean_cid.is_none() && min_seq == 0 {
        return;
    }
    let _guard = BATCH_LOCK.get_or_init(|| Mutex::new(())).lock().unwrap();
    mutate_state(|s| {
        if let Some(new_cid) = clean_cid {
            if s.client_id != new_cid {
                s.client_id = new_cid;
                s.telemetry_seq = min_seq;
                s.inflight_seq = 0;
                s.inflight_bytes = 0;
            } else if min_seq > s.telemetry_seq {
                s.telemetry_seq = min_seq;
            }
        } else if min_seq > s.telemetry_seq {
            s.telemetry_seq = min_seq;
        }
    });
}

pub fn build_stats_url(base_url: &str, cid: &str, via_proxy: bool) -> String {
    let base = base_url.trim_end_matches('/');
    if via_proxy {
        format!("{base}/v1/stats?cid={cid}&via=proxy")
    } else {
        format!("{base}/v1/stats?cid={cid}")
    }
}

pub async fn refresh_stats(use_proxy: bool, socks_port: Option<u16>) -> Option<u64> {
    if is_in_backoff() || hotaru_guard::is_environment_compromised() {
        return None;
    }
    let base_url = hotaru_guard::get_telemetry_url()?;
    let secret = hotaru_guard::get_telemetry_secret()?;
    let cid = with_state(|s| s.client_id.clone());
    let sig = sign_payload(&secret, &format!("stats:{cid}"));
    let port = if use_proxy { socks_port.filter(|p| *p > 0) } else { None };
    let url = build_stats_url(&base_url, &cid, port.is_some());

    for client in build_telemetry_clients(port, 4500) {
        if let Ok(resp) = client
            .get(&url)
            .header("User-Agent", "HotaruNet/2.3")
            .header("X-Hotaru-Sig", &sig)
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(text) = resp.text().await {
                    if let Some(online) = parse_online(&text) {
                        apply_server_online(online);
                        return Some(online);
                    }
                }
            } else {
                let st = resp.status().as_u16();
                let ra = resp
                    .headers()
                    .get("retry-after")
                    .and_then(|v| v.to_str().ok())
                    .map(str::to_string);
                record_server_http_status(st, ra.as_deref());
                if st >= 400 {
                    break;
                }
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hmac_signature_is_deterministic_hex() {
        let sig = sign_payload("test-secret", "beat:abc:1:0");
        assert_eq!(sig.len(), 64);
        assert_eq!(sig, sign_payload("test-secret", "beat:abc:1:0"));
    }

    #[test]
    fn effective_count_floors_to_one_when_connected() {
        assert_eq!(calculate_effective_count(false, 0), 0);
        assert_eq!(calculate_effective_count(true, 0), 1);
        assert_eq!(calculate_effective_count(true, 15), 15);
    }

    #[test]
    fn freshness_window_marks_cached_counts_stale() {
        let now = 1_800_000_000_000u64;
        assert!(!is_online_count_fresh(0, now));
        assert!(is_online_count_fresh(now - 1_000, now));
        assert!(is_online_count_fresh(now - COUNT_FRESH_WINDOW_MS, now));
        assert!(!is_online_count_fresh(now - COUNT_FRESH_WINDOW_MS - 1, now));
    }

    #[test]
    fn connected_session_keeps_last_count_on_incomplete_zero() {
        assert!(should_keep_previous_online(0, true, 12));
        assert!(!should_keep_previous_online(0, false, 12));
        assert!(!should_keep_previous_online(0, true, 0));
        assert!(!should_keep_previous_online(3, true, 12));
    }

    #[test]
    fn stats_url_marks_proxied_queries() {
        assert_eq!(
            build_stats_url("https://demo.supabase.co/functions/v1/hotaru-telemetry/", "cid_1234", false),
            "https://demo.supabase.co/functions/v1/hotaru-telemetry/v1/stats?cid=cid_1234"
        );
        assert_eq!(
            build_stats_url("https://demo.supabase.co/functions/v1/hotaru-telemetry", "cid_1234", true),
            "https://demo.supabase.co/functions/v1/hotaru-telemetry/v1/stats?cid=cid_1234&via=proxy"
        );
    }

    #[test]
    fn retry_after_backoff_is_bounded() {
        assert_eq!(parse_retry_after_ms(None), 300_000);
        assert_eq!(parse_retry_after_ms(Some("15")), 60_000);
        assert_eq!(parse_retry_after_ms(Some("3600")), 900_000);
        assert_eq!(parse_retry_after_ms(Some("180")), 180_000);
    }
}
