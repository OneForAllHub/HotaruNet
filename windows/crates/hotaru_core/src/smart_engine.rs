//! Autonomous Smart Auto-Pilot Engine (`HotaruSmartEngine.kt` port).
//! Ranks nodes per user network, performs 32-concurrent Stage 1 TCP filtering,
//! stratified 32 KiB in-memory Xray throughput probing, CloudRecovery, and Dedicated WARP fallback.

use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{Mutex, Semaphore};
use zeroize::Zeroizing;

use crate::config::{build_probe_config_json, parse_uri, ConfigType, ProfileItem, TransportTier};
use crate::crypto_http::{
    build_anti_sniff_direct_client_bound, fetch_primary_feed, load_bundled_uris, should_accept_feed,
};
use crate::ffi_core::CoreLibrary;
use crate::health_policy::{
    bytes_per_second, compare_quality, is_fast, is_fresh, recent_samples, throughput_quality,
    ThroughputSample, MEASUREMENT_TTL_MS, MIN_PAYLOAD_BYTES,
};
use crate::network::{detect_physical_network, NetworkKind, PhysicalNetworkInfo};
use crate::storage::{mutate_state, with_state, TierNetworkStat, TunnelEvidence};

const SCAN_TOTAL_BUDGET_MS: u64 = 75_000;
const GATE_FALLBACK_POOL_SIZE: usize = 12;
const PROBE_ATTEMPT_TIMEOUT_MS: i32 = 5_500;

fn probe_concurrency(cores: usize) -> usize {
    cores.clamp(4, 12)
}

fn remaining_budget_ms(started_ms: u64, now_ms: u64, budget_ms: u64) -> u64 {
    budget_ms.saturating_sub(now_ms.saturating_sub(started_ms))
}

fn minimum_wave_budget_ms(probe_timeout_ms: u64) -> u64 {
    probe_timeout_ms + 1_500
}

fn scan_batch_size(cores: usize, remaining_ms: u64, probe_timeout_ms: u64) -> usize {
    let c = probe_concurrency(cores);
    let single = minimum_wave_budget_ms(probe_timeout_ms);
    if remaining_ms >= single.saturating_mul(2) { c * 2 } else { c }
}

fn select_gate_candidates(
    ordered_guids: &[String],
    excluded: &HashSet<String>,
    blacklisted: &HashSet<String>,
    limit: usize,
) -> Vec<String> {
    let mut healthy = Vec::new();
    let mut rescued = Vec::new();
    let mut seen = HashSet::new();
    for raw in ordered_guids {
        let g = raw.trim();
        if g.is_empty() || excluded.contains(g) || !seen.insert(g) {
            continue;
        }
        if blacklisted.contains(g) {
            rescued.push(g.to_string());
        } else {
            healthy.push(g.to_string());
        }
    }
    healthy.into_iter().chain(rescued).take(limit).collect()
}

const STAGE1_CONCURRENCY: usize = 96;
const STAGE1_TIMEOUT_MS: u64 = 1200;
const STAGE1_RETRY_TIMEOUT_MS: u64 = 900;
const STAGE1_TOP_CANDIDATES: usize = 450;
const STAGE3_TIMEOUT_MS: i32 = PROBE_ATTEMPT_TIMEOUT_MS;
const STAGE3_RESCUE_TIMEOUT_MS: i32 = 5_000;
const PROBE_BYTES: i32 = 32_768;
const SHOOTOUT_PROBE_BYTES: i32 = 65_536;
const SUSTAINED_STREAM_BYTES: i32 = 65_536;
const FAST_PATH_MAX_CANDIDATES: usize = 6;
const FAST_PATH_MIN_WIRE_BPS: i64 = 128_000;
const WARM_CACHE_MAX: usize = 8;
const WARM_CACHE_TTL_MS: i64 = 24 * 60 * 60_000;

fn profile_warm_identity(p: &ProfileItem) -> String {
    format!(
        "{:?}|{}:{}",
        p.config_type,
        p.server.trim().to_ascii_lowercase(),
        p.server_port
    )
}

fn upsert_warm_winners(
    existing: &mut Vec<crate::storage::WarmWinnerEntry>,
    winners: &[VerifiedCandidate],
    net_key: &str,
    now: i64,
) {
    existing.retain(|e| {
        e.saved_at_ms > 0
            && now >= e.saved_at_ms
            && now - e.saved_at_ms <= WARM_CACHE_TTL_MS
            && !e.identity.is_empty()
    });
    for w in winners.iter().take(WARM_CACHE_MAX) {
        let id = profile_warm_identity(&w.profile);
        if id.is_empty() || w.speed_bps <= 0 {
            continue;
        }
        existing.retain(|e| e.identity != id);
        existing.push(crate::storage::WarmWinnerEntry {
            guid: w.profile.guid.clone(),
            identity: id,
            network: net_key.to_string(),
            speed_bps: w.speed_bps,
            saved_at_ms: now,
        });
    }
    // Keep a separate top-N per physical network; a faster cellular winner must never
    // evict the Wi-Fi winners that are matched by exact network_key later.
    let mut per_network: HashMap<String, Vec<crate::storage::WarmWinnerEntry>> = HashMap::new();
    for e in existing.drain(..) {
        per_network.entry(e.network.clone()).or_default().push(e);
    }
    let mut trimmed = Vec::new();
    for (_, mut list) in per_network {
        list.sort_by(|a, b| {
            b.speed_bps
                .cmp(&a.speed_bps)
                .then_with(|| b.saved_at_ms.cmp(&a.saved_at_ms))
        });
        list.truncate(WARM_CACHE_MAX);
        trimmed.extend(list);
    }
    trimmed.sort_by(|a, b| b.saved_at_ms.cmp(&a.saved_at_ms));
    trimmed.truncate(WARM_CACHE_MAX * 4);
    *existing = trimmed;
}

pub fn match_warm_cache_guids(
    warm_winners: &[crate::storage::WarmWinnerEntry],
    pool: &[ProfileItem],
    net_key: &str,
    blacklisted: &HashSet<String>,
    now: i64,
) -> Vec<String> {
    let mut by_guid: HashMap<&str, &ProfileItem> = HashMap::with_capacity(pool.len());
    let mut by_identity: HashMap<String, &ProfileItem> = HashMap::with_capacity(pool.len());
    for p in pool {
        if blacklisted.contains(&p.guid) {
            continue;
        }
        by_guid.insert(p.guid.as_str(), p);
        by_identity.entry(profile_warm_identity(p)).or_insert(p);
    }
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for w in warm_winners {
        if w.saved_at_ms <= 0 || now < w.saved_at_ms || now - w.saved_at_ms > WARM_CACHE_TTL_MS {
            continue;
        }
        if !net_key.is_empty() && !w.network.is_empty() && w.network != net_key {
            continue;
        }
        let matched = by_guid
            .get(w.guid.as_str())
            .copied()
            .or_else(|| by_identity.get(&w.identity).copied());
        if let Some(p) = matched {
            if seen.insert(p.guid.clone()) {
                out.push(p.guid.clone());
            }
        }
    }
    out
}
const HOT_BACKUP_MAX: usize = 3;
const HOT_BACKUP_TTL_MS: i64 = 120_000;
const HOT_BACKUP_REFRESH_MARGIN_MS: i64 = 35_000;
const MIN_SATISFICING_WIRE_BPS: i64 = 256_000;
const FAST_ENOUGH_FINALIST_WIRE_BPS: i64 = 512_000;

const CF_PAYLOAD_URL: &str = "https://speed.cloudflare.com/__down?bytes=32768";
const CF_SUSTAINED_URL: &str = "https://speed.cloudflare.com/__down?bytes=65536";
const JSDELIVR_PAYLOAD_URL: &str = "https://cdn.jsdelivr.net/npm/marked@12.0.2/marked.min.js";
const JSDELIVR_SUSTAINED_URL: &str = "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js";
const GOOGLE_CDN_PAYLOAD_URL: &str =
    "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js";
const GOOGLE_CDN_SUSTAINED_URL: &str =
    "https://ajax.googleapis.com/ajax/libs/angularjs/1.8.2/angular.min.js";
const RESCUE_204_URL: &str = "https://www.gstatic.com/generate_204";

static HARVEST_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static SCAN_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static PREWARM_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static PROBE_SEM: OnceLock<Arc<Semaphore>> = OnceLock::new();
static BLACKLIST: OnceLock<std::sync::Mutex<HashSet<String>>> = OnceLock::new();
static VERIFIED_QUEUE: OnceLock<std::sync::Mutex<Vec<ProfileItem>>> = OnceLock::new();
static HOT_BACKUP_QUEUE: OnceLock<std::sync::Mutex<Vec<HotBackupEntry>>> = OnceLock::new();
static CONNECT_STAGE: OnceLock<std::sync::Mutex<String>> = OnceLock::new();
// Stage-1 TCP-reachability/RTT order from the latest scan, reused by gate rotation.
static LAST_GATE_ORDER: OnceLock<std::sync::Mutex<Vec<String>>> = OnceLock::new();

fn last_gate_order() -> &'static std::sync::Mutex<Vec<String>> {
    LAST_GATE_ORDER.get_or_init(|| std::sync::Mutex::new(Vec::new()))
}

#[derive(Debug, Clone)]
pub struct HotBackupEntry {
    pub profile: ProfileItem,
    pub net_key: String,
    pub delay_ms: i64,
    pub speed_bps: i64,
    pub verified_at_ms: i64,
    pub score: i64,
}

pub fn set_connect_stage(stage: &str) {
    let lock = CONNECT_STAGE.get_or_init(|| std::sync::Mutex::new("idle".to_string()));
    if let Ok(mut g) = lock.lock() {
        *g = stage.to_string();
    }
}

pub fn current_connect_stage() -> String {
    let lock = CONNECT_STAGE.get_or_init(|| std::sync::Mutex::new("idle".to_string()));
    lock.lock()
        .map(|g| g.clone())
        .unwrap_or_else(|_| "idle".to_string())
}

pub fn compute_feed_sha256(uris: &[String]) -> String {
    let mut h = Sha256::new();
    for (i, u) in uris.iter().enumerate() {
        if i > 0 {
            h.update(b"\n");
        }
        h.update(u.as_bytes());
    }
    hex::encode(h.finalize())
}

#[derive(Debug, Clone)]
pub struct SelectionResult {
    pub winner: ProfileItem,
    pub delay_ms: i64,
    pub speed_bps: i64,
    pub network: PhysicalNetworkInfo,
    pub pool_count: usize,
    pub warm_hit: bool,
}

#[derive(Debug, Clone)]
struct CandidatePotential {
    profile: ProfileItem,
    prebench_kbps: i64,
    tier: TransportTier,
    score: i64,
    /// RTT measured from this user's network in Stage 1; 0 means unknown/UDP.
    user_rtt_ms: i64,
}

#[derive(Debug, Clone)]
struct VerifiedCandidate {
    profile: ProfileItem,
    delay_ms: i64,
    pure_rtt_ms: i64,
    speed_bps: i64,
    score: i64,
    youtube_ok: bool,
    /// True only when this candidate passed the heavier 64 KiB sustained phase itself.
    sustained_verified: bool,
}

fn probe_semaphore() -> Arc<Semaphore> {
    PROBE_SEM
        .get_or_init(|| {
            let cores = std::thread::available_parallelism()
                .map(|n| n.get())
                .unwrap_or(4);
            Arc::new(Semaphore::new(probe_concurrency(cores)))
        })
        .clone()
}

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn blacklist_set() -> &'static std::sync::Mutex<HashSet<String>> {
    BLACKLIST.get_or_init(|| std::sync::Mutex::new(HashSet::new()))
}

fn verified_queue() -> &'static std::sync::Mutex<Vec<ProfileItem>> {
    VERIFIED_QUEUE.get_or_init(|| std::sync::Mutex::new(Vec::new()))
}

fn hot_backup_queue() -> &'static std::sync::Mutex<Vec<HotBackupEntry>> {
    HOT_BACKUP_QUEUE.get_or_init(|| std::sync::Mutex::new(Vec::new()))
}

pub fn clear_hot_backup_queue() {
    hot_backup_queue().lock().unwrap().clear();
}

pub fn hot_backup_count() -> usize {
    hot_backup_queue().lock().unwrap().len()
}

pub fn select_fast_path_profiles(
    last_winner_guid: Option<&str>,
    verified_guids: &[String],
    pool: &[ProfileItem],
    blacklisted: &HashSet<String>,
    limit: usize,
) -> Vec<ProfileItem> {
    let by_guid: HashMap<&str, &ProfileItem> =
        pool.iter().map(|p| (p.guid.as_str(), p)).collect();
    let mut seen: HashSet<String> = HashSet::with_capacity(limit);
    let mut out = Vec::with_capacity(limit);

    if let Some(lw) = last_winner_guid.map(str::trim).filter(|s| !s.is_empty()) {
        if !blacklisted.contains(lw) {
            if let Some(p) = by_guid.get(lw) {
                if seen.insert(p.guid.clone()) {
                    out.push((*p).clone());
                }
            }
        }
    }
    for g in verified_guids {
        if out.len() >= limit {
            break;
        }
        if blacklisted.contains(g) {
            continue;
        }
        if let Some(p) = by_guid.get(g.as_str()) {
            if seen.insert(p.guid.clone()) {
                out.push((*p).clone());
            }
        }
    }
    out
}

pub fn pop_valid_hot_backup_from(
    entries: &mut Vec<HotBackupEntry>,
    failed_guid: Option<&str>,
    net_key: &str,
    blacklisted: &HashSet<String>,
    now: i64,
) -> Option<HotBackupEntry> {
    entries.retain(|e| {
        let expired = e.verified_at_ms <= 0 || now - e.verified_at_ms > HOT_BACKUP_TTL_MS || now < e.verified_at_ms;
        let wrong_net = !net_key.is_empty() && !e.net_key.is_empty() && e.net_key != net_key;
        let is_failed = failed_guid == Some(e.profile.guid.as_str());
        // Only genuinely measured backups may be used for instant switch.
        let unmeasured = e.speed_bps <= 1;
        !expired && !wrong_net && !unmeasured && !is_failed && !blacklisted.contains(&e.profile.guid)
    });
    let best_idx = entries
        .iter()
        .enumerate()
        .max_by_key(|(_, e)| (e.score, e.speed_bps))
        .map(|(i, _)| i)?;
    Some(entries.remove(best_idx))
}

pub fn pop_hot_backup(failed_guid: Option<&str>, net_key: &str) -> Option<(ProfileItem, i64)> {
    let bl = blacklist_set().lock().unwrap_or_else(|p| p.into_inner()).clone();
    let now = now_ms();
    let mut q = hot_backup_queue().lock().unwrap_or_else(|p| p.into_inner());
    pop_valid_hot_backup_from(&mut q, failed_guid, net_key, &bl, now)
        .filter(|e| e.profile.config_type.is_hotaru_supported())
        .map(|e| (e.profile, e.delay_ms))
}

pub fn blacklist_guid(guid: &str) {
    if guid.is_empty() || guid == "hotaru_direct_dpi_shield" {
        return;
    }
    blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .insert(guid.to_string());
}

/// Removes a guid from the transient blacklist (used after a manual Switch Route so the
/// previously healthy active node is not poisoned for the next 3 minutes).
pub fn unblacklist_guid(guid: &str) {
    if guid.is_empty() {
        return;
    }
    blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .remove(guid);
}

pub fn clear_transient_blocks() {
    blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clear();
    if let Ok(mut order) = last_gate_order().lock() {
        order.clear();
    }
    clear_hot_backup_queue();
}

pub fn peek_cached_verified(exclude_guid: Option<&str>, max_count: usize) -> Vec<ProfileItem> {
    let q = verified_queue().lock().unwrap_or_else(|p| p.into_inner());
    let bl = blacklist_set().lock().unwrap_or_else(|p| p.into_inner());
    q.iter()
        .filter(|p| !bl.contains(&p.guid) && exclude_guid != Some(p.guid.as_str()))
        .take(max_count)
        .cloned()
        .collect()
}

pub fn replace_verified_queue(items: Vec<ProfileItem>) {
    let mut q = verified_queue().lock().unwrap_or_else(|p| p.into_inner());
    *q = items;
}

pub fn extract_prebench_kbps(remarks: &str) -> i64 {
    let bytes = remarks.as_bytes();
    for i in 0..bytes.len() {
        if bytes[i].is_ascii_digit() {
            let mut j = i;
            while j < bytes.len() && (bytes[j].is_ascii_digit() || bytes[j] == b'.') {
                j += 1;
            }
            if let Ok(val) = remarks[i..j].parse::<f64>() {
                let rest = remarks[j..].trim_start().to_ascii_lowercase();
                if rest.starts_with("mb/s") || rest.starts_with("mib/s") {
                    return (val * 1024.0) as i64;
                }
                if rest.starts_with("kb/s") || rest.starts_with("kib/s") {
                    return val as i64;
                }
            }
        }
    }
    0
}

fn compute_adaptive_tier_bonus(stat: Option<&TierNetworkStat>, now: i64) -> i64 {
    let Some(s) = stat else {
        return 0;
    };
    if s.updated_at <= 0 || now - s.updated_at > 24 * 60 * 60_000 {
        return 0;
    }
    if s.fail_streak >= 3 {
        return -900;
    }
    if s.fail_streak == 2 {
        return -450;
    }
    if s.samples > 0 && s.ewma_kbps >= 64 {
        return (s.ewma_kbps * 4).clamp(200, 3600);
    }
    0
}

fn record_tier_outcome(network: &str, tier: TransportTier, bps: i64, success: bool) {
    if network.is_empty() {
        return;
    }
    let key = format!("{network}:{}", tier.name());
    let now = now_ms();
    let sample_kbps = (bps / 1000).max(0);
    mutate_state(|s| {
        let prev = s.tier_stats.get(&key).cloned().unwrap_or_default();
        let next = if success && sample_kbps > 0 {
            let blended = if prev.samples == 0 || prev.ewma_kbps <= 0 {
                sample_kbps
            } else {
                (prev.ewma_kbps * 6 + sample_kbps * 4) / 10
            };
            TierNetworkStat {
                samples: prev.samples + 1,
                ewma_kbps: blended,
                fail_streak: 0,
                updated_at: now,
            }
        } else {
            TierNetworkStat {
                samples: prev.samples + 1,
                ewma_kbps: prev.ewma_kbps,
                fail_streak: prev.fail_streak + 1,
                updated_at: now,
            }
        };
        s.tier_stats.insert(key, next);
    });
}

