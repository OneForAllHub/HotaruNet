#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State, WindowEvent};

use hotaru_core::ipc::IpcStatusSnapshot;
use hotaru_core::smart_engine::ProtocolHealthEntry;
use hotaru_core::storage::{SplitTunnelMode, TunnelMode};
use hotaru_core::updater::{check_for_update_silently, UpdateCheckResult};
use hotaru_core::{HotaruEngine, UiSettingsSnapshot, DEFAULT_SOCKS_PORT};

struct TrayHandles {
    show: MenuItem<tauri::Wry>,
    toggle: MenuItem<tauri::Wry>,
    switch_route: MenuItem<tauri::Wry>,
    proxy: MenuItem<tauri::Wry>,
    no_proxy: MenuItem<tauri::Wry>,
    tun: MenuItem<tauri::Wry>,
    direct_apps: MenuItem<tauri::Wry>,
    autostart: MenuItem<tauri::Wry>,
    quit: MenuItem<tauri::Wry>,
}

struct AppState {
    engine: Arc<HotaruEngine>,
    tray: Arc<std::sync::Mutex<Option<Arc<TrayHandles>>>>,
}

#[derive(Debug, Clone, serde::Serialize)]
struct WindowsAppEntry {
    display_name: String,
    exe_name: String,
    path: String,
    is_domestic: bool,
}

#[derive(serde::Serialize)]
struct ExtendedSettingsView {
    #[serde(flatten)]
    base: UiSettingsSnapshot,
    autostart: bool,
    platform: String,
}

fn build_extended_settings(engine: &HotaruEngine) -> ExtendedSettingsView {
    ExtendedSettingsView {
        base: engine.settings(),
        autostart: is_autostart_enabled(),
        platform: if cfg!(windows) {
            "windows".to_string()
        } else {
            "linux".to_string()
        },
    }
}

fn sync_tray_labels(
    tray: &Arc<std::sync::Mutex<Option<Arc<TrayHandles>>>>,
    lang: &str,
    mode: TunnelMode,
    direct_apps_count: usize,
    autostart: bool,
    is_running: bool,
    is_optimizing: bool,
) {
    // Clone the handle out and release the mutex immediately: Tauri menu item setters
    // dispatch to the main thread and block until it runs. Holding this lock across
    // those calls can deadlock against a main-thread tray menu handler.
    let handles = match tray.lock() {
        Ok(guard) => guard.as_ref().cloned(),
        Err(_) => None,
    };
    let Some(h) = handles else {
        return;
    };
    let is_fa = lang == "fa";
    let (
        show_lbl,
        toggle_lbl,
        switch_lbl,
        proxy_lbl,
        no_proxy_lbl,
        tun_lbl,
        direct_apps_lbl,
        autostart_lbl,
        quit_lbl,
    ) = if is_fa {
        let tog = if is_running {
            "قطع اتصال"
        } else if is_optimizing {
            "لغو اسکن..."
        } else {
            "اتصال هوشمند"
        };
        let d_lbl = if direct_apps_count > 0 {
            format!("✓ تونل انتخابی ({direct_apps_count})")
        } else {
            "  تونل انتخابی...".to_string()
        };
        (
            "نمایش HotaruNet",
            tog,
            "🔄 تعویض سریع مسیر",
            if mode == TunnelMode::SystemProxy {
                "● حالت: پروکسی سیستم"
            } else {
                "  حالت: پروکسی سیستم"
            },
            if mode == TunnelMode::NoProxy {
                "● حالت: بدون پروکسی (پورت محلی)"
            } else {
                "  حالت: بدون پروکسی (پورت محلی)"
            },
            if mode == TunnelMode::Tun {
                "● حالت: TUN (کل سیستم)"
            } else {
                "  حالت: TUN (کل سیستم)"
            },
            d_lbl,
            if autostart {
                if cfg!(windows) {
                    "✓ اجرا همراه با ویندوز"
                } else {
                    "✓ اجرا همراه با سیستم"
                }
            } else if cfg!(windows) {
                "  اجرا همراه با ویندوز"
            } else {
                "  اجرا همراه با سیستم"
            },
            "خروج کامل",
        )
    } else {
        let tog = if is_running {
            "Disconnect"
        } else if is_optimizing {
            "Cancel Optimization"
        } else {
            "Connect"
        };
        let d_lbl = if direct_apps_count > 0 {
            format!("✓ Split Tunnel ({direct_apps_count})")
        } else {
            "  Split Tunneling...".to_string()
        };
        (
            "Show HotaruNet",
            tog,
            "🔄 Switch Route",
            if mode == TunnelMode::SystemProxy {
                "● Mode: System Proxy"
            } else {
                "  Mode: System Proxy"
            },
            if mode == TunnelMode::NoProxy {
                "● Mode: No Proxy (Local Ports)"
            } else {
                "  Mode: No Proxy (Local Ports)"
            },
            if mode == TunnelMode::Tun {
                "● Mode: TUN (Full System)"
            } else {
                "  Mode: TUN (Full System)"
            },
            d_lbl,
            if autostart {
                if cfg!(windows) {
                    "✓ Start with Windows"
                } else {
                    "✓ Start with system"
                }
            } else if cfg!(windows) {
                "  Start with Windows"
            } else {
                "  Start with system"
            },
            "Quit HotaruNet",
        )
    };
    let _ = h.show.set_text(show_lbl);
    let _ = h.toggle.set_text(toggle_lbl);
    let _ = h.switch_route.set_text(switch_lbl);
    let _ = h.switch_route.set_enabled(is_running);
    let _ = h.proxy.set_text(proxy_lbl);
    let _ = h.no_proxy.set_text(no_proxy_lbl);
    if cfg!(windows) {
        let _ = h.tun.set_text(tun_lbl);
        let _ = h.tun.set_enabled(true);
    } else {
        let _ = h.tun.set_text(if is_fa {
            "  حالت: TUN (فقط ویندوز)"
        } else {
            "  Mode: TUN (Windows only)"
        });
        let _ = h.tun.set_enabled(false);
    }
    let _ = h.direct_apps.set_text(direct_apps_lbl);
    let _ = h.autostart.set_text(autostart_lbl);
    let _ = h.quit.set_text(quit_lbl);
}

fn active_direct_count(sets: &UiSettingsSnapshot) -> usize {
    if sets.split_tunnel_mode != SplitTunnelMode::Off && !sets.direct_apps.is_empty() {
        sets.direct_apps.len()
    } else {
        0
    }
}

/// Sanitized status snapshot sent to WebView JS:
/// omits raw remote proxy server IPs, remarks, ports, credentials, and server locations.
#[derive(serde::Serialize)]
struct UiStatusView {
    state: String,
    mode: TunnelMode,
    is_running: bool,
    is_optimizing: bool,
    connect_stage: String,
    listen_ip: String,
    socks_port: u16,
    http_port: u16,
    ping_ms: i64,
    network_summary_en: String,
    network_summary_fa: String,
    mtu: u16,
    pool_count: usize,
    down_bytes: u64,
    up_bytes: u64,
    connected_users: u64,
    connected_users_updated_at_ms: u64,
    active_method: String,
    scan_percent: u8,
    scan_running: bool,
    scan_done: bool,
    healthy_count: usize,
    protocol_health: Vec<ProtocolHealthEntry>,
    error_message: Option<String>,
}

