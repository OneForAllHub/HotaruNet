//! Live session watchdog and automatic seamless failover (`startSmartWatchdog` port).
//! Alternates CDN 204 health checks every 5s, probes 32 KiB real download throughput every 35s,
//! and triggers automatic in-memory `reload_core` failover after 3 consecutive failures or slow samples.

use std::sync::atomic::{AtomicBool, Ordering};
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
    blacklist_guid, now_ms, peek_cached_verified, pop_hot_backup, prewarm_hot_backup_queue,
    record_throughput, reverify_candidates_for_failover, select_best_server,
};
use crate::storage::TunnelMode;
use crate::telemetry::{send_beat, set_self_connected};

const CONNECTIVITY_URLS: [&str; 2] = [
    "https://cp.cloudflare.com/generate_204",
    "https://www.gstatic.com/generate_204",
];
const THROUGHPUT_URLS: [&str; 3] = [
    "https://speed.cloudflare.com/__down?bytes=65536",
    "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js",
    "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js",
];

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
    pub stop_notify: Arc<Notify>,
    pub reset_notify: Arc<Notify>,
    pub switch_mutex: Arc<AsyncMutex<()>>,
    pub last_ping_ms: Arc<std::sync::Mutex<i64>>,
    pub last_error: Arc<std::sync::Mutex<Option<String>>>,
    pub on_failover: Arc<dyn Fn(String, i64) + Send + Sync>,
}

pub fn spawn_watchdog_and_telemetry(ctx: WatchdogContext) {
    // 1. Live Health + 32 KiB Throughput Watchdog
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
        let mut last_prewarm_ms = 0i64;
        let mut stable_since_ms = now_ms();
        let mut youtube_verified = false;
        let mut geo_sync_checked = false;

        loop {
            let delay = watchdog_poll_delay_ms(failures, consecutive_null_switches);
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(delay)) => {}
                _ = wd_ctx.reset_notify.notified() => {
                    failures = 0;
                    slow_samples = 0;
                    slow_switches = 0;
                    consecutive_null_switches = 0;
                    last_switch_ms = 0;
                    stable_since_ms = now_ms();
                    last_throughput_ms = 0;
                    youtube_verified = false;
                    continue;
                }
                _ = wd_ctx.stop_notify.notified() => break,
            }
            if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                break;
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
            if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                break;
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
            if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                break;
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
                    last_throughput_ms = now;
                    let mut fast_ok = false;
                    let mut sustained_ok = false;
                    let mut aborted = false;
                    let throughput_deadline = std::time::Instant::now()
                        + std::time::Duration::from_millis(18_000);
                    for t_url in THROUGHPUT_URLS {
                        let remaining = throughput_deadline
                            .saturating_duration_since(std::time::Instant::now());
                        if remaining < std::time::Duration::from_millis(1_000) {
                            break;
                        }
                        let timeout_ms = (remaining.as_millis() as i64).clamp(1_000, 6_500) as i32;
                        let lib_t = core_lib.clone();
                        let t_url_owned = t_url.to_string();
                        let res = tokio::select! {
                            _ = wd_ctx.stop_notify.notified() => {
                                aborted = true;
                                break;
                            }
                            r = tokio::task::spawn_blocking(move || {
                                lib_t.probe_live(&t_url_owned, SUSTAINED_PAYLOAD_BYTES, timeout_ms)
                            }) => r.unwrap_or_default(),
                        };
                        if !wd_ctx.running_flag.load(Ordering::Relaxed) {
                            aborted = true;
                            break;
                        }
                        if res.valid_payload && res.bytes >= SUSTAINED_PAYLOAD_BYTES {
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
                            sustained_ok = is_sustained_stream_healthy(res.valid_payload, res.bytes, res.elapsed_ms);
                            fast_ok = is_fast(res.bytes, res.elapsed_ms);
                            break;
                        }
                    }
                    if aborted {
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
                            break;
                        }
                        youtube_verified = yt_ok;
                        if !yt_ok {
                            // Immediate failover if YouTube web/media CDN is blocked on this node
                            failures = 3;
                        }
                    }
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
                } else if slow_samples == 0 && now - stable_since_ms >= 180_000 {
                    slow_switches = 0;
                }
                let prewarm_due =
                    (now - stable_since_ms >= 10_000) && (last_prewarm_ms == 0 || now - last_prewarm_ms >= 75_000);
                if prewarm_due && net_now.has_internet && wd_ctx.running_flag.load(Ordering::Relaxed) {
                    last_prewarm_ms = now;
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
                        let _ = prewarm_hot_backup_queue(Some(&active_g), &net_c, bind_c.as_deref(), 3).await;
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
                blacklist_guid(&prev_guid);

                let fresh_bind =
                    if wd_ctx.mode == TunnelMode::Tun && !net_now.friendly_name.is_empty() {
                        Some(net_now.friendly_name.clone())
                    } else {
                        wd_ctx.bind_interface.clone()
                    };

                // Prefer instant pre-warmed hot backup; otherwise re-verify stored fallback nodes.
                let mut next_choice = pop_hot_backup(Some(&prev_guid), &net_now.network_key);
                if next_choice.is_none() {
                    let cached_cands = peek_cached_verified(Some(&prev_guid), 6);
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
                        if is_dead {
                            slow_switches = 0;
                        } else {
                            slow_switches += 1;
                        }
                        failures = 0;
                        slow_samples = 0;
                        consecutive_null_switches = 0;
                        last_prewarm_ms = last_switch_ms;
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
                        blacklist_guid(&next_p.guid);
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
        let Ok(core_lib) = CoreLibrary::global() else {
            return;
        };
        let (up0, down0, _) = core_lib.query_traffic();
        if send_beat(up0 + down0, Some(ctx.socks_port)).await.is_none() {
            tokio::time::sleep(Duration::from_secs(2)).await;
            if ctx.running_flag.load(Ordering::Relaxed)
                && send_beat(0, Some(ctx.socks_port)).await.is_none()
            {
                tokio::time::sleep(Duration::from_secs(4)).await;
                if ctx.running_flag.load(Ordering::Relaxed) {
                    let _ = send_beat(0, Some(ctx.socks_port)).await;
                }
            }
        }
        loop {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(120)) => {}
                _ = ctx.stop_notify.notified() => break,
            }
            if !ctx.running_flag.load(Ordering::Relaxed) {
                break;
            }
            let (up, down, _) = core_lib.query_traffic();
            let _ = send_beat(up + down, Some(ctx.socks_port)).await;
        }
    });
}