pub fn record_throughput(
    network: &str,
    profile: &ProfileItem,
    bytes: i32,
    elapsed_ms: i64,
    latency_ms: i64,
) {
    record_throughput_and_tier(network, profile, bytes, elapsed_ms, latency_ms, None);
}

fn record_throughput_and_tier(
    network: &str,
    profile: &ProfileItem,
    bytes: i32,
    elapsed_ms: i64,
    latency_ms: i64,
    tier_update: Option<(TransportTier, i64, bool)>,
) {
    if network.is_empty() {
        return;
    }
    let now = now_ms();
    let key = format!("{}:{}", profile.guid, network);
    mutate_state(|s| {
        let mut ev = s
            .evidence
            .get(&key)
            .cloned()
            .unwrap_or_else(|| TunnelEvidence {
                fingerprint: profile.guid.clone(),
                network: network.to_string(),
                ..Default::default()
            });
        let mut samples = recent_samples(&ev.samples, now);
        samples.push(ThroughputSample {
            measured_at: now,
            bytes,
            elapsed_ms,
        });
        ev.samples = recent_samples(&samples, now);
        ev.measured_at = now;
        ev.bytes = bytes;
        ev.elapsed_ms = elapsed_ms;
        if latency_ms > 0 {
            ev.latency_ms = latency_ms;
            ev.latency_measured_at = now;
        }
        s.evidence.insert(key, ev);

        if let Some((tier, bps, success)) = tier_update {
            let tier_key = format!("{network}:{}", tier.name());
            let sample_kbps = (bps / 1000).max(0);
            let prev = s.tier_stats.get(&tier_key).cloned().unwrap_or_default();
            let next = if success && sample_kbps > 0 {
                let blended = if prev.samples == 0 || prev.ewma_kbps <= 0 {
                    sample_kbps
                } else {
                    (prev.ewma_kbps * 6 + sample_kbps * 4) / 10
                };
                TierNetworkStat {
                    samples: prev.samples + 1,
                    ewma_kbps: blended,
                    fail_streak: 0,
                    updated_at: now,
                }
            } else {
                TierNetworkStat {
                    samples: prev.samples + 1,
                    ewma_kbps: prev.ewma_kbps,
                    fail_streak: prev.fail_streak + 1,
                    updated_at: now,
                }
            };
            s.tier_stats.insert(tier_key, next);
        }
    });
}

pub fn compute_candidate_potential_score(
    profile: &ProfileItem,
    prebench_kbps: i64,
    tier: TransportTier,
    _net_kind: NetworkKind,
    recent_net_bps: i64,
    recent_latency_ms: i64,
    adaptive_bonus: i64,
) -> i64 {
    let mut score = 0i64;
    let user_kbps = (recent_net_bps / 1000).max(0);
    if user_kbps >= 64 {
        score += 8000 + (user_kbps * 16).clamp(0, 32000);
    } else if recent_net_bps > 0 {
        score -= 4000;
    }

    if (1..=3000).contains(&recent_latency_ms) {
        score += (1200 - recent_latency_ms).clamp(-150, 150);
    }

    score += adaptive_bonus;

    let effective_prebench = match tier {
        TransportTier::WarpDedicated => 575,
        TransportTier::DirectDpiShield => 0,
        _ => prebench_kbps.max(0),
    };
    score += (effective_prebench * 4).clamp(0, 8000);

    score += match tier {
        TransportTier::RealityVision => 4200,
        TransportTier::Xhttp => 3000,
        TransportTier::WsTls => 2500,
        TransportTier::Hysteria2 => 3600,
        TransportTier::WarpDedicated => {
            if profile.config_type == ConfigType::Masque {
                3350
            } else {
                3000
            }
        }
        TransportTier::Grpc => 1600,
        TransportTier::MultiProto => 400,
        TransportTier::DirectDpiShield => -25000,
    };

    score += match profile.server_port {
        443 => 700,
        8443 | 2053 | 2083 | 2087 | 2096 => -100,
        _ => -400,
    };

    if profile.config_type == ConfigType::Shadowsocks && !profile.is_modern_or_outline_ss() {
        score -= 1800;
    }
    if profile.is_fragile_or_bogus() {
        score -= 20000;
    }
    score
}

fn score_verified_candidate(
    cand: &CandidatePotential,
    delay_ms: i64,
    pure_rtt_ms: i64,
    bytes: i32,
) -> VerifiedCandidate {
    // Separate 1x in-tunnel TTFB from pure body wire transfer so 32 KiB probes do not
    // under-report distant high-bandwidth nodes behind short-TTFB congested nodes.
    let eff_transfer_ms = if pure_rtt_ms > 0 && delay_ms > pure_rtt_ms {
        let wire_ms = (delay_ms - pure_rtt_ms).max(12);
        ((wire_ms * 2) + delay_ms) / 3
    } else {
        delay_ms
    };
    let bps = if bytes > 0 {
        bytes_per_second(bytes, eff_transfer_ms.max(1))
    } else {
        0
    };
    let throughput_score = bps / 100;
    let ratio = bps / delay_ms.max(100);
    let prebench_hint = (cand.prebench_kbps / 15).clamp(0, 500);
    let payload_bonus = if bytes >= MIN_PAYLOAD_BYTES {
        5000
    } else {
        -5000
    };
    let delay_tie = (delay_ms / 3).min(500);
    let score =
        payload_bonus + throughput_score + (ratio / 2) + cand.tier.speed_bonus_ms() + prebench_hint
            - delay_tie;

    VerifiedCandidate {
        profile: cand.profile.clone(),
        delay_ms,
        pure_rtt_ms: if pure_rtt_ms > 0 {
            pure_rtt_ms
        } else {
            delay_ms
        },
        speed_bps: bps,
        score,
        youtube_ok: true,
        sustained_verified: false,
    }
}

pub async fn refresh_subscription_silently(force: bool) -> usize {
    let local_ip = detect_physical_network()
        .local_ipv4
        .map(std::net::IpAddr::V4);
    refresh_subscription_silently_bound(force, local_ip).await
}

pub async fn refresh_subscription_silently_bound(
    force: bool,
    local_ip: Option<std::net::IpAddr>,
) -> usize {
    refresh_subscription_silently_bounded(force, local_ip, 5000).await
}

pub async fn refresh_subscription_silently_bounded(
    force: bool,
    local_ip: Option<std::net::IpAddr>,
    max_wait_ms: u64,
) -> usize {
    let lock = HARVEST_LOCK.get_or_init(|| Mutex::new(()));
    let _guard = lock.lock().await;

    let now = now_ms();
    let (last_harvest, existing_count) = with_state(|s| (s.last_harvest_ms, s.cached_uris.len()));
    let interval = if existing_count >= 40 {
        30 * 60_000
    } else {
        10 * 60_000
    };

    // Avoid duplicate fetches from app-start warmup + an immediate Connect tap.
    if existing_count >= 20 && (now - last_harvest) < 2_000 {
        return 0;
    }
    if !force && existing_count >= 20 && (now - last_harvest) < interval {
        return 0;
    }

    let Ok(client) = build_anti_sniff_direct_client_bound(max_wait_ms.min(5000), local_ip) else {
        return 0;
    };
    let fetched = tokio::time::timeout(
        Duration::from_millis(max_wait_ms),
        fetch_primary_feed(&client),
    )
    .await
    .ok()
    .flatten();

    let Some(reply) = fetched else {
        return 0;
    };
    if reply.uris.is_empty() {
        return 0;
    }
    if !should_accept_feed(reply.uris.len(), existing_count, reply.authoritative) {
        return 0;
    }

    let count = reply.uris.len();
    let new_hash = compute_feed_sha256(&reply.uris);
    mutate_state(|s| {
        if s.last_feed_sha256 == new_hash && !s.cached_uris.is_empty() {
            s.last_harvest_ms = now_ms();
        } else {
            s.cached_uris = reply.uris;
            s.last_feed_sha256 = new_hash;
            s.last_harvest_ms = now_ms();
        }
    });
    count
}

pub fn load_pool_profiles() -> Vec<ProfileItem> {
    let mut uris = with_state(|s| s.cached_uris.clone());
    if uris.is_empty() {
        uris = load_bundled_uris();
        if !uris.is_empty() {
            mutate_state(|s| s.cached_uris = uris.clone());
        }
    }
    let mut out = Vec::with_capacity(uris.len());
    for u in &uris {
        if let Some(p) = parse_uri(u) {
            if p.config_type.is_hotaru_supported() && !p.is_fragile_or_bogus() {
                out.push(p);
            }
        }
    }
    out
}

pub fn current_pool_count() -> usize {
    let n = with_state(|s| s.cached_uris.len());
    if n > 0 {
        n
    } else {
        load_bundled_uris().len()
    }
}

#[cfg(windows)]
fn bind_socket_to_if_index(sock: &tokio::net::TcpSocket, if_index: u32) {
    if if_index == 0 {
        return;
    }
    use std::os::windows::io::AsRawSocket;
    use windows_sys::Win32::Networking::WinSock::{setsockopt, IPPROTO_IP, IP_UNICAST_IF, SOCKET};
    let val = if_index.to_be();
    unsafe {
        setsockopt(
            sock.as_raw_socket() as SOCKET,
            IPPROTO_IP as i32,
            IP_UNICAST_IF as i32,
            (&val as *const u32).cast::<u8>(),
            std::mem::size_of::<u32>() as i32,
        );
    }
}

#[cfg(not(windows))]
fn bind_socket_to_if_index(_sock: &tokio::net::TcpSocket, _if_index: u32) {}

async fn tcp_connect_ms(host: &str, port: u16, timeout_ms: u64, bind_if_index: u32) -> Option<i64> {
    let budget_start = Instant::now();
    let addr: SocketAddr = if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        SocketAddr::new(ip, port)
    } else {
        let mut resolved = tokio::time::timeout(
            Duration::from_millis(timeout_ms),
            tokio::net::lookup_host((host, port)),
        )
        .await
        .ok()?
        .ok()?;
        resolved.find(|a| a.is_ipv4()).or_else(|| resolved.next())?
    };

    let elapsed_dns = budget_start.elapsed().as_millis() as u64;
    let remaining_ms = timeout_ms.saturating_sub(elapsed_dns).max(250);
    let sock = if addr.is_ipv4() {
        tokio::net::TcpSocket::new_v4().ok()?
    } else {
        tokio::net::TcpSocket::new_v6().ok()?
    };
    if addr.is_ipv4() && bind_if_index > 0 {
        bind_socket_to_if_index(&sock, bind_if_index);
    }
    let conn_start = Instant::now();
    let res = tokio::time::timeout(Duration::from_millis(remaining_ms), sock.connect(addr)).await;
    match res {
        Ok(Ok(_stream)) => Some(conn_start.elapsed().as_millis().max(1) as i64),
        _ => None,
    }
}

async fn rank_tcp_reachable(
    profiles: &[ProfileItem],
    net: &PhysicalNetworkInfo,
    now: i64,
    bind_if_index: u32,
) -> Vec<CandidatePotential> {
    let mut pre_ranked: Vec<CandidatePotential> = with_state(|state| {
        profiles
            .iter()
            .map(|p| {
                let tier = p.transport_tier();
                let prebench = if p.config_type == ConfigType::Shadowsocks && !p.is_aead_ss() {
                    0
                } else {
                    extract_prebench_kbps(&p.remarks)
                };
                let ev_key = format!("{}:{}", p.guid, net.network_key);
                let (recent_bps, recent_lat) = if let Some(ev) = state.evidence.get(&ev_key) {
                    let q = throughput_quality(&ev.samples, now);
                    let lat = if is_fresh(ev.latency_measured_at, now, MEASUREMENT_TTL_MS) {
                        ev.latency_ms
                    } else {
                        0
                    };
                    (q.conservative_bps, lat)
                } else {
                    (0, 0)
                };
                let tier_key = format!("{}:{}", net.network_key, tier.name());
                let adaptive = compute_adaptive_tier_bonus(state.tier_stats.get(&tier_key), now);
                let score = compute_candidate_potential_score(
                    p, prebench, tier, net.kind, recent_bps, recent_lat, adaptive,
                );
                CandidatePotential {
                    profile: p.clone(),
                    prebench_kbps: prebench,
                    tier,
                    score,
                    user_rtt_ms: 0,
                }
            })
            .collect()
    });

    pre_ranked.sort_by(|a, b| b.score.cmp(&a.score));
    // Stratify BEFORE truncating Stage 1 so minority protocols (REALITY/Hysteria2/XHTTP) always enter Stage 1.
    let stage1_targets = build_stratified_batch(&pre_ranked, STAGE1_TOP_CANDIDATES);
    let stage1_guids: HashSet<String> = stage1_targets
        .iter()
        .map(|c| c.profile.guid.clone())
        .collect();

    let sem = std::sync::Arc::new(Semaphore::new(STAGE1_CONCURRENCY));
    let mut handles = Vec::with_capacity(stage1_targets.len());
    for (idx, cand) in stage1_targets.into_iter().enumerate() {
        let sem_c = sem.clone();
        handles.push(tokio::spawn(async move {
            let Ok(_permit) = sem_c.acquire().await else {
                return (idx, cand, false);
            };
            if cand.profile.is_udp_or_complex()
                || cand.profile.config_type == ConfigType::CustomOutbound
            {
                return (idx, cand, true);
            }
            if let Some(rtt) = tcp_connect_ms(
                &cand.profile.server,
                cand.profile.server_port,
                STAGE1_TIMEOUT_MS,
                bind_if_index,
            )
            .await
            {
                let rtt_penalty = (rtt * 10).min(4500);
                (
                    idx,
                    CandidatePotential {
                        score: cand.score - rtt_penalty,
                        user_rtt_ms: rtt,
                        ..cand
                    },
                    true,
                )
            } else {
                (idx, cand, false)
            }
        }));
    }

    let mut reachable_top = Vec::new();
    let mut retry_top = Vec::new();
    let mut failed_rest = Vec::new();
    for h in handles {
        if let Ok((idx, cand, ok)) = h.await {
            if ok {
                reachable_top.push(cand);
            } else if idx < 80 {
                retry_top.push(cand);
            } else {
                failed_rest.push(cand);
            }
        }
    }

    // One fast retry across top-80 timeouts catches single-SYN packet drops on lossy ISPs.
    let mut retry_failed = Vec::new();
    if !retry_top.is_empty() {
        let mut r_handles = Vec::with_capacity(retry_top.len());
        for cand in retry_top {
            let sem_c = sem.clone();
            r_handles.push(tokio::spawn(async move {
                let Ok(_permit) = sem_c.acquire().await else {
                    return (cand, false);
                };
                if let Some(rtt) = tcp_connect_ms(
                    &cand.profile.server,
                    cand.profile.server_port,
                    STAGE1_RETRY_TIMEOUT_MS,
                    bind_if_index,
                )
                .await
                {
                    let rtt_penalty = (rtt * 10).min(4500);
                    (
                        CandidatePotential {
                            score: cand.score - rtt_penalty,
                            user_rtt_ms: rtt,
                            ..cand
                        },
                        true,
                    )
                } else {
                    (cand, false)
                }
            }));
        }
        for rh in r_handles {
            if let Ok((cand, ok)) = rh.await {
                if ok {
                    reachable_top.push(cand);
                } else {
                    retry_failed.push(cand);
                }
            }
        }
    }

    reachable_top = sort_normal_stage1_candidates(reachable_top);
    // Preserve un-probed tail & penalized failed nodes so DeepSweep/Rescue waves never starve.
    if reachable_top.is_empty() {
        pre_ranked
    } else {
        for tail in pre_ranked {
            if !stage1_guids.contains(&tail.profile.guid) {
                reachable_top.push(tail);
            }
        }
        for mut failed in retry_failed.into_iter().chain(failed_rest.into_iter()) {
            failed.score -= 6000;
            reachable_top.push(failed);
        }
        reachable_top
    }
}

fn sort_normal_stage1_candidates(
    mut candidates: Vec<CandidatePotential>,
) -> Vec<CandidatePotential> {
    candidates.sort_by(|a, b| {
        b.score.cmp(&a.score).then_with(|| {
            let a_rtt = if a.user_rtt_ms > 0 {
                a.user_rtt_ms
            } else {
                i64::MAX
            };
            let b_rtt = if b.user_rtt_ms > 0 {
                b.user_rtt_ms
            } else {
                i64::MAX
            };
            a_rtt.cmp(&b_rtt)
        })
    });
    candidates
}

#[allow(dead_code)]
fn sort_candidates_by_user_ping(
    mut candidates: Vec<CandidatePotential>,
) -> Vec<CandidatePotential> {
    candidates.sort_by(|a, b| {
        let a_rtt = if a.user_rtt_ms > 0 {
            a.user_rtt_ms
        } else {
            i64::MAX
        };
        let b_rtt = if b.user_rtt_ms > 0 {
            b.user_rtt_ms
        } else {
            i64::MAX
        };
        a_rtt.cmp(&b_rtt).then_with(|| b.score.cmp(&a.score))
    });
    candidates
}

/// Extracts the human-readable country from a feed remark such as
/// `HotaruNet #022 | 🇩🇪 Germany | REALITY 2292KB/s`.
pub fn country_from_remarks(remarks: &str) -> String {
    let part = remarks.split('|').nth(1).unwrap_or("");
    // The feed puts a flag emoji before the country. Without it this is just a
    // protocol/speed field (or a local profile), so don't invent a country.
    if !part.chars().any(|c| !c.is_ascii()) {
        return String::new();
    }
    part.chars()
        .filter(|c| c.is_ascii_alphabetic() || *c == ' ' || *c == '-' || *c == '.')
        .collect::<String>()
        .trim()
        .to_string()
}

fn host_subnet_key(server: &str) -> String {
    let clean = server
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    let parts: Vec<&str> = clean.split('.').collect();
    if parts.len() == 4 && parts.iter().all(|p| p.parse::<u8>().is_ok()) {
        return format!("{}.{}.{}.0/24", parts[0], parts[1], parts[2]);
    }
    clean
}