impl From<IpcStatusSnapshot> for UiStatusView {
    fn from(s: IpcStatusSnapshot) -> Self {
        Self {
            state: s.state,
            mode: s.mode,
            is_running: s.is_running,
            is_optimizing: s.is_optimizing,
            connect_stage: s.connect_stage,
            listen_ip: if s.listen_ip.is_empty() {
                "127.0.0.1".to_string()
            } else {
                s.listen_ip
            },
            socks_port: if s.socks_port == 0 {
                DEFAULT_SOCKS_PORT
            } else {
                s.socks_port
            },
            http_port: if s.http_port == 0 {
                hotaru_core::DEFAULT_HTTP_PORT
            } else {
                s.http_port
            },
            ping_ms: s.ping_ms,
            network_summary_en: s.network_summary_en,
            network_summary_fa: s.network_summary_fa,
            mtu: s.mtu,
            pool_count: s.pool_count,
            down_bytes: s.down_bytes,
            up_bytes: s.up_bytes,
            connected_users: s.connected_users,
            connected_users_updated_at_ms: s.connected_users_updated_at_ms,
            active_method: s.active_method,
            scan_percent: s.scan_percent,
            scan_running: s.scan_running,
            scan_done: s.scan_done,
            healthy_count: s.healthy_count,
            protocol_health: s.protocol_health,
            error_message: s.error_message,
        }
    }
}

#[tauri::command]
fn get_settings(state: State<'_, AppState>) -> ExtendedSettingsView {
    build_extended_settings(&state.engine)
}

