//! HotaruNet Core Engine for Windows.
//! Orchestrates System Proxy & Wintun TUN mode, Smart Auto-Pilot selection,
//! Warm Fast-Reconnect, Live Route Switching, Per-App Direct Bypass,
//! Live Watchdog failover, Anti-Sniff feed updates, and HMAC-signed telemetry.

pub mod aether_manager;
pub mod byedpi_sos;
pub mod config;
pub mod crypto_http;
pub mod ffi_core;
pub mod geo_updater;
pub mod health_policy;
pub mod ipc;
pub mod network;
pub mod proxy_win;
pub mod smart_engine;
pub mod storage;
pub mod telemetry;
pub mod tun_win;
pub mod updater;
pub mod warp_serverless;
pub mod watchdog;

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::{Mutex as AsyncMutex, Notify};

use crate::config::{build_runtime_config_json, sanitize_direct_app_list, ProfileItem};
use crate::ffi_core::CoreLibrary;
use crate::ipc::IpcStatusSnapshot;
use crate::network::detect_physical_network;
use crate::proxy_win::{disable_system_proxy, enable_system_proxy, recover_if_dirty};
use crate::smart_engine::{
    blacklist_guid, current_connect_stage, current_pool_count, current_startup_scan_status,
    peek_cached_verified_for_network, peek_ready_startup_winner, refresh_subscription_silently,
    reverify_candidates_for_failover, select_best_server, set_connect_stage,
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
    // Hold the first ephemeral socket open while binding the second so the OS
    // cannot assign the same port to both SOCKS and HTTP listeners.
    let socks_listener = std::net::TcpListener::bind(("127.0.0.1", 0)).ok();
    let http_listener = std::net::TcpListener::bind(("127.0.0.1", 0)).ok();
    let socks = socks_listener
        .as_ref()
        .and_then(|l| l.local_addr().ok())
        .map(|a| a.port())
        .unwrap_or(DEFAULT_SOCKS_PORT);
    let http = http_listener
        .as_ref()
        .and_then(|l| l.local_addr().ok())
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
    pub protocol_lock: String,
    pub emergency_mode: bool,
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
    remote_status_misses: Arc<AtomicU32>,
    disconnecting: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
    op_epoch: Arc<AtomicU64>,
    watchdog_session: Arc<AtomicU64>,
    watchdog_reset_epoch: Arc<AtomicU64>,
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
                let writable = crate::geo_updater::seed_writable_assets_from(&assets);
                let _ = lib.init_env(&writable);
            } else {
                let _ = lib.init_env(&crate::geo_updater::writable_assets_dir());
            }
        }
        // Linux builds do not support the Windows Wintun TUN service. Migrate any stale
        // persisted `tun` selection back to System Proxy so the app never boots into a
        // mode whose Connect always fails.
        if !cfg!(windows) {
            let saved = with_state(|s| s.tunnel_mode);
            if saved == TunnelMode::Tun {
                mutate_state(|s| s.tunnel_mode = TunnelMode::SystemProxy);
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
            remote_status_misses: Arc::new(AtomicU32::new(0)),
            disconnecting: Arc::new(AtomicBool::new(false)),
            cancel_flag: Arc::new(AtomicBool::new(false)),
            op_epoch: Arc::new(AtomicU64::new(0)),
            watchdog_session: Arc::new(AtomicU64::new(0)),
            watchdog_reset_epoch: Arc::new(AtomicU64::new(0)),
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
            protocol_lock,
            emergency_mode,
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
                smart_engine::normalize_protocol_lock(&s.protocol_lock),
                s.emergency_mode,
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
            protocol_lock,
            emergency_mode,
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

    pub fn set_protocol_lock(&self, lock: &str) -> UiSettingsSnapshot {
        let norm = smart_engine::normalize_protocol_lock(lock);
        mutate_state(|s| s.protocol_lock = norm);
        self.settings()
    }

    pub fn set_emergency_mode(&self, enabled: bool) -> UiSettingsSnapshot {
        mutate_state(|s| {
            s.emergency_mode = enabled;
            if !enabled && s.protocol_lock == smart_engine::PROTOCOL_LOCK_SOS_BYEDPI {
                s.protocol_lock = "auto".to_string();
            }
        });
        if !enabled {
            crate::byedpi_sos::stop_byedpi_sos();
        }
        self.settings()
    }

    pub fn set_language(&self, lang: &str) {
        let clean = match lang {
            "fa" => "fa",
            "ru" => "ru",
            "zh" => "zh",
            _ => "en",
        };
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

    pub fn record_successful_connect(&self) -> u32 {
        mutate_state(|s| {
            s.successful_connect_count = s.successful_connect_count.saturating_add(1);
            s.successful_connect_count
        })
    }

    pub fn mark_security_notice_shown(&self) {
        mutate_state(|s| s.security_notice_shown = true);
    }

    pub fn set_tunnel_mode(&self, mode: TunnelMode) -> Result<(), String> {
        if self.is_running.load(Ordering::Relaxed) || self.is_optimizing.load(Ordering::Relaxed) {
            return Err("Disconnect before switching tunnel mode".to_string());
        }
        if mode == TunnelMode::Tun && !cfg!(windows) {
            return Err(
                "TUN Mode is only available on Windows; use System Proxy or No Proxy mode on Linux."
                    .to_string(),
            );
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
        crate::smart_engine::seed_protocol_health_matrix(
            &crate::smart_engine::load_pool_profiles(),
            false,
        );
        self.refresh_idle_stats().await;
    }

    pub async fn snapshot(&self) -> IpcStatusSnapshot {
        if self.using_remote_tun.load(Ordering::SeqCst) {
            if let Some(mut snap) = remote_status_tun().await {
                self.remote_status_misses.store(0, Ordering::SeqCst);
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
            } else {
                // The helper/service pipe disappeared. Do not stay "CONNECTED" forever:
                // after two consecutive missed status polls, clear the remote session and
                // fall through to the local error snapshot.
                let misses = self.remote_status_misses.fetch_add(1, Ordering::SeqCst) + 1;
                if misses >= 2 {
                    self.using_remote_tun.store(false, Ordering::SeqCst);
                    self.is_running.store(false, Ordering::SeqCst);
                    self.is_optimizing.store(false, Ordering::SeqCst);
                    self.remote_tun_inflight.store(false, Ordering::SeqCst);
                    set_self_connected(false);
                    *self.last_error.lock().unwrap() = Some(
                        "TUN helper connection lost. Click Connect to retry.".to_string(),
                    );
                }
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

        let (scan_percent, scan_running, scan_done, healthy_count) = current_startup_scan_status();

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
            network_summary_en: summary_en,
            network_summary_fa: summary_fa,
            mtu: eff_mtu,
            pool_count: current_pool_count(),
            down_bytes,
            up_bytes,
            connected_users: current_effective_count(),
            connected_users_updated_at_ms: current_online_updated_at_ms(),
            ping_ms: *self.last_ping_ms.lock().unwrap(),
            scan_percent,
            scan_running,
            scan_done,
            healthy_count,
            protocol_health: smart_engine::current_protocol_health_matrix(),
            error_message: err,
            service_protocol: 0,
        }
    }

    pub async fn toggle(&self) -> Result<IpcStatusSnapshot, String> {
        if self.disconnecting.load(Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }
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
        let _sw_guard = OptimizingResetGuard::plain(self.is_switching.clone());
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
            let cached_cands = peek_cached_verified_for_network(
                if prev_guid.is_empty() {
                    None
                } else {
                    Some(prev_guid.as_str())
                },
                &net_now.network_key,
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
            crate::smart_engine::unblacklist_guid(&prev_guid);
            return Err("No alternative verified route available right now".to_string());
        };
        if !self.is_running.load(Ordering::SeqCst) {
            crate::smart_engine::unblacklist_guid(&prev_guid);
            return Err("Tunnel is not active".to_string());
        }

        let core_lib = match CoreLibrary::global() {
            Ok(l) => l,
            Err(e) => {
                crate::smart_engine::unblacklist_guid(&prev_guid);
                return Err(e);
            }
        };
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
                    crate::smart_engine::unblacklist_guid(&prev_guid);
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
                crate::smart_engine::unblacklist_guid(&prev_guid);
                return Err(err);
            }
        }
        if !self.is_running.load(Ordering::SeqCst) {
            // Disconnect won the race while selecting; never reload a leaked core after stop.
            crate::smart_engine::unblacklist_guid(&prev_guid);
            let _ = core_lib.stop_core();
            return Err("Tunnel is not active".to_string());
        }
        // Manual Switch Route is not a failure of the previous node; restore it for later use.
        crate::smart_engine::unblacklist_guid(&prev_guid);
        if !next_p.is_aether_masque() {
            crate::aether_manager::stop_aether();
        }

        let next_guid = next_p.guid.clone();
        mutate_state(|s| s.last_winner_guid = next_guid.clone());
        *self.active_profile.lock().unwrap() = Some(next_p.clone());
        *self.last_ping_ms.lock().unwrap() = next_delay;
        if let Some(wd_prof) = self.watchdog_profile.lock().unwrap().as_ref() {
            *wd_prof.lock().unwrap() = next_p;
        }
        // Bump the reset generation *and* notify: the generation is checked after probes,
        // so a reset arriving while the watchdog is blocked in a probe is never lost.
        self.watchdog_reset_epoch.fetch_add(1, Ordering::SeqCst);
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
        if self.disconnecting.load(Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }
        if mode == TunnelMode::Tun && !cfg!(windows) {
            return Err(
                "TUN Mode is only available on Windows; use System Proxy or No Proxy mode on Linux."
                    .to_string(),
            );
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
            let _guard = OptimizingResetGuard::with_epoch(
                self.is_optimizing.clone(),
                self.op_epoch.clone(),
                my_epoch,
            );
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
            // If the GUI startup scan already verified a winner on this network, hand its GUID
            // to the service so TUN does not repeat a full 60-75s scan in another process.
            let net_now = detect_physical_network();
            let startup_ready = peek_ready_startup_winner(&net_now.network_key);
            let preferred_guid = startup_ready.as_ref().map(|s| s.winner.guid.clone());
            let preferred_delay_ms = startup_ready.as_ref().map(|s| s.delay_ms);
            // Release any local helper processes spawned during GUI startup scan so the
            // elevated TUN service owns the sole Aether/ByeDPI instance on port 10891.
            crate::aether_manager::stop_aether();
            crate::byedpi_sos::stop_byedpi_sos();
            let res = remote_connect_tun(
                force_rescan,
                direct_apps_enabled,
                direct_apps,
                split_mode,
                preferred_guid,
                preferred_delay_ms,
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
                    self.remote_status_misses.store(0, Ordering::SeqCst);
                    self.using_remote_tun.store(true, Ordering::SeqCst);
                    self.is_running.store(snap.is_running, Ordering::SeqCst);
                    set_self_connected(snap.is_running);
                    set_connect_stage("idle");
                    Ok(snap)
                }
                Err(e) => {
                    // The pipe client may time out while the elevated service is still
                    // scanning/starting TUN. Ask it to cancel/disconnect in the background
                    // so it never leaves an untracked TUN running after the UI shows an error.
                    tokio::spawn(async move {
                        let _ = remote_disconnect_tun().await;
                    });
                    if !self.cancel_flag.load(Ordering::SeqCst)
                        && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                    {
                        *self.last_error.lock().unwrap() = Some(e.clone());
                    }
                    Err(e)
                }
            };
        }

        self.connect_local_with_epoch(mode, force_rescan, my_epoch, None).await
    }

    pub async fn connect_local(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
    ) -> Result<IpcStatusSnapshot, String> {
        let my_epoch = self.op_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        self.connect_local_with_epoch(mode, force_rescan, my_epoch, None).await
    }

    /// Used by the elevated TUN service: if the desktop app's verified Startup Scan winner
    /// is supplied, use it directly instead of repeating the full selection scan.
    pub async fn connect_local_with_preferred(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
        preferred_guid: Option<String>,
        preferred_delay_ms: Option<i64>,
    ) -> Result<IpcStatusSnapshot, String> {
        let my_epoch = self.op_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        let preferred = preferred_guid.map(|g| (g, preferred_delay_ms.unwrap_or(0).max(0)));
        self.connect_local_with_epoch(mode, force_rescan, my_epoch, preferred).await
    }

    async fn connect_local_with_epoch(
        &self,
        mode: TunnelMode,
        force_rescan: bool,
        my_epoch: u64,
        preferred: Option<(String, i64)>,
    ) -> Result<IpcStatusSnapshot, String> {
        if self.is_running.load(Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }
        if self.disconnecting.load(Ordering::SeqCst) {
            return Err("Disconnect in progress".to_string());
        }
        if mode == TunnelMode::Tun && !cfg!(windows) {
            return Err(
                "TUN Mode is only available on Windows; use System Proxy or No Proxy mode on Linux."
                    .to_string(),
            );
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
        let _opt_guard = OptimizingResetGuard::with_epoch(
            self.is_optimizing.clone(),
            self.op_epoch.clone(),
            my_epoch,
        );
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
            let writable = crate::geo_updater::seed_writable_assets_from(&assets);
            let _ = core_lib.init_env(&writable);
        } else {
            let _ = core_lib.init_env(&crate::geo_updater::writable_assets_dir());
        }

        let net_info = detect_physical_network();
        let bind_if = if mode == TunnelMode::Tun && !net_info.friendly_name.is_empty() {
            Some(net_info.friendly_name.clone())
        } else {
            None
        };

        // Reuse a fresh, fully verified Startup Scan winner even on a user Connect tap —
        // EXCEPT in Gaming Mode, which must always run its dedicated low-latency shortlist
        // and 10s stability check rather than reusing a throughput-ranked startup winner.
        let is_gaming_mode = with_state(|s| s.gaming_mode);
        let mut cached_startup = if is_gaming_mode {
            None
        } else {
            peek_ready_startup_winner(&net_info.network_key)
        };
        if !is_gaming_mode && cached_startup.is_none() {
            // TUN service: GUI passed the verified startup-scan winner over IPC.
            let protocol_lock = with_state(|s| {
                crate::smart_engine::normalize_protocol_lock(&s.protocol_lock)
            });
            if let Some((guid, delay_ms)) = preferred {
                if guid == "hotaru_aether_masque"
                    && (protocol_lock == "auto" || protocol_lock == "warp_masque")
                {
                    let nk = net_info.network_key.clone();
                    if let Ok(Ok(aether_port)) = tokio::task::spawn_blocking(move || {
                        crate::aether_manager::start_aether_for_network(None, &nk, None, 12_000)
                    })
                    .await
                    {
                        cached_startup = Some(crate::smart_engine::SelectionResult {
                            winner: crate::config::create_aether_masque_profile(aether_port),
                            delay_ms,
                            speed_bps: 0,
                            network: net_info.clone(),
                            pool_count: crate::smart_engine::current_pool_count(),
                            warm_hit: true,
                        });
                    }
                } else if let Some(profile) = crate::smart_engine::load_pool_profiles()
                    .into_iter()
                    .find(|p| {
                        p.guid == guid
                            && (protocol_lock == "auto"
                                || crate::smart_engine::classify_protocol_family(p)
                                    == protocol_lock.as_str())
                    })
                {
                    cached_startup = Some(crate::smart_engine::SelectionResult {
                        winner: profile,
                        delay_ms,
                        speed_bps: 0,
                        network: net_info.clone(),
                        pool_count: crate::smart_engine::current_pool_count(),
                        warm_hit: true,
                    });
                }
            }
        }
        let mut sel = if let Some(ready) = cached_startup {
            ready
        } else {
            match select_best_server(force_rescan, bind_if.as_deref(), &self.cancel_flag).await {
                Ok(s) => s,
                Err(e) => {
                    if !self.cancel_flag.load(Ordering::SeqCst)
                        && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                    {
                        *self.last_error.lock().unwrap() = Some(e.clone());
                    }
                    return Err(e);
                }
            }
        };

        // Guard against stale Startup Scan winners whose local helper process (aether.exe /
        // ciadpi.exe) was stopped on a previous Disconnect: ensure it is alive on its live port
        // before starting Xray, or fall back cleanly to a fresh selection.
        if sel.winner.is_aether_masque() {
            let live_port = if let Some(p) = crate::aether_manager::active_aether_port() {
                Some(p)
            } else {
                let nk = sel.network.network_key.clone();
                tokio::task::spawn_blocking(move || {
                    crate::aether_manager::start_aether_for_network(None, &nk, None, 12_000)
                })
                .await
                .ok()
                .and_then(|r| r.ok())
            };
            if let Some(p) = live_port {
                sel.winner = crate::config::create_aether_masque_profile(p);
            } else {
                match select_best_server(force_rescan, bind_if.as_deref(), &self.cancel_flag).await {
                    Ok(s) => sel = s,
                    Err(e) => {
                        if !self.cancel_flag.load(Ordering::SeqCst)
                            && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                        {
                            *self.last_error.lock().unwrap() = Some(e.clone());
                        }
                        return Err(e);
                    }
                }
            }
        } else if sel.winner.is_byedpi_sos() {
            let live_port = if let Some(p) = crate::byedpi_sos::active_byedpi_port() {
                Some(p)
            } else {
                tokio::task::spawn_blocking(|| crate::byedpi_sos::start_byedpi_sos(None))
                    .await
                    .ok()
                    .and_then(|r| r.ok())
            };
            if let Some(p) = live_port {
                sel.winner = crate::config::create_byedpi_sos_profile(p);
            } else {
                match select_best_server(force_rescan, bind_if.as_deref(), &self.cancel_flag).await {
                    Ok(s) => sel = s,
                    Err(e) => {
                        if !self.cancel_flag.load(Ordering::SeqCst)
                            && self.op_epoch.load(Ordering::SeqCst) == my_epoch
                        {
                            *self.last_error.lock().unwrap() = Some(e.clone());
                        }
                        return Err(e);
                    }
                }
            }
        }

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
        // Re-check after the stage-4 transition sleep so a Disconnect tap during this
        // window cannot publish a connected state with an already-stopped core.
        if self.cancel_flag.load(Ordering::SeqCst)
            || self.op_epoch.load(Ordering::SeqCst) != my_epoch
            || self.disconnecting.load(Ordering::SeqCst)
        {
            if mode == TunnelMode::SystemProxy {
                let _ = disable_system_proxy();
            }
            core_lib.stop_core();
            return Err("Cancelled".to_string());
        }

        let active_winner = sel.winner;
        let active_delay_ms = sel.delay_ms;
        let active_network = sel.network;

        *self.active_profile.lock().unwrap() = Some(active_winner.clone());
        mutate_state(|s| {
            s.last_winner_guid = active_winner.guid.clone();
        });
        *self.last_ping_ms.lock().unwrap() = active_delay_ms;
        self.is_running.store(true, Ordering::SeqCst);
        set_self_connected(true);
        set_connect_stage("idle");

        let notify = Arc::new(Notify::new());
        let reset_notify = Arc::new(Notify::new());
        *self.stop_notify.lock().unwrap() = Some(notify.clone());
        *self.watchdog_reset.lock().unwrap() = Some(reset_notify.clone());
        let watchdog_session_id = self.watchdog_session.fetch_add(1, Ordering::SeqCst) + 1;
        let watchdog_session_counter = self.watchdog_session.clone();
        let watchdog_reset_epoch = self.watchdog_reset_epoch.clone();
        self.remote_status_misses.store(0, Ordering::SeqCst);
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
            session_id: watchdog_session_id,
            session_counter: watchdog_session_counter,
            reset_epoch: watchdog_reset_epoch,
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
        if self.disconnecting.swap(true, Ordering::SeqCst) {
            return Ok(self.snapshot().await);
        }
        let _disconnect_guard = DisconnectResetGuard(self.disconnecting.clone());
        let my_epoch = self.op_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        self.cancel_flag.store(true, Ordering::SeqCst);
        self.is_optimizing.store(false, Ordering::SeqCst);
        set_connect_stage("idle");
        *self.last_error.lock().unwrap() = None;

        // Retire the current watchdog/telemetry session immediately. Even if a notify is
        // missed while a task is blocked in a probe, it observes this changed counter and exits.
        self.watchdog_session.fetch_add(1, Ordering::SeqCst);

        let was_running = self.is_running.swap(false, Ordering::SeqCst);
        let was_remote = self.using_remote_tun.swap(false, Ordering::SeqCst);
        let remote_inflight = self.remote_tun_inflight.load(Ordering::SeqCst);
        if was_remote || remote_inflight {
            self.remote_status_misses.store(0, Ordering::SeqCst);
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
                // A newer Connect may have started while send_leave was awaiting; it now
                // owns the core/profile, so this stale disconnect must not stop it.
                if self.op_epoch.load(Ordering::SeqCst) != my_epoch {
                    return Ok(self.snapshot().await);
                }
            } else {
                set_self_connected(false);
            }
            core_lib.stop_core();
        } else {
            set_self_connected(false);
        }

        if self.op_epoch.load(Ordering::SeqCst) == my_epoch {
            *self.active_profile.lock().unwrap() = None;
        }
        crate::aether_manager::stop_aether();
        crate::byedpi_sos::stop_byedpi_sos();
        Ok(self.snapshot().await)
    }

    pub async fn shutdown_cleanly(&self) {
        let _ = self.disconnect().await;
        remote_shutdown_helper().await;
    }
}

struct DisconnectResetGuard(Arc<AtomicBool>);
impl Drop for DisconnectResetGuard {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

struct OptimizingResetGuard {
    flag: Arc<AtomicBool>,
    epoch: Option<(Arc<AtomicU64>, u64)>,
}
impl OptimizingResetGuard {
    fn plain(flag: Arc<AtomicBool>) -> Self {
        Self { flag, epoch: None }
    }
    fn with_epoch(flag: Arc<AtomicBool>, epoch_counter: Arc<AtomicU64>, my_epoch: u64) -> Self {
        Self {
            flag,
            epoch: Some((epoch_counter, my_epoch)),
        }
    }
}
impl Drop for OptimizingResetGuard {
    fn drop(&mut self) {
        // An older connect/failover may finish after a newer operation has started. Only
        // clear the flag when this guard still owns the current operation epoch.
        if let Some((counter, my_epoch)) = &self.epoch {
            if counter.load(Ordering::SeqCst) != *my_epoch {
                return;
            }
        }
        self.flag.store(false, Ordering::SeqCst);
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