fn build_stratified_batch(
    queue: &[CandidatePotential],
    target_size: usize,
) -> Vec<CandidatePotential> {
    if queue.len() <= target_size {
        return queue.to_vec();
    }
    // Prioritize TCP-based censorship-resistant transports AND unique /24 subnets so a single ISP
    // ASN/IP block or UDP blackhole never stalls an entire wave.
    let priority_tiers = [
        TransportTier::RealityVision,
        TransportTier::Xhttp,
        TransportTier::WsTls,
        TransportTier::Grpc,
        TransportTier::MultiProto,
        TransportTier::Hysteria2,
        TransportTier::WarpDedicated,
    ];
    let max_udp_per_batch = if target_size >= 16 { 2 } else { 1 };
    let mut by_tier: HashMap<TransportTier, Vec<&CandidatePotential>> = HashMap::new();
    for c in queue {
        if c.tier == TransportTier::WarpDedicated && c.score < 10_000 {
            continue;
        }
        by_tier.entry(c.tier).or_default().push(c);
    }

    let mut selected = Vec::with_capacity(target_size);
    let mut seen_guids = HashSet::new();
    let mut seen_hosts = HashSet::new();

    for require_unique_host in [true, false] {
        let mut udp_count = selected
            .iter()
            .filter(|c: &&CandidatePotential| c.profile.is_udp_or_complex())
            .count();
        let mut tier_offsets: HashMap<TransportTier, usize> = HashMap::new();
        while selected.len() < target_size {
            let mut added = false;
            for tier in priority_tiers {
                if selected.len() >= target_size {
                    break;
                }
                if tier == TransportTier::Hysteria2 && udp_count >= max_udp_per_batch {
                    continue;
                }
                let Some(list) = by_tier.get(&tier) else {
                    continue;
                };
                let picks_target = match tier {
                    TransportTier::RealityVision => 3,
                    TransportTier::Xhttp | TransportTier::WsTls => 2,
                    _ => 1,
                };
                let mut picked_this_tier = 0usize;
                let mut idx = *tier_offsets.get(&tier).unwrap_or(&0);
                while idx < list.len()
                    && picked_this_tier < picks_target
                    && selected.len() < target_size
                {
                    let cand = list[idx];
                    idx += 1;
                    if seen_guids.contains(&cand.profile.guid) {
                        continue;
                    }
                    let h_key = host_subnet_key(&cand.profile.server);
                    if require_unique_host && !h_key.is_empty() && seen_hosts.contains(&h_key) {
                        continue;
                    }
                    seen_guids.insert(cand.profile.guid.clone());
                    if !h_key.is_empty() {
                        seen_hosts.insert(h_key);
                    }
                    if cand.profile.is_udp_or_complex() {
                        udp_count += 1;
                    }
                    selected.push(cand.clone());
                    added = true;
                    picked_this_tier += 1;
                }
                tier_offsets.insert(tier, idx);
            }
            if !added {
                break;
            }
        }
    }

    for c in queue {
        if selected.len() >= target_size {
            break;
        }
        if c.tier == TransportTier::WarpDedicated && c.score < 10_000 {
            continue;
        }
        let h_key = host_subnet_key(&c.profile.server);
        if !h_key.is_empty() && seen_hosts.contains(&h_key) {
            continue;
        }
        if seen_guids.insert(c.profile.guid.clone()) {
            if !h_key.is_empty() {
                seen_hosts.insert(h_key);
            }
            selected.push(c.clone());
        }
    }
    for c in queue {
        if selected.len() >= target_size {
            break;
        }
        if c.tier == TransportTier::WarpDedicated && c.score < 10_000 {
            continue;
        }
        if seen_guids.insert(c.profile.guid.clone()) {
            selected.push(c.clone());
        }
    }
    selected
}

/// Parallel 99%-accuracy finalist shootout across top winners (`SHOOTOUT_PROBE_BYTES` = 64 KiB
/// on an independent alternate CDN). Uses an early grace window so one slow finalist never stalls
/// already-verified high-speed nodes, and preserves primary winners if an alternate CDN is unreachable.
async fn verify_finalists_shootout(
    winners: Vec<VerifiedCandidate>,
    net: &PhysicalNetworkInfo,
    primary_url: &str,
    bind_if: Option<&str>,
    require_payload: bool,
    preserve_winners_on_failure: bool,
) -> Vec<VerifiedCandidate> {
    if winners.is_empty() {
        return winners;
    }
    let alt_url = if primary_url == CF_PAYLOAD_URL {
        JSDELIVR_PAYLOAD_URL
    } else {
        CF_PAYLOAD_URL
    };
    let finalist_count = winners.len().min(5);
    let finalists: Vec<VerifiedCandidate> = winners.iter().take(finalist_count).cloned().collect();
    let remainder: Vec<VerifiedCandidate> = winners.iter().skip(finalist_count).cloned().collect();
    let max_bytes = if require_payload {
        SHOOTOUT_PROBE_BYTES
    } else {
        0
    };
    let net_key = net.network_key.clone();

    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<Option<VerifiedCandidate>>();
    let cancel_shootout = std::sync::Arc::new(AtomicBool::new(false));
    let sem = std::sync::Arc::new(Semaphore::new(4));
    let mut handles = Vec::with_capacity(finalists.len());
    for vc in &finalists {
        let vc = vc.clone();
        let bind_c = bind_if.map(String::from);
        let alt_c = alt_url.to_string();
        let net_k = net_key.clone();
        let lib_opt = CoreLibrary::global().ok();
        let sem_c = sem.clone();
        let tx_c = tx.clone();
        let cancel_c = cancel_shootout.clone();
        handles.push(tokio::spawn(async move {
            let Ok(local_permit) = sem_c.acquire_owned().await else {
                let _ = tx_c.send(None);
                return;
            };
            if cancel_c.load(Ordering::Relaxed) {
                drop(local_permit);
                let _ = tx_c.send(None);
                return;
            }
            let global_sem = probe_semaphore();
            let Ok(global_permit) = global_sem.acquire_owned().await else {
                let _ = tx_c.send(None);
                return;
            };
            if cancel_c.load(Ordering::Relaxed) {
                drop(global_permit);
                drop(local_permit);
                let _ = tx_c.send(None);
                return;
            }
            let out = tokio::task::spawn_blocking(move || {
                // Keep both permits inside the blocking closure: aborting the outer task must not
                // release a slot while the Go/Xray core probe is still running.
                let _local_permit = local_permit;
                let _global_permit = global_permit;
                if cancel_c.load(Ordering::Relaxed) {
                    return None;
                }
                let Some(lib) = lib_opt else {
                    return if cancel_c.load(Ordering::Relaxed) { None } else { Some(vc) };
                };
                let Some(cfg) = build_probe_config_json(&vc.profile, bind_c.as_deref()) else {
                    return None;
                };
                let check_url = |url: &str, size: i32| {
                    let res = lib.probe_outbound(cfg.clone(), url, size, STAGE3_TIMEOUT_MS);
                    let ok = if require_payload {
                        res.ok
                            && res.valid_payload
                            && res.bytes >= MIN_PAYLOAD_BYTES
                            && res.elapsed_ms > 0
                    } else {
                        res.ok && res.elapsed_ms > 0
                    };
                    (res, ok)
                };
                let (mut res, mut passed) = check_url(&alt_c, max_bytes);
                if cancel_c.load(Ordering::Relaxed) {
                    return None;
                }
                if !passed && !cancel_c.load(Ordering::Relaxed) {
                    // Fallback to a 2nd independent CDN so a single blocked CDN never disqualifies healthy nodes.
                    let second_url = if alt_c == GOOGLE_CDN_PAYLOAD_URL {
                        CF_PAYLOAD_URL
                    } else {
                        GOOGLE_CDN_PAYLOAD_URL
                    };
                    let fallback_bytes = if require_payload { PROBE_BYTES } else { 0 };
                    (res, passed) = check_url(second_url, fallback_bytes);
                    if cancel_c.load(Ordering::Relaxed) {
                        return None;
                    }
                }
                if passed {
                    let yt_ok = if require_payload && !cancel_c.load(Ordering::Relaxed) {
                        let yt_web = lib.probe_outbound(
                            cfg.clone(),
                            "https://www.youtube.com/generate_204",
                            0,
                            4200,
                        );
                        if cancel_c.load(Ordering::Relaxed) {
                            return None;
                        }
                        if !(yt_web.ok && yt_web.elapsed_ms > 0) {
                            false
                        } else {
                            let yt_img = lib.probe_outbound(
                                cfg.clone(),
                                "https://i.ytimg.com/generate_204",
                                0,
                                4200,
                            );
                            if cancel_c.load(Ordering::Relaxed) {
                                return None;
                            }
                            if yt_img.ok && yt_img.elapsed_ms > 0 {
                                true
                            } else {
                                let yt_redir = lib.probe_outbound(
                                    cfg.clone(),
                                    "https://redirector.googlevideo.com/report_mapping",
                                    1024,
                                    4200,
                                );
                                if cancel_c.load(Ordering::Relaxed) {
                                    return None;
                                }
                                yt_redir.ok && yt_redir.elapsed_ms > 0
                            }
                        }
                    } else {
                        true
                    };
                    if cancel_c.load(Ordering::Relaxed) {
                        return None;
                    }
                    let cand = CandidatePotential {
                        profile: vc.profile.clone(),
                        prebench_kbps: extract_prebench_kbps(&vc.profile.remarks),
                        tier: vc.profile.transport_tier(),
                        score: vc.score,
                        user_rtt_ms: vc.pure_rtt_ms,
                    };
                    let eff_bytes = if require_payload { res.bytes } else { 0 };
                    let re_scored =
                        score_verified_candidate(&cand, res.elapsed_ms, res.latency_ms, eff_bytes);
                    if require_payload {
                        let fast = is_fast(res.bytes, re_scored.delay_ms);
                        record_throughput_and_tier(
                            &net_k,
                            &vc.profile,
                            res.bytes,
                            re_scored.delay_ms,
                            res.latency_ms.max(re_scored.delay_ms),
                            Some((cand.tier, re_scored.speed_bps, fast)),
                        );
                    }
                    let yt_bonus = if yt_ok { 15_000 } else { -15_000 };
                    // Blend primary + shootout evidence so sustained dual-CDN throughput dominates.
                    Some(VerifiedCandidate {
                        delay_ms: ((vc.delay_ms + re_scored.delay_ms) / 2).max(1),
                        pure_rtt_ms: re_scored.pure_rtt_ms.min(vc.pure_rtt_ms.max(1)),
                        speed_bps: (vc.speed_bps + re_scored.speed_bps) / 2,
                        score: ((vc.score + re_scored.score) / 2) + yt_bonus,
                        youtube_ok: yt_ok,
                        ..re_scored
                    })
                } else {
                    None
                }
            })
            .await
            .ok()
            .flatten();
            let _ = tx_c.send(out);
        }));
    }
    drop(tx);

    let total = finalists.len();
    let mut completed = 0usize;
    let mut survivors = Vec::new();
    let mut grace_deadline: Option<tokio::time::Instant> = None;
    while completed < total {
        let msg = if let Some(dl) = grace_deadline {
            match tokio::time::timeout_at(dl, rx.recv()).await {
                Ok(m) => m,
                Err(_) => break,
            }
        } else {
            rx.recv().await
        };
        let Some(opt) = msg else {
            break;
        };
        completed += 1;
        if let Some(vc) = opt {
            survivors.push(vc);
            if survivors.len() >= 3 {
                break;
            }
            if grace_deadline.is_none() {
                let wait_ms = if survivors[0].speed_bps >= FAST_ENOUGH_FINALIST_WIRE_BPS {
                    1400
                } else {
                    2000
                };
                grace_deadline =
                    Some(tokio::time::Instant::now() + Duration::from_millis(wait_ms));
            }
        }
    }
    cancel_shootout.store(true, Ordering::Relaxed);
    for h in handles {
        h.abort();
    }

    if survivors.is_empty() {
        // Payload waves may preserve their already payload-verified winners when alternate CDNs
        // are throttled; connectivity-only rescue winners must fail closed instead.
        return if preserve_winners_on_failure {
            winners
        } else {
            Vec::new()
        };
    }

    survivors.sort_by(|a, b| {
        b.youtube_ok
            .cmp(&a.youtube_ok)
            .then_with(|| b.score.cmp(&a.score))
            .then_with(|| b.speed_bps.cmp(&a.speed_bps))
            .then_with(|| a.delay_ms.cmp(&b.delay_ms))
    });
    survivors.extend(remainder);
    survivors
}

#[allow(clippy::too_many_arguments)]
async fn verify_candidate_batch_two_phase(
    _core_lib: &CoreLibrary,
    batch: &[CandidatePotential],
    net: &PhysicalNetworkInfo,
    wave_url: &str,
    sustained_url: &str,
    sustained_bytes: i32,
    bind_if: Option<&str>,
    early_target_winners: usize,
    grace_ms_after_first: u64,
    blacklist_on_failure: bool,
    timeout_ms: i32,
) -> (Vec<VerifiedCandidate>, bool, Vec<String>) {
    if batch.is_empty() {
        return (Vec::new(), false, Vec::new());
    }
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<Option<(VerifiedCandidate, bool)>>();
    let physical_ok = net.has_internet;
    let net_key = net.network_key.clone();
    let phase_cancel = std::sync::Arc::new(AtomicBool::new(false));
    let failed: Arc<std::sync::Mutex<Vec<String>>> = Arc::new(std::sync::Mutex::new(Vec::new()));
    let sem = probe_semaphore();
    let mut handles = Vec::with_capacity(batch.len());

    for cand in batch {
        let cand_c = cand.clone();
        let w_url = wave_url.to_string();
        let s_url = sustained_url.to_string();
        let bind_c = bind_if.map(String::from);
        let net_k = net_key.clone();
        let tx_c = tx.clone();
        let lib_ptr = CoreLibrary::global().ok();
        let sem_c = sem.clone();
        let cancel_c = phase_cancel.clone();
        let failed_c = failed.clone();
        handles.push(tokio::spawn(async move {
            let Ok(permit) = sem_c.acquire_owned().await else {
                let _ = tx_c.send(None);
                return;
            };
            if cancel_c.load(Ordering::Relaxed) {
                drop(permit);
                let _ = tx_c.send(None);
                return;
            }
            let _ = tokio::task::spawn_blocking(move || {
                // Hold the global probe permit inside the blocking closure: aborting the outer
                // task must never release a slot while this Go/Xray probe core is still running.
                let _permit = permit;
                if cancel_c.load(Ordering::Relaxed) {
                    let _ = tx_c.send(None);
                    return;
                }
                let Some(lib) = lib_ptr else {
                    let _ = tx_c.send(None);
                    return;
                };
                let Some(cfg): Option<Zeroizing<String>> =
                    build_probe_config_json(&cand_c.profile, bind_c.as_deref())
                else {
                    let _ = tx_c.send(None);
                    return;
                };
                if let Some(two) = lib.probe_outbound_two_phase(
                    cfg.clone(),
                    &w_url,
                    PROBE_BYTES,
                    timeout_ms,
                    &s_url,
                    sustained_bytes,
                    5500,
                ) {
                    if cancel_c.load(Ordering::Relaxed) {
                        let _ = tx_c.send(None);
                        return;
                    }
                    let wave_ok = two.wave.ok
                        && two.wave.valid_payload
                        && two.wave.bytes >= MIN_PAYLOAD_BYTES
                        && two.wave.elapsed_ms > 0;
                    if !wave_ok {
                        failed_c
                            .lock()
                            .unwrap_or_else(|p| p.into_inner())
                            .push(cand_c.profile.guid.clone());
                        if blacklist_on_failure && physical_ok {
                            record_tier_outcome(&net_k, cand_c.tier, 0, false);
                            blacklist_guid(&cand_c.profile.guid);
                        }
                        let _ = tx_c.send(None);
                        return;
                    }
                    let wave_v = score_verified_candidate(
                        &cand_c,
                        two.wave.elapsed_ms,
                        two.wave.latency_ms,
                        two.wave.bytes,
                    );
                    let sust_ok = two.sustained.ok
                        && two.sustained.valid_payload
                        && two.sustained.bytes >= MIN_PAYLOAD_BYTES
                        && two.sustained.elapsed_ms > 0
                        && bytes_per_second(two.sustained.bytes, two.sustained.elapsed_ms)
                            >= crate::health_policy::FAST_BYTES_PER_SECOND;
                    if sust_ok {
                        let sust_v = score_verified_candidate(
                            &cand_c,
                            two.sustained.elapsed_ms,
                            two.sustained.latency_ms,
                            two.sustained.bytes,
                        );
                        let blended = VerifiedCandidate {
                            delay_ms: ((wave_v.delay_ms + sust_v.delay_ms) / 2).max(1),
                            pure_rtt_ms: sust_v.pure_rtt_ms.min(wave_v.pure_rtt_ms.max(1)),
                            speed_bps: (wave_v.speed_bps + sust_v.speed_bps * 2) / 3,
                            score: (wave_v.score + sust_v.score * 2) / 3,
                            sustained_verified: true,
                            ..sust_v
                        };
                        let fast = is_fast(two.sustained.bytes, blended.delay_ms);
                        record_throughput_and_tier(
                            &net_k,
                            &cand_c.profile,
                            two.sustained.bytes,
                            blended.delay_ms,
                            two.sustained.latency_ms.max(blended.delay_ms),
                            Some((cand_c.tier, blended.speed_bps, fast)),
                        );
                        let _ = tx_c.send(Some((blended, true)));
                    } else {
                        let fast = is_fast(two.wave.bytes, wave_v.delay_ms);
                        record_throughput_and_tier(
                            &net_k,
                            &cand_c.profile,
                            two.wave.bytes,
                            wave_v.delay_ms,
                            two.wave.latency_ms.max(wave_v.delay_ms),
                            Some((cand_c.tier, wave_v.speed_bps, fast)),
                        );
                        let _ = tx_c.send(Some((wave_v, false)));
                    }
                    return;
                }

                // Fallback when legacy DLL does not export HotaruProbeOutboundTwoPhase
                let res = lib.probe_outbound(cfg, &w_url, PROBE_BYTES, timeout_ms);
                if cancel_c.load(Ordering::Relaxed) {
                    let _ = tx_c.send(None);
                    return;
                }
                let passed = res.ok
                    && res.valid_payload
                    && res.bytes >= MIN_PAYLOAD_BYTES
                    && res.elapsed_ms > 0;
                if passed {
                    let verified =
                        score_verified_candidate(&cand_c, res.elapsed_ms, res.latency_ms, res.bytes);
                    let fast = is_fast(res.bytes, verified.delay_ms);
                    record_throughput_and_tier(
                        &net_k,
                        &cand_c.profile,
                        res.bytes,
                        verified.delay_ms,
                        res.latency_ms.max(verified.delay_ms),
                        Some((cand_c.tier, verified.speed_bps, fast)),
                    );
                    let _ = tx_c.send(Some((verified, false)));
                } else {
                    failed_c
                        .lock()
                        .unwrap_or_else(|p| p.into_inner())
                        .push(cand_c.profile.guid.clone());
                    if blacklist_on_failure && physical_ok {
                        record_tier_outcome(&net_k, cand_c.tier, 0, false);
                        blacklist_guid(&cand_c.profile.guid);
                    }
                    let _ = tx_c.send(None);
                }
            })
            .await;
        }));
    }
    drop(tx);

    let total = batch.len();
    let mut completed = 0usize;
    let mut winners = Vec::new();
    let mut any_sustained = false;
    let mut grace_deadline: Option<tokio::time::Instant> = None;

    while completed < total {
        let next_msg = if let Some(deadline) = grace_deadline {
            match tokio::time::timeout_at(deadline, rx.recv()).await {
                Ok(msg) => msg,
                Err(_) => break,
            }
        } else {
            rx.recv().await
        };
        let Some(outcome) = next_msg else {
            break;
        };
        completed += 1;
        if let Some((v, sust_ok)) = outcome {
            if sust_ok {
                any_sustained = true;
            }
            winners.push(v);
            if early_target_winners > 0 {
                if winners.len() >= early_target_winners {
                    break;
                }
                if grace_deadline.is_none() {
                    grace_deadline = Some(
                        tokio::time::Instant::now() + Duration::from_millis(grace_ms_after_first),
                    );
                }
            }
        }
    }
    phase_cancel.store(true, Ordering::Relaxed);
    for h in handles {
        h.abort();
    }
    winners.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| b.speed_bps.cmp(&a.speed_bps))
            .then_with(|| a.delay_ms.cmp(&b.delay_ms))
    });
    let failed_guids = failed.lock().unwrap_or_else(|p| p.into_inner()).clone();
    (winners, any_sustained, failed_guids)
}