#[tauri::command]
async fn get_status(state: State<'_, AppState>) -> Result<UiStatusView, String> {
    let snap = state.engine.snapshot().await;
    let sets = state.engine.settings();
    sync_tray_labels(
        &state.tray,
        &sets.language,
        snap.mode,
        active_direct_count(&sets),
        is_autostart_enabled(),
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(snap.into())
}

#[tauri::command]
async fn toggle_connection(state: State<'_, AppState>) -> Result<UiStatusView, String> {
    let snap = state.engine.toggle().await?;
    let sets = state.engine.settings();
    sync_tray_labels(
        &state.tray,
        &sets.language,
        snap.mode,
        active_direct_count(&sets),
        is_autostart_enabled(),
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(snap.into())
}

#[tauri::command]
async fn switch_route(state: State<'_, AppState>) -> Result<UiStatusView, String> {
    let snap = state.engine.switch_route().await?;
    let sets = state.engine.settings();
    sync_tray_labels(
        &state.tray,
        &sets.language,
        snap.mode,
        active_direct_count(&sets),
        is_autostart_enabled(),
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(snap.into())
}

#[tauri::command]
async fn set_language(state: State<'_, AppState>, lang: String) -> Result<ExtendedSettingsView, String> {
    state.engine.set_language(&lang);
    let view = build_extended_settings(&state.engine);
    let snap = state.engine.snapshot().await;
    sync_tray_labels(
        &state.tray,
        &view.base.language,
        snap.mode,
        active_direct_count(&view.base),
        view.autostart,
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(view)
}

#[tauri::command]
fn set_tunnel_mode(
    state: State<'_, AppState>,
    mode: TunnelMode,
) -> Result<ExtendedSettingsView, String> {
    state.engine.set_tunnel_mode(mode)?;
    let view = build_extended_settings(&state.engine);
    sync_tray_labels(
        &state.tray,
        &view.base.language,
        view.base.tunnel_mode,
        active_direct_count(&view.base),
        view.autostart,
        false,
        false,
    );
    Ok(view)
}

#[tauri::command]
fn set_gaming_mode(state: State<'_, AppState>, enabled: bool) -> ExtendedSettingsView {
    let _ = state.engine.set_gaming_mode(enabled);
    build_extended_settings(&state.engine)
}

#[tauri::command]
fn set_protocol_lock(state: State<'_, AppState>, protocol: String) -> ExtendedSettingsView {
    let _ = state.engine.set_protocol_lock(&protocol);
    build_extended_settings(&state.engine)
}

#[tauri::command]
fn set_emergency_mode(state: State<'_, AppState>, enabled: bool) -> ExtendedSettingsView {
    let _ = state.engine.set_emergency_mode(enabled);
    build_extended_settings(&state.engine)
}

#[tauri::command]
async fn set_direct_apps(
    state: State<'_, AppState>,
    enabled: bool,
    apps: Vec<String>,
) -> Result<ExtendedSettingsView, String> {
    let _ = state.engine.set_direct_apps(enabled, apps).await?;
    let view = build_extended_settings(&state.engine);
    let snap = state.engine.snapshot().await;
    sync_tray_labels(
        &state.tray,
        &view.base.language,
        snap.mode,
        active_direct_count(&view.base),
        view.autostart,
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(view)
}

#[tauri::command]
async fn set_split_tunnel(
    state: State<'_, AppState>,
    mode: SplitTunnelMode,
    apps: Vec<String>,
) -> Result<ExtendedSettingsView, String> {
    let _ = state.engine.set_split_tunnel(mode, apps).await?;
    let view = build_extended_settings(&state.engine);
    let snap = state.engine.snapshot().await;
    sync_tray_labels(
        &state.tray,
        &view.base.language,
        snap.mode,
        active_direct_count(&view.base),
        view.autostart,
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(view)
}

#[tauri::command]
async fn list_windows_apps() -> Vec<WindowsAppEntry> {
    tokio::task::spawn_blocking(discover_windows_apps)
        .await
        .unwrap_or_default()
}

#[tauri::command]
async fn pick_windows_exe() -> Option<WindowsAppEntry> {
    tokio::task::spawn_blocking(browse_for_exe_dialog)
        .await
        .ok()
        .flatten()
}

#[tauri::command]
async fn set_autostart(
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<ExtendedSettingsView, String> {
    set_autostart_enabled(enabled)?;
    let view = build_extended_settings(&state.engine);
    let snap = state.engine.snapshot().await;
    sync_tray_labels(
        &state.tray,
        &view.base.language,
        snap.mode,
        active_direct_count(&view.base),
        view.autostart,
        snap.is_running,
        snap.is_optimizing,
    );
    Ok(view)
}

#[tauri::command]
fn mark_first_connect_shown(state: State<'_, AppState>) {
    state.engine.mark_first_connect_shown();
}

#[tauri::command]
fn record_successful_connect(state: State<'_, AppState>) -> u32 {
    state.engine.record_successful_connect()
}

#[tauri::command]
fn mark_security_notice_shown(state: State<'_, AppState>) {
    state.engine.mark_security_notice_shown();
}

#[tauri::command]
async fn check_update(state: State<'_, AppState>) -> Result<UpdateCheckResult, String> {
    let port = if state.engine.is_active_sync() {
        Some(state.engine.active_socks_port())
    } else {
        None
    };
    Ok(check_for_update_silently(port).await)
}

fn is_permitted_external_url(url: &str) -> bool {
    if url.is_empty()
        || url.chars().any(|c| c.is_whitespace() || c.is_control())
        || url.contains('@')
        || url.contains("..")
        || url.contains('\\')
    {
        return false;
    }
    url == "https://github.com/OneForAllHub/HotaruNet"
        || url.starts_with("https://github.com/OneForAllHub/HotaruNet/")
        || url == "https://oneforallhub.github.io/HotaruNet"
        || url.starts_with("https://oneforallhub.github.io/HotaruNet/")
        || url == "https://t.me/OneForAllHub"
        || url.starts_with("https://t.me/OneForAllHub/")
        || url == "https://t.me/OneForAllHubBot"
        || url.starts_with("https://t.me/OneForAllHubBot/")
}

fn resolve_preferred_external_url(url: &str, tg_scheme_registered: bool) -> String {
    if tg_scheme_registered {
        let trimmed = url.trim_end_matches('/');
        if trimmed == "https://t.me/OneForAllHubBot" {
            return "tg://resolve?domain=OneForAllHubBot".to_string();
        }
        if trimmed == "https://t.me/OneForAllHub" {
            return "tg://resolve?domain=OneForAllHub".to_string();
        }
    }
    url.to_string()
}

#[tauri::command]
async fn refresh_feed() -> Result<usize, String> {
    Ok(hotaru_core::smart_engine::refresh_subscription_silently(true).await)
}

#[tauri::command]
async fn start_startup_scan(force: Option<bool>) -> Result<(), String> {
    let f = force.unwrap_or(false);
    tokio::spawn(async move {
        let _ = hotaru_core::smart_engine::run_startup_network_scan(f, None).await;
    });
    Ok(())
}

#[tauri::command]
async fn deep_scan_protocols() -> Result<Vec<ProtocolHealthEntry>, String> {
    Ok(hotaru_core::smart_engine::run_zero_skip_protocol_scan(None, true).await)
}

#[tauri::command]
fn open_external_url(url: String) -> Result<(), String> {
    if !is_permitted_external_url(&url) {
        return Err("URL not permitted".to_string());
    }
    let preferred = resolve_preferred_external_url(&url, is_telegram_url_scheme_registered());
    if !open_url_in_browser(&preferred) && preferred != url {
        let _ = open_url_in_browser(&url);
    }
    Ok(())
}

#[cfg(windows)]
fn is_autostart_enabled() -> bool {
    use std::ptr;

    type Hkey = isize;
    const HKEY_CURRENT_USER: Hkey = -2147483647i32 as isize;
    const KEY_READ: u32 = 0x20019;
    const ERROR_SUCCESS: i32 = 0;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hKey: Hkey,
            lpSubKey: *const u16,
            ulOptions: u32,
            samDesired: u32,
            phkResult: *mut Hkey,
        ) -> i32;
        fn RegQueryValueExW(
            hKey: Hkey,
            lpValueName: *const u16,
            lpReserved: *mut u32,
            lpType: *mut u32,
            lpData: *mut u8,
            lpcbData: *mut u32,
        ) -> i32;
        fn RegCloseKey(hKey: Hkey) -> i32;
    }

    let subkey: Vec<u16> = "Software\\Microsoft\\Windows\\CurrentVersion\\Run\0"
        .encode_utf16()
        .collect();
    let val_name: Vec<u16> = "HotaruNet\0".encode_utf16().collect();
    let mut hkey: Hkey = 0;
    let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_READ, &mut hkey) };
    if st != ERROR_SUCCESS {
        return false;
    }
    let mut data_len: u32 = 0;
    let q = unsafe {
        RegQueryValueExW(
            hkey,
            val_name.as_ptr(),
            ptr::null_mut(),
            ptr::null_mut(),
            ptr::null_mut(),
            &mut data_len,
        )
    };
    unsafe {
        RegCloseKey(hkey);
    }
    q == ERROR_SUCCESS && data_len > 2
}

#[cfg(not(windows))]
fn linux_autostart_file() -> Option<std::path::PathBuf> {
    let base = std::env::var_os("XDG_CONFIG_HOME")
        .filter(|v| !v.is_empty())
        .map(std::path::PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME")
                .filter(|v| !v.is_empty())
                .map(|h| std::path::PathBuf::from(h).join(".config"))
        })?;
    Some(base.join("autostart").join("hotarunet.desktop"))
}

#[cfg(not(windows))]
fn is_autostart_enabled() -> bool {
    let Some(path) = linux_autostart_file() else {
        return false;
    };
    std::fs::read_to_string(path)
        .map(|text| !text.contains("Hidden=true") && text.contains("Exec="))
        .unwrap_or(false)
}

#[cfg(windows)]
fn set_autostart_enabled(enable: bool) -> Result<(), String> {
    type Hkey = isize;
    const HKEY_CURRENT_USER: Hkey = -2147483647i32 as isize;
    const KEY_SET_VALUE: u32 = 0x0002;
    const REG_SZ: u32 = 1;
    const ERROR_SUCCESS: i32 = 0;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hKey: Hkey,
            lpSubKey: *const u16,
            ulOptions: u32,
            samDesired: u32,
            phkResult: *mut Hkey,
        ) -> i32;
        fn RegSetValueExW(
            hKey: Hkey,
            lpValueName: *const u16,
            Reserved: u32,
            dwType: u32,
            lpData: *const u8,
            cbData: u32,
        ) -> i32;
        fn RegDeleteValueW(hKey: Hkey, lpValueName: *const u16) -> i32;
        fn RegCloseKey(hKey: Hkey) -> i32;
    }

    let subkey: Vec<u16> = "Software\\Microsoft\\Windows\\CurrentVersion\\Run\0"
        .encode_utf16()
        .collect();
    let val_name: Vec<u16> = "HotaruNet\0".encode_utf16().collect();
    let mut hkey: Hkey = 0;
    let st =
        unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_SET_VALUE, &mut hkey) };
    if st != ERROR_SUCCESS {
        return Err(format!("Cannot open Run registry key (code={st})"));
    }

    let res = if enable {
        let exe = std::env::current_exe().map_err(|e| e.to_string())?;
        let cmd = format!("\"{}\" --minimized", exe.to_string_lossy());
        let cmd_w: Vec<u16> = cmd.encode_utf16().chain(std::iter::once(0)).collect();
        let rc = unsafe {
            RegSetValueExW(
                hkey,
                val_name.as_ptr(),
                0,
                REG_SZ,
                cmd_w.as_ptr().cast::<u8>(),
                (cmd_w.len() * 2) as u32,
            )
        };
        if rc == ERROR_SUCCESS {
            Ok(())
        } else {
            Err(format!("Failed writing Run registry value (code={rc})"))
        }
    } else {
        let _ = unsafe { RegDeleteValueW(hkey, val_name.as_ptr()) };
        Ok(())
    };
    unsafe {
        RegCloseKey(hkey);
    }
    res
}

#[cfg(not(windows))]
fn escape_desktop_exec_arg(arg: &str) -> String {
    let mut out = String::with_capacity(arg.len() + 8);
    for ch in arg.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '$' => out.push_str("\\$"),
            '`' => out.push_str("\\`"),
            '%' => out.push_str("%%"),
            _ => out.push(ch),
        }
    }
    out
}

