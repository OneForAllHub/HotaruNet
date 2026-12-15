//! HotaruNet Core Engine for Windows.
//! Orchestrates System Proxy & Wintun TUN mode, Smart Auto-Pilot selection,
//! Warm Fast-Reconnect, Live Route Switching, Per-App Direct Bypass,
//! Live Watchdog failover, Anti-Sniff feed updates, and HMAC-signed telemetry.

pub mod config;
pub mod crypto_http;
pub mod ffi_core;
pub mod health_policy;
pub mod ipc;
pub mod network;
pub mod proxy_win;
pub mod smart_engine;
pub mod speedtest;
pub mod storage;
pub mod telemetry;
pub mod tun_win;
pub mod updater;

pub mod watchdog;

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::{Mutex as AsyncMutex, Notify};

use crate::config::{build_runtime_config_json, sanitize_direct_app_list, ProfileItem};
use crate::ffi_core::CoreLibrary;
use crate::ipc::IpcStatusSnapshot;
use crate::network::detect_physical_network;
use crate::proxy_win::{disable_system_proxy, enable_system_proxy, recover_if_dirty};
use crate::smart_engine::{
    blacklist_guid, current_connect_stage, current_pool_count, peek_cached_verified,
    refresh_subscription_silently, reverify_candidates_for_failover, select_best_server,
    set_connect_stage,
};
use crate::storage::{mutate_state, with_state, SplitTunnelMode, TunnelMode};
use crate::telemetry::{current_effective_count, current_online_updated_at_ms, refresh_stats, send_leave, set_self_connected};
use crate::tun_win::{
    is_process_elevated, is_tun_service_installed, remote_connect_tun, remote_disconnect_tun,
    remote_shutdown_helper, remote_status_tun, remote_switch_tun, remote_update_tun_options,
};
use crate::watchdog::{spawn_watchdog_and_telemetry, WatchdogContext};

pub const DEFAULT_LISTEN_IP: &str = "127.0.0.1";
pub const DEFAULT_SOCKS_PORT: u16 = 10808;
pub const DEFAULT_HTTP_PORT: u16 = 10809;

fn is_port_free(port: u16) -> bool {
    std::net::TcpListener::bind(("127.0.0.1", port)).is_ok()
}

/// Selects `DEFAULT_SOCKS_PORT` / `DEFAULT_HTTP_PORT` when free, or falls back to
/// an available `(even, even+1)` local port pair in `10810..=10890` (plus ephemeral fallback)
/// so HotaruNet never fails to start if another proxy/tool already binds `10808` or `10809`.
pub fn select_available_local_ports() -> (u16, u16) {
    if is_port_free(DEFAULT_SOCKS_PORT) && is_port_free(DEFAULT_HTTP_PORT) {
        return (DEFAULT_SOCKS_PORT, DEFAULT_HTTP_PORT);
    }
    for base in (10810..=10890).step_by(2) {
        if is_port_free(base) && is_port_free(base + 1) {
            return (base, base + 1);
        }
    }
    let socks = std::net::TcpListener::bind(("127.0.0.1", 0))
        .and_then(|l| l.local_addr())
        .map(|a| a.port())
        .unwrap_or(DEFAULT_SOCKS_PORT);
    let http = std::net::TcpListener::bind(("127.0.0.1", 0))
        .and_then(|l| l.local_addr())
        .map(|a| a.port())
        .unwrap_or(DEFAULT_HTTP_PORT);
    (socks, http)
}

#[derive(Debug, Clone, serde::Serialize)]
pub struct UiSettingsSnapshot {
    pub language: String,
    pub first_run_language_chosen: bool,
    pub first_connect_guide_shown: bool,
    pub tunnel_mode: TunnelMode,
    pub gaming_mode: bool,
    pub direct_apps_enabled: bool,
    pub direct_apps: Vec<String>,
    pub split_tunnel_mode: SplitTunnelMode,
    pub security_notice_shown: bool,
    pub close_to_tray: bool,
    pub tun_service_installed: bool,
    pub repo_url: String,
    pub telegram_url: String,
    pub creator_telegram_url: String,
    pub version: String,
}

pub struct HotaruEngine {
    is_running: Arc<AtomicBool>,
    is_optimizing: Arc<AtomicBool>,
    is_switching: Arc<AtomicBool>,
    using_remote_tun: Arc<AtomicBool>,
    remote_tun_inflight: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
    op_epoch: Arc<AtomicU64>,
    switch_mutex: Arc<AsyncMutex<()>>,
    active_mode: Arc<Mutex<TunnelMode>>,
    active_socks_port: Arc<AtomicU16>,
    active_http_port: Arc<AtomicU16>,
    stop_notify: Arc<Mutex<Option<Arc<Notify>>>>,
    watchdog_reset: Arc<Mutex<Option<Arc<Notify>>>>,
    watchdog_profile: Arc<Mutex<Option<Arc<Mutex<ProfileItem>>>>>,
    active_profile: Arc<Mutex<Option<ProfileItem>>>,
    last_ping_ms: Arc<Mutex<i64>>,
    last_error: Arc<Mutex<Option<String>>>,
}