#[allow(clippy::too_many_arguments)]
async fn verify_candidate_batch_with_goal(
    _core_lib: &CoreLibrary,
    batch: &[CandidatePotential],
    net: &PhysicalNetworkInfo,
    payload_url: &str,
    bind_if: Option<&str>,
    early_target_winners: usize,
    grace_ms_after_first: u64,
    blacklist_on_failure: bool,
    require_payload: bool,
    timeout_ms: i32,
) -> Vec<VerifiedCandidate> {
    if batch.is_empty() {
        return Vec::new();
    }
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<Option<VerifiedCandidate>>();
    let physical_ok = net.has_internet;
    let net_key = net.network_key.clone();
    let max_bytes = if require_payload { PROBE_BYTES } else { 0 };
    let goal_cancel = std::sync::Arc::new(AtomicBool::new(false));
    let sem = probe_semaphore();
    let mut handles = Vec::with_capacity(batch.len());

    for cand in batch {
        let cand_c = cand.clone();
        let url_c = payload_url.to_string();
        let bind_c = bind_if.map(String::from);
        let net_k = net_key.clone();
        let tx_c = tx.clone();
        let lib_ptr = CoreLibrary::global().ok();
        let sem_c = sem.clone();
        let cancel_c = goal_cancel.clone();
        handles.push(tokio::spawn(async move {
            let Ok(permit) = sem_c.acquire_owned().await else {
                let _ = tx_c.send(None);
                return;
            };
            if cancel_c.load(Ordering::Relaxed) {
                drop(permit);
                let _ = tx_c.send(None);
                return;
            }
            let _ = tokio::task::spawn_blocking(move || {
                let _permit = permit;
                if cancel_c.load(Ordering::Relaxed) {
                    let _ = tx_c.send(None);
                    return;
                }
                let Some(lib) = lib_ptr else {
                    let _ = tx_c.send(None);
                    return;
                };
                let Some(cfg): Option<Zeroizing<String>> =
                    build_probe_config_json(&cand_c.profile, bind_c.as_deref())
                else {
                    let _ = tx_c.send(None);
                    return;
                };
                let res = lib.probe_outbound(cfg, &url_c, max_bytes, timeout_ms);
                if cancel_c.load(Ordering::Relaxed) {
                    let _ = tx_c.send(None);
                    return;
                }
                let passed = if require_payload {
                    res.ok
                        && res.valid_payload
                        && res.bytes >= MIN_PAYLOAD_BYTES
                        && res.elapsed_ms > 0
                } else {
                    res.ok && res.elapsed_ms > 0
                };
                if passed {
                    let eff_bytes = if require_payload { res.bytes } else { 0 };
                    let verified = score_verified_candidate(
                        &cand_c,
                        res.elapsed_ms,
                        res.latency_ms,
                        eff_bytes,
                    );
                    if require_payload {
                        let fast = is_fast(res.bytes, verified.delay_ms);
                        record_throughput_and_tier(
                            &net_k,
                            &cand_c.profile,
                            res.bytes,
                            verified.delay_ms,
                            res.latency_ms.max(verified.delay_ms),
                            Some((cand_c.tier, verified.speed_bps, fast)),
                        );
                    }
                    let _ = tx_c.send(Some(verified));
                } else {
                    if blacklist_on_failure && physical_ok {
                        record_tier_outcome(&net_k, cand_c.tier, 0, false);
                        blacklist_guid(&cand_c.profile.guid);
                    }
                    let _ = tx_c.send(None);
                }
            })
            .await;
        }));
    }
    drop(tx);

    let total = batch.len();
    let mut completed = 0usize;
    let mut winners = Vec::new();
    let mut grace_deadline: Option<tokio::time::Instant> = None;

    while completed < total {
        let next_msg = if let Some(deadline) = grace_deadline {
            match tokio::time::timeout_at(deadline, rx.recv()).await {
                Ok(msg) => msg,
                Err(_) => break, // Grace window expired after fast winner(s) arrived — short-circuit dead timeouts!
            }
        } else {
            rx.recv().await
        };

        let Some(outcome) = next_msg else {
            break;
        };
        completed += 1;
        if let Some(v) = outcome {
            winners.push(v);
            if early_target_winners > 0 {
                if winners.len() >= early_target_winners {
                    break;
                }
                if grace_deadline.is_none() {
                    grace_deadline = Some(
                        tokio::time::Instant::now() + Duration::from_millis(grace_ms_after_first),
                    );
                }
            }
        }
    }
    goal_cancel.store(true, Ordering::Relaxed);
    for h in handles {
        h.abort();
    }

    // Rank empirical throughput & composite score ahead of historical sample counts so
    // fast fresh nodes beat stale 65 KB/s cached entries (GEMINI.md Rule 2).
    let now = now_ms();
    let qualities: HashMap<String, crate::health_policy::ThroughputQuality> = with_state(|s| {
        winners
            .iter()
            .map(|w| {
                let key = format!("{}:{}", w.profile.guid, net.network_key);
                let q = s
                    .evidence
                    .get(&key)
                    .map(|ev| throughput_quality(&ev.samples, now))
                    .unwrap_or_default();
                (w.profile.guid.clone(), q)
            })
            .collect()
    });

    winners.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| b.speed_bps.cmp(&a.speed_bps))
            .then_with(|| {
                let qa = qualities.get(&a.profile.guid).cloned().unwrap_or_default();
                let qb = qualities.get(&b.profile.guid).cloned().unwrap_or_default();
                compare_quality(&qa, &qb)
            })
            .then_with(|| a.delay_ms.cmp(&b.delay_ms))
    });
    winners
}

pub async fn reverify_candidates_for_failover(
    candidates: &[ProfileItem],
    net: &PhysicalNetworkInfo,
    bind_if: Option<&str>,
) -> Option<(ProfileItem, i64)> {
    if candidates.is_empty() {
        return None;
    }
    let Ok(core_lib) = CoreLibrary::global() else {
        return None;
    };
    let batch: Vec<CandidatePotential> = candidates
        .iter()
        .take(6)
        .map(|p| {
            let tier = p.transport_tier();
            CandidatePotential {
                profile: p.clone(),
                prebench_kbps: extract_prebench_kbps(&p.remarks),
                tier,
                score: 0,
                user_rtt_ms: 0,
            }
        })
        .collect();
    let mut winners = verify_candidate_batch_with_goal(
        &core_lib,
        &batch,
        net,
        CF_PAYLOAD_URL,
        bind_if,
        3,
        900,
        false,
        true,
        STAGE3_TIMEOUT_MS,
    )
    .await;
    if winners.is_empty() {
        winners = verify_candidate_batch_with_goal(
            &core_lib,
            &batch,
            net,
            JSDELIVR_PAYLOAD_URL,
            bind_if,
            2,
            800,
            false,
            true,
            STAGE3_TIMEOUT_MS,
        )
        .await;
    }
    winners.first().map(|w| (w.profile.clone(), w.delay_ms))
}

fn commit_winners(
    winners: &[VerifiedCandidate],
    net: PhysicalNetworkInfo,
    pool_len: usize,
    warm_hit: bool,
) -> SelectionResult {
    let best = &winners[0];
    let winner_guid = best.profile.guid.clone();
    let bl = blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    let mut verified_list: Vec<ProfileItem> = winners
        .iter()
        .filter(|w| w.speed_bps > 0)
        .map(|w| w.profile.clone())
        .collect();
    let mut seen_v: HashSet<String> = verified_list.iter().map(|p| p.guid.clone()).collect();
    for prev in peek_cached_verified(Some(&winner_guid), 12) {
        if !bl.contains(&prev.guid) && seen_v.insert(prev.guid.clone()) {
            verified_list.push(prev);
        }
        if verified_list.len() >= 12 {
            break;
        }
    }
    let mut verified_guids: Vec<String> = verified_list.iter().map(|p| p.guid.clone()).collect();
    replace_verified_queue(verified_list.into_iter().skip(1).collect());
    let now = now_ms();
    {
        let mut hq = hot_backup_queue().lock().unwrap_or_else(|p| p.into_inner());
        hq.clear();
        for backup in winners.iter().skip(1).filter(|b| b.speed_bps > 0).take(HOT_BACKUP_MAX) {
            hq.push(HotBackupEntry {
                profile: backup.profile.clone(),
                net_key: net.network_key.clone(),
                delay_ms: backup.delay_ms,
                speed_bps: backup.speed_bps,
                verified_at_ms: now,
                score: backup.score,
            });
        }
    }
    mutate_state(|s| {
        for prev_g in &s.verified_guids {
            if verified_guids.len() >= 16 {
                break;
            }
            if !bl.contains(prev_g) && seen_v.insert(prev_g.clone()) {
                verified_guids.push(prev_g.clone());
            }
        }
        s.last_scan_ms = now;
        s.last_winner_guid = winner_guid;
        s.verified_guids = verified_guids;
        upsert_warm_winners(&mut s.warm_winners, winners, &net.network_key, now);
    });
    SelectionResult {
        winner: best.profile.clone(),
        delay_ms: best.delay_ms,
        speed_bps: best.speed_bps,
        network: net,
        pool_count: pool_len,
        warm_hit,
    }
}

pub async fn prewarm_hot_backup_queue(
    active_guid: Option<&str>,
    net: &PhysicalNetworkInfo,
    bind_if: Option<&str>,
    target_count: usize,
) -> usize {
    if !net.has_internet {
        return 0;
    }
    let prewarm_lock = PREWARM_LOCK.get_or_init(|| Mutex::new(()));
    let _prewarm_guard = prewarm_lock.lock().await;
    let bl = blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    let now = now_ms();
    let (existing_valid, queued_guids) = {
        let mut hq = hot_backup_queue().lock().unwrap_or_else(|p| p.into_inner());
        // Drop entries that are already expired OR about to expire inside this prewarm cycle;
        // keeping near-expiry entries used to fill target_count and made the newly probed
        // replacements get discarded, leaving the hot-backup queue empty on failover.
        hq.retain(|e| {
            let expired = e.verified_at_ms <= 0
                || now < e.verified_at_ms
                || now - e.verified_at_ms > HOT_BACKUP_TTL_MS - HOT_BACKUP_REFRESH_MARGIN_MS;
            let wrong_net = !net.network_key.is_empty()
                && !e.net_key.is_empty()
                && e.net_key != net.network_key;
            let is_active = active_guid == Some(e.profile.guid.as_str());
            !expired && !wrong_net && !is_active && !bl.contains(&e.profile.guid)
        });
        let q: HashSet<String> = hq.iter().map(|e| e.profile.guid.clone()).collect();
        (hq.len(), q)
    };
    if existing_valid >= target_count {
        return existing_valid;
    }

    let Ok(core_lib) = CoreLibrary::global() else {
        return existing_valid;
    };
    let mut cands: Vec<ProfileItem> = peek_cached_verified(active_guid, 8)
        .into_iter()
        .filter(|p| !queued_guids.contains(&p.guid) && !bl.contains(&p.guid))
        .collect();
    if cands.len() < 4 {
        let seen: HashSet<String> = cands.iter().map(|p| p.guid.clone()).collect();
        let pool_extra: Vec<ProfileItem> = load_pool_profiles()
            .into_iter()
            .filter(|p| {
                active_guid != Some(p.guid.as_str())
                    && !bl.contains(&p.guid)
                    && !queued_guids.contains(&p.guid)
                    && !seen.contains(&p.guid)
            })
            .take(36)
            .collect();
        if !pool_extra.is_empty() {
            let ranked_extra = rank_tcp_reachable(&pool_extra, net, now, net.if_index).await;
            for cand in build_stratified_batch(&ranked_extra, 8) {
                if cands.len() >= 8 {
                    break;
                }
                cands.push(cand.profile);
            }
        }
    }
    if cands.is_empty() {
        return existing_valid;
    }
    let batch: Vec<CandidatePotential> = cands
        .into_iter()
        .take(6)
        .map(|p| CandidatePotential {
            tier: p.transport_tier(),
            prebench_kbps: extract_prebench_kbps(&p.remarks),
            profile: p,
            score: 0,
            user_rtt_ms: 0,
        })
        .collect();

    let mut winners = verify_candidate_batch_with_goal(
        &core_lib,
        &batch,
        net,
        CF_PAYLOAD_URL,
        bind_if,
        target_count.saturating_sub(existing_valid).max(2),
        1000,
        false,
        true,
        4500,
    )
    .await;
    if winners.is_empty() {
        winners = verify_candidate_batch_with_goal(
            &core_lib,
            &batch,
            net,
            JSDELIVR_PAYLOAD_URL,
            bind_if,
            target_count.saturating_sub(existing_valid).max(2),
            1000,
            false,
            true,
            4500,
        )
        .await;
    }

    let verified_at = now_ms();
    let latest_bl = blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    let mut hq = hot_backup_queue().lock().unwrap_or_else(|p| p.into_inner());
    // Re-prune before appending in case a failover/expiry/network change ran while probing.
    hq.retain(|e| {
        let wrong_net = !net.network_key.is_empty()
            && !e.net_key.is_empty()
            && e.net_key != net.network_key;
        e.verified_at_ms > 0
            && verified_at >= e.verified_at_ms
            && verified_at - e.verified_at_ms <= HOT_BACKUP_TTL_MS - HOT_BACKUP_REFRESH_MARGIN_MS
            && active_guid != Some(e.profile.guid.as_str())
            && !wrong_net
            && !latest_bl.contains(&e.profile.guid)
    });
    for w in winners {
        if hq.len() >= target_count {
            break;
        }
        if active_guid == Some(w.profile.guid.as_str())
            || latest_bl.contains(&w.profile.guid)
            || hq.iter().any(|e| e.profile.guid == w.profile.guid)
        {
            continue;
        }
        hq.push(HotBackupEntry {
            profile: w.profile,
            net_key: net.network_key.clone(),
            delay_ms: w.delay_ms,
            speed_bps: w.speed_bps,
            verified_at_ms: verified_at,
            score: w.score,
        });
    }
    hq.len()
}

#[derive(Debug, Clone)]
pub struct GamingStabilityMetrics {
    pub sent: usize,
    pub received: usize,
    pub loss_ratio: f64,
    pub avg_ping_ms: i64,
    pub min_ping_ms: i64,
    pub max_ping_ms: i64,
    pub p90_ping_ms: i64,
    pub jitter_ms: f64,
    pub stability_percent: i32,
    pub stability_score: i64,
}