#[cfg(not(windows))]
fn set_autostart_enabled(enable: bool) -> Result<(), String> {
    let Some(path) = linux_autostart_file() else {
        return Err("HOME and XDG_CONFIG_HOME are unset; cannot configure autostart".to_string());
    };
    if !enable {
        return match std::fs::remove_file(&path) {
            Ok(_) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(format!("Failed to remove autostart entry: {e}")),
        };
    }
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)
            .map_err(|e| format!("Failed to create autostart directory: {e}"))?;
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let exe_s = escape_desktop_exec_arg(&exe.to_string_lossy());
    let content = format!(
        "[Desktop Entry]\nType=Application\nName=HotaruNet\nComment=HotaruNet VPN Client\nExec=\"{exe_s}\" --minimized\nTerminal=false\nX-GNOME-Autostart-enabled=true\n"
    );
    std::fs::write(&path, content)
        .map_err(|e| format!("Failed to write autostart entry: {e}"))
}

#[cfg(windows)]
fn is_telegram_url_scheme_registered() -> bool {
    type Hkey = isize;
    const HKEY_CLASSES_ROOT: Hkey = -2147483648i32 as isize;
    const HKEY_CURRENT_USER: Hkey = -2147483647i32 as isize;
    const KEY_READ: u32 = 0x20019;
    const ERROR_SUCCESS: i32 = 0;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hKey: Hkey,
            lpSubKey: *const u16,
            ulOptions: u32,
            samDesired: u32,
            phkResult: *mut Hkey,
        ) -> i32;
        fn RegCloseKey(hKey: Hkey) -> i32;
    }

    for (root, subkey) in [
        (HKEY_CURRENT_USER, r"Software\Classes\tg\shell\open\command"),
        (HKEY_CLASSES_ROOT, r"tg\shell\open\command"),
    ] {
        let sk: Vec<u16> = subkey.encode_utf16().chain(std::iter::once(0)).collect();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(root, sk.as_ptr(), 0, KEY_READ, &mut hkey) };
        if st == ERROR_SUCCESS {
            unsafe {
                RegCloseKey(hkey);
            }
            return true;
        }
    }
    false
}

#[cfg(not(windows))]
fn is_telegram_url_scheme_registered() -> bool {
    false
}

#[cfg(windows)]
fn open_url_in_browser(url: &str) -> bool {
    use std::ffi::c_void;
    use std::ptr;

    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(
            hwnd: *mut c_void,
            lpOperation: *const u16,
            lpFile: *const u16,
            lpParameters: *const u16,
            lpDirectory: *const u16,
            nShowCmd: i32,
        ) -> isize;
    }

    let op: Vec<u16> = "open\0".encode_utf16().collect();
    let target: Vec<u16> = url.encode_utf16().chain(std::iter::once(0)).collect();
    let hinst = unsafe {
        ShellExecuteW(
            ptr::null_mut(),
            op.as_ptr(),
            target.as_ptr(),
            ptr::null(),
            ptr::null(),
            1, // SW_SHOWNORMAL
        )
    };
    hinst > 32
}

#[cfg(not(windows))]
fn open_url_in_browser(url: &str) -> bool {
    if !url.starts_with("https://") && !url.starts_with("http://") && !url.starts_with("tg://") {
        return false;
    }
    match std::process::Command::new("xdg-open")
        .arg(url)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn()
    {
        Ok(_) => true,
        Err(_) => false,
    }
}

#[cfg(windows)]
fn ensure_single_instance() -> bool {
    use std::ffi::c_void;
    use std::ptr;

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateMutexW(
            lpMutexAttributes: *mut c_void,
            bInitialOwner: i32,
            lpName: *const u16,
        ) -> *mut c_void;
        fn GetLastError() -> u32;
    }

    #[link(name = "user32")]
    extern "system" {
        fn FindWindowW(lpClassName: *const u16, lpWindowName: *const u16) -> *mut c_void;
        fn ShowWindow(hWnd: *mut c_void, nCmdShow: i32) -> i32;
        fn SetForegroundWindow(hWnd: *mut c_void) -> i32;
    }

    const ERROR_ALREADY_EXISTS: u32 = 183;
    let name: Vec<u16> = "Local\\HotaruNetWindowsSingleInstanceV1\0"
        .encode_utf16()
        .collect();
    let handle = unsafe { CreateMutexW(ptr::null_mut(), 1, name.as_ptr()) };
    if !handle.is_null() && unsafe { GetLastError() } == ERROR_ALREADY_EXISTS {
        let title: Vec<u16> = "HotaruNet\0".encode_utf16().collect();
        let hwnd = unsafe { FindWindowW(ptr::null(), title.as_ptr()) };
        if !hwnd.is_null() {
            unsafe {
                ShowWindow(hwnd, 9); // SW_RESTORE
                ShowWindow(hwnd, 5); // SW_SHOW (unhides tray-hidden window)
                SetForegroundWindow(hwnd);
            }
        }
        return false;
    }
    true
}

#[cfg(not(windows))]
static SHOW_REQUESTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
#[cfg(not(windows))]
static APP_HANDLE_FOR_SHOW: std::sync::OnceLock<tauri::AppHandle> = std::sync::OnceLock::new();
#[cfg(not(windows))]
static INSTANCE_GUARD: std::sync::OnceLock<std::os::unix::net::UnixListener> =
    std::sync::OnceLock::new();

#[cfg(not(windows))]
fn unix_single_instance_path() -> PathBuf {
    if let Some(dir) = std::env::var_os("XDG_RUNTIME_DIR").filter(|v| !v.is_empty()) {
        return PathBuf::from(dir).join("hotarunet-desktop-single-v1.sock");
    }
    let user: String = std::env::var("USER")
        .unwrap_or_else(|_| "user".to_string())
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .collect();
    let safe_user = if user.is_empty() { "user" } else { &user };
    std::env::temp_dir().join(format!("hotarunet-desktop-single-{safe_user}-v1.sock"))
}

#[cfg(not(windows))]
fn ensure_single_instance() -> bool {
    use std::os::unix::net::UnixStream;
    let path = unix_single_instance_path();
    if UnixStream::connect(&path).is_ok() {
        // Existing instance is alive and listening: it will surface its hidden window.
        return false;
    }
    let _ = std::fs::remove_file(&path);
    match std::os::unix::net::UnixListener::bind(&path) {
        Ok(listener) => {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
            }
            let _ = INSTANCE_GUARD.set(listener);
            std::thread::spawn(|| {
                if let Some(listener) = INSTANCE_GUARD.get() {
                    while let Ok((stream, _)) = listener.accept() {
                        drop(stream);
                        if let Some(h) = APP_HANDLE_FOR_SHOW.get() {
                            let h2 = h.clone();
                            let _ = h.run_on_main_thread(move || show_main_window(&h2));
                        } else {
                            SHOW_REQUESTED.store(true, std::sync::atomic::Ordering::SeqCst);
                        }
                    }
                }
            });
            true
        }
        Err(_) => true,
    }
}

#[cfg(windows)]
fn is_likely_domestic_windows_app(exe_or_name: &str) -> bool {
    let lower = exe_or_name.to_ascii_lowercase();
    [
        "rubika",
        "eitaa",
        "bale",
        "igap",
        "soroush",
        "splus",
        "shad",
        "snapp",
        "aparat",
        "filimo",
        "namava",
        "digikala",
        "myket",
        "bazaar",
        "sibapp",
    ]
    .iter()
    .any(|kw| lower.contains(kw))
}