impl Default for HotaruEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl HotaruEngine {
    pub fn new() -> Self {
        recover_if_dirty();
        if let Ok(lib) = CoreLibrary::global() {
            if let Some(assets) = find_assets_dir() {
                let _ = lib.init_env(&assets);
            }
        }
        let saved_mode = with_state(|s| s.tunnel_mode);
        let (init_socks, init_http) = select_available_local_ports();
        Self {
            is_running: Arc::new(AtomicBool::new(false)),
            is_optimizing: Arc::new(AtomicBool::new(false)),
            is_switching: Arc::new(AtomicBool::new(false)),
            using_remote_tun: Arc::new(AtomicBool::new(false)),
            remote_tun_inflight: Arc::new(AtomicBool::new(false)),
            cancel_flag: Arc::new(AtomicBool::new(false)),
            op_epoch: Arc::new(AtomicU64::new(0)),
            switch_mutex: Arc::new(AsyncMutex::new(())),
            active_mode: Arc::new(Mutex::new(saved_mode)),
            active_socks_port: Arc::new(AtomicU16::new(init_socks)),
            active_http_port: Arc::new(AtomicU16::new(init_http)),
            stop_notify: Arc::new(Mutex::new(None)),
            watchdog_reset: Arc::new(Mutex::new(None)),
            watchdog_profile: Arc::new(Mutex::new(None)),
            active_profile: Arc::new(Mutex::new(None)),
            last_ping_ms: Arc::new(Mutex::new(0)),
            last_error: Arc::new(Mutex::new(None)),
        }
    }

    pub fn active_socks_port(&self) -> u16 {
        self.active_socks_port.load(Ordering::Relaxed)
    }

    pub fn active_http_port(&self) -> u16 {
        self.active_http_port.load(Ordering::Relaxed)
    }

    pub fn settings(&self) -> UiSettingsSnapshot {
        let (
            language,
            first_run_language_chosen,
            first_connect_guide_shown,
            tunnel_mode,
            gaming_mode,
            direct_apps_enabled,
            direct_apps,
            split_tunnel_mode,
            security_notice_shown,
            close_to_tray,
        ) = with_state(|s| {
            (
                s.language.clone(),
                s.first_run_language_chosen,
                s.first_connect_guide_shown,
                s.tunnel_mode,
                s.gaming_mode,
                s.direct_apps_enabled,
                s.direct_apps.clone(),
                s.effective_split_tunnel_mode(),
                s.security_notice_shown,
                s.close_to_tray,
            )
        });
        UiSettingsSnapshot {
            language,
            first_run_language_chosen,
            first_connect_guide_shown,
            tunnel_mode,
            gaming_mode,
            direct_apps_enabled,
            direct_apps,
            split_tunnel_mode,
            security_notice_shown,
            close_to_tray,
            tun_service_installed: is_tun_service_installed(),
            repo_url: hotaru_guard::get_app_repo_url(),
            telegram_url: "https://t.me/OneForAllHub".to_string(),
            creator_telegram_url: "https://t.me/OneForAllHubBot".to_string(),
            version: env!("CARGO_PKG_VERSION").to_string(),
        }
    }

    pub fn set_gaming_mode(&self, enabled: bool) -> UiSettingsSnapshot {
        mutate_state(|s| s.gaming_mode = enabled);
        if self.is_running.load(Ordering::SeqCst) && !self.using_remote_tun.load(Ordering::SeqCst) {
            let _ = self.reload_active_runtime_config();
        }
        self.settings()
    }

    pub fn set_language(&self, lang: &str) {
        let clean = if lang == "fa" { "fa" } else { "en" };
        mutate_state(|s| {
            s.language = clean.to_string();
            s.first_run_language_chosen = true;
        });
    }

    pub fn set_close_to_tray(&self, enabled: bool) -> UiSettingsSnapshot {
        mutate_state(|s| s.close_to_tray = enabled);
        self.settings()
    }

    pub fn mark_first_connect_shown(&self) {
        mutate_state(|s| s.first_connect_guide_shown = true);
    }

    pub fn mark_security_notice_shown(&self) {
        mutate_state(|s| s.security_notice_shown = true);
    }

    pub fn set_tunnel_mode(&self, mode: TunnelMode) -> Result<(), String> {
        if self.is_running.load(Ordering::Relaxed) || self.is_optimizing.load(Ordering::Relaxed) {
            return Err("Disconnect before switching tunnel mode".to_string());
        }
        mutate_state(|s| s.tunnel_mode = mode);
        Ok(())
    }

    pub async fn set_direct_apps(
        &self,
        enabled: bool,
        apps: Vec<String>,
    ) -> Result<UiSettingsSnapshot, String> {
        let mode = if enabled {
            SplitTunnelMode::AllExceptSelected
        } else {
            SplitTunnelMode::Off
        };
        self.set_split_tunnel(mode, apps).await
    }

    pub async fn set_split_tunnel(
        &self,
        mode: SplitTunnelMode,
        apps: Vec<String>,
    ) -> Result<UiSettingsSnapshot, String> {
        let sanitized = sanitize_direct_app_list(&apps);
        let eff_mode = if sanitized.is_empty() {
            SplitTunnelMode::Off
        } else {
            mode
        };
        let eff_enabled = eff_mode != SplitTunnelMode::Off;
        mutate_state(|s| {
            s.split_tunnel_mode = Some(eff_mode);
            s.direct_apps_enabled = eff_enabled;
            s.direct_apps = sanitized.clone();
        });
        if self.using_remote_tun.load(Ordering::SeqCst) {
            let _ = remote_update_tun_options(eff_enabled, sanitized, eff_mode).await;
        } else if self.is_running.load(Ordering::SeqCst) {
            let _ = self.reload_active_runtime_config();
        }
        Ok(self.settings())
    }