pub fn evaluate_gaming_stability(rtts: &[i64], total_sent: usize) -> GamingStabilityMetrics {
    let valid: Vec<i64> = rtts.iter().copied().filter(|&x| x > 0).collect();
    let sent = total_sent.max(valid.len()).max(1);
    if valid.is_empty() {
        return GamingStabilityMetrics {
            sent,
            received: 0,
            loss_ratio: 1.0,
            avg_ping_ms: -1,
            min_ping_ms: -1,
            max_ping_ms: -1,
            p90_ping_ms: -1,
            jitter_ms: 9999.0,
            stability_percent: 0,
            stability_score: i64::MIN,
        };
    }

    let loss_ratio = (sent.saturating_sub(valid.len())) as f64 / (sent as f64);
    let sum: i64 = valid.iter().sum();
    let avg_ping = (sum as f64) / (valid.len() as f64);
    let jitter = if valid.len() >= 2 {
        let diff_sum: f64 = valid.windows(2).map(|w| (w[1] - w[0]).abs() as f64).sum();
        diff_sum / ((valid.len() - 1) as f64)
    } else {
        0.0
    };

    let mut sorted = valid.clone();
    sorted.sort_unstable();
    let min_ping = sorted[0];
    let max_ping = *sorted.last().unwrap_or(&min_ping);
    let median_ping = sorted[sorted.len() / 2] as f64;
    let p15_idx = ((sorted.len() as f64) * 0.15) as usize;
    let p90_idx = (((sorted.len() - 1) as f64) * 0.90) as usize;
    let p90_ping = sorted[p90_idx.min(sorted.len() - 1)];
    let spike_spread = (p90_ping - sorted[p15_idx.min(sorted.len() - 1)]).max(0) as f64;

    let max_spike = (max_ping - min_ping).max(0) as f64;
    let raw_pct = 100.0 - (loss_ratio * 250.0) - (jitter * 0.50) - (spike_spread * 0.15) - (max_spike * 0.05);
    let stability_percent = (raw_pct.round() as i32).clamp(0, 100);
    let blended_rtt = (median_ping * 0.45) + (avg_ping * 0.55);
    let excess_jitter = (jitter - 20.0).max(0.0) * 1.4;
    let effective_cost = blended_rtt
        + (jitter * 2.0)
        + excess_jitter
        + (spike_spread * 0.50)
        + (max_spike * 0.15)
        + (loss_ratio * 6000.0);
    let stability_score = (200_000.0 - effective_cost * 100.0) as i64;

    GamingStabilityMetrics {
        sent,
        received: valid.len(),
        loss_ratio,
        avg_ping_ms: (avg_ping.round() as i64).max(1),
        min_ping_ms: min_ping,
        max_ping_ms: max_ping,
        p90_ping_ms: p90_ping,
        jitter_ms: jitter,
        stability_percent,
        stability_score,
    }
}

fn gaming_transport_tie_break_ms(p: &ProfileItem) -> i64 {
    // Gentle tie-breaker (max +-3ms) so real lower ping on the user's ISP ALWAYS dominates!
    match p.transport_tier() {
        TransportTier::RealityVision => 2,
        TransportTier::Hysteria2 => 1,
        TransportTier::WarpDedicated | TransportTier::WsTls => 0,
        TransportTier::Grpc => -2,
        TransportTier::Xhttp => -3,
        TransportTier::MultiProto => {
            if p.config_type == ConfigType::Shadowsocks && p.is_modern_or_outline_ss() {
                1
            } else if p.config_type == ConfigType::Trojan {
                1
            } else {
                0
            }
        }
        TransportTier::DirectDpiShield => -500,
    }
}

fn build_lowest_ping_gaming_batch(
    ranked_by_low_rtt: &[CandidatePotential],
    target_size: usize,
) -> Vec<CandidatePotential> {
    if ranked_by_low_rtt.len() <= target_size {
        return ranked_by_low_rtt.to_vec();
    }
    let mut selected = Vec::with_capacity(target_size);
    let mut host_counts: HashMap<String, usize> = HashMap::new();
    let mut udp_count = 0usize;
    for cand in ranked_by_low_rtt {
        if selected.len() >= target_size {
            break;
        }
        let is_udp = cand.profile.is_udp_or_complex();
        if is_udp && udp_count >= 1 {
            continue;
        }
        let h_key = if cand.profile.server.trim().is_empty() {
            cand.profile.guid.clone()
        } else {
            cand.profile.server.trim().to_ascii_lowercase()
        };
        let cnt = host_counts.get(&h_key).copied().unwrap_or(0);
        if cnt >= 2 {
            continue;
        }
        host_counts.insert(h_key, cnt + 1);
        if is_udp {
            udp_count += 1;
        }
        selected.push(cand.clone());
    }
    if selected.len() < target_size {
        let chosen: HashSet<String> = selected.iter().map(|c| c.profile.guid.clone()).collect();
        for cand in ranked_by_low_rtt {
            if selected.len() >= target_size {
                break;
            }
            if !chosen.contains(&cand.profile.guid) {
                selected.push(cand.clone());
            }
        }
    }
    selected
}

async fn rank_low_latency_for_gaming(
    profiles: &[ProfileItem],
    bind_if_index: u32,
) -> Vec<CandidatePotential> {
    // Sweep ALL non-blacklisted servers in the pool directly on the user's ISP (0 reliance on US-East prebench MB/s!)
    let mut tcp_targets = Vec::with_capacity(profiles.len());
    let mut udp_wildcards = Vec::new();
    for p in profiles {
        let tier = p.transport_tier();
        if tier == TransportTier::DirectDpiShield || p.config_type == ConfigType::CustomOutbound {
            continue;
        }
        let cand = CandidatePotential {
            profile: p.clone(),
            prebench_kbps: extract_prebench_kbps(&p.remarks),
            tier,
            score: 0,
            user_rtt_ms: 0,
        };
        if p.is_udp_or_complex() {
            if tier == TransportTier::Hysteria2 && udp_wildcards.len() < 2 {
                udp_wildcards.push(cand);
            }
        } else {
            tcp_targets.push(cand);
        }
    }

    let sem = std::sync::Arc::new(Semaphore::new(64));
    let mut handles = Vec::with_capacity(tcp_targets.len());
    for cand in tcp_targets {
        let sem_c = sem.clone();
        handles.push(tokio::spawn(async move {
            let _permit = sem_c.acquire().await.ok()?;
            let rtt1 = tcp_connect_ms(
                &cand.profile.server,
                cand.profile.server_port,
                750,
                bind_if_index,
            )
            .await?;
            Some((cand, rtt1))
        }));
    }

    let mut first_pass = Vec::new();
    for h in handles {
        if let Ok(Some(item)) = h.await {
            first_pass.push(item);
        }
    }
    first_pass.sort_by_key(|x| x.1);

    if first_pass.is_empty() {
        return profiles
            .iter()
            .map(|p| CandidatePotential {
                profile: p.clone(),
                prebench_kbps: extract_prebench_kbps(&p.remarks),
                tier: p.transport_tier(),
                score: 0,
                user_rtt_ms: 0,
            })
            .collect();
    }

    // Confirm top 24 fastest responders with a 2nd live socket RTT sample on user's ISP
    let split_at = first_pass.len().min(24);
    let tail_items = first_pass.split_off(split_at);
    let mut confirm_handles = Vec::with_capacity(first_pass.len());
    for (cand, rtt1) in first_pass {
        confirm_handles.push(tokio::spawn(async move {
            let rtt2 = tcp_connect_ms(
                &cand.profile.server,
                cand.profile.server_port,
                550,
                bind_if_index,
            )
            .await;
            let eff_rtt = match rtt2 {
                Some(r2) => (rtt1 + r2 + 1) / 2,
                None => rtt1 + 140,
            };
            let eff_cost = (eff_rtt - gaming_transport_tie_break_ms(&cand.profile)).max(1);
            CandidatePotential {
                score: 100_000 - eff_cost * 100,
                ..cand
            }
        }));
    }

    let mut confirmed_top = Vec::with_capacity(confirm_handles.len());
    for h in confirm_handles {
        if let Ok(c) = h.await {
            confirmed_top.push(c);
        }
    }
    confirmed_top.sort_by(|a, b| b.score.cmp(&a.score));

    let mut result =
        Vec::with_capacity(confirmed_top.len() + tail_items.len() + udp_wildcards.len());
    result.extend(confirmed_top);
    if let Some(hy2) = udp_wildcards.into_iter().next() {
        let insert_idx = result.len().min(14);
        result.insert(insert_idx, hy2);
    }
    for (cand, rtt1) in tail_items {
        let eff_cost = (rtt1 - gaming_transport_tie_break_ms(&cand.profile)).max(1);
        result.push(CandidatePotential {
            score: 100_000 - eff_cost * 100,
            ..cand
        });
    }
    result
}

async fn probe_gaming_stability_10s(
    profile: &ProfileItem,
    bind_if: Option<&str>,
    cancel_flag: &AtomicBool,
) -> GamingStabilityMetrics {
    if cancel_flag.load(Ordering::Relaxed) {
        return evaluate_gaming_stability(&[], 1);
    }

    // Prefer persistent single-instance Keep-Alive in-tunnel 10s ping (20 samples @ 500ms)
    // so we measure pure in-tunnel RTT & micro-jitter instead of 10 cold Xray/TLS boots!
    let p_fast = profile.clone();
    let bind_fast = bind_if.map(String::from);
    if let Ok(lib) = CoreLibrary::global() {
        if let Some(cfg) = build_probe_config_json(&p_fast, bind_fast.as_deref()) {
            let mut handle = tokio::task::spawn_blocking(move || {
                lib.probe_gaming_10s(cfg, "https://cp.cloudflare.com/generate_204", 10_000, 500)
            });
            let fast_outcome = loop {
                if cancel_flag.load(Ordering::Relaxed) {
                    return evaluate_gaming_stability(&[], 1);
                }
                tokio::select! {
                    res = &mut handle => break res.ok().flatten(),
                    _ = tokio::time::sleep(Duration::from_millis(120)) => {}
                }
            };
            if let Some((rtts, sent)) = fast_outcome {
                if sent > 0 {
                    let mut m = evaluate_gaming_stability(&rtts, sent);
                    if m.received > 0 {
                        m.stability_score += gaming_transport_tie_break_ms(profile) * 100;
                    }
                    return m;
                }
            }
        }
    }

    let mut rtts = Vec::with_capacity(12);
    let mut sent = 0usize;
    let mut consecutive_losses = 0usize;
    let started = Instant::now();
    let window = Duration::from_secs(10);

    while started.elapsed() < window {
        if cancel_flag.load(Ordering::Relaxed) {
            break;
        }
        let tick_start = Instant::now();
        sent += 1;
        let p_clone = profile.clone();
        let bind_c = bind_if.map(String::from);
        let lib_opt = CoreLibrary::global().ok();
        let sample = tokio::task::spawn_blocking(move || -> Option<i64> {
            let lib = lib_opt?;
            let cfg = build_probe_config_json(&p_clone, bind_c.as_deref())?;
            let res = lib.probe_outbound(cfg, "https://cp.cloudflare.com/generate_204", 0, 4000);
            if res.ok && (res.latency_ms > 0 || res.elapsed_ms > 0) {
                Some(if res.latency_ms > 0 {
                    res.latency_ms
                } else {
                    res.elapsed_ms
                })
            } else {
                None
            }
        })
        .await
        .ok()
        .flatten();

        if let Some(rtt) = sample {
            rtts.push(rtt);
            consecutive_losses = 0;
        } else {
            consecutive_losses += 1;
            if consecutive_losses >= 3 && rtts.is_empty() {
                break;
            }
        }

        if started.elapsed() >= window || cancel_flag.load(Ordering::Relaxed) {
            break;
        }
        let elapsed_tick = tick_start.elapsed();
        let rem_window = window.saturating_sub(started.elapsed());
        let rem_tick = Duration::from_secs(1)
            .saturating_sub(elapsed_tick)
            .min(rem_window);
        if rem_tick > Duration::from_millis(20) {
            tokio::time::sleep(rem_tick).await;
        }
    }

    let mut m = evaluate_gaming_stability(&rtts, sent);
    if m.received > 0 {
        m.stability_score += gaming_transport_tie_break_ms(profile) * 100;
    }
    m
}

async fn select_best_server_for_gaming(
    core_lib: &CoreLibrary,
    pool: &[ProfileItem],
    net: &PhysicalNetworkInfo,
    bind_if: Option<&str>,
    bind_if_idx: u32,
    total_pool_len: usize,
    cancel_flag: &AtomicBool,
) -> Result<Option<SelectionResult>, String> {
    set_connect_stage("gaming_shortlist");
    let ranked = rank_low_latency_for_gaming(pool, bind_if_idx).await;
    let mut verified_guids = HashSet::new();
    let mut verified_pool = Vec::new();

    for (wave_idx, payload_url) in [CF_PAYLOAD_URL, JSDELIVR_PAYLOAD_URL].iter().enumerate() {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        let remaining: Vec<CandidatePotential> = ranked
            .iter()
            .filter(|c| !verified_guids.contains(&c.profile.guid))
            .cloned()
            .collect();
        let batch = build_lowest_ping_gaming_batch(&remaining, if wave_idx == 0 { 16 } else { 10 });
        if batch.is_empty() {
            break;
        }
        let wave_winners = verify_candidate_batch_with_goal(
            core_lib,
            &batch,
            net,
            payload_url,
            bind_if,
            8,
            1500,
            false,
            true,
            STAGE3_TIMEOUT_MS,
        )
        .await;
        for wv in wave_winners {
            if verified_guids.insert(wv.profile.guid.clone()) {
                verified_pool.push(wv);
            }
        }
        if verified_pool.len() >= 4 {
            break;
        }
    }

    if verified_pool.is_empty() {
        return Ok(None);
    }

    // Refine pure 0-payload tunnel RTT (`generate_204`) in parallel so shortlist ranks strictly
    // by true game ping on the user's ISP (never 32 KiB transfer duration!)
    let mut pure_handles = Vec::with_capacity(verified_pool.len());
    for mut v in verified_pool {
        let bind_c = bind_if.map(String::from);
        let lib_opt = CoreLibrary::global().ok();
        pure_handles.push(tokio::task::spawn_blocking(move || {
            if let Some(lib) = lib_opt {
                if let Some(cfg) = build_probe_config_json(&v.profile, bind_c.as_deref()) {
                    let p_res =
                        lib.probe_outbound(cfg, "https://cp.cloudflare.com/generate_204", 0, 4000);
                    if p_res.ok && p_res.latency_ms > 0 {
                        v.pure_rtt_ms = p_res.latency_ms;
                    }
                }
            }
            v.delay_ms = v.pure_rtt_ms;
            v
        }));
    }
    let mut pure_pool = Vec::with_capacity(pure_handles.len());
    for h in pure_handles {
        if let Ok(v) = h.await {
            pure_pool.push(v);
        }
    }

    pure_pool.sort_by_key(|v| v.pure_rtt_ms - gaming_transport_tie_break_ms(&v.profile));
    let mut seen_hosts = HashSet::new();
    let mut shortlist = Vec::with_capacity(4);
    for v in &pure_pool {
        let h = v.profile.server.trim().to_ascii_lowercase();
        if !h.is_empty() && !seen_hosts.insert(h) && pure_pool.len() > 4 {
            continue;
        }
        shortlist.push(v.clone());
        if shortlist.len() >= 4 {
            break;
        }
    }
    if shortlist.is_empty() {
        shortlist.extend(pure_pool.iter().take(4).cloned());
    }

    let mut evaluated: Vec<(VerifiedCandidate, GamingStabilityMetrics)> = Vec::new();
    for (idx, finalist) in shortlist.iter().enumerate() {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        let stage_name = match idx {
            0 => "gaming_stability_1",
            1 => "gaming_stability_2",
            _ => "gaming_stability_3",
        };
        set_connect_stage(stage_name);
        let metrics = probe_gaming_stability_10s(&finalist.profile, bind_if, cancel_flag).await;
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        if metrics.received >= 2 {
            let mut updated = finalist.clone();
            updated.delay_ms = metrics.avg_ping_ms;
            updated.pure_rtt_ms = metrics.avg_ping_ms;
            updated.score = metrics.stability_score;
            evaluated.push((updated, metrics));
        }
    }

    let low_loss: Vec<(VerifiedCandidate, GamingStabilityMetrics)> = evaluated
        .iter()
        .filter(|(_, m)| m.received >= 5 && m.loss_ratio <= 0.10)
        .cloned()
        .collect();
    let mut final_pool = if !low_loss.is_empty() { low_loss } else { evaluated };
    let final_ranked: Vec<VerifiedCandidate> = if !final_pool.is_empty() {
        final_pool.sort_by(|a, b| {
            b.1.stability_score
                .cmp(&a.1.stability_score)
                .then_with(|| a.1.avg_ping_ms.cmp(&b.1.avg_ping_ms))
        });
        let chosen: HashSet<String> = final_pool.iter().map(|x| x.0.profile.guid.clone()).collect();
        let mut out: Vec<VerifiedCandidate> = final_pool.into_iter().map(|x| x.0).collect();
        for rest in pure_pool {
            if !chosen.contains(&rest.profile.guid) {
                out.push(rest);
            }
        }
        out
    } else {
        pure_pool
    };

    Ok(Some(commit_winners(
        &final_ranked,
        net.clone(),
        total_pool_len,
        false,
    )))
}

fn register_wave_failures(
    failed_guids: &[String],
    batch: &[CandidatePotential],
    net_key: &str,
    physical_online: bool,
    counts: &mut HashMap<String, u32>,
    tiers: &mut HashMap<String, TransportTier>,
) {
    if failed_guids.is_empty() || !physical_online {
        return;
    }
    for guid in failed_guids {
        let count = counts.entry(guid.clone()).or_insert(0);
        *count += 1;
        if let Some(c) = batch.iter().find(|c| &c.profile.guid == guid) {
            tiers.insert(guid.clone(), c.tier);
        }
        // One CDN timeout/reset must never poison a healthy node; require two independent
        // failed live checks before blacklisting it for the session.
        if *count >= 2 {
            let tier = tiers.get(guid).copied().unwrap_or(TransportTier::MultiProto);
            record_tier_outcome(net_key, tier, 0, false);
            blacklist_guid(guid);
        }
    }
}

fn ranked_potentials_from_profiles(
    pool: &[ProfileItem],
    net: &PhysicalNetworkInfo,
    _now: i64,
) -> Vec<CandidatePotential> {
    let mut out: Vec<CandidatePotential> = pool
        .iter()
        .filter(|p| p.config_type.is_hotaru_supported())
        .map(|p| {
            let tier = p.transport_tier();
            let prebench = extract_prebench_kbps(&p.remarks);
            let score = compute_candidate_potential_score(
                p,
                prebench,
                tier,
                net.kind,
                0,
                0,
                0,
            );
            CandidatePotential {
                profile: p.clone(),
                prebench_kbps: prebench,
                tier,
                score,
                user_rtt_ms: 0,
            }
        })
        .collect();
    out.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.profile.guid.cmp(&b.profile.guid))
    });
    out
}