#[cfg(windows)]
fn is_noise_executable(fname_lower: &str) -> bool {
    let skip_exact = [
        "hotarunet.exe",
        "hotaru_desktop.exe",
        "hotaru_service.exe",
        "msedgewebview2.exe",
        "conhost.exe",
        "svchost.exe",
        "dllhost.exe",
        "sihost.exe",
        "taskhostw.exe",
        "RuntimeBroker.exe",
        "runtimebroker.exe",
        "searchhost.exe",
        "startmenuexperiencehost.exe",
        "shellexperiencehost.exe",
        "applicationframehost.exe",
        "ctfmon.exe",
        "dwm.exe",
        "explorer.exe",
        "csrss.exe",
        "lsass.exe",
        "services.exe",
        "smss.exe",
        "wininit.exe",
        "winlogon.exe",
        "fontdrvhost.exe",
        "smartscreen.exe",
        "securityhealthsystray.exe",
        "securityhealthservice.exe",
        "widgets.exe",
    ];
    if skip_exact.contains(&fname_lower) {
        return true;
    }
    ["unins", "uninstall", "crashpad", "crashreporter", "updater", "setup", "vc_redist", "dxsetup"]
        .iter()
        .any(|p| fname_lower.contains(p))
}

#[cfg(windows)]
fn prettify_app_title(stem: &str, parent_dir_name: Option<&str>) -> String {
    let known = match stem.to_ascii_lowercase().as_str() {
        "chrome" => Some("Google Chrome"),
        "msedge" => Some("Microsoft Edge"),
        "firefox" => Some("Mozilla Firefox"),
        "brave" => Some("Brave Browser"),
        "opera" => Some("Opera Browser"),
        "telegram" => Some("Telegram Desktop"),
        "whatsapp" => Some("WhatsApp"),
        "discord" => Some("Discord"),
        "spotify" => Some("Spotify"),
        "steam" => Some("Steam"),
        "anydesk" => Some("AnyDesk"),
        "rustdesk" => Some("RustDesk"),
        "teamviewer" => Some("TeamViewer"),
        "rubika" => Some("Rubika (روبیکا)"),
        "eitaa" => Some("Eitaa (ایتا)"),
        "bale" => Some("Bale (بله)"),
        "igap" => Some("iGap (آی‌گپ)"),
        "splus" | "soroush" => Some("Soroush+ (سروش)"),
        "shad" => Some("Shad (شاد)"),
        "mstsc" => Some("Windows Remote Desktop (RDP)"),
        "code" => Some("Visual Studio Code"),
        "obs64" | "obs32" => Some("OBS Studio"),
        "potplayer" | "potplayermini64" => Some("PotPlayer"),
        "vlc" => Some("VLC Media Player"),
        "idman" => Some("Internet Download Manager (IDM)"),
        _ => None,
    };
    if let Some(k) = known {
        return k.to_string();
    }
    if let Some(dir) = parent_dir_name.filter(|d| {
        let dl = d.to_ascii_lowercase();
        !d.is_empty() && !matches!(dl.as_str(), "bin" | "app" | "application" | "x64" | "win64" | "release")
    }) {
        if dir.len() >= 3 {
            return dir.to_string();
        }
    }
    let mut chars = stem.chars();
    match chars.next() {
        Some(first) => format!("{}{}", first.to_uppercase(), chars.as_str()),
        None => stem.to_string(),
    }
}

#[cfg(windows)]
fn make_app_entry(full_path: &Path) -> Option<WindowsAppEntry> {
    let fname = full_path.file_name()?.to_string_lossy().to_string();
    let fname_lower = fname.to_ascii_lowercase();
    if !fname_lower.ends_with(".exe") || is_noise_executable(&fname_lower) {
        return None;
    }
    let norm_path = full_path.to_string_lossy().replace('\\', "/");
    let lower_path = norm_path.to_ascii_lowercase();
    if lower_path.contains("/windows/") && fname_lower != "mstsc.exe" {
        return None;
    }
    let stem = &fname[..fname.len() - 4];
    let parent_name = full_path
        .parent()
        .and_then(|p| p.file_name())
        .map(|s| s.to_string_lossy().to_string());
    let display_name = prettify_app_title(stem, parent_name.as_deref());
    let is_domestic = is_likely_domestic_windows_app(&fname_lower)
        || is_likely_domestic_windows_app(&display_name);
    Some(WindowsAppEntry {
        display_name,
        exe_name: fname,
        path: norm_path,
        is_domestic,
    })
}

#[cfg(windows)]
fn scan_app_folder_shallow(root: &Path, max_depth: usize, map: &mut HashMap<String, WindowsAppEntry>) {
    if max_depth == 0 || !root.exists() {
        return;
    }
    let Ok(entries) = std::fs::read_dir(root) else {
        return;
    };
    for entry in entries.flatten().take(120) {
        let path = entry.path();
        if path.is_file() {
            if let Some(app) = make_app_entry(&path) {
                map.entry(app.exe_name.to_ascii_lowercase()).or_insert(app);
            }
        } else if path.is_dir() && max_depth > 1 {
            let dir_name = path
                .file_name()
                .map(|n| n.to_string_lossy().to_ascii_lowercase())
                .unwrap_or_default();
            if matches!(
                dir_name.as_str(),
                "windowsapps"
                    | "common files"
                    | "windows defender"
                    | "windows nt"
                    | "msbuild"
                    | "reference assemblies"
                    | "uninstall information"
            ) {
                continue;
            }
            scan_app_folder_shallow(&path, max_depth - 1, map);
        }
    }
}

#[cfg(windows)]
fn collect_running_user_apps(map: &mut HashMap<String, WindowsAppEntry>) {
    use std::ffi::c_void;

    const TH32CS_SNAPPROCESS: u32 = 0x00000002;
    const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;

    #[repr(C)]
    struct ProcessEntry32W {
        dw_size: u32,
        cnt_usage: u32,
        th32_process_id: u32,
        th32_default_heap_id: usize,
        th32_module_id: u32,
        cnt_threads: u32,
        th32_parent_process_id: u32,
        pc_pri_class_base: i32,
        dw_flags: u32,
        sz_exe_file: [u16; 260],
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateToolhelp32Snapshot(dwFlags: u32, th32ProcessID: u32) -> *mut c_void;
        fn Process32FirstW(hSnapshot: *mut c_void, lppe: *mut ProcessEntry32W) -> i32;
        fn Process32NextW(hSnapshot: *mut c_void, lppe: *mut ProcessEntry32W) -> i32;
        fn OpenProcess(dwDesiredAccess: u32, bInheritHandle: i32, dwProcessId: u32) -> *mut c_void;
        fn QueryFullProcessImageNameW(
            hProcess: *mut c_void,
            dwFlags: u32,
            lpExeName: *mut u16,
            lpdwSize: *mut u32,
        ) -> i32;
        fn CloseHandle(hObject: *mut c_void) -> i32;
    }

    unsafe {
        let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if snap.is_null() || snap as isize == -1 {
            return;
        }
        let mut pe = ProcessEntry32W {
            dw_size: std::mem::size_of::<ProcessEntry32W>() as u32,
            cnt_usage: 0,
            th32_process_id: 0,
            th32_default_heap_id: 0,
            th32_module_id: 0,
            cnt_threads: 0,
            th32_parent_process_id: 0,
            pc_pri_class_base: 0,
            dw_flags: 0,
            sz_exe_file: [0; 260],
        };
        if Process32FirstW(snap, &mut pe) != 0 {
            loop {
                if pe.th32_process_id > 4 {
                    let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pe.th32_process_id);
                    if !h.is_null() {
                        let mut buf = [0u16; 520];
                        let mut sz = buf.len() as u32;
                        if QueryFullProcessImageNameW(h, 0, buf.as_mut_ptr(), &mut sz) != 0 && sz > 0 {
                            let p_str = String::from_utf16_lossy(&buf[..sz as usize]);
                            if let Some(app) = make_app_entry(Path::new(&p_str)) {
                                map.entry(app.exe_name.to_ascii_lowercase()).or_insert(app);
                            }
                        }
                        CloseHandle(h);
                    }
                }
                if Process32NextW(snap, &mut pe) == 0 {
                    break;
                }
            }
        }
        CloseHandle(snap);
    }
}