    pub async fn apply_tun_options(&self, direct_apps_enabled: bool, direct_apps: Vec<String>) {
        let mode = if direct_apps_enabled {
            SplitTunnelMode::AllExceptSelected
        } else {
            SplitTunnelMode::Off
        };
        self.apply_tun_options_with_mode(mode, direct_apps).await;
    }

    pub async fn apply_tun_options_with_mode(
        &self,
        split_tunnel_mode: SplitTunnelMode,
        direct_apps: Vec<String>,
    ) {
        let sanitized = sanitize_direct_app_list(&direct_apps);
        let eff_mode = if sanitized.is_empty() {
            SplitTunnelMode::Off
        } else {
            split_tunnel_mode
        };
        let eff_enabled = eff_mode != SplitTunnelMode::Off;
        let changed = mutate_state(|s| {
            let diff = s.effective_split_tunnel_mode() != eff_mode
                || s.direct_apps_enabled != eff_enabled
                || s.direct_apps != sanitized;
            s.split_tunnel_mode = Some(eff_mode);
            s.direct_apps_enabled = eff_enabled;
            s.direct_apps = sanitized;
            diff
        });
        if changed && self.is_running.load(Ordering::SeqCst) {
            let _ = self.reload_active_runtime_config();
        }
    }

    fn reload_active_runtime_config(&self) -> Result<(), String> {
        let Some(prof) = self.active_profile.lock().unwrap().clone() else {
            return Ok(());
        };
        let core_lib = CoreLibrary::global()?;
        let mode = *self.active_mode.lock().unwrap();
        let net = detect_physical_network();
        let bind_if = if mode == TunnelMode::Tun && !net.friendly_name.is_empty() {
            Some(net.friendly_name)
        } else {
            None
        };
        let cfg = build_runtime_config_json(
            &prof,
            mode,
            self.active_socks_port(),
            self.active_http_port(),
            net.mtu.max(1280),
            bind_if.as_deref(),
        )
        .ok_or_else(|| "Failed to rebuild runtime config".to_string())?;
        core_lib.reload_core(cfg)
    }

    pub fn is_active_sync(&self) -> bool {
        self.is_running.load(Ordering::Relaxed) || self.is_optimizing.load(Ordering::Relaxed)
    }

    pub async fn refresh_idle_stats(&self) {
        let running = self.is_running.load(Ordering::Relaxed);
        let _ = refresh_stats(running, Some(self.active_socks_port())).await;
    }

    pub async fn silent_warmup(&self) {
        // App launch must see the newest published feed, not wait for the
        // 10/30-minute freshness gate.
        let _ = refresh_subscription_silently(true).await;
        self.refresh_idle_stats().await;
    }

    pub async fn snapshot(&self) -> IpcStatusSnapshot {
        if self.using_remote_tun.load(Ordering::SeqCst) {
            if let Some(mut snap) = remote_status_tun().await {
                snap.mode = TunnelMode::Tun;
                if snap.listen_ip.is_empty() {
                    snap.listen_ip = DEFAULT_LISTEN_IP.to_string();
                }
                if snap.socks_port == 0 {
                    snap.socks_port = DEFAULT_SOCKS_PORT;
                }
                if snap.http_port == 0 {
                    snap.http_port = DEFAULT_HTTP_PORT;
                }
                self.active_socks_port.store(snap.socks_port, Ordering::Relaxed);
                self.active_http_port.store(snap.http_port, Ordering::Relaxed);
                if snap.connect_stage.is_empty() {
                    snap.connect_stage = "idle".to_string();
                }
                if snap.is_running && snap.active_method.is_empty() && !snap.active_remark.is_empty()
                {
                    snap.active_method = crate::smart_engine::load_pool_profiles()
                        .into_iter()
                        .find(|p| p.remarks == snap.active_remark)
                        .map(|p| p.describe_method())
                        .unwrap_or_else(|| {
                            crate::config::infer_method_from_remarks(&snap.active_remark)
                        });
                }
                if !snap.is_running && !snap.is_optimizing {
                    self.is_running.store(false, Ordering::SeqCst);
                    self.using_remote_tun.store(false, Ordering::SeqCst);
                    set_self_connected(false);
                    if snap.error_message.is_some() {
                        *self.last_error.lock().unwrap() = snap.error_message.clone();
                    }
                }
                return snap;
            }
        }

        let running = self.is_running.load(Ordering::Relaxed);
        let optimizing = self.is_optimizing.load(Ordering::Relaxed);
        let mode = if running || optimizing {
            *self.active_mode.lock().unwrap()
        } else {
            with_state(|s| s.tunnel_mode)
        };
        let mut stage = if running {
            "idle".to_string()
        } else {
            current_connect_stage()
        };
        if optimizing && !running && mode == TunnelMode::Tun && !is_process_elevated() {
            if let Some(remote_snap) = remote_status_tun().await {
                if !remote_snap.connect_stage.is_empty() && remote_snap.connect_stage != "idle" {
                    stage = remote_snap.connect_stage;
                }
            }
        }
        let net = detect_physical_network();
        let (up_bytes, down_bytes) = if running {
            CoreLibrary::global()
                .map(|l| {
                    let (u, d, _) = l.query_traffic();
                    (u, d)
                })
                .unwrap_or((0, 0))
        } else {
            (0, 0)
        };
        let (active_remark, active_method) = {
            let g = self.active_profile.lock().unwrap();
            match g.as_ref() {
                Some(p) => (p.remarks.clone(), p.describe_method()),
                None => (String::new(), String::new()),
            }
        };
        let active_country = crate::smart_engine::country_from_remarks(&active_remark);
        let err = self.last_error.lock().unwrap().clone();
        let state = if running {
            "connected"
        } else if optimizing {
            "optimizing"
        } else if err.is_some() {
            "error"
        } else {
            "idle"
        };

        let is_gaming = with_state(|s| s.gaming_mode);
        let (eff_mtu, summary_en, summary_fa) = if is_gaming {
            (
                1340,
                format!("{} • Gaming Low-Jitter", net.summary_en),
                format!("{} • بهینه‌ساز گیمینگ", net.summary_fa),
            )
        } else {
            (net.mtu, net.summary_en, net.summary_fa)
        };

        IpcStatusSnapshot {
            state: state.to_string(),
            mode,
            is_running: running,
            is_optimizing: optimizing,
            connect_stage: stage,
            listen_ip: DEFAULT_LISTEN_IP.to_string(),
            socks_port: self.active_socks_port(),
            http_port: self.active_http_port(),
            active_remark,
            active_method,
            active_country,
            network_summary_en: summary_en,
            network_summary_fa: summary_fa,
            mtu: eff_mtu,
            pool_count: current_pool_count(),
            down_bytes,
            up_bytes,
            connected_users: current_effective_count(),
            connected_users_updated_at_ms: current_online_updated_at_ms(),
            ping_ms: *self.last_ping_ms.lock().unwrap(),
            error_message: err,
        }
    }