/// Quick PostConnectGate failover picker (no network scan) mirroring Android
/// `selectNextGateCandidate`: ranks all non-excluded candidates from local signals,
/// preferring non-blacklisted nodes, and never returns an already-excluded GUID.
pub fn select_next_gate_candidate(exclude: &HashSet<String>) -> Option<(ProfileItem, i64)> {
    let net = detect_physical_network();
    let pool: Vec<ProfileItem> = load_pool_profiles()
        .into_iter()
        .filter(|p| !exclude.contains(&p.guid))
        .collect();
    if pool.is_empty() {
        return None;
    }
    let bl = blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    let potentials = ranked_potentials_from_profiles(&pool, &net, now_ms());
    let by_guid: HashMap<&str, &CandidatePotential> = potentials
        .iter()
        .map(|c| (c.profile.guid.as_str(), c))
        .collect();
    let mut ordered: Vec<String> = Vec::with_capacity(potentials.len());
    let mut seen: HashSet<String> = HashSet::with_capacity(potentials.len());
    if let Ok(cached) = last_gate_order().lock() {
        for g in cached.iter() {
            if !exclude.contains(g) && by_guid.contains_key(g.as_str()) && seen.insert(g.clone()) {
                ordered.push(g.clone());
            }
        }
    }
    for p in &potentials {
        if !exclude.contains(&p.profile.guid) && seen.insert(p.profile.guid.clone()) {
            ordered.push(p.profile.guid.clone());
        }
    }
    let shortlist = select_gate_candidates(
        &ordered,
        exclude,
        &bl,
        GATE_FALLBACK_POOL_SIZE,
    );
    let guid = shortlist.first()?;
    let pick = potentials
        .iter()
        .find(|c| &c.profile.guid == guid)?
        .clone();
    Some((pick.profile, 0))
}

pub async fn select_best_server(
    force_rescan: bool,
    bind_if: Option<&str>,
    cancel_flag: &AtomicBool,
) -> Result<SelectionResult, String> {
    let lock = SCAN_LOCK.get_or_init(|| Mutex::new(()));
    let _guard = lock.lock().await;

    let net = detect_physical_network();
    let local_ip = net.local_ipv4.map(std::net::IpAddr::V4);
    let core_lib = CoreLibrary::global()?;
    let is_gaming_mode = with_state(|s| s.gaming_mode);

    // Stage 1: Sync feed only when pool is scarce/stale or explicitly forced (prevents 3.5s blocking on every tap).
    let existing_count = with_state(|s| s.cached_uris.len());
    if force_rescan || existing_count < 30 {
        set_connect_stage("updating_nodes");
        let _ = refresh_subscription_silently_bounded(force_rescan, local_ip, 5000).await;
    } else {
        let _ = refresh_subscription_silently_bounded(false, local_ip, 2200).await;
    }
    if cancel_flag.load(Ordering::Relaxed) {
        return Err("Cancelled".to_string());
    }

    let mut pool = load_pool_profiles();
    if pool.is_empty() {
        set_connect_stage("updating_nodes");
        let _ = refresh_subscription_silently_bounded(true, local_ip, 4500).await;
        pool = load_pool_profiles();
    }
    if cancel_flag.load(Ordering::Relaxed) {
        return Err("Cancelled".to_string());
    }

    if force_rescan {
        clear_transient_blocks();
    }
    let total_pool_len = pool.len();
    // Never wipe the whole transient blacklist just because fewer than three healthy nodes
    // remain: that caused PostConnectGate/watchdog failover to cycle the same dead top nodes.
    // Prefer non-blacklisted nodes and only fall back to the remaining pool when none are left.
    let non_blacklisted: Vec<ProfileItem> = {
        let bl = blacklist_set().lock().unwrap_or_else(|p| p.into_inner());
        let filtered: Vec<ProfileItem> = pool
            .iter()
            .filter(|p| !bl.contains(&p.guid))
            .cloned()
            .collect();
        if filtered.is_empty() && !pool.is_empty() {
            pool
        } else {
            filtered
        }
    };

    let bind_if_idx = if bind_if.is_some() { net.if_index } else { 0 };

    if is_gaming_mode {
        if let Some(gaming_res) = select_best_server_for_gaming(
            &core_lib,
            &non_blacklisted,
            &net,
            bind_if,
            bind_if_idx,
            total_pool_len,
            cancel_flag,
        )
        .await?
        {
            return Ok(gaming_res);
        }
    }

    // Stage 0 (Client-Side Fast-Path): test up to 6 previously proven winners on the active network
    // via single-pass two-phase probe BEFORE running a 450-node TCP sweep.
    {
        let now_fp = now_ms();
        let bl_fp = blacklist_set().lock().unwrap().clone();
        let (last_winner, verified_guids, recent_scan_ok, fast_eligible_guids) = with_state(|s| {
            let scan_fresh = is_fresh(s.last_scan_ms, now_fp, 30 * 60_000);
            let lw = if s.last_winner_guid.is_empty() {
                None
            } else {
                Some(s.last_winner_guid.clone())
            };
            let mut eligible: HashSet<String> = HashSet::new();
            for p in &non_blacklisted {
                let key = format!("{}:{}", p.guid, net.network_key);
                if let Some(ev) = s.evidence.get(&key) {
                    let q = throughput_quality(&ev.samples, now_fp);
                    if q.latest_fast || q.confirmed_fast || is_fresh(ev.measured_at, now_fp, 30 * 60_000) {
                        eligible.insert(p.guid.clone());
                    }
                }
            }
            let warm_guids = match_warm_cache_guids(
                &s.warm_winners,
                &non_blacklisted,
                &net.network_key,
                &bl_fp,
                now_fp,
            );
            let mut merged_verified = warm_guids.clone();
            for g in &warm_guids {
                eligible.insert(g.clone());
            }
            for g in &s.verified_guids {
                if !merged_verified.contains(g) {
                    merged_verified.push(g.clone());
                }
            }
            (lw, merged_verified, scan_fresh, eligible)
        });
        let fast_profiles = select_fast_path_profiles(
            last_winner.as_deref(),
            &verified_guids,
            &non_blacklisted,
            &bl_fp,
            FAST_PATH_MAX_CANDIDATES,
        );
        let fast_batch: Vec<CandidatePotential> = fast_profiles
            .into_iter()
            .filter(|p| {
                recent_scan_ok
                    || last_winner.as_deref() == Some(p.guid.as_str())
                    || fast_eligible_guids.contains(&p.guid)
            })
            .map(|p| CandidatePotential {
                tier: p.transport_tier(),
                prebench_kbps: extract_prebench_kbps(&p.remarks),
                profile: p,
                score: 0,
                user_rtt_ms: 0,
            })
            .collect();
        if !fast_batch.is_empty() && !cancel_flag.load(Ordering::Relaxed) {
            set_connect_stage("speed_test_wave_1");
            let (fast_winners, fast_sustained, _fast_failed) = verify_candidate_batch_two_phase(
                &core_lib,
                &fast_batch,
                &net,
                GOOGLE_CDN_PAYLOAD_URL,
                GOOGLE_CDN_SUSTAINED_URL,
                SUSTAINED_STREAM_BYTES,
                bind_if,
                3,
                700,
                false,
                4200,
            )
            .await;
            if fast_sustained {
                let sustained_winners: Vec<VerifiedCandidate> = fast_winners
                    .into_iter()
                    .filter(|w| w.sustained_verified)
                    .collect();
                if let Some(best) = sustained_winners.first() {
                    if best.speed_bps >= FAST_PATH_MIN_WIRE_BPS {
                        return Ok(commit_winners(
                            &sustained_winners,
                            net,
                            total_pool_len,
                            true,
                        ));
                    }
                }
            }
        }
    }

    // Stage 2: Fast single-wave 48-concurrent TCP reachability & smart candidate ranking (~0.3s-1.0s)
    set_connect_stage("tcp_sweep");
    let now = now_ms();
    let scan_started = Instant::now();
    let probe_cores = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4);
    let scan_remaining_ms = || {
        remaining_budget_ms(
            0,
            scan_started.elapsed().as_millis() as u64,
            SCAN_TOTAL_BUDGET_MS,
        )
    };
    let ranked = rank_tcp_reachable(&non_blacklisted, &net, now, bind_if_idx).await;
    if let Ok(mut order) = last_gate_order().lock() {
        *order = ranked.iter().map(|c| c.profile.guid.clone()).collect();
    }

    let mut attempted = HashSet::new();
    let mut wave1_failed_pool: Vec<CandidatePotential> = Vec::new();
    let mut reserve_winners: Vec<VerifiedCandidate> = Vec::new();
    let mut scan_failure_counts: HashMap<String, u32> = HashMap::new();
    let mut scan_failure_tiers: HashMap<String, TransportTier> = HashMap::new();
    let waves = [
        ("speed_test_wave_1", CF_PAYLOAD_URL),
        ("speed_test_wave_2", JSDELIVR_PAYLOAD_URL),
        ("speed_test_wave_3", GOOGLE_CDN_PAYLOAD_URL),
    ];

    for (stage_name, payload_url) in &waves {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        let remaining_scan_ms = scan_remaining_ms();
        if remaining_scan_ms < minimum_wave_budget_ms(STAGE3_TIMEOUT_MS as u64) {
            break;
        }
        let target_batch = scan_batch_size(
            probe_cores,
            remaining_scan_ms,
            STAGE3_TIMEOUT_MS as u64,
        );
        let wave_timeout_ms = remaining_scan_ms
            .min(STAGE3_TIMEOUT_MS as u64)
            .clamp(2_500, STAGE3_TIMEOUT_MS as u64) as i32;
        set_connect_stage(stage_name);
        let bl_now = blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let batch = if *stage_name == "speed_test_wave_2" && !wave1_failed_pool.is_empty() {
            let retry_len = wave1_failed_pool.len().min((target_batch / 2).max(2));
            let retry_slice: Vec<CandidatePotential> = wave1_failed_pool
                .iter()
                .filter(|c| !bl_now.contains(&c.profile.guid))
                .take(retry_len)
                .cloned()
                .collect();
            let retry_set: HashSet<String> =
                retry_slice.iter().map(|c| c.profile.guid.clone()).collect();
            let remaining: Vec<CandidatePotential> = ranked
                .iter()
                .filter(|c| {
                    !attempted.contains(&c.profile.guid)
                        && !retry_set.contains(&c.profile.guid)
                        && !bl_now.contains(&c.profile.guid)
                })
                .cloned()
                .collect();
            let mut combined = retry_slice;
            let fresh_target = target_batch.saturating_sub(combined.len()).max(1);
            combined.extend(build_stratified_batch(&remaining, fresh_target));
            combined
        } else {
            let remaining: Vec<CandidatePotential> = ranked
                .iter()
                .filter(|c| {
                    !attempted.contains(&c.profile.guid) && !bl_now.contains(&c.profile.guid)
                })
                .cloned()
                .collect();
            build_stratified_batch(&remaining, target_batch)
        };
        if batch.is_empty() {
            break;
        }
        for c in &batch {
            attempted.insert(c.profile.guid.clone());
        }
        let sust_url = if *payload_url == JSDELIVR_PAYLOAD_URL {
            JSDELIVR_SUSTAINED_URL
        } else if *payload_url == GOOGLE_CDN_PAYLOAD_URL {
            GOOGLE_CDN_SUSTAINED_URL
        } else {
            CF_SUSTAINED_URL
        };
        let (winners, already_sustained, failed_guids) = verify_candidate_batch_two_phase(
            &core_lib,
            &batch,
            &net,
            payload_url,
            sust_url,
            SUSTAINED_STREAM_BYTES,
            bind_if,
            6,
            1000,
            false,
            wave_timeout_ms,
        )
        .await;
        register_wave_failures(
            &failed_guids,
            &batch,
            &net.network_key,
            net.has_internet,
            &mut scan_failure_counts,
            &mut scan_failure_tiers,
        );
        if !winners.is_empty() {
            let confirmed = if already_sustained {
                // Only candidates that individually passed the 64 KiB sustained phase here;
                // never let a wave-only burst winner ride along merely because another did.
                winners
                    .into_iter()
                    .filter(|w| w.sustained_verified)
                    .collect()
            } else {
                verify_finalists_shootout(winners, &net, payload_url, bind_if, true, true).await
            };
            if !confirmed.is_empty() {
                let existing: HashSet<String> = reserve_winners
                    .iter()
                    .map(|w| w.profile.guid.clone())
                    .collect();
                for c in confirmed {
                    if !existing.contains(&c.profile.guid) {
                        reserve_winners.push(c);
                    }
                }
                let best_bps = reserve_winners
                    .iter()
                    .map(|w| w.speed_bps)
                    .max()
                    .unwrap_or(0);
                let satisfied = !reserve_winners.is_empty()
                    && (best_bps >= FAST_ENOUGH_FINALIST_WIRE_BPS
                        || (best_bps >= MIN_SATISFICING_WIRE_BPS && reserve_winners.len() >= 2));
                if satisfied {
                    reserve_winners.sort_by(|a, b| {
                        b.score
                            .cmp(&a.score)
                            .then_with(|| b.speed_bps.cmp(&a.speed_bps))
                            .then_with(|| a.delay_ms.cmp(&b.delay_ms))
                    });
                    return Ok(commit_winners(&reserve_winners, net, total_pool_len, false));
                }
            }
        }
        if *stage_name == "speed_test_wave_1" {
            let pass_set: HashSet<String> = reserve_winners
                .iter()
                .map(|w| w.profile.guid.clone())
                .collect();
            for c in batch {
                if !pass_set.contains(&c.profile.guid) {
                    wave1_failed_pool.push(c);
                }
            }
        }
    }

    // Focused Deep Sweep Wave: probes more diverse untested nodes if speed target wasn't reached yet
    let deep_remaining_ms = scan_remaining_ms();
    if deep_remaining_ms >= minimum_wave_budget_ms(STAGE3_TIMEOUT_MS as u64) {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        set_connect_stage("speed_test_wave_2");
        let bl_now = blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let remaining: Vec<CandidatePotential> = ranked
            .iter()
            .filter(|c| {
                !attempted.contains(&c.profile.guid) && !bl_now.contains(&c.profile.guid)
            })
            .cloned()
            .collect();
        let deep_target = scan_batch_size(
            probe_cores,
            deep_remaining_ms,
            STAGE3_TIMEOUT_MS as u64,
        );
        let deep_timeout_ms = deep_remaining_ms
            .min(STAGE3_TIMEOUT_MS as u64)
            .clamp(2_500, STAGE3_TIMEOUT_MS as u64) as i32;
        let batch = build_stratified_batch(&remaining, deep_target);
        if !batch.is_empty() {
            for c in &batch {
                attempted.insert(c.profile.guid.clone());
            }
            let winners = verify_candidate_batch_with_goal(
                &core_lib,
                &batch,
                &net,
                JSDELIVR_PAYLOAD_URL,
                bind_if,
                5,
                2000,
                false,
                true,
                deep_timeout_ms,
            )
            .await;
            if !winners.is_empty() {
                let confirmed = verify_finalists_shootout(
                    winners,
                    &net,
                    JSDELIVR_PAYLOAD_URL,
                    bind_if,
                    true,
                    true,
                )
                .await;
                let existing: HashSet<String> = reserve_winners
                    .iter()
                    .map(|w| w.profile.guid.clone())
                    .collect();
                for c in confirmed {
                    if !existing.contains(&c.profile.guid) {
                        reserve_winners.push(c);
                    }
                }
            }
        }
    }

    if !reserve_winners.is_empty() {
        reserve_winners.sort_by(|a, b| {
            b.score
                .cmp(&a.score)
                .then_with(|| b.speed_bps.cmp(&a.speed_bps))
                .then_with(|| a.delay_ms.cmp(&b.delay_ms))
        });
        return Ok(commit_winners(&reserve_winners, net, total_pool_len, false));
    }

    // CloudRecovery (bound to physical NIC IPv4 if running inside active TUN failover)
    let cloud_remaining_ms = scan_remaining_ms();
    if !cancel_flag.load(Ordering::Relaxed)
        && cloud_remaining_ms >= minimum_wave_budget_ms(STAGE3_TIMEOUT_MS as u64)
    {
        set_connect_stage("cloud_recovery");
        let _ = refresh_subscription_silently_bounded(true, local_ip, 1_500).await;
        let bl_now = blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let fresh_pool: Vec<ProfileItem> = load_pool_profiles()
            .into_iter()
            .filter(|p| !attempted.contains(&p.guid) && !bl_now.contains(&p.guid))
            .collect();
        if !fresh_pool.is_empty() {
            let fresh_ranked = rank_tcp_reachable(&fresh_pool, &net, now_ms(), bind_if_idx).await;
            let fresh_remaining = scan_remaining_ms();
            let fresh_target = scan_batch_size(
                probe_cores,
                fresh_remaining,
                STAGE3_TIMEOUT_MS as u64,
            );
            let batch = build_stratified_batch(&fresh_ranked, fresh_target);
            for c in &batch {
                attempted.insert(c.profile.guid.clone());
            }
            let fresh_timeout_ms = fresh_remaining
                .min(STAGE3_TIMEOUT_MS as u64)
                .clamp(2_500, STAGE3_TIMEOUT_MS as u64) as i32;
            let winners = verify_candidate_batch_with_goal(
                &core_lib,
                &batch,
                &net,
                JSDELIVR_PAYLOAD_URL,
                bind_if,
                2,
                900,
                false,
                true,
                fresh_timeout_ms,
            )
            .await;
            if !winners.is_empty() {
                let confirmed = verify_finalists_shootout(
                    winners,
                    &net,
                    JSDELIVR_PAYLOAD_URL,
                    bind_if,
                    true,
                    true,
                )
                .await;
                if !confirmed.is_empty() {
                    return Ok(commit_winners(&confirmed, net, fresh_pool.len(), false));
                }
            }
        }
    }

    // Final Connectivity-First Rescue Wave (HTTPS 204): catches heavily throttled ISPs where
    // downloading 32 KiB payloads times out inside probe while real HTTPS tunnels work cleanly.
    let rescue_remaining_ms = scan_remaining_ms();
    if !cancel_flag.load(Ordering::Relaxed)
        && rescue_remaining_ms
            >= minimum_wave_budget_ms(STAGE3_RESCUE_TIMEOUT_MS as u64)
    {
        let bl_now = blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let mut rescue_pool: Vec<CandidatePotential> = ranked
            .iter()
            .filter(|c| !attempted.contains(&c.profile.guid) && !bl_now.contains(&c.profile.guid))
            .cloned()
            .collect();
        let mut seen_rescue: HashSet<String> =
            rescue_pool.iter().map(|c| c.profile.guid.clone()).collect();
        for c in &ranked {
            if !bl_now.contains(&c.profile.guid) && seen_rescue.insert(c.profile.guid.clone()) {
                rescue_pool.push(c.clone());
            }
        }
        let rescue_target = scan_batch_size(
            probe_cores,
            rescue_remaining_ms,
            STAGE3_RESCUE_TIMEOUT_MS as u64,
        );
        let rescue_batch = build_stratified_batch(&rescue_pool, rescue_target);
        if !rescue_batch.is_empty() {
            let winners = verify_candidate_batch_with_goal(
                &core_lib,
                &rescue_batch,
                &net,
                RESCUE_204_URL,
                bind_if,
                1,
                500,
                false,
                false,
                STAGE3_RESCUE_TIMEOUT_MS,
            )
            .await;
            if !winners.is_empty() {
                // Rescue only proved HTTPS 204; shootout must prove real payload and fail closed.
                let confirmed = verify_finalists_shootout(
                    winners,
                    &net,
                    JSDELIVR_PAYLOAD_URL,
                    bind_if,
                    true,
                    false,
                )
                .await;
                if !confirmed.is_empty() {
                    return Ok(commit_winners(&confirmed, net, total_pool_len, false));
                }
            }
        }
    }

    // Final gate-delegated fallback: scan probes can be starved by temporary ISP throttling
    // while a node still works through the real core. Hand a ranked diverse pool (up to 12,
    // never just the same fixed top-3) to the strict PostConnectGate, which rotates through
    // untried nodes within a hard budget. Unmeasured picks carry speed_bps=0 and never enter
    // the measured hot-backup queue, verified list, or warm-winner cache.
    let bl_all = blacklist_set()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    // Prefer the Stage-1 ranked queue (TCP-reachable + measured RTT first) instead of
    // re-ranking raw remarks, so dead top-remark nodes cannot crowd out live routes.
    let ordered: Vec<String> = ranked.iter().map(|c| c.profile.guid.clone()).collect();
    let shortlist = select_gate_candidates(
        &ordered,
        &HashSet::new(),
        &bl_all,
        GATE_FALLBACK_POOL_SIZE,
    );
    if !shortlist.is_empty() {
        let by_guid: HashMap<&str, &CandidatePotential> = ranked
            .iter()
            .map(|c| (c.profile.guid.as_str(), c))
            .collect();
        let winners: Vec<VerifiedCandidate> = shortlist
            .iter()
            .filter_map(|guid| by_guid.get(guid.as_str()).map(|c| (*c).clone()))
            .map(|c| VerifiedCandidate {
                profile: c.profile,
                delay_ms: 0,
                pure_rtt_ms: 0,
                speed_bps: 0,
                score: c.score,
                youtube_ok: false,
                sustained_verified: false,
            })
            .collect();
        if !winners.is_empty() {
            set_connect_stage("locking_tunnel");
            return Ok(commit_winners(&winners, net, total_pool_len, false));
        }
    }

    // WARP/MASQUE/Hysteria2 fallbacks were removed deliberately. Only the
    // V2Ray-family pool is allowed to satisfy Connect.

    // Match Android HotaruSmartEngine: never connect blindly to unverified/dead routes.
    Err(
        "No verified healthy route found on your network. Check internet connection and retry."
            .to_string(),
    )
}