#[cfg(windows)]
fn discover_windows_apps() -> Vec<WindowsAppEntry> {
    let mut map: HashMap<String, WindowsAppEntry> = HashMap::new();
    collect_running_user_apps(&mut map);

    if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
        let lp = PathBuf::from(&local_app);
        scan_app_folder_shallow(&lp.join("Programs"), 3, &mut map);
        scan_app_folder_shallow(&lp, 2, &mut map);
    }
    if let Ok(roaming) = std::env::var("APPDATA") {
        scan_app_folder_shallow(Path::new(&roaming), 2, &mut map);
    }
    if let Ok(pf) = std::env::var("ProgramFiles") {
        scan_app_folder_shallow(Path::new(&pf), 3, &mut map);
    }
    if let Ok(pf86) = std::env::var("ProgramFiles(x86)") {
        scan_app_folder_shallow(Path::new(&pf86), 3, &mut map);
    }

    let mut out: Vec<WindowsAppEntry> = map.into_values().collect();
    out.sort_by(|a, b| {
        b.is_domestic
            .cmp(&a.is_domestic)
            .then_with(|| a.display_name.to_ascii_lowercase().cmp(&b.display_name.to_ascii_lowercase()))
    });
    out
}

#[cfg(not(windows))]
fn discover_windows_apps() -> Vec<WindowsAppEntry> {
    let mut map: HashMap<String, WindowsAppEntry> = HashMap::new();
    let mut dirs = vec![PathBuf::from("/usr/share/applications")];
    if let Ok(home) = std::env::var("HOME") {
        dirs.push(PathBuf::from(home).join(".local/share/applications"));
    }
    for dir in dirs {
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) != Some("desktop") {
                continue;
            }
            let Ok(text) = std::fs::read_to_string(&path) else {
                continue;
            };
            let mut name = String::new();
            let mut exec = String::new();
            let mut no_display = false;
            for line in text.lines() {
                let l = line.trim();
                if l.starts_with("NoDisplay=true") {
                    no_display = true;
                } else if name.is_empty() && l.starts_with("Name=") {
                    name = l.trim_start_matches("Name=").trim().to_string();
                } else if exec.is_empty() && l.starts_with("Exec=") {
                    exec = l.trim_start_matches("Exec=").trim().to_string();
                }
            }
            if no_display || name.is_empty() || exec.is_empty() {
                continue;
            }
            let first_tok = exec
                .split_whitespace()
                .find(|t| !t.contains('=') && *t != "env")
                .unwrap_or("")
                .trim_matches('"');
            if first_tok.is_empty() {
                continue;
            }
            let bin_name = Path::new(first_tok)
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or(first_tok)
                .to_string();
            let lower = bin_name.to_ascii_lowercase();
            if lower.contains("hotaru") || lower == "sh" || lower == "bash" {
                continue;
            }
            map.entry(lower).or_insert(WindowsAppEntry {
                display_name: name,
                exe_name: bin_name,
                path: first_tok.to_string(),
                is_domestic: false,
            });
        }
    }
    let mut out: Vec<WindowsAppEntry> = map.into_values().collect();
    out.sort_by(|a, b| {
        a.display_name
            .to_ascii_lowercase()
            .cmp(&b.display_name.to_ascii_lowercase())
    });
    out
}

#[cfg(windows)]
fn browse_for_exe_dialog() -> Option<WindowsAppEntry> {
    use std::ffi::c_void;
    use std::ptr;

    #[repr(C)]
    struct OpenFileNameW {
        l_struct_size: u32,
        hwnd_owner: *mut c_void,
        h_instance: *mut c_void,
        lpstr_filter: *const u16,
        lpstr_custom_filter: *mut u16,
        n_max_cust_filter: u32,
        n_filter_index: u32,
        lpstr_file: *mut u16,
        n_max_file: u32,
        lpstr_file_title: *mut u16,
        n_max_file_title: u32,
        lpstr_initial_dir: *const u16,
        lpstr_title: *const u16,
        flags: u32,
        n_file_offset: u16,
        n_file_extension: u16,
        lpstr_def_ext: *const u16,
        l_cust_data: isize,
        lpfn_hook: *const c_void,
        lp_template_name: *const u16,
        pv_reserved: *mut c_void,
        dw_reserved: u32,
        flags_ex: u32,
    }

    #[link(name = "comdlg32")]
    extern "system" {
        fn GetOpenFileNameW(lpofn: *mut OpenFileNameW) -> i32;
    }

    const OFN_PATHMUSTEXIST: u32 = 0x00000800;
    const OFN_FILEMUSTEXIST: u32 = 0x00001000;
    const OFN_NOCHANGEDIR: u32 = 0x00000008;

    let filter: Vec<u16> = "Applications (*.exe)\0*.exe\0All Files (*.*)\0*.*\0\0"
        .encode_utf16()
        .collect();
    let title: Vec<u16> = "Select Application (.exe) for Direct Connection\0"
        .encode_utf16()
        .collect();
    let mut file_buf = vec![0u16; 1024];

    let mut ofn = OpenFileNameW {
        l_struct_size: std::mem::size_of::<OpenFileNameW>() as u32,
        hwnd_owner: ptr::null_mut(),
        h_instance: ptr::null_mut(),
        lpstr_filter: filter.as_ptr(),
        lpstr_custom_filter: ptr::null_mut(),
        n_max_cust_filter: 0,
        n_filter_index: 1,
        lpstr_file: file_buf.as_mut_ptr(),
        n_max_file: file_buf.len() as u32,
        lpstr_file_title: ptr::null_mut(),
        n_max_file_title: 0,
        lpstr_initial_dir: ptr::null(),
        lpstr_title: title.as_ptr(),
        flags: OFN_PATHMUSTEXIST | OFN_FILEMUSTEXIST | OFN_NOCHANGEDIR,
        n_file_offset: 0,
        n_file_extension: 0,
        lpstr_def_ext: ptr::null(),
        l_cust_data: 0,
        lpfn_hook: ptr::null(),
        lp_template_name: ptr::null(),
        pv_reserved: ptr::null_mut(),
        dw_reserved: 0,
        flags_ex: 0,
    };

    let ok = unsafe { GetOpenFileNameW(&mut ofn) };
    if ok == 0 {
        return None;
    }
    let end = file_buf.iter().position(|&c| c == 0).unwrap_or(file_buf.len());
    if end == 0 {
        return None;
    }
    let selected = String::from_utf16_lossy(&file_buf[..end]);
    let path = Path::new(&selected);
    make_app_entry(path).or_else(|| {
        let fname = path.file_name()?.to_string_lossy().to_string();
        if fname.eq_ignore_ascii_case("HotaruNet.exe")
            || fname.eq_ignore_ascii_case("hotaru_service.exe")
        {
            return None;
        }
        let stem = fname.strip_suffix(".exe").unwrap_or(&fname);
        let display_name = prettify_app_title(stem, None);
        let is_domestic = is_likely_domestic_windows_app(stem);
        Some(WindowsAppEntry {
            display_name,
            exe_name: fname,
            path: selected.replace('\\', "/"),
            is_domestic,
        })
    })
}