    pub async fn toggle(&self) -> Result<IpcStatusSnapshot, String> {
        if self.is_running.load(Ordering::SeqCst) || self.is_optimizing.load(Ordering::SeqCst) {
            return self.disconnect().await;
        }
        let mode = with_state(|s| s.tunnel_mode);
        // Every user Connect tap forces a fresh feed fetch before selection.
        self.connect(mode, true).await
    }

    pub async fn switch_route(&self) -> Result<IpcStatusSnapshot, String> {
        if !self.is_running.load(Ordering::SeqCst) {
            return Err("Connect first before switching route".to_string());
        }
        if self.using_remote_tun.load(Ordering::SeqCst) {
            let (direct_apps_enabled, direct_apps, split_mode) = with_state(|s| {
                (
                    s.direct_apps_enabled,
                    s.direct_apps.clone(),
                    s.effective_split_tunnel_mode(),
                )
            });
            return remote_switch_tun(direct_apps_enabled, direct_apps, split_mode).await;
        }
        self.switch_route_local().await
    }

    pub async fn switch_route_local(&self) -> Result<IpcStatusSnapshot, String> {
        if !self.is_running.load(Ordering::SeqCst) {
            return Err("Tunnel is not active".to_string());
        }
        if self
            .is_switching
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return Ok(self.snapshot().await);
        }
        let _sw_guard = OptimizingResetGuard(self.is_switching.clone());
        let _switch_lock = self.switch_mutex.lock().await;
        if !self.is_running.load(Ordering::SeqCst) {
            return Err("Tunnel is not active".to_string());
        }

        let prev_guid = self
            .active_profile
            .lock()
            .unwrap()
            .as_ref()
            .map(|p| p.guid.clone())
            .unwrap_or_default();
        if !prev_guid.is_empty() {
            blacklist_guid(&prev_guid);
        }

        let mode = *self.active_mode.lock().unwrap();
        let net_now = detect_physical_network();
        let bind_if = if mode == TunnelMode::Tun && !net_now.friendly_name.is_empty() {
            Some(net_now.friendly_name.clone())
        } else {
            None
        };

        let mut next_choice =
            crate::smart_engine::pop_hot_backup(Some(prev_guid.as_str()), &net_now.network_key);
        if next_choice.is_none() {
            let cached_cands = peek_cached_verified(
                if prev_guid.is_empty() {
                    None
                } else {
                    Some(prev_guid.as_str())
                },
                6,
            );
            next_choice =
                reverify_candidates_for_failover(&cached_cands, &net_now, bind_if.as_deref()).await;
        }
        if next_choice.is_none() {
            let cancel = AtomicBool::new(false);
            if let Ok(sel) = select_best_server(false, bind_if.as_deref(), &cancel).await {
                next_choice = Some((sel.winner, sel.delay_ms));
            }
        }

        let Some((mut next_p, mut next_delay)) = next_choice else {
            return Err("No alternative verified route available right now".to_string());
        };

        let core_lib = CoreLibrary::global()?;
        let mut reload_err = match build_runtime_config_json(
            &next_p,
            mode,
            self.active_socks_port(),
            self.active_http_port(),
            net_now.mtu.max(1280),
            bind_if.as_deref(),
        ) {
            Some(cfg) => core_lib.reload_core(cfg).err(),
            None => Some("Failed to build runtime config for new route".to_string()),
        };

