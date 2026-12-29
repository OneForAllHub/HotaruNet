//! Live session watchdog and automatic seamless failover (`startSmartWatchdog` port).
//! Alternates CDN 204 health checks every 5s, probes 32 KiB real download throughput every 35s,
//! and triggers automatic in-memory `reload_core` failover after 3 consecutive failures or slow samples.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{Mutex as AsyncMutex, Notify};

use crate::config::{build_runtime_config_json, ProfileItem};
use crate::ffi_core::CoreLibrary;
use crate::health_policy::{
    is_fast, is_sustained_stream_healthy, should_switch, watchdog_poll_delay_ms, DEAD_COOLDOWN_MS,
    MAX_SLOW_ROUTE_SWITCHES, SLOW_COOLDOWN_MS, SUSTAINED_PAYLOAD_BYTES, THROUGHPUT_INTERVAL_MS,
};
use crate::network::detect_physical_network;
use crate::proxy_win::disable_system_proxy;
use crate::smart_engine::{
    blacklist_guid_for_network, hot_backup_queue_len, now_ms, peek_cached_verified_for_network,
    pop_hot_backup, prewarm_hot_backup_queue, record_protocol_probe, record_throughput,
    reverify_candidates_for_failover, select_best_server,
};
use crate::storage::TunnelMode;
use crate::telemetry::{send_beat, set_self_connected};

const CONNECTIVITY_URLS: [&str; 2] = [
    "https://cp.cloudflare.com/generate_204",
    "https://www.gstatic.com/generate_204",
];
const THROUGHPUT_URLS: [&str; 3] = [
    "https://speed.cloudflare.com/__down?bytes=131072",
    "https://cdn.jsdelivr.net/npm/three@0.160.0/build/three.min.js",
    "https://ajax.googleapis.com/ajax/libs/threejs/r84/three.min.js",
];
const IDLE_WATCHDOG_THROUGHPUT_BYTES: i32 = 131_072;

fn probe_youtube_reachable(core_lib: &CoreLibrary) -> bool {
    let web = core_lib.probe_live("https://www.youtube.com/generate_204", 0, 4500);
    let web_ok = web.code == 204 || ((200..=399).contains(&web.code) && !web.restricted);
    if !web_ok {
        return false;
    }
    let thumb = core_lib.probe_live("https://i.ytimg.com/generate_204", 0, 4500);
    if thumb.code == 204 || ((200..=399).contains(&thumb.code) && !thumb.restricted) {
        return true;
    }
    let redir = core_lib.probe_live("https://redirector.googlevideo.com/report_mapping", 1024, 4500);
    (200..=399).contains(&redir.code) && !redir.restricted
}

#[derive(Clone)]
pub struct WatchdogContext {
    pub active_profile: Arc<std::sync::Mutex<ProfileItem>>,
    pub mode: TunnelMode,
    pub socks_port: u16,
    pub http_port: u16,
    pub mtu: u16,
    pub bind_interface: Option<String>,
    pub net_key: String,
    pub running_flag: Arc<AtomicBool>,
    pub session_id: u64,
    pub session_counter: Arc<AtomicU64>,
    pub reset_epoch: Arc<AtomicU64>,
    pub stop_notify: Arc<Notify>,
    pub reset_notify: Arc<Notify>,
    pub switch_mutex: Arc<AsyncMutex<()>>,
    pub last_ping_ms: Arc<std::sync::Mutex<i64>>,
    pub last_error: Arc<std::sync::Mutex<Option<String>>>,
    pub on_failover: Arc<dyn Fn(String, i64) + Send + Sync>,
}

fn session_is_current(ctx: &WatchdogContext) -> bool {
    ctx.session_counter.load(Ordering::Relaxed) == ctx.session_id
        && ctx.running_flag.load(Ordering::Relaxed)
}