#[cfg(not(windows))]
fn browse_for_exe_dialog() -> Option<WindowsAppEntry> {
    let run_picker = |bin: &str, args: &[&str]| -> Option<String> {
        let output = std::process::Command::new(bin).args(args).output().ok()?;
        if !output.status.success() {
            return None;
        }
        let selected = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if selected.is_empty() { None } else { Some(selected) }
    };
    let selected = run_picker("zenity", &["--file-selection", "--title=Select Application Binary"])
        .or_else(|| run_picker("kdialog", &["--getopenfilename", ".", "Select Application Binary"]))?;
    let path = Path::new(&selected);
    let fname = path.file_name()?.to_string_lossy().to_string();
    if fname.to_ascii_lowercase().contains("hotaru") {
        return None;
    }
    Some(WindowsAppEntry {
        display_name: fname.clone(),
        exe_name: fname,
        path: selected,
        is_domestic: false,
    })
}

fn show_main_window(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

fn main() {
    if !ensure_single_instance() {
        return;
    }
    let start_minimized = std::env::args().any(|a| a == "--minimized");

    let engine = Arc::new(HotaruEngine::new());
    let warmup_engine = engine.clone();
    let tray_slot: Arc<std::sync::Mutex<Option<Arc<TrayHandles>>>> =
        Arc::new(std::sync::Mutex::new(None));
    let tray_slot_setup = tray_slot.clone();

    tauri::Builder::default()
        .manage(AppState {
            engine: engine.clone(),
            tray: tray_slot.clone(),
        })
        .invoke_handler(tauri::generate_handler![
            get_settings,
            get_status,
            toggle_connection,
            switch_route,
            set_language,
            set_tunnel_mode,
            set_gaming_mode,
            set_protocol_lock,
            set_emergency_mode,
            set_direct_apps,
            set_split_tunnel,
            list_windows_apps,
            pick_windows_exe,
            set_autostart,
            mark_first_connect_shown,
            record_successful_connect,
            mark_security_notice_shown,
            check_update,
            refresh_feed,
            start_startup_scan,
            deep_scan_protocols,
            open_external_url,
        ])
        .setup(move |app| {
            if start_minimized {
                if let Some(w) = app.get_webview_window("main") {
                    let _ = w.hide();
                }
            }

            #[cfg(not(windows))]
            {
                let _ = APP_HANDLE_FOR_SHOW.set(app.handle().clone());
                if SHOW_REQUESTED.swap(false, std::sync::atomic::Ordering::SeqCst) {
                    show_main_window(app.handle());
                }
                // Restore GNOME/KDE system proxy and stop the core when the desktop session
                // ends, logs out, or the process receives SIGINT/SIGTERM/SIGHUP.
                let sig_engine = engine.clone();
                let sig_app = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    use tokio::signal::unix::{signal, SignalKind};
                    let Ok(mut term) = signal(SignalKind::terminate()) else {
                        return;
                    };
                    let mut hangup = signal(SignalKind::hangup()).ok();
                    let mut interrupt = signal(SignalKind::interrupt()).ok();
                    loop {
                        tokio::select! {
                            _ = term.recv() => break,
                            _ = async {
                                match hangup.as_mut() {
                                    Some(s) => { s.recv().await; }
                                    None => std::future::pending::<()>().await,
                                }
                            } => break,
                            _ = async {
                                match interrupt.as_mut() {
                                    Some(s) => { s.recv().await; }
                                    None => std::future::pending::<()>().await,
                                }
                            } => break,
                        }
                    }
                    sig_engine.shutdown_cleanly().await;
                    sig_app.exit(0);
                });
            }

            tauri::async_runtime::spawn(async move {
                warmup_engine.silent_warmup().await;
                if !warmup_engine.is_active_sync() {
                    let _ = hotaru_core::smart_engine::run_startup_network_scan(false, None).await;
                }
                loop {
                    // While connected, refresh through SOCKS more often so the live
                    // figure moves smoothly; when idle, Iran usually blocks the
                    // telemetry host, so poll sparingly instead of timing out often.
                    let active = warmup_engine.is_active_sync();
                    let delay = if active { 60 } else { 120 };
                    tokio::time::sleep(std::time::Duration::from_secs(delay)).await;
                    warmup_engine.refresh_idle_stats().await;
                }
            });

            let show_item = MenuItem::with_id(app, "show", "Show HotaruNet", true, None::<&str>)?;
            let toggle_item = MenuItem::with_id(app, "toggle", "Connect", true, None::<&str>)?;
            let switch_item =
                MenuItem::with_id(app, "switch_route", "🔄 Switch Route", false, None::<&str>)?;
            let sep1 = PredefinedMenuItem::separator(app)?;
            let proxy_item =
                MenuItem::with_id(app, "mode_proxy", "Mode: System Proxy", true, None::<&str>)?;
            let no_proxy_item = MenuItem::with_id(
                app,
                "mode_no_proxy",
                "Mode: No Proxy (Local Ports)",
                true,
                None::<&str>,
            )?;
            let tun_label = if cfg!(windows) {
                "Mode: TUN (Full System)"
            } else {
                "Mode: TUN (Windows only)"
            };
            let tun_item =
                MenuItem::with_id(app, "mode_tun", tun_label, cfg!(windows), None::<&str>)?;
            let sep2 = PredefinedMenuItem::separator(app)?;
            let direct_apps_item = MenuItem::with_id(
                app,
                "direct_apps",
                "  Direct Apps (Bypass)...",
                true,
                None::<&str>,
            )?;
            let autostart_item = MenuItem::with_id(
                app,
                "autostart",
                if cfg!(windows) {
                    "  Start with Windows"
                } else {
                    "  Start with system"
                },
                true,
                None::<&str>,
            )?;
            let sep3 = PredefinedMenuItem::separator(app)?;
            let quit_item = MenuItem::with_id(app, "quit", "Quit HotaruNet", true, None::<&str>)?;

            let menu = Menu::with_items(
                app,
                &[
                    &show_item,
                    &toggle_item,
                    &switch_item,
                    &sep1,
                    &proxy_item,
                    &no_proxy_item,
                    &tun_item,
                    &sep2,
                    &direct_apps_item,
                    &autostart_item,
                    &sep3,
                    &quit_item,
                ],
            )?;

            if let Ok(mut g) = tray_slot_setup.lock() {
                *g = Some(Arc::new(TrayHandles {
                    show: show_item.clone(),
                    toggle: toggle_item.clone(),
                    switch_route: switch_item.clone(),
                    proxy: proxy_item.clone(),
                    no_proxy: no_proxy_item.clone(),
                    tun: tun_item.clone(),
                    direct_apps: direct_apps_item.clone(),
                    autostart: autostart_item.clone(),
                    quit: quit_item.clone(),
                }));
            }
            let init_sets = engine.settings();
            sync_tray_labels(
                &tray_slot_setup,
                &init_sets.language,
                init_sets.tunnel_mode,
                active_direct_count(&init_sets),
                is_autostart_enabled(),
                false,
                false,
            );

            let icon = tauri::image::Image::from_bytes(include_bytes!("../icons/icon.png"))?;
            let tray_engine = engine.clone();
            let tray_handles_ev = tray_slot_setup.clone();

            let tray_build = TrayIconBuilder::new()
                .icon(icon)
                .tooltip("HotaruNet")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main_window(tray.app_handle());
                    }
                })
                .on_menu_event(move |app, event| {
                    let eng = tray_engine.clone();
                    let tr_c = tray_handles_ev.clone();
                    match event.id.as_ref() {
                        "show" => show_main_window(app),
                        "toggle" => {
                            tauri::async_runtime::spawn(async move {
                                let _ = eng.toggle().await;
                                let snap = eng.snapshot().await;
                                let s = eng.settings();
                                sync_tray_labels(
                                    &tr_c,
                                    &s.language,
                                    snap.mode,
                                    active_direct_count(&s),
                                    is_autostart_enabled(),
                                    snap.is_running,
                                    snap.is_optimizing,
                                );
                            });
                        }
                        "switch_route" => {
                            tauri::async_runtime::spawn(async move {
                                let _ = eng.switch_route().await;
                            });
                        }
                        "mode_proxy" => {
                            tauri::async_runtime::spawn(async move {
                                if eng.set_tunnel_mode(TunnelMode::SystemProxy).is_ok() {
                                    let s = eng.settings();
                                    sync_tray_labels(
                                        &tr_c,
                                        &s.language,
                                        s.tunnel_mode,
                                        active_direct_count(&s),
                                        is_autostart_enabled(),
                                        false,
                                        false,
                                    );
                                }
                            });
                        }
                        "mode_no_proxy" => {
                            tauri::async_runtime::spawn(async move {
                                if eng.set_tunnel_mode(TunnelMode::NoProxy).is_ok() {
                                    let s = eng.settings();
                                    sync_tray_labels(
                                        &tr_c,
                                        &s.language,
                                        s.tunnel_mode,
                                        active_direct_count(&s),
                                        is_autostart_enabled(),
                                        false,
                                        false,
                                    );
                                }
                            });
                        }
                        "mode_tun" => {
                            tauri::async_runtime::spawn(async move {
                                if eng.set_tunnel_mode(TunnelMode::Tun).is_ok() {
                                    let s = eng.settings();
                                    sync_tray_labels(
                                        &tr_c,
                                        &s.language,
                                        s.tunnel_mode,
                                        active_direct_count(&s),
                                        is_autostart_enabled(),
                                        false,
                                        false,
                                    );
                                }
                            });
                        }
                        "direct_apps" => {
                            show_main_window(app);
                            let _ = app.emit("open-direct-apps", ());
                        }
                        "autostart" => {
                            tauri::async_runtime::spawn(async move {
                                let next = !is_autostart_enabled();
                                if set_autostart_enabled(next).is_ok() {
                                    let s = eng.settings();
                                    let active = eng.is_active_sync();
                                    sync_tray_labels(
                                        &tr_c,
                                        &s.language,
                                        s.tunnel_mode,
                                        active_direct_count(&s),
                                        next,
                                        active,
                                        false,
                                    );
                                }
                            });
                        }
                        "quit" => {
                            let app_h = app.clone();
                            tauri::async_runtime::spawn(async move {
                                eng.shutdown_cleanly().await;
                                app_h.exit(0);
                            });
                        }
                        _ => {}
                    }
                })
                .build(app);
            if let Err(e) = tray_build {
                // A missing AppIndicator runtime must never abort the whole app: System Proxy
                // and No Proxy modes still work without a tray icon.
                eprintln!("[HotaruNet] system tray unavailable: {e}");
            }

            Ok(())
        })
        .on_window_event(|window, event| {
            match event {
                WindowEvent::Focused(true) => {
                    if window.is_visible().unwrap_or(false) {
                        let eng = window.state::<AppState>().engine.clone();
                        tauri::async_runtime::spawn(async move {
                            let _ = hotaru_core::smart_engine::refresh_subscription_silently(true).await;
                            eng.refresh_idle_stats().await;
                        });
                    }
                }
                WindowEvent::CloseRequested { api, .. } => {
                    let state = window.state::<AppState>();
                    let close_to_tray = state.engine.settings().close_to_tray;
                    api.prevent_close();
                    if close_to_tray || state.engine.is_active_sync() {
                        let _ = window.hide();
                    } else {
                        let eng = state.engine.clone();
                        let app_h = window.app_handle().clone();
                        tauri::async_runtime::spawn(async move {
                            eng.shutdown_cleanly().await;
                            app_h.exit(0);
                        });
                    }
                }
                _ => {}
            }
        })
        .run(tauri::generate_context!())
        .expect("error running HotaruNet");
}