        if let Some(err) = reload_err.take() {
            // ReloadCore closes the active instance before starting the replacement;
            // if start failed, recover with one more verified node or tear down cleanly.
            let (_, _, still_running) = core_lib.query_traffic();
            if !still_running {
                blacklist_guid(&next_p.guid);
                let mut recovered = false;
                if let Some((b_p, b_delay)) =
                    crate::smart_engine::pop_hot_backup(Some(next_p.guid.as_str()), &net_now.network_key)
                {
                    if let Some(b_cfg) = build_runtime_config_json(
                        &b_p,
                        mode,
                        self.active_socks_port(),
                        self.active_http_port(),
                        net_now.mtu.max(1280),
                        bind_if.as_deref(),
                    ) {
                        if core_lib.reload_core(b_cfg).is_ok() {
                            next_p = b_p;
                            next_delay = b_delay;
                            recovered = true;
                        }
                    }
                }
                if !recovered {
                    self.is_running.store(false, Ordering::SeqCst);
                    if mode == TunnelMode::SystemProxy {
                        let _ = disable_system_proxy();
                    }
                    core_lib.stop_core();
                    set_self_connected(false);
                    *self.active_profile.lock().unwrap() = None;
                    let clean_err = format!("Switch Route failed ({err}) — tunnel stopped safely.");
                    *self.last_error.lock().unwrap() = Some(clean_err.clone());
                    return Err(clean_err);
                }
            } else {
                return Err(err);
            }
        }

        let next_guid = next_p.guid.clone();
        mutate_state(|s| s.last_winner_guid = next_guid.clone());
        *self.active_profile.lock().unwrap() = Some(next_p.clone());
        *self.last_ping_ms.lock().unwrap() = next_delay;
        if let Some(wd_prof) = self.watchdog_profile.lock().unwrap().as_ref() {
            *wd_prof.lock().unwrap() = next_p;
        }
        if let Some(rst) = self.watchdog_reset.lock().unwrap().as_ref() {
            rst.notify_waiters();
        }
        let net_bg = net_now.clone();
        let bind_bg = bind_if.clone();
        tokio::spawn(async move {
            let _ = crate::smart_engine::prewarm_hot_backup_queue(
                Some(&next_guid),
                &net_bg,
                bind_bg.as_deref(),
                3,
            )
            .await;
        });