pub fn spawn_watchdog_and_telemetry(ctx: WatchdogContext) {
    // 1. Live Health + 64 KiB Throughput Watchdog
    let wd_ctx = ctx.clone();
    tokio::spawn(async move {
        let Ok(core_lib) = CoreLibrary::global() else {
            return;
        };
        let mut cursor = 0usize;
        let mut failures = 0usize;
        let mut slow_samples = 0usize;
        let mut slow_switches = 0usize;
        let mut consecutive_null_switches = 0usize;
        let mut last_switch_ms = 0i64;
        let mut last_throughput_ms = 0i64;
        let mut last_observed_rx_bytes = core_lib.query_traffic().1;
        let mut prewarmed_empty_once = false;
        let mut stable_since_ms = now_ms();
        let mut youtube_verified = false;
        let mut geo_sync_checked = false;
        let mut seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);

        macro_rules! apply_reset {
            () => {{
                failures = 0;
                slow_samples = 0;
                slow_switches = 0;
                consecutive_null_switches = 0;
                last_switch_ms = 0;
                stable_since_ms = now_ms();
                last_throughput_ms = 0;
                last_observed_rx_bytes = core_lib.query_traffic().1;
                prewarmed_empty_once = false;
                youtube_verified = false;
                geo_sync_checked = false;
            }};
        }

        'watchdog: loop {
            let delay = watchdog_poll_delay_ms(failures, consecutive_null_switches);
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(delay)) => {}
                _ = wd_ctx.reset_notify.notified() => {
                    apply_reset!();
                    seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                    continue;
                }
                _ = wd_ctx.stop_notify.notified() => break,
            }
            if !session_is_current(&wd_ctx) {
                break;
            }
            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                apply_reset!();
                seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                continue;
            }

            let url_a = CONNECTIVITY_URLS[cursor & 1];
            let url_b = CONNECTIVITY_URLS[(cursor + 1) & 1];
            cursor = cursor.wrapping_add(1);

            let lib_c = core_lib.clone();
            let probe1 = tokio::select! {
                _ = wd_ctx.stop_notify.notified() => break,
                res = tokio::task::spawn_blocking(move || lib_c.probe_live(url_a, 0, 4200)) => {
                    res.unwrap_or_default()
                }
            };
            if !session_is_current(&wd_ctx) {
                break;
            }
            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                apply_reset!();
                seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                continue;
            }

            let mut alive_rtt = 0i64;
            let alive = if probe1.code == 204 {
                alive_rtt = probe1.elapsed_ms;
                true
            } else {
                let lib_c2 = core_lib.clone();
                let probe2 = tokio::select! {
                    _ = wd_ctx.stop_notify.notified() => break,
                    res = tokio::task::spawn_blocking(move || lib_c2.probe_live(url_b, 0, 4200)) => {
                        res.unwrap_or_default()
                    }
                };
                if probe2.code == 204 {
                    alive_rtt = probe2.elapsed_ms;
                    true
                } else {
                    false
                }
            };
            if !session_is_current(&wd_ctx) {
                break;
            }
            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                apply_reset!();
                seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                continue;
            }

            let net_now = detect_physical_network();
            let now = now_ms();
            if alive {
                failures = 0;
                if alive_rtt > 0 {
                    *wd_ctx.last_ping_ms.lock().unwrap_or_else(|p| p.into_inner()) = alive_rtt;
                }
                if last_throughput_ms == 0 || (now - last_throughput_ms) as u64 >= THROUGHPUT_INTERVAL_MS {
                    let is_initial_check = last_throughput_ms == 0;
                    let current_rx_bytes = core_lib.query_traffic().1;
                    let rx_delta = current_rx_bytes.saturating_sub(last_observed_rx_bytes);
                    last_observed_rx_bytes = current_rx_bytes;

                    // Traffic-Aware Zero-Waste Watchdog: when real user traffic >= 64 KiB flowed
                    // over the last 30s and HTTP 204 + YouTube are already healthy, skip synthetic
                    // download probes completely (0 extra bytes consumed).
                    if !is_initial_check
                        && youtube_verified
                        && rx_delta >= SUSTAINED_PAYLOAD_BYTES as u64
                    {
                        last_throughput_ms = now;
                        slow_samples = 0;
                        if now - stable_since_ms >= 180_000 {
                            slow_switches = 0;
                        }
                        let prof = wd_ctx
                            .active_profile
                            .lock()
                            .unwrap_or_else(|p| p.into_inner())
                            .clone();
                        let approx_bps = ((rx_delta * 1000) / THROUGHPUT_INTERVAL_MS.max(1)) as i64;
                        record_protocol_probe(&prof, true, approx_bps.max(64_000), alive_rtt, true);
                    } else {
                        last_throughput_ms = now;
                        let target_bytes = if is_initial_check {
                            SUSTAINED_PAYLOAD_BYTES
                        } else {
                            IDLE_WATCHDOG_THROUGHPUT_BYTES
                        };
                        let active_is_warp = wd_ctx
                            .active_profile
                            .lock()
                            .map(|p| {
                                p.is_aether_masque()
                                    || p.is_warp_in_warp()
                                    || matches!(
                                        p.config_type,
                                        crate::config::ConfigType::Wireguard
                                            | crate::config::ConfigType::Masque
                                    )
                            })
                            .unwrap_or(false);
                        // Cloudflare WARP/Aether egress IPs often get challenged on speed.cloudflare.com,
                        // so start with jsDelivr -> Google CDN for WARP routes and always allow 2 URLs.
                        let urls_for_check: [&str; 2] = if active_is_warp {
                            [THROUGHPUT_URLS[1], THROUGHPUT_URLS[2]]
                        } else {
                            [THROUGHPUT_URLS[0], THROUGHPUT_URLS[1]]
                        };
                        let mut fast_ok = false;
                        let mut sustained_ok = false;
                        let mut aborted = false;
                        let mut measured_bps = 0i64;
                        let throughput_deadline = std::time::Instant::now()
                            + std::time::Duration::from_millis(if is_initial_check { 12_000 } else { 8_500 });
                        for t_url in urls_for_check.iter() {
                            let remaining = throughput_deadline
                                .saturating_duration_since(std::time::Instant::now());
                            if remaining < std::time::Duration::from_millis(1_000) {
                                break;
                            }
                            let timeout_ms = (remaining.as_millis() as i64).clamp(4_000, 6_500) as i32;
                            let lib_t = core_lib.clone();
                            let t_url_owned = if !is_initial_check && *t_url == THROUGHPUT_URLS[0] {
                                format!("https://speed.cloudflare.com/__down?bytes={target_bytes}")
                            } else {
                                t_url.to_string()
                            };
                            let res = tokio::select! {
                                _ = wd_ctx.stop_notify.notified() => {
                                    aborted = true;
                                    break;
                                }
                                r = tokio::task::spawn_blocking(move || {
                                    lib_t.probe_live(&t_url_owned, target_bytes, timeout_ms)
                                }) => r.unwrap_or_default(),
                            };
                            if !session_is_current(&wd_ctx) {
                                aborted = true;
                                break;
                            }
                            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                                aborted = true;
                                break;
                            }
                            if res.valid_payload && res.bytes >= target_bytes {
                                let prof = wd_ctx
                                    .active_profile
                                    .lock()
                                    .unwrap_or_else(|p| p.into_inner())
                                    .clone();
                                record_throughput(
                                    &net_now.network_key,
                                    &prof,
                                    res.bytes,
                                    res.elapsed_ms,
                                    0,
                                );
                                measured_bps = if res.elapsed_ms > 0 {
                                    (res.bytes as i64 * 1000) / res.elapsed_ms
                                } else {
                                    0
                                };
                                sustained_ok = if is_initial_check {
                                    is_sustained_stream_healthy(res.valid_payload, res.bytes, res.elapsed_ms)
                                } else {
                                    res.valid_payload && is_fast(res.bytes, res.elapsed_ms)
                                };
                                fast_ok = is_fast(res.bytes, res.elapsed_ms);
                                break;
                            }
                        }
                        if aborted {
                            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                                apply_reset!();
                                seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                                continue 'watchdog;
                            }
                            break;
                        }
                        if !youtube_verified && sustained_ok {
                            let lib_yt = core_lib.clone();
                            let yt_ok = tokio::select! {
                                _ = wd_ctx.stop_notify.notified() => {
                                    aborted = true;
                                    false
                                }
                                r = tokio::task::spawn_blocking(move || probe_youtube_reachable(&lib_yt)) => {
                                    r.unwrap_or(false)
                                }
                            };
                            if aborted {
                                if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                                    apply_reset!();
                                    seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                                    continue 'watchdog;
                                }
                                break;
                            }
                            if wd_ctx.reset_epoch.load(Ordering::SeqCst) != seen_reset_epoch {
                                apply_reset!();
                                seen_reset_epoch = wd_ctx.reset_epoch.load(Ordering::SeqCst);
                                continue 'watchdog;
                            }
                            youtube_verified = yt_ok;
                            if !yt_ok {
                                // Immediate failover if YouTube web/media CDN is blocked on this node
                                failures = 3;
                            }
                        }
                        let prof_now = wd_ctx
                            .active_profile
                            .lock()
                            .unwrap_or_else(|p| p.into_inner())
                            .clone();
                        record_protocol_probe(
                            &prof_now,
                            sustained_ok && youtube_verified,
                            measured_bps,
                            alive_rtt,
                            youtube_verified,
                        );
                        if sustained_ok && !geo_sync_checked {
                            geo_sync_checked = true;
                            let sp = wd_ctx.socks_port;
                            tokio::spawn(async move {
                                crate::geo_updater::sync_geo_assets_if_due(sp).await;
                            });
                        }
                        if is_initial_check && !sustained_ok {
                            // Immediate failover on initial 64 KiB DPI mid-stream cut
                            failures = 3;
                        } else if fast_ok {
                            slow_samples = 0;
                            if now - stable_since_ms >= 180_000 {
                                slow_switches = 0;
                            }
                        } else {
                            slow_samples += 1;
                        }
                    }
                } else if slow_samples == 0 && now - stable_since_ms >= 180_000 {
                    slow_switches = 0;
                }
                // Smart Engine v3: No 75s background prewarm loop!
                // Backups are populated from connect-race runner-ups (0 extra bytes).
                // Only run a single one-shot refresh if the backup queue is completely empty.
                let need_one_shot_backup = !prewarmed_empty_once
                    && now - stable_since_ms >= 15_000
                    && hot_backup_queue_len(&net_now.network_key) == 0;
                if need_one_shot_backup && net_now.has_internet && wd_ctx.running_flag.load(Ordering::Relaxed) {
                    prewarmed_empty_once = true;
                    let active_g = wd_ctx
                        .active_profile
                        .lock()
                        .unwrap_or_else(|p| p.into_inner())
                        .guid
                        .clone();
                    let net_c = net_now.clone();
                    let bind_c = if wd_ctx.mode == TunnelMode::Tun && !net_now.friendly_name.is_empty() {
                        Some(net_now.friendly_name.clone())
                    } else {
                        wd_ctx.bind_interface.clone()
                    };
                    tokio::spawn(async move {
                        let _ = prewarm_hot_backup_queue(Some(&active_g), &net_c, bind_c.as_deref(), 2).await;
                    });
                }
            } else if net_now.has_internet {
                failures += 1;
            }

            let is_dead = failures >= 3;
            let cooldown = if is_dead {
                DEAD_COOLDOWN_MS
            } else {
                SLOW_COOLDOWN_MS
            };
            let allow_slow = slow_switches < MAX_SLOW_ROUTE_SWITCHES;

            if net_now.has_internet
                && should_switch(failures, slow_samples, now, last_switch_ms, cooldown)
                && (is_dead || allow_slow)
            {
                let Ok(_sw_guard) = wd_ctx.switch_mutex.try_lock() else {
                    continue;
                };
                if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                    break;
                }
                let prev_guid = wd_ctx
                    .active_profile
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .guid
                    .clone();
                blacklist_guid_for_network(&net_now.network_key, &prev_guid);
                prewarmed_empty_once = false;

                let fresh_bind =
                    if wd_ctx.mode == TunnelMode::Tun && !net_now.friendly_name.is_empty() {
                        Some(net_now.friendly_name.clone())
                    } else {
                        wd_ctx.bind_interface.clone()
                    };

                // Prefer instant pre-warmed hot backup; otherwise re-verify stored fallback nodes.
                let mut next_choice = pop_hot_backup(Some(&prev_guid), &net_now.network_key);
                if next_choice.is_none() {
                    let cached_cands = peek_cached_verified_for_network(
                        Some(&prev_guid),
                        &net_now.network_key,
                        6,
                    );
                    next_choice = reverify_candidates_for_failover(
                        &cached_cands,
                        &net_now,
                        fresh_bind.as_deref(),
                    )
                    .await;
                }
                if next_choice.is_none() {
                    let cancel = AtomicBool::new(false);
                    if let Ok(sel) = select_best_server(false, fresh_bind.as_deref(), &cancel).await
                    {
                        next_choice = Some((sel.winner, sel.delay_ms));
                    }
                }

                if let Some((next_p, next_delay)) = next_choice {
                    if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                        break;
                    }
                    if !next_p.is_aether_masque() {
                        crate::aether_manager::stop_aether();
                    }
                    let mut reloaded_ok = false;
                    if let Some(cfg) = build_runtime_config_json(
                        &next_p,
                        wd_ctx.mode,
                        wd_ctx.socks_port,
                        wd_ctx.http_port,
                        net_now.mtu.max(1280),
                        fresh_bind.as_deref(),
                    ) {
                        reloaded_ok = core_lib.reload_core(cfg).is_ok();
                    }

                    if reloaded_ok {
                        *wd_ctx.active_profile.lock().unwrap() = next_p.clone();
                        *wd_ctx.last_ping_ms.lock().unwrap() = next_delay;
                        last_switch_ms = now_ms();
                        stable_since_ms = last_switch_ms;
                        // A new route must be re-verified for YouTube and throughput.
                        youtube_verified = false;
                        last_throughput_ms = 0;
                        geo_sync_checked = false;
                        if is_dead {
                            slow_switches = 0;
                        } else {
                            slow_switches += 1;
                        }
                        failures = 0;
                        slow_samples = 0;
                        consecutive_null_switches = 0;
                        prewarmed_empty_once = false;
                        let next_g = next_p.guid.clone();
                        let net_bg = net_now.clone();
                        let bind_bg = fresh_bind.clone();
                        tokio::spawn(async move {
                            let _ = prewarm_hot_backup_queue(
                                Some(&next_g),
                                &net_bg,
                                bind_bg.as_deref(),
                                3,
                            )
                            .await;
                        });
                        (wd_ctx.on_failover)(next_p.remarks, next_delay);
                        continue;
                    }

                    // If ReloadCore left Xray core stopped (`coreLeftDead`), recover once or tear down safely!
                    let (_, _, still_running) = core_lib.query_traffic();
                    if !still_running {
                        blacklist_guid_for_network(&net_now.network_key, &next_p.guid);
                        let cancel = AtomicBool::new(false);
                        let recovered = if let Ok(backup) =
                            select_best_server(false, fresh_bind.as_deref(), &cancel).await
                        {
                            if let Some(b_cfg) = build_runtime_config_json(
                                &backup.winner,
                                wd_ctx.mode,
                                wd_ctx.socks_port,
                                wd_ctx.http_port,
                                net_now.mtu.max(1280),
                                fresh_bind.as_deref(),
                            ) {
                                if core_lib.reload_core(b_cfg).is_ok() {
                                    *wd_ctx.active_profile.lock().unwrap() = backup.winner.clone();
                                    *wd_ctx.last_ping_ms.lock().unwrap() = backup.delay_ms;
                                    last_switch_ms = now_ms();
                                    stable_since_ms = last_switch_ms;
                                    failures = 0;
                                    slow_samples = 0;
                                    consecutive_null_switches = 0;
                                    youtube_verified = false;
                                    last_throughput_ms = 0;
                                    geo_sync_checked = false;
                                    (wd_ctx.on_failover)(backup.winner.remarks, backup.delay_ms);
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        } else {
                            false
                        };

                        if recovered {
                            continue;
                        }

                        // Core remained dead -> clean up immediately so Windows is never blackholed!
                        wd_ctx.running_flag.store(false, Ordering::Relaxed);
                        if wd_ctx.mode == TunnelMode::SystemProxy {
                            let _ = disable_system_proxy();
                        }
                        core_lib.stop_core();
                        crate::aether_manager::stop_aether();
                        crate::byedpi_sos::stop_byedpi_sos();
                        set_self_connected(false);
                        *wd_ctx.last_error.lock().unwrap() = Some(
                            "Tunnel failover lost connection cleanly — click Connect to retry."
                                .to_string(),
                        );
                        break;
                    }
                }
                consecutive_null_switches += 1;
                if is_dead && consecutive_null_switches >= 2 {
                    wd_ctx.running_flag.store(false, Ordering::Relaxed);
                    if wd_ctx.mode == TunnelMode::SystemProxy {
                        let _ = disable_system_proxy();
                    }
                    core_lib.stop_core();
                    crate::aether_manager::stop_aether();
                    crate::byedpi_sos::stop_byedpi_sos();
                    set_self_connected(false);
                    *wd_ctx.last_error.lock().unwrap() = Some(
                        "No working server available on this network — click Connect to retry."
                            .to_string(),
                    );
                    break;
                }
            }
        }
    });

    // 2. Live 120s Heartbeat & Delta-Byte Telemetry Loop
    tokio::spawn(async move {
        if !session_is_current(&ctx) {
            return;
        }
        let Ok(core_lib) = CoreLibrary::global() else {
            return;
        };
        let (up0, down0, _) = core_lib.query_traffic();
        if send_beat(up0 + down0, Some(ctx.socks_port)).await.is_none() {
            tokio::time::sleep(Duration::from_secs(2)).await;
            if session_is_current(&ctx)
                && send_beat(0, Some(ctx.socks_port)).await.is_none()
            {
                tokio::time::sleep(Duration::from_secs(4)).await;
                if session_is_current(&ctx) {
                    let _ = send_beat(0, Some(ctx.socks_port)).await;
                }
            }
        }
        loop {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(120)) => {}
                _ = ctx.stop_notify.notified() => break,
            }
            if !session_is_current(&ctx) {
                break;
            }
            let (up, down, _) = core_lib.query_traffic();
            let _ = send_beat(up + down, Some(ctx.socks_port)).await;
        }
    });
}