// ─────────────────────────────────────────────────────────────────────────────
// Startup 0%→100% Network Scan, Staged Multi-Variant Probing & Last-Resort Fallback
// Ported from Android `HotaruSmartEngine.kt` for Windows & Linux parity.
// ─────────────────────────────────────────────────────────────────────────────

const STAGED_PAYLOAD_STEPS: [(i32, i32); 3] = [
    (131_072, 5_000), // Stage 1: 128 KiB (avoids cold TLS false-0)
    (262_144, 6_000), // Stage 2: 256 KiB
    (524_288, 7_500), // Stage 3: 512 KiB (sustained streaming throughput)
];
const PHASE2_MAX_NODES: usize = 12;
const PHASE2_CONCURRENCY: usize = 4;
const PHASE2_MAX_WALL_MS: u64 = 40_000;
const FALLBACK_MIN_FREE_BYTES: i32 = 65_536;
const FALLBACK_GUID: &str = "hotaru-last-resort-fallback";
const FALLBACK_B64_XOR: &str = "LDY/KSlgdXVtPz5uPjxoY3c5a29pd25tamx3O2xiaXdtPzliPmM+OWw4b2oaaWt0b2x0bXRoaW1gaGpiaWU/NDkoIyouMzU0ZzQ1ND98PDY1LWciLjYpdygqKCJ3LDMpMzU0fCk/OS8oMy4jZyg/OzYzLiN8KTQzZy0tLXQ3MzkoNSk1PC50OTU3fDwqZzkyKDU3P3wqODFnPCIvNjtsDyxpKR87GwoeIzYUOBxqNClsYihtLSMzLzgpNW0pC287CCkLMXwpMz5naG05azk/Pm18LiMqP2cuOSp5EjUuOygvHDs2Njg7OTE=";

#[derive(Debug, Clone, Default)]
struct StartupScanState {
    scan_percent: u8,
    scan_running: bool,
    scan_done: bool,
    healthy_count: usize,
    using_fallback: bool,
    net_key: String,
    winner: Option<SelectionResult>,
}

static STARTUP_SCAN_STATE: OnceLock<std::sync::Mutex<StartupScanState>> = OnceLock::new();
static STARTUP_SCAN_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

fn startup_scan_state() -> &'static std::sync::Mutex<StartupScanState> {
    STARTUP_SCAN_STATE.get_or_init(|| std::sync::Mutex::new(StartupScanState::default()))
}

fn update_startup_progress(percent: u8, healthy_count: Option<usize>) {
    if let Ok(mut st) = startup_scan_state().lock() {
        st.scan_percent = percent.min(100);
        if let Some(h) = healthy_count {
            st.healthy_count = h;
        }
    }
}

pub fn current_startup_scan_status() -> (u8, bool, bool, usize) {
    startup_scan_state()
        .lock()
        .map(|s| (s.scan_percent, s.scan_running, s.scan_done, s.healthy_count))
        .unwrap_or((0, false, false, 0))
}

pub fn peek_ready_startup_winner(net_key: &str) -> Option<SelectionResult> {
    let st = startup_scan_state().lock().ok()?;
    if !st.scan_done || st.scan_running {
        return None;
    }
    if !net_key.is_empty() && !st.net_key.is_empty() && st.net_key != net_key {
        return None;
    }
    st.winner.clone()
}

pub fn decode_last_resort_fallback_uri() -> Option<Zeroizing<String>> {
    use base64::engine::general_purpose::STANDARD;
    use base64::Engine;
    let raw = STANDARD.decode(FALLBACK_B64_XOR.as_bytes()).ok()?;
    let decoded: Vec<u8> = raw.into_iter().map(|b| b ^ 0x5A).collect();
    let uri = String::from_utf8(decoded).ok()?;
    Some(Zeroizing::new(uri))
}

/// Builds the private last-resort fallback profile (capped server-side at 400 KB/s per client IP).
/// Never published in the public GitHub feed and never logged.
pub fn build_last_resort_fallback_profile() -> Option<ProfileItem> {
    let uri = decode_last_resort_fallback_uri()?;
    let mut prof = parse_uri(&uri)?;
    prof.guid = FALLBACK_GUID.to_string();
    prof.remarks = "🇩🇪 Emergency Fallback".to_string();
    Some(prof)
}

#[derive(Debug, Clone)]
pub struct StagedProbeResult {
    pub profile: ProfileItem,
    pub variant: String,
    pub total_bytes: i32,
    pub elapsed_ms: i64,
    pub stages_passed: usize,
    pub avg_kbps: i64,
    pub stable_ok: bool,
    pub youtube_ok: bool,
}

fn build_fingerprint_variants(base: &ProfileItem) -> Vec<(String, ProfileItem)> {
    let is_tls_or_reality = base
        .security
        .as_deref()
        .map(|s| s.eq_ignore_ascii_case("tls") || s.eq_ignore_ascii_case("reality"))
        .unwrap_or(false);
    let mut out = vec![("default".to_string(), base.clone())];
    if is_tls_or_reality {
        let mut r = base.clone();
        r.fingerprint = Some("random".to_string());
        out.push(("fp=random".to_string(), r));
        let mut e = base.clone();
        e.fingerprint = Some("edge".to_string());
        out.push(("fp=edge".to_string(), e));
    }
    out
}

fn rank_staged_results(results: &mut [StagedProbeResult]) {
    results.sort_by(|a, b| {
        b.stable_ok
            .cmp(&a.stable_ok)
            .then_with(|| b.stages_passed.cmp(&a.stages_passed))
            .then_with(|| b.avg_kbps.cmp(&a.avg_kbps))
            .then_with(|| b.total_bytes.cmp(&a.total_bytes))
            .then_with(|| b.youtube_ok.cmp(&a.youtube_ok))
            .then_with(|| a.elapsed_ms.cmp(&b.elapsed_ms))
    });
}

fn run_staged_probe_sync(
    lib: &CoreLibrary,
    profile: &ProfileItem,
    variant: &str,
    bind_if: Option<&str>,
) -> StagedProbeResult {
    let Some(cfg) = build_probe_config_json(profile, bind_if) else {
        return StagedProbeResult {
            profile: profile.clone(),
            variant: variant.to_string(),
            total_bytes: 0,
            elapsed_ms: 0,
            stages_passed: 0,
            avg_kbps: 0,
            stable_ok: false,
            youtube_ok: false,
        };
    };
    let mut total_bytes: i32 = 0;
    let mut total_elapsed_ms: i64 = 0;
    let mut stages_passed: usize = 0;
    for (target_bytes, timeout_ms) in STAGED_PAYLOAD_STEPS {
        let url = format!("https://speed.cloudflare.com/__down?bytes={target_bytes}");
        let res = lib.probe_outbound(cfg.clone(), &url, target_bytes, timeout_ms);
        total_bytes = total_bytes.saturating_add(res.bytes.max(0));
        total_elapsed_ms = total_elapsed_ms.saturating_add(res.elapsed_ms.max(1));
        if res.ok && res.valid_payload && res.bytes >= (target_bytes * 9) / 10 {
            stages_passed += 1;
        } else {
            break;
        }
    }
    let youtube_ok = if total_bytes > 0 {
        let yt = lib.probe_outbound(
            cfg,
            "https://www.youtube.com/generate_204",
            0,
            2_500,
        );
        yt.ok && yt.elapsed_ms > 0
    } else {
        false
    };
    let avg_kbps = if total_elapsed_ms > 0 {
        ((total_bytes as i64) * 1000 / total_elapsed_ms) / 1024
    } else {
        0
    };
    let stable_ok = stages_passed == STAGED_PAYLOAD_STEPS.len() && avg_kbps >= 64 && youtube_ok;
    StagedProbeResult {
        profile: profile.clone(),
        variant: variant.to_string(),
        total_bytes,
        elapsed_ms: total_elapsed_ms,
        stages_passed,
        avg_kbps,
        stable_ok,
        youtube_ok,
    }
}