        Ok(self.snapshot().await)
    }

    pub async fn connect(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
    ) -> Result<IpcStatusSnapshot, String> {
        if self.is_running.load(Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }

        *self.last_error.lock().unwrap() = None;
        let my_epoch = self.op_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        self.cancel_flag.store(false, Ordering::SeqCst);
        *self.active_mode.lock().unwrap() = mode;

        if mode == TunnelMode::Tun && !is_process_elevated() {
            if self
                .is_optimizing
                .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                .is_err()
            {
                return Ok(self.snapshot().await);
            }
            let _guard = OptimizingResetGuard(self.is_optimizing.clone());
            let _stage_guard = ConnectStageResetGuard;
            set_connect_stage("updating_nodes");
            let (direct_apps_enabled, direct_apps, split_mode) = with_state(|s| {
                (
                    s.direct_apps_enabled,
                    s.direct_apps.clone(),
                    s.effective_split_tunnel_mode(),
                )
            });
            self.remote_tun_inflight.store(true, Ordering::SeqCst);
            let res = remote_connect_tun(
                force_rescan,
                direct_apps_enabled,
                direct_apps,
                split_mode,
                &self.cancel_flag,
            )
            .await;
            self.remote_tun_inflight.store(false, Ordering::SeqCst);
            return match res {
                Ok(snap) => {
                    if self.cancel_flag.load(Ordering::SeqCst)
                        || self.op_epoch.load(Ordering::SeqCst) != my_epoch
                    {
                        let _ = remote_disconnect_tun().await;
                        return Err("Cancelled".to_string());
                    }
                    self.using_remote_tun.store(true, Ordering::SeqCst);
                    self.is_running.store(snap.is_running, Ordering::SeqCst);
                    set_self_connected(snap.is_running);
                    set_connect_stage("idle");
                    Ok(snap)
                }
                Err(e) => {
                    if !self.cancel_flag.load(Ordering::SeqCst)
                        && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                    {
                        *self.last_error.lock().unwrap() = Some(e.clone());
                    }
                    Err(e)
                }
            };
        }

        self.connect_local_with_epoch(mode, force_rescan, my_epoch).await
    }

    pub async fn connect_local(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
    ) -> Result<IpcStatusSnapshot, String> {
        let my_epoch = self.op_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        self.connect_local_with_epoch(mode, force_rescan, my_epoch).await
    }

    async fn connect_local_with_epoch(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
        my_epoch: u64,
    ) -> Result<IpcStatusSnapshot, String> {
        if self.is_running.load(Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }
        // The elevated TUN service calls connect_local directly (not connect),
        // and disconnect() leaves cancel_flag=true. Reset it here or every
        // reconnect after a disconnect fails immediately with "Cancelled".
        *self.last_error.lock().unwrap() = None;
        self.cancel_flag.store(false, Ordering::SeqCst);
        if self
            .is_optimizing
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return Ok(self.snapshot().await);
        }
        let _opt_guard = OptimizingResetGuard(self.is_optimizing.clone());
        let _stage_guard = ConnectStageResetGuard;
        *self.active_mode.lock().unwrap() = mode;

        let core_lib = match CoreLibrary::global() {
            Ok(l) => l,
            Err(e) => {
                *self.last_error.lock().unwrap() = Some(e.clone());
                return Err(e);
            }
        };

        if let Some(assets) = find_assets_dir() {
            let _ = core_lib.init_env(&assets);
        }

        let net_info = detect_physical_network();
        let bind_if = if mode == TunnelMode::Tun && !net_info.friendly_name.is_empty() {
            Some(net_info.friendly_name.clone())
        } else {
            None
        };

        let sel = match select_best_server(force_rescan, bind_if.as_deref(), &self.cancel_flag).await
        {
            Ok(s) => s,
            Err(e) => {
                if !self.cancel_flag.load(Ordering::SeqCst)
                    && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                {
                    *self.last_error.lock().unwrap() = Some(e.clone());
                }
                return Err(e);
            }
        };

        if self.cancel_flag.load(Ordering::SeqCst) || self.op_epoch.load(Ordering::SeqCst) != my_epoch {
            return Err("Cancelled".to_string());
        }

        // Stage 4: Lock tunnel (fast 250ms transition on warm reconnect, 900ms on full 4-stage scan)
        let stage4_start = std::time::Instant::now();
        set_connect_stage("locking_tunnel");

        let (socks_port, http_port) = select_available_local_ports();
        self.active_socks_port.store(socks_port, Ordering::SeqCst);
        self.active_http_port.store(http_port, Ordering::SeqCst);

        let cfg = match build_runtime_config_json(
            &sel.winner,
            mode,
            socks_port,
            http_port,
            sel.network.mtu,
            bind_if.as_deref(),
        ) {
            Some(c) => c,
            None => {
                let msg = "Failed to build Xray runtime config".to_string();
                *self.last_error.lock().unwrap() = Some(msg.clone());
                return Err(msg);
            }
        };

        if self.cancel_flag.load(Ordering::SeqCst) || self.op_epoch.load(Ordering::SeqCst) != my_epoch {
            return Err("Cancelled".to_string());
        }

        if let Err(e) = core_lib.start_core(cfg) {
            *self.last_error.lock().unwrap() = Some(e.clone());
            return Err(e);
        }

        if mode == TunnelMode::SystemProxy {
            if let Err(e) = enable_system_proxy(http_port) {
                core_lib.stop_core();
                *self.last_error.lock().unwrap() = Some(e.clone());
                return Err(e);
            }
        }

        let min_stage4 = std::time::Duration::from_millis(if sel.warm_hit { 250 } else { 900 });
        while stage4_start.elapsed() < min_stage4 {
            if self.cancel_flag.load(Ordering::SeqCst)
                || self.op_epoch.load(Ordering::SeqCst) != my_epoch
            {
                if mode == TunnelMode::SystemProxy {
                    let _ = disable_system_proxy();
                }
                core_lib.stop_core();
                return Err("Cancelled".to_string());
            }
            let rem = min_stage4.saturating_sub(stage4_start.elapsed());
            tokio::time::sleep(rem.min(std::time::Duration::from_millis(80))).await;
        }

        // 100% Post-Connect Live Verification Gate:
        // Verify through the LIVE running tunnel itself (HTTPS 204 reachability + sustained 32 KiB
        // download speed >= 64 KB/s) BEFORE marking the session Connected.
        let mut active_winner = sel.winner;
        let mut active_delay_ms = sel.delay_ms;
        let mut active_network = sel.network;
        let mut gate_passed = false;

        for attempt in 1..=crate::health_policy::POST_CONNECT_MAX_ATTEMPTS {
            if self.cancel_flag.load(Ordering::SeqCst)
                || self.op_epoch.load(Ordering::SeqCst) != my_epoch
            {
                if mode == TunnelMode::SystemProxy {
                    let _ = disable_system_proxy();
                }
                core_lib.stop_core();
                return Err("Cancelled".to_string());
            }

            let lib_conn = core_lib.clone();
            let mut conn_res = tokio::task::spawn_blocking(move || {
                let r1 = lib_conn.probe_live("https://cp.cloudflare.com/generate_204", 0, 4200);
                if r1.code == 204 {
                    r1
                } else {
                    lib_conn.probe_live("https://www.gstatic.com/generate_204", 0, 4200)
                }
            })
            .await
            .unwrap_or_default();

            if conn_res.code != 204
                && !self.cancel_flag.load(Ordering::SeqCst)
                && self.op_epoch.load(Ordering::SeqCst) == my_epoch
            {
                tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                let lib_conn2 = core_lib.clone();
                conn_res = tokio::task::spawn_blocking(move || {
                    let r1 = lib_conn2.probe_live("https://www.gstatic.com/generate_204", 0, 4200);
                    if r1.code == 204 {
                        r1
                    } else {
                        lib_conn2.probe_live("https://cp.cloudflare.com/generate_204", 0, 4200)
                    }
                })
                .await
                .unwrap_or_default();
            }

            if self.cancel_flag.load(Ordering::SeqCst)
                || self.op_epoch.load(Ordering::SeqCst) != my_epoch
            {
                if mode == TunnelMode::SystemProxy {
                    let _ = disable_system_proxy();
                }
                core_lib.stop_core();
                return Err("Cancelled".to_string());
            }

            let mut tp_res = crate::ffi_core::LiveProbeResult::default();
            if conn_res.code == 204 {
                let probe_tp = |lib: Arc<CoreLibrary>| {
                    for u in [
                        "https://speed.cloudflare.com/__down?bytes=32768",
                        "https://cdn.jsdelivr.net/npm/axios@1.7.0/dist/axios.min.js",
                        "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js",
                    ] {
                        let r = lib.probe_live(u, 32_768, 8000);
                        if r.valid_payload && r.bytes >= crate::health_policy::MIN_PAYLOAD_BYTES {
                            return r;
                        }
                    }
                    crate::ffi_core::LiveProbeResult::default()
                };
                let lib_tp = core_lib.clone();
                tp_res = tokio::task::spawn_blocking(move || probe_tp(lib_tp))
                    .await
                    .unwrap_or_default();
                if !crate::health_policy::is_live_verification_passed(
                    conn_res.code,
                    tp_res.valid_payload,
                    tp_res.bytes,
                    tp_res.elapsed_ms,
                ) && !self.cancel_flag.load(Ordering::SeqCst)
                    && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                {
                    tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                    let lib_tp2 = core_lib.clone();
                    tp_res = tokio::task::spawn_blocking(move || probe_tp(lib_tp2))
                        .await
                        .unwrap_or_default();
                }
            }

            if crate::health_policy::is_live_verification_passed(
                conn_res.code,
                tp_res.valid_payload,
                tp_res.bytes,
                tp_res.elapsed_ms,
            ) {
                crate::smart_engine::record_throughput(
                    &active_network.network_key,
                    &active_winner,
                    tp_res.bytes,
                    tp_res.elapsed_ms,
                    tp_res.elapsed_ms,
                );
                if conn_res.elapsed_ms > 0 {
                    active_delay_ms = conn_res.elapsed_ms;
                }
                gate_passed = true;
                break;
            }

            blacklist_guid(&active_winner.guid);
            if attempt >= crate::health_policy::POST_CONNECT_MAX_ATTEMPTS {
                break;
            }

            let net_now = detect_physical_network();
            let fresh_bind = if mode == TunnelMode::Tun && !net_now.friendly_name.is_empty() {
                Some(net_now.friendly_name.clone())
            } else {
                bind_if.clone()
            };
            let prev_guid = active_winner.guid.clone();
            let mut next_choice =
                crate::smart_engine::pop_hot_backup(Some(&prev_guid), &net_now.network_key);
            if next_choice.is_none() {
                let cached = peek_cached_verified(Some(&prev_guid), 6);
                next_choice =
                    reverify_candidates_for_failover(&cached, &net_now, fresh_bind.as_deref()).await;
            }
            if next_choice.is_none() {
                if let Ok(next_sel) =
                    select_best_server(false, fresh_bind.as_deref(), &self.cancel_flag).await
                {
                    next_choice = Some((next_sel.winner, next_sel.delay_ms));
                }
            }

            let Some((next_p, next_delay)) = next_choice else {
                break;
            };
            let Some(next_cfg) = build_runtime_config_json(
                &next_p,
                mode,
                socks_port,
                http_port,
                net_now.mtu.max(1280),
                fresh_bind.as_deref(),
            ) else {
                blacklist_guid(&next_p.guid);
                continue;
            };
            if core_lib.reload_core(next_cfg).is_err() {
                blacklist_guid(&next_p.guid);
                break;
            }
            active_winner = next_p;
            active_delay_ms = next_delay;
            active_network = net_now;
            tokio::time::sleep(std::time::Duration::from_millis(250)).await;
        }

        if !gate_passed {
            if mode == TunnelMode::SystemProxy {
                let _ = disable_system_proxy();
            }
            core_lib.stop_core();
            set_self_connected(false);
            let msg = "Live tunnel verification failed — no fast reachable route".to_string();
            *self.last_error.lock().unwrap() = Some(msg.clone());
            return Err(msg);
        }

        *self.active_profile.lock().unwrap() = Some(active_winner.clone());
        *self.last_ping_ms.lock().unwrap() = active_delay_ms;
        self.is_running.store(true, Ordering::SeqCst);
        set_self_connected(true);
        set_connect_stage("idle");

        let notify = Arc::new(Notify::new());
        let reset_notify = Arc::new(Notify::new());
        *self.stop_notify.lock().unwrap() = Some(notify.clone());
        *self.watchdog_reset.lock().unwrap() = Some(reset_notify.clone());
        let active_guid_prewarm = active_winner.guid.clone();
        let active_arc = Arc::new(Mutex::new(active_winner));
        *self.watchdog_profile.lock().unwrap() = Some(active_arc.clone());
        let active_clone = self.active_profile.clone();
        let net_prewarm = active_network.clone();
        let bind_prewarm = bind_if.clone();

        spawn_watchdog_and_telemetry(WatchdogContext {
            active_profile: active_arc.clone(),
            mode,
            socks_port,
            http_port,
            mtu: active_network.mtu,
            bind_interface: bind_if,
            net_key: active_network.network_key,
            running_flag: self.is_running.clone(),
            stop_notify: notify,
            reset_notify,
            switch_mutex: self.switch_mutex.clone(),
            last_ping_ms: self.last_ping_ms.clone(),
            last_error: self.last_error.clone(),
            on_failover: Arc::new(move |_new_remark, _new_ping| {
                if let Ok(new_p) = active_arc.lock() {
                    let g = new_p.guid.clone();
                    mutate_state(|s| s.last_winner_guid = g);
                    *active_clone.lock().unwrap() = Some(new_p.clone());
                }
            }),
        });

        if crate::smart_engine::hot_backup_count() < 2 {
            tokio::spawn(async move {
                let _ = crate::smart_engine::prewarm_hot_backup_queue(
                    Some(&active_guid_prewarm),
                    &net_prewarm,
                    bind_prewarm.as_deref(),
                    3,
                )
                .await;
            });
        }

        drop(_opt_guard);
        drop(_stage_guard);
        Ok(self.snapshot().await)
    }

    pub async fn disconnect(&self) -> Result<IpcStatusSnapshot, String> {
        self.op_epoch.fetch_add(1, Ordering::SeqCst);
        self.cancel_flag.store(true, Ordering::SeqCst);
        self.is_optimizing.store(false, Ordering::SeqCst);
        set_connect_stage("idle");
        *self.last_error.lock().unwrap() = None;

        let was_running = self.is_running.swap(false, Ordering::SeqCst);
        let was_remote = self.using_remote_tun.swap(false, Ordering::SeqCst);
        let remote_inflight = self.remote_tun_inflight.load(Ordering::SeqCst);
        if was_remote || remote_inflight {
            set_self_connected(false);
            let _ = remote_disconnect_tun().await;
            return Ok(self.snapshot().await);
        }

        if let Some(n) = self.stop_notify.lock().unwrap().take() {
            n.notify_waiters();
        }
        *self.watchdog_reset.lock().unwrap() = None;
        *self.watchdog_profile.lock().unwrap() = None;

        let cur_active_mode = *self.active_mode.lock().unwrap();
        if cur_active_mode == TunnelMode::SystemProxy
            || with_state(|s| s.proxy_backup.active || s.tunnel_mode == TunnelMode::SystemProxy)
        {
            let _ = disable_system_proxy();
        }

        if let Ok(core_lib) = CoreLibrary::global() {
            let (u, d, running) = core_lib.query_traffic();
            if running || was_running || (u + d) > 0 {
                let socks_port = self.active_socks_port();
                send_leave(u + d, if running { Some(socks_port) } else { None }).await;
            } else {
                set_self_connected(false);
            }
            core_lib.stop_core();
        } else {
            set_self_connected(false);
        }

        *self.active_profile.lock().unwrap() = None;
        Ok(self.snapshot().await)
    }

    pub async fn shutdown_cleanly(&self) {
        let _ = self.disconnect().await;
        remote_shutdown_helper().await;
    }
}

