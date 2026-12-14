//! Exact port of `HotaruHealthPolicy.kt` for autonomous throughput monitoring and failover.

use serde::{Deserialize, Serialize};

pub const FAST_BYTES_PER_SECOND: i64 = 64_000;
pub const MIN_PAYLOAD_BYTES: i32 = 8_192;
pub const MEASUREMENT_TTL_MS: i64 = 5 * 60_000;
pub const THROUGHPUT_INTERVAL_MS: u64 = 35_000;
pub const SWITCH_COOLDOWN_MS: i64 = 30_000;
pub const DEAD_COOLDOWN_MS: i64 = 10_000;
pub const SLOW_COOLDOWN_MS: i64 = 20_000;
pub const MAX_SLOW_ROUTE_SWITCHES: usize = 3;
pub const MAX_HISTORY_SAMPLES: usize = 5;
const MIN_QUALIFICATION_SPAN_MS: i64 = 30_000;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ThroughputSample {
    pub measured_at: i64,
    pub bytes: i32,
    pub elapsed_ms: i64,
}

#[derive(Debug, Clone, Default)]
pub struct ThroughputQuality {
    pub sample_count: usize,
    pub fast_samples: usize,
    pub reliability_permille: i32,
    pub conservative_bps: i64,
    pub latest_payload_valid: bool,
    pub latest_fast: bool,
    pub confirmed_fast: bool,
}

pub fn bytes_per_second(bytes: i32, elapsed_ms: i64) -> i64 {
    (bytes as i64) * 1000 / elapsed_ms.max(1)
}

pub fn is_fast(bytes: i32, elapsed_ms: i64) -> bool {
    bytes >= MIN_PAYLOAD_BYTES && elapsed_ms > 0 && bytes_per_second(bytes, elapsed_ms) >= FAST_BYTES_PER_SECOND
}

pub fn is_fresh(measured_at: i64, now: i64, ttl_ms: i64) -> bool {
    measured_at > 0 && (0..=ttl_ms).contains(&(now - measured_at))
}

pub fn recent_samples(samples: &[ThroughputSample], now: i64) -> Vec<ThroughputSample> {
    let mut out: Vec<ThroughputSample> = samples
        .iter()
        .filter(|s| is_fresh(s.measured_at, now, MEASUREMENT_TTL_MS) && s.bytes >= 0 && s.elapsed_ms >= 0)
        .cloned()
        .collect();
    out.sort_by_key(|s| s.measured_at);
    out.dedup_by_key(|s| s.measured_at);
    if out.len() > MAX_HISTORY_SAMPLES {
        out.drain(0..out.len() - MAX_HISTORY_SAMPLES);
    }
    out
}

pub fn throughput_quality(samples: &[ThroughputSample], now: i64) -> ThroughputQuality {
    let recent = recent_samples(samples, now);
    if recent.is_empty() {
        return ThroughputQuality::default();
    }
    let mut rates: Vec<i64> = recent
        .iter()
        .map(|s| {
            if s.bytes >= MIN_PAYLOAD_BYTES && s.elapsed_ms > 0 {
                bytes_per_second(s.bytes, s.elapsed_ms)
            } else {
                0
            }
        })
        .collect();
    rates.sort_unstable();
    let fast = recent.iter().filter(|s| is_fast(s.bytes, s.elapsed_ms)).count();
    let last = recent.last().unwrap();
    let latest_fast = is_fast(last.bytes, last.elapsed_ms);
    let span = last.measured_at - recent.first().unwrap().measured_at;

    ThroughputQuality {
        sample_count: recent.len(),
        fast_samples: fast,
        reliability_permille: ((fast * 1000) / recent.len()) as i32,
        conservative_bps: rates[(rates.len() - 1) / 2],
        latest_payload_valid: last.bytes >= MIN_PAYLOAD_BYTES && last.elapsed_ms > 0,
        latest_fast,
        confirmed_fast: recent.len() >= 3
            && fast * 3 >= recent.len() * 2
            && latest_fast
            && span >= MIN_QUALIFICATION_SPAN_MS,
    }
}

pub fn quality_tier(q: &ThroughputQuality) -> i32 {
    if q.confirmed_fast {
        0
    } else if q.latest_fast {
        1
    } else if q.sample_count == 0 {
        2
    } else if q.latest_payload_valid {
        3
    } else {
        4
    }
}

pub fn compare_quality(left: &ThroughputQuality, right: &ThroughputQuality) -> std::cmp::Ordering {
    quality_tier(left)
        .cmp(&quality_tier(right))
        .then_with(|| right.reliability_permille.cmp(&left.reliability_permille))
        .then_with(|| right.conservative_bps.cmp(&left.conservative_bps))
}

pub fn should_switch(
    failures: usize,
    slow_samples: usize,
    now_ms: i64,
    last_switch_ms: i64,
    cooldown_ms: i64,
) -> bool {
    let cooldown_ok = last_switch_ms == 0 || (now_ms - last_switch_ms) >= cooldown_ms;
    cooldown_ok && (failures >= 3 || (failures >= 2 && slow_samples >= 6) || slow_samples >= 3)
}

pub fn watchdog_poll_delay_ms(failures: usize, consecutive_null_switches: usize) -> u64 {
    if consecutive_null_switches > 0 {
        (10_000 * consecutive_null_switches as u64).min(30_000)
    } else if failures > 0 {
        2_000
    } else {
        5_000
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fast_threshold_matches_64kbps() {
        // 32 KiB in 500ms = 65,536 B/s -> fast
        assert!(is_fast(32_768, 500));
        // 32 KiB in 800ms = 40,960 B/s -> slow
        assert!(!is_fast(32_768, 800));
    }

    #[test]
    fn switch_triggers_after_three_failures_or_slow_samples() {
        assert!(!should_switch(2, 2, 100_000, 0, SWITCH_COOLDOWN_MS));
        assert!(should_switch(3, 0, 100_000, 0, SWITCH_COOLDOWN_MS));
        assert!(should_switch(0, 3, 100_000, 0, SWITCH_COOLDOWN_MS));
        assert!(!should_switch(3, 0, 100_000, 90_000, SWITCH_COOLDOWN_MS));
    }
}