/// Runs the startup 0%→100% network scan (cross-platform Windows & Linux):
/// - Phase 1 (5%→48%): Feed refresh + parallel TCP reachability sweep.
/// - Phase 2 (48%→98%): 4-thread staged download (128 KB → 256 KB → 512 KB, 5s/6s/7.5s)
///   with `default` / `fp=random` / `fp=edge` variants + `youtube.com/generate_204` check.
/// - Last-Resort Fallback: Only if NO free node passes >= 64 KB, arms the private fallback
///   server (`31.56.7.237:2083`, capped server-side at 400 KB/s per client IP).
pub async fn run_startup_network_scan(force: bool, bind_if: Option<&str>) -> Option<SelectionResult> {
    let lock = STARTUP_SCAN_LOCK.get_or_init(|| Mutex::new(()));
    let _guard = lock.lock().await;

    let net = detect_physical_network();
    if !force {
        if let Ok(st) = startup_scan_state().lock() {
            if st.scan_done && st.net_key == net.network_key && st.winner.is_some() {
                return st.winner.clone();
            }
        }
    }

    {
        if let Ok(mut st) = startup_scan_state().lock() {
            st.scan_running = true;
            st.scan_done = false;
            st.scan_percent = 5;
            st.healthy_count = 0;
            st.using_fallback = false;
            st.net_key = net.network_key.clone();
            st.winner = None;
        }
    }

    let local_ip = net.local_ipv4.map(std::net::IpAddr::V4);
    let _ = refresh_subscription_silently_bounded(true, local_ip, 5_000).await;
    update_startup_progress(15, None);

    let pool = load_pool_profiles();
    let total_pool_len = pool.len();
    if pool.is_empty() {
        let fb_res = build_last_resort_fallback_profile().map(|fb| SelectionResult {
            winner: fb,
            delay_ms: 0,
            speed_bps: 0,
            network: net.clone(),
            pool_count: 0,
            warm_hit: false,
        });
        if let Ok(mut st) = startup_scan_state().lock() {
            st.scan_percent = 100;
            st.scan_running = false;
            st.scan_done = true;
            st.using_fallback = fb_res.is_some();
            st.winner = fb_res.clone();
        }
        return fb_res;
    }

    let bind_if_idx = if bind_if.is_some() { net.if_index } else { 0 };
    let ranked = rank_tcp_reachable(&pool, &net, now_ms(), bind_if_idx).await;
    let shortlist = build_stratified_batch(&ranked, PHASE2_MAX_NODES);
    update_startup_progress(48, None);

    let mut results: Vec<StagedProbeResult> = Vec::new();
    let shortlist_len = shortlist.len().max(1);
    let sem = Arc::new(Semaphore::new(PHASE2_CONCURRENCY));
    let completed = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let healthy = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let deadline = Instant::now() + Duration::from_millis(PHASE2_MAX_WALL_MS);

    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<Option<StagedProbeResult>>();
    let mut handles = Vec::with_capacity(shortlist.len());
    for cand in shortlist {
        let sem_c = sem.clone();
        let tx_c = tx.clone();
        let completed_c = completed.clone();
        let healthy_c = healthy.clone();
        let bind_c = bind_if.map(String::from);
        let lib_opt = CoreLibrary::global().ok();
        handles.push(tokio::spawn(async move {
            let Ok(_permit) = sem_c.acquire_owned().await else {
                let _ = tx_c.send(None);
                return;
            };
            if Instant::now() >= deadline {
                let _ = tx_c.send(None);
                return;
            }
            let best_var = tokio::task::spawn_blocking(move || {
                let lib = lib_opt?;
                let variants = build_fingerprint_variants(&cand.profile);
                let mut per_node = Vec::with_capacity(variants.len());
                for (label, prof) in variants {
                    if Instant::now() >= deadline {
                        break;
                    }
                    let r = run_staged_probe_sync(&lib, &prof, &label, bind_c.as_deref());
                    let done_early = r.stable_ok && r.avg_kbps >= 512;
                    per_node.push(r);
                    if done_early {
                        break;
                    }
                }
                rank_staged_results(&mut per_node);
                per_node.into_iter().next()
            })
            .await
            .ok()
            .flatten();

            if let Some(ref r) = best_var {
                if r.total_bytes >= FALLBACK_MIN_FREE_BYTES {
                    healthy_c.fetch_add(1, Ordering::Relaxed);
                }
            }
            let done_n = completed_c.fetch_add(1, Ordering::Relaxed) + 1;
            let pct = 48u8.saturating_add(((done_n * 50) / shortlist_len).min(50) as u8);
            update_startup_progress(pct, Some(healthy_c.load(Ordering::Relaxed)));
            let _ = tx_c.send(best_var);
        }));
    }
    drop(tx);

    while let Ok(Some(msg)) = tokio::time::timeout_at(
        tokio::time::Instant::from_std(deadline),
        rx.recv(),
    )
    .await
    {
        if let Some(r) = msg {
            results.push(r);
        }
    }
    for h in handles {
        h.abort();
    }

    rank_staged_results(&mut results);
    let passing: Vec<StagedProbeResult> = results
        .into_iter()
        .filter(|r| r.total_bytes >= FALLBACK_MIN_FREE_BYTES)
        .collect();

    let (selection, used_fb) = if !passing.is_empty() {
        let verified: Vec<VerifiedCandidate> = passing
            .iter()
            .map(|r| {
                let speed_bps = r.avg_kbps * 1024;
                VerifiedCandidate {
                    profile: r.profile.clone(),
                    delay_ms: (r.elapsed_ms / r.stages_passed.max(1) as i64).max(1),
                    pure_rtt_ms: 0,
                    speed_bps,
                    score: if r.stable_ok { 100_000 } else { 50_000 } + r.avg_kbps,
                    youtube_ok: r.youtube_ok,
                    sustained_verified: r.stable_ok,
                }
            })
            .collect();
        let sel = commit_winners(&verified, net.clone(), total_pool_len, true);
        (Some(sel), false)
    } else if let Some(fb) = build_last_resort_fallback_profile() {
        (
            Some(SelectionResult {
                winner: fb,
                delay_ms: 0,
                speed_bps: 0,
                network: net.clone(),
                pool_count: total_pool_len,
                warm_hit: true,
            }),
            true,
        )
    } else {
        (None, false)
    };

    if let Ok(mut st) = startup_scan_state().lock() {
        st.scan_percent = 100;
        st.scan_running = false;
        st.scan_done = true;
        st.healthy_count = passing.len();
        st.using_fallback = used_fb;
        st.net_key = net.network_key;
        st.winner = selection.clone();
    }
    selection
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::create_direct_dpi_profile;

    #[test]
    fn parses_prebench_kbps_and_mbps() {
        assert_eq!(extract_prebench_kbps("HotaruNet #001 | US | 950 KB/s"), 950);
        assert_eq!(
            extract_prebench_kbps("HotaruNet #002 | NL | 2.5 MB/s"),
            2560
        );
    }

    #[test]
    fn high_empirical_speed_beats_low_latency_slow_node() {
        let fast = CandidatePotential {
            profile: create_direct_dpi_profile(),
            prebench_kbps: 1500,
            tier: TransportTier::RealityVision,
            score: 0,
            user_rtt_ms: 0,
        };
        let slow = CandidatePotential {
            profile: create_direct_dpi_profile(),
            prebench_kbps: 100,
            tier: TransportTier::RealityVision,
            score: 0,
            user_rtt_ms: 0,
        };
        let vf = score_verified_candidate(&fast, 200, 110, 32_768);
        let vs = score_verified_candidate(&slow, 900, 320, 32_768);
        assert!(vf.score > vs.score);
    }

    #[test]
    fn lower_latency_wins_when_throughput_is_comparable() {
        let eu = CandidatePotential {
            profile: create_direct_dpi_profile(),
            prebench_kbps: 1500,
            tier: TransportTier::RealityVision,
            score: 0,
            user_rtt_ms: 0,
        };
        let us = CandidatePotential {
            profile: create_direct_dpi_profile(),
            prebench_kbps: 5000,
            tier: TransportTier::RealityVision,
            score: 0,
            user_rtt_ms: 0,
        };
        let v_eu = score_verified_candidate(&eu, 140, 110, 32_768);
        let v_us = score_verified_candidate(&us, 420, 380, 32_768);
        assert!(v_eu.score > v_us.score);
    }

    #[test]
    fn gaming_stability_ranks_lower_isp_ping_ahead_of_higher_ping() {
        let low_isp = evaluate_gaming_stability(&[78, 82, 80, 84, 79, 125, 81, 80, 83, 79], 10);
        let high_isp =
            evaluate_gaming_stability(&[158, 162, 160, 164, 159, 161, 163, 160, 162, 161], 10);
        assert!(low_isp.stability_score > high_isp.stability_score);
    }

    #[test]
    fn connect_stage_and_feed_hash_behave_deterministically() {
        set_connect_stage("updating_nodes");
        assert_eq!(current_connect_stage(), "updating_nodes");
        set_connect_stage("idle");
        assert_eq!(current_connect_stage(), "idle");

        let a = vec![
            "vless://a@1.1.1.1:443#A".to_string(),
            "hy2://b@2.2.2.2:443#B".to_string(),
        ];
        let b = vec![
            "vless://a@1.1.1.1:443#A".to_string(),
            "hy2://b@2.2.2.2:443#B".to_string(),
        ];
        let c = vec!["vless://a@1.1.1.1:443#A".to_string()];
        assert_eq!(compute_feed_sha256(&a), compute_feed_sha256(&b));
        assert_ne!(compute_feed_sha256(&a), compute_feed_sha256(&c));
    }

    #[test]
    fn country_from_remarks_extracts_the_middle_field() {
        assert_eq!(
            country_from_remarks("HotaruNet #022 | 🇩🇪 Germany | REALITY 2292KB/s"),
            "Germany"
        );
        assert_eq!(
            country_from_remarks("HotaruNet #075 | 🇳🇱 The Netherlands | REALITY 1859KB/s"),
            "The Netherlands"
        );
        assert_eq!(
            country_from_remarks("HotaruNet #001 | REALITY 2400KB/s"),
            ""
        );
    }

    #[test]
    fn stage1_queue_orders_by_user_measured_rtt_before_cloud_score() {
        fn candidate(id: &str, rtt: i64, score: i64) -> CandidatePotential {
            let mut profile = create_direct_dpi_profile();
            profile.guid = id.to_string();
            CandidatePotential {
                profile,
                prebench_kbps: 0,
                tier: TransportTier::RealityVision,
                score,
                user_rtt_ms: rtt,
            }
        }

        let ordered = sort_candidates_by_user_ping(vec![
            candidate("us", 280, 20_000),
            candidate("eu", 110, 10_000),
            candidate("udp", 0, 30_000),
        ]);
        let ids: Vec<&str> = ordered.iter().map(|c| c.profile.guid.as_str()).collect();
        assert_eq!(ids, vec!["eu", "us", "udp"]);
    }

    #[test]
    fn stratified_batch_prefers_unique_slash24_subnets() {
        let mut queue = Vec::new();
        for idx in 1..=5 {
            let mut p = create_direct_dpi_profile();
            p.guid = format!("same-{idx}");
            p.server = format!("198.51.100.{idx}");
            queue.push(CandidatePotential {
                profile: p,
                prebench_kbps: 2000 - idx as i64,
                tier: TransportTier::RealityVision,
                score: 5000 - idx as i64,
                user_rtt_ms: 80 + idx as i64,
            });
        }
        for idx in 1..=4 {
            let mut p = create_direct_dpi_profile();
            p.guid = format!("div-{idx}");
            p.server = format!("203.0.{idx}.10");
            queue.push(CandidatePotential {
                profile: p,
                prebench_kbps: 1000 - idx as i64,
                tier: TransportTier::RealityVision,
                score: 4000 - idx as i64,
                user_rtt_ms: 100 + idx as i64,
            });
        }
        let batch = build_stratified_batch(&queue, 5);
        let hosts: HashSet<String> = batch
            .iter()
            .map(|c| host_subnet_key(&c.profile.server))
            .collect();
        assert_eq!(batch.len(), 5);
        assert_eq!(hosts.len(), 5);
    }

    #[test]
    fn normal_stage1_ranking_prefers_high_bandwidth_over_low_ping_slow_node() {
        let mut slow_p = create_direct_dpi_profile();
        slow_p.guid = "eu-slow".to_string();
        let mut fast_p = create_direct_dpi_profile();
        fast_p.guid = "us-fast".to_string();

        let slow = CandidatePotential {
            profile: slow_p,
            prebench_kbps: 250,
            tier: TransportTier::RealityVision,
            score: 6000 - (80 * 6),
            user_rtt_ms: 80,
        };
        let fast = CandidatePotential {
            profile: fast_p,
            prebench_kbps: 5000,
            tier: TransportTier::RealityVision,
            score: 16000 - (210 * 6),
            user_rtt_ms: 210,
        };

        let ordered = sort_normal_stage1_candidates(vec![slow, fast]);
        let ids: Vec<&str> = ordered.iter().map(|c| c.profile.guid.as_str()).collect();
        assert_eq!(ids, vec!["us-fast", "eu-slow"]);
    }

    #[test]
    fn probe_payload_constants_stay_within_gemini_rule_bounds() {
        assert!(PROBE_BYTES <= 65_536);
        assert!(SHOOTOUT_PROBE_BYTES <= 65_536);
        assert!(SUSTAINED_STREAM_BYTES <= 65_536);
        assert!(STAGE3_TIMEOUT_MS >= 4000);
        assert!(STAGE3_RESCUE_TIMEOUT_MS >= 4000);
    }

    #[test]
    fn select_fast_path_profiles_prioritizes_last_winner_and_skips_blacklisted() {
        let mut p1 = create_direct_dpi_profile();
        p1.guid = "g1".to_string();
        let mut p2 = create_direct_dpi_profile();
        p2.guid = "g2".to_string();
        let mut p3 = create_direct_dpi_profile();
        p3.guid = "g3".to_string();
        let mut p_dead = create_direct_dpi_profile();
        p_dead.guid = "g-dead".to_string();

        let mut bl = HashSet::new();
        bl.insert("g-dead".to_string());

        let selected = select_fast_path_profiles(
            Some("g2"),
            &[
                "g1".to_string(),
                "g2".to_string(),
                "g-dead".to_string(),
                "g3".to_string(),
            ],
            &[p1, p2, p3, p_dead],
            &bl,
            6,
        );
        let ids: Vec<&str> = selected.iter().map(|p| p.guid.as_str()).collect();
        assert_eq!(ids, vec!["g2", "g1", "g3"]);
    }

    #[test]
    fn pop_valid_hot_backup_from_enforces_ttl_network_and_blacklist() {
        let now = 1_000_000;
        let mut p_exp = create_direct_dpi_profile();
        p_exp.guid = "expired".to_string();
        let mut p_net = create_direct_dpi_profile();
        p_net.guid = "wrong-net".to_string();
        let mut p_slow = create_direct_dpi_profile();
        p_slow.guid = "slow".to_string();
        let mut p_fast = create_direct_dpi_profile();
        p_fast.guid = "fast".to_string();

        let mut entries = vec![
            HotBackupEntry {
                profile: p_exp,
                net_key: "net-a".to_string(),
                delay_ms: 100,
                speed_bps: 900_000,
                verified_at_ms: now - 130_000,
                score: 99_000,
            },
            HotBackupEntry {
                profile: p_net,
                net_key: "net-b".to_string(),
                delay_ms: 100,
                speed_bps: 900_000,
                verified_at_ms: now - 5_000,
                score: 99_000,
            },
            HotBackupEntry {
                profile: p_slow,
                net_key: "net-a".to_string(),
                delay_ms: 200,
                speed_bps: 200_000,
                verified_at_ms: now - 5_000,
                score: 20_000,
            },
            HotBackupEntry {
                profile: p_fast,
                net_key: "net-a".to_string(),
                delay_ms: 140,
                speed_bps: 850_000,
                verified_at_ms: now - 5_000,
                score: 80_000,
            },
        ];

        let bl = HashSet::new();
        let popped = pop_valid_hot_backup_from(&mut entries, Some("active"), "net-a", &bl, now)
            .expect("expected valid hot backup");
        assert_eq!(popped.profile.guid, "fast");
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].profile.guid, "slow");
    }

    #[test]
    fn blacklist_guid_prevents_fast_path_reselection() {
        let mut p1 = create_direct_dpi_profile();
        p1.guid = "node-current".to_string();
        let mut p2 = create_direct_dpi_profile();
        p2.guid = "node-alt".to_string();

        let mut bl = HashSet::new();
        bl.insert("node-current".to_string());

        let selected = select_fast_path_profiles(
            Some("node-current"),
            &["node-current".to_string(), "node-alt".to_string()],
            &[p1, p2],
            &bl,
            6,
        );
        let ids: Vec<&str> = selected.iter().map(|p| p.guid.as_str()).collect();
        assert_eq!(ids, vec!["node-alt"]);
    }

    #[test]
    fn warm_winner_cache_matches_across_guid_regeneration() {
        let now = 1_700_000_000_000i64;
        let mut orig = create_direct_dpi_profile();
        orig.guid = "old-guid-1".to_string();
        orig.server = "198.51.100.42".to_string();
        orig.server_port = 443;

        let mut warm = Vec::new();
        let cand = VerifiedCandidate {
            profile: orig,
            delay_ms: 95,
            pure_rtt_ms: 90,
            speed_bps: 1_200_000,
            score: 120_000,
            youtube_ok: true,
            sustained_verified: true,
        };
        upsert_warm_winners(&mut warm, &[cand], "net-x", now);
        assert_eq!(warm.len(), 1);

        let mut refreshed = create_direct_dpi_profile();
        refreshed.guid = "new-guid-99".to_string();
        refreshed.server = "198.51.100.42".to_string();
        refreshed.server_port = 443;

        let bl = HashSet::new();
        let matched = match_warm_cache_guids(&warm, &[refreshed], "net-x", &bl, now + 3_600_000);
        assert_eq!(matched, vec!["new-guid-99"]);

        // Expired entries (>24h) must not be returned
        let expired = match_warm_cache_guids(&warm, &[], "net-x", &bl, now + WARM_CACHE_TTL_MS + 1);
        assert!(expired.is_empty());
    }

    #[test]
    fn gaming_stability_prefers_zero_loss_stable_node_over_lossy_spiky_node() {
        let stable_rtts: Vec<i64> = (0..20).map(|i| if i % 2 == 0 { 92 } else { 95 }).collect();
        let lossy_spiky_rtts = vec![70, 72, 380, 75, 71, 420, 74, 73, 70, 350, 71, 72, 73, 74, 70, 72];
        let stable = evaluate_gaming_stability(&stable_rtts, 20);
        let lossy = evaluate_gaming_stability(&lossy_spiky_rtts, 20);

        assert_eq!(stable.loss_ratio, 0.0);
        assert!(stable.stability_percent >= 95);
        assert!(lossy.loss_ratio >= 0.19);
        assert!(
            stable.stability_score > lossy.stability_score,
            "zero-loss stable node must beat 20%-loss spiky node"
        );
    }

    #[test]
    fn warm_winner_cache_keeps_top_entries_per_network() {
        let now = 1_700_000_000_000i64;
        let mut warm = Vec::new();
        let mut wifi_winners = Vec::new();
        for i in 0..WARM_CACHE_MAX {
            let mut p = create_direct_dpi_profile();
            p.guid = format!("wifi-{i}");
            p.server = format!("198.51.100.{}", 10 + i);
            p.server_port = 443;
            wifi_winners.push(VerifiedCandidate {
                profile: p,
                delay_ms: 90 + i as i64,
                pure_rtt_ms: 80,
                speed_bps: 1_000_000 + i as i64 * 100_000,
                score: 50_000,
                youtube_ok: true,
                sustained_verified: true,
            });
        }
        upsert_warm_winners(&mut warm, &wifi_winners, "net-wifi", now);
        let mut cell = create_direct_dpi_profile();
        cell.guid = "cell-1".to_string();
        cell.server = "203.0.113.77".to_string();
        cell.server_port = 443;
        upsert_warm_winners(
            &mut warm,
            &[VerifiedCandidate {
                profile: cell,
                delay_ms: 40,
                pure_rtt_ms: 35,
                speed_bps: 9_000_000,
                score: 90_000,
                youtube_ok: true,
                sustained_verified: true,
            }],
            "net-cell",
            now + 1000,
        );
        assert_eq!(warm.len(), WARM_CACHE_MAX + 1);
        let bl = HashSet::new();
        let wifi_matched = match_warm_cache_guids(
            &warm,
            &wifi_winners.iter().map(|w| w.profile.clone()).collect::<Vec<_>>(),
            "net-wifi",
            &bl,
            now + 2000,
        );
        assert_eq!(wifi_matched.len(), WARM_CACHE_MAX);
        assert!(warm.iter().any(|w| w.network == "net-cell"));
    }

    #[test]
    fn unblacklist_guid_removes_session_block() {
        let guid = "unit-unblacklist-guid-1";
        blacklist_guid(guid);
        assert!(blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .contains(guid));
        unblacklist_guid(guid);
        assert!(!blacklist_set()
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .contains(guid));
    }

    #[test]
    fn ipv6_server_literals_are_not_treated_as_fragile() {
        let mut p = crate::config::ProfileItem::new(crate::config::ConfigType::Vless);
        p.server = "2001:db8::42".to_string();
        p.server_port = 443;
        assert!(!p.is_fragile_or_bogus());
        p.server = "[2001:db8::42]".to_string();
        assert!(!p.is_fragile_or_bogus());
        p.server = "example.com:443".to_string();
        assert!(p.is_fragile_or_bogus());
    }

    #[test]
    fn shootout_sort_prefers_youtube_reachable_over_faster_youtube_blocked() {
        let mut blocked = create_direct_dpi_profile();
        blocked.guid = "blocked-fast".to_string();
        let mut yt_ok = create_direct_dpi_profile();
        yt_ok.guid = "yt-ok".to_string();
        let mut survivors = vec![
            VerifiedCandidate {
                profile: blocked,
                delay_ms: 80,
                pure_rtt_ms: 80,
                speed_bps: 4_000_000,
                score: 65_000,
                youtube_ok: false,
                sustained_verified: true,
            },
            VerifiedCandidate {
                profile: yt_ok,
                delay_ms: 110,
                pure_rtt_ms: 110,
                speed_bps: 1_000_000,
                score: 25_000,
                youtube_ok: true,
                sustained_verified: true,
            },
        ];
        survivors.sort_by(|a, b| {
            b.youtube_ok
                .cmp(&a.youtube_ok)
                .then_with(|| b.score.cmp(&a.score))
                .then_with(|| b.speed_bps.cmp(&a.speed_bps))
                .then_with(|| a.delay_ms.cmp(&b.delay_ms))
        });
        assert_eq!(survivors[0].profile.guid, "yt-ok");
    }

    #[test]
    fn last_resort_fallback_decodes_cleanly_without_exposing_uri() {
        let fb = build_last_resort_fallback_profile()
            .expect("private last-resort fallback must decode and parse cleanly");
        assert_eq!(fb.guid, FALLBACK_GUID);
        assert_eq!(fb.config_type, ConfigType::Vless);
        assert_eq!(fb.server_port, 2083);
        assert_eq!(fb.security.as_deref(), Some("reality"));
    }

    #[test]
    fn build_fingerprint_variants_includes_random_and_edge_for_tls_and_reality() {
        let mut p = crate::config::ProfileItem::new(ConfigType::Vless);
        p.security = Some("reality".to_string());
        let vars = build_fingerprint_variants(&p);
        let labels: Vec<&str> = vars.iter().map(|(l, _)| l.as_str()).collect();
        assert_eq!(labels, vec!["default", "fp=random", "fp=edge"]);
        assert_eq!(vars[1].1.fingerprint.as_deref(), Some("random"));
        assert_eq!(vars[2].1.fingerprint.as_deref(), Some("edge"));

        let mut plain = crate::config::ProfileItem::new(ConfigType::Shadowsocks);
        plain.security = None;
        let pvars = build_fingerprint_variants(&plain);
        assert_eq!(pvars.len(), 1);
        assert_eq!(pvars[0].0, "default");
    }

    #[test]
    fn rank_staged_results_prefers_stable_and_youtube_ok() {
        let p = create_direct_dpi_profile();
        let mut list = vec![
            StagedProbeResult {
                profile: p.clone(),
                variant: "default".to_string(),
                total_bytes: 524_288,
                elapsed_ms: 800,
                stages_passed: 2,
                avg_kbps: 640,
                stable_ok: false,
                youtube_ok: false,
            },
            StagedProbeResult {
                profile: p,
                variant: "fp=random".to_string(),
                total_bytes: 917_504,
                elapsed_ms: 2_400,
                stages_passed: 3,
                avg_kbps: 373,
                stable_ok: true,
                youtube_ok: true,
            },
        ];
        rank_staged_results(&mut list);
        assert_eq!(list[0].variant, "fp=random");
        assert!(list[0].stable_ok);
    }
}