struct OptimizingResetGuard(Arc<AtomicBool>);
impl Drop for OptimizingResetGuard {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

struct ConnectStageResetGuard;
impl Drop for ConnectStageResetGuard {
    fn drop(&mut self) {
        set_connect_stage("idle");
    }
}

pub fn find_assets_dir() -> Option<PathBuf> {
    let mut cands = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            cands.push(dir.join("assets"));
            cands.push(dir.to_path_buf());
            #[cfg(not(windows))]
            {
                cands.push(dir.join("../lib/hotarunet/assets"));
                cands.push(dir.join("../lib/assets"));
            }
        }
    }
    #[cfg(not(windows))]
    {
        cands.push(PathBuf::from("/usr/lib/hotarunet/assets"));
        cands.push(PathBuf::from("/usr/local/lib/hotarunet/assets"));
    }
    cands.push(PathBuf::from("assets"));
    cands.push(PathBuf::from("bin"));
    cands.push(PathBuf::from("../../bin/assets"));
    cands.push(PathBuf::from("../../v2rayNG/AndroidLibXrayLite/assets"));
    cands.push(PathBuf::from("v2rayNG/AndroidLibXrayLite/assets"));
    for c in cands {
        if c.join("geoip.dat").exists() && c.join("geosite.dat").exists() {
            return Some(c);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_non_zero_available_local_port_pair() {
        let (socks, http) = select_available_local_ports();
        assert!(socks >= 10808);
        assert!(http > 0);
        assert_ne!(socks, http);
    }

    #[tokio::test]
    async fn connect_local_resets_cancel_flag_left_by_disconnect() {
        let engine = HotaruEngine::new();
        // disconnect() leaves the flag set; the TUN service calls connect_local
        // directly, so a reconnect must not inherit the cancelled state.
        engine.cancel_flag.store(true, Ordering::SeqCst);
        // Keep the engine busy so connect_local returns before any network work
        // while still exercising the reset at the top of the method.
        engine.is_optimizing.store(true, Ordering::SeqCst);
        let _ = engine.connect_local(TunnelMode::Tun, false).await;
        assert!(!engine.cancel_flag.load(Ordering::SeqCst));
        engine.is_optimizing.store(false, Ordering::SeqCst);
    }
}