#[cfg(test)]
mod tests {
    use super::{is_permitted_external_url, resolve_preferred_external_url};

    #[test]
    fn restricts_external_url_whitelist_strictly() {
        assert!(is_permitted_external_url("https://github.com/OneForAllHub/HotaruNet"));
        assert!(is_permitted_external_url("https://github.com/OneForAllHub/HotaruNet/releases/latest"));
        assert!(is_permitted_external_url("https://t.me/OneForAllHub"));
        assert!(is_permitted_external_url("https://t.me/OneForAllHubBot"));
        assert!(!is_permitted_external_url("https://t.me/OneForAllHubBotFake"));
        assert!(!is_permitted_external_url("https://github.com/OneForAllHub.evil.com/HotaruNet"));
        assert!(!is_permitted_external_url("https://github.com/OneForAllHub/HotaruNet/../../evil"));
        assert!(!is_permitted_external_url("https://user@github.com/OneForAllHub/HotaruNet"));
        assert!(!is_permitted_external_url("javascript:alert(1)"));
        assert!(is_permitted_external_url("https://oneforallhub.github.io/HotaruNet/"));
    }

    #[test]
    fn prefers_telegram_desktop_deep_link_when_registered() {
        assert_eq!(
            resolve_preferred_external_url("https://t.me/OneForAllHubBot", true),
            "tg://resolve?domain=OneForAllHubBot"
        );
        assert_eq!(
            resolve_preferred_external_url("https://t.me/OneForAllHub", true),
            "tg://resolve?domain=OneForAllHub"
        );
        assert_eq!(
            resolve_preferred_external_url("https://t.me/OneForAllHubBot", false),
            "https://t.me/OneForAllHubBot"
        );
        assert_eq!(
            resolve_preferred_external_url("https://github.com/OneForAllHub/HotaruNet", true),
            "https://github.com/OneForAllHub/HotaruNet"
        );
    }
}
