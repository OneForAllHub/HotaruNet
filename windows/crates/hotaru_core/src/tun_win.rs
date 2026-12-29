//! Windows privilege detection and elevated TUN helper orchestration.
//! System Proxy runs with zero UAC elevation; TUN Mode connects either directly (if elevated),
//! via the installed `HotaruNetService`, or via an on-demand UAC-elevated `hotaru_service.exe`
//! helper communicating over an ACL-restricted + token-authenticated Named Pipe.

use rand::RngCore;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use crate::ipc::{
    send_pipe_request, send_pipe_request_timeout, IpcRequest, IpcResponse, IpcStatusSnapshot,
    SERVICE_PIPE_NAME, SERVICE_PROTOCOL_VERSION,
};
use crate::storage::SplitTunnelMode;
#[cfg(windows)]
use crate::storage::with_state;

pub const WINDOWS_SERVICE_NAME: &str = "HotaruNetService";

#[cfg(windows)]
pub fn is_tun_service_installed() -> bool {
    use std::ffi::c_void;
    use std::ptr;

    #[link(name = "advapi32")]
    extern "system" {
        fn OpenSCManagerW(
            lpMachineName: *const u16,
            lpDatabaseName: *const u16,
            dwDesiredAccess: u32,
        ) -> *mut c_void;
        fn OpenServiceW(
            hSCManager: *mut c_void,
            lpServiceName: *const u16,
            dwDesiredAccess: u32,
        ) -> *mut c_void;
        fn CloseServiceHandle(hSCObject: *mut c_void) -> i32;
    }

    const SC_MANAGER_CONNECT: u32 = 0x0001;
    const SERVICE_QUERY_STATUS: u32 = 0x0004;

    unsafe {
        let scm = OpenSCManagerW(ptr::null(), ptr::null(), SC_MANAGER_CONNECT);
        if scm.is_null() {
            return false;
        }
        let svc_name: Vec<u16> = format!("{WINDOWS_SERVICE_NAME}\0").encode_utf16().collect();
        let svc = OpenServiceW(scm, svc_name.as_ptr(), SERVICE_QUERY_STATUS);
        let ok = !svc.is_null();
        if ok {
            CloseServiceHandle(svc);
        }
        CloseServiceHandle(scm);
        ok
    }
}

#[cfg(not(windows))]
pub fn is_tun_service_installed() -> bool {
    false
}

#[derive(Default)]
struct ElevatedHelperHandle {
    pipe_name: Option<String>,
    token: Option<String>,
}

static HELPER_HANDLE: OnceLock<Mutex<ElevatedHelperHandle>> = OnceLock::new();

fn helper_lock() -> &'static Mutex<ElevatedHelperHandle> {
    HELPER_HANDLE.get_or_init(|| Mutex::new(ElevatedHelperHandle::default()))
}

#[cfg(windows)]
pub fn is_process_elevated() -> bool {
    use windows_sys::Win32::UI::Shell::IsUserAnAdmin;
    unsafe { IsUserAnAdmin() != 0 }
}

#[cfg(not(windows))]
pub fn is_process_elevated() -> bool {
    false
}

#[cfg(windows)]
pub fn wait_for_process_exit(pid: u32) -> bool {
    use windows_sys::Win32::Foundation::{CloseHandle, WAIT_OBJECT_0};
    use windows_sys::Win32::System::Threading::{
        OpenProcess, WaitForSingleObject, INFINITE, PROCESS_SYNCHRONIZE,
    };
    unsafe {
        let h = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
        if h.is_null() {
            return true;
        }
        let wait = WaitForSingleObject(h, INFINITE);
        CloseHandle(h);
        wait == WAIT_OBJECT_0
    }
}

#[cfg(not(windows))]
pub fn wait_for_process_exit(_pid: u32) -> bool {
    false
}

fn find_service_exe() -> Option<PathBuf> {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            // build_windows.ps1 stages a newer service as hotaru_service.exe.new when the
            // canonical file is locked by a running service. Always prefer the newest copy.
            let mut cands: Vec<PathBuf> = ["hotaru_service.exe", "hotaru_service_upgrade.exe", "hotaru_service.exe.new"]
                .iter()
                .map(|name| dir.join(name))
                .filter(|p| p.exists())
                .collect();
            cands.sort_by_key(|p| {
                std::fs::metadata(p)
                    .and_then(|m| m.modified())
                    .ok()
            });
            if let Some(newest) = cands.pop() {
                return Some(newest);
            }
        }
    }
    for name in ["hotaru_service.exe", "hotaru_service_upgrade.exe", "hotaru_service.exe.new"] {
        let dev_cand = PathBuf::from(name);
        if dev_cand.exists() {
            return Some(dev_cand);
        }
    }
    None
}

fn generate_pipe_and_token() -> (String, String) {
    let mut rnd = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut rnd);
    let tok = hex::encode(rnd);
    let suffix = &tok[..16];
    (format!(r"\\.\pipe\HotaruTun_{suffix}"), tok)
}

/// ShellExecute "runas" requires an executable `.exe` extension. When `build_windows.ps1`
/// stages an updated service as `hotaru_service.exe.new` (because the canonical file is locked),
/// copy it to an unlocked `.exe` alias before invoking UAC elevation.
#[cfg(windows)]
fn prepare_elevated_exe(exe: &PathBuf) -> Result<PathBuf, String> {
    let file_name = exe
        .file_name()
        .map(|n| n.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    if file_name.ends_with(".new") {
        let upgraded = exe.with_file_name("hotaru_service_upgrade.exe");
        std::fs::copy(exe, &upgraded)
            .map_err(|e| format!("Failed to stage elevated helper exe: {e}"))?;
        Ok(upgraded)
    } else {
        Ok(exe.clone())
    }
}

#[cfg(windows)]
fn launch_elevated_helper(exe: &PathBuf, pipe_name: &str, token: &str) -> Result<(), String> {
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

    let launch_exe = prepare_elevated_exe(exe)?;
    let verb: Vec<u16> = "runas\0".encode_utf16().collect();
    let file_str = launch_exe.to_string_lossy();
    let file_w: Vec<u16> = file_str.encode_utf16().chain(std::iter::once(0)).collect();
    let pid = std::process::id();
    let auto_svc = if with_state(|s| s.auto_install_tun_service) {
        " --auto-install-service"
    } else {
        ""
    };
    let params_str = format!(
        "--elevated-pipe \"{pipe_name}\" --token \"{token}\" --parent-pid {pid}{auto_svc}"
    );
    let params_w: Vec<u16> = params_str.encode_utf16().chain(std::iter::once(0)).collect();
    let work_dir = launch_exe
        .parent()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();
    let work_w: Vec<u16> = work_dir.encode_utf16().chain(std::iter::once(0)).collect();

    let hinst = unsafe {
        ShellExecuteW(
            ptr::null_mut(),
            verb.as_ptr(),
            file_w.as_ptr(),
            params_w.as_ptr(),
            if work_dir.is_empty() {
                ptr::null()
            } else {
                work_w.as_ptr()
            },
            0, // SW_HIDE
        )
    };
    if hinst <= 32 {
        return Err(format!(
            "Administrator elevation declined or failed (code={hinst})"
        ));
    }
    Ok(())
}

#[cfg(not(windows))]
fn launch_elevated_helper(_exe: &PathBuf, _pipe_name: &str, _token: &str) -> Result<(), String> {
    Err("Not on Windows".to_string())
}

/// Run `hotaru_service.exe --install-service` elevated so a stale installed service is
/// replaced with the copy shipped alongside the current HotaruNet build.
#[cfg(windows)]
fn launch_elevated_service_install(exe: &PathBuf) -> bool {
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

    let Ok(launch_exe) = prepare_elevated_exe(exe) else {
        return false;
    };

    let verb: Vec<u16> = "runas\0".encode_utf16().collect();
    let file_str = launch_exe.to_string_lossy();
    let file_w: Vec<u16> = file_str.encode_utf16().chain(std::iter::once(0)).collect();
    let params_w: Vec<u16> = "--install-service\0".encode_utf16().collect();
    let work_dir = launch_exe
        .parent()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();
    let work_w: Vec<u16> = work_dir.encode_utf16().chain(std::iter::once(0)).collect();
    let hinst = unsafe {
        ShellExecuteW(
            ptr::null_mut(),
            verb.as_ptr(),
            file_w.as_ptr(),
            params_w.as_ptr(),
            if work_dir.is_empty() {
                ptr::null()
            } else {
                work_w.as_ptr()
            },
            0,
        )
    };
    hinst > 32
}

#[cfg(not(windows))]
fn launch_elevated_service_install(_exe: &PathBuf) -> bool {
    false
}

pub async fn ensure_elevated_tun_channel(cancel_flag: &AtomicBool) -> Result<(String, String), String> {
    // 1. Check already-active helper pipe
    let existing = {
        let g = helper_lock().lock().unwrap();
        match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        }
    };
    if let Some((pipe, tok)) = existing {
        if matches!(
            send_pipe_request(&pipe, &IpcRequest::Ping { token: tok.clone() }).await,
            Ok(IpcResponse::Ok { .. })
        ) {
            return Ok((pipe, tok));
        }
    }

    // 2. Check standing Windows service pipe if user installed it as a system service.
    // If it is an older build, ask for elevation once to replace/restart it with the copy
    // next to this app; if the user declines we still keep working with the old service.
    let service_token = String::new();
    let mut service_ping = send_pipe_request(
        SERVICE_PIPE_NAME,
        &IpcRequest::Ping {
            token: service_token.clone(),
        },
    )
    .await;
    if let Ok(IpcResponse::Ok { snapshot }) = &service_ping {
        if snapshot.service_protocol < SERVICE_PROTOCOL_VERSION && !cancel_flag.load(Ordering::Relaxed)
        {
            if let Some(exe) = find_service_exe() {
                if launch_elevated_service_install(&exe) {
                    for _ in 0..75 {
                        if cancel_flag.load(Ordering::Relaxed) {
                            break;
                        }
                        tokio::time::sleep(Duration::from_millis(200)).await;
                        service_ping = send_pipe_request(
                            SERVICE_PIPE_NAME,
                            &IpcRequest::Ping {
                                token: service_token.clone(),
                            },
                        )
                        .await;
                        if let Ok(IpcResponse::Ok { snapshot }) = &service_ping {
                            if snapshot.service_protocol >= SERVICE_PROTOCOL_VERSION {
                                break;
                            }
                        }
                    }
                }
            }
        }
    }
    if matches!(service_ping, Ok(IpcResponse::Ok { .. })) {
        let mut g = helper_lock().lock().unwrap();
        g.pipe_name = Some(SERVICE_PIPE_NAME.to_string());
        g.token = Some(service_token.clone());
        return Ok((SERVICE_PIPE_NAME.to_string(), service_token));
    }

    // 3. Launch UAC-elevated helper (`hotaru_service.exe`) on demand
    let exe = find_service_exe().ok_or_else(|| {
        "TUN mode requires Administrator rights or hotaru_service.exe next to HotaruNet.exe"
            .to_string()
    })?;
    let (pipe, tok) = generate_pipe_and_token();
    launch_elevated_helper(&exe, &pipe, &tok)?;

    // Wait up to 45 seconds for UAC confirmation and elevated pipe readiness.
    for _ in 0..225 {
        if cancel_flag.load(Ordering::Relaxed) {
            let p_clean = pipe.clone();
            let t_clean = tok.clone();
            tokio::spawn(async move {
                for _ in 0..25 {
                    if send_pipe_request(&p_clean, &IpcRequest::Shutdown { token: t_clean.clone() })
                        .await
                        .is_ok()
                    {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(400)).await;
                }
            });
            return Err("Cancelled".to_string());
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
        if matches!(
            send_pipe_request(&pipe, &IpcRequest::Ping { token: tok.clone() }).await,
            Ok(IpcResponse::Ok { .. })
        ) {
            let mut g = helper_lock().lock().unwrap();
            g.pipe_name = Some(pipe.clone());
            g.token = Some(tok.clone());
            return Ok((pipe, tok));
        }
    }

    // Timed out waiting for the helper: make sure an elevation prompt that eventually
    // succeeded does not leave an orphaned elevated helper process behind.
    tokio::spawn(async move {
        for _ in 0..15 {
            if send_pipe_request(&pipe, &IpcRequest::Shutdown { token: tok.clone() })
                .await
                .is_ok()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(400)).await;
        }
    });
    Err("Timed out waiting for elevated TUN helper to start".to_string())
}

pub async fn remote_connect_tun(
    force_rescan: bool,
    direct_apps_enabled: bool,
    direct_apps: Vec<String>,
    split_tunnel_mode: SplitTunnelMode,
    preferred_guid: Option<String>,
    preferred_delay_ms: Option<i64>,
    cancel_flag: &AtomicBool,
) -> Result<IpcStatusSnapshot, String> {
    #[cfg(not(windows))]
    {
        let _ = (
            force_rescan,
            direct_apps_enabled,
            direct_apps,
            split_tunnel_mode,
            preferred_guid,
            preferred_delay_ms,
            cancel_flag,
        );
        return Err("TUN Mode is only available on Windows; use System Proxy or No Proxy mode on Linux.".to_string());
    }
    #[cfg(windows)]
    {
        let (pipe, token) = ensure_elevated_tun_channel(cancel_flag).await?;
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Cancelled".to_string());
        }
        let (client_id, telemetry_seq, gaming_mode, protocol_lock, emergency_mode) = with_state(|s| {
            (
                s.client_id.clone(),
                s.telemetry_seq,
                s.gaming_mode,
                s.protocol_lock.clone(),
                s.emergency_mode,
            )
        });
        match send_pipe_request_timeout(
            &pipe,
            &IpcRequest::ConnectTun {
                token,
                force_rescan,
                gaming_mode: Some(gaming_mode),
                direct_apps_enabled: Some(direct_apps_enabled),
                direct_apps: Some(direct_apps),
                split_tunnel_mode: Some(split_tunnel_mode),
                client_id: Some(client_id),
                telemetry_seq: Some(telemetry_seq),
                preferred_guid,
                preferred_delay_ms,
                protocol_lock: Some(protocol_lock),
                emergency_mode: Some(emergency_mode),
            },
            // A full scan in the service process can take up to ~75s on slow networks plus
            // feed refresh and shootout; 150s avoids aborting a still-progressing TUN connect.
            Duration::from_secs(150),
        )
        .await?
        {
            IpcResponse::Ok { snapshot } => Ok(snapshot),
            IpcResponse::Err { message } => Err(message),
        }
    }
}

pub async fn remote_switch_tun(
    direct_apps_enabled: bool,
    direct_apps: Vec<String>,
    split_tunnel_mode: SplitTunnelMode,
) -> Result<IpcStatusSnapshot, String> {
    let existing = {
        let g = helper_lock().lock().unwrap();
        match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        }
    };
    let Some((pipe, token)) = existing else {
        return Err("TUN helper channel is not active".to_string());
    };
    match send_pipe_request_timeout(
        &pipe,
        &IpcRequest::SwitchTun {
            token,
            direct_apps_enabled: Some(direct_apps_enabled),
            direct_apps: Some(direct_apps),
            split_tunnel_mode: Some(split_tunnel_mode),
        },
        Duration::from_secs(45),
    )
    .await?
    {
        IpcResponse::Ok { snapshot } => Ok(snapshot),
        IpcResponse::Err { message } => Err(message),
    }
}

pub async fn remote_update_tun_options(
    direct_apps_enabled: bool,
    direct_apps: Vec<String>,
    split_tunnel_mode: SplitTunnelMode,
) -> Result<IpcStatusSnapshot, String> {
    let existing = {
        let g = helper_lock().lock().unwrap();
        match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        }
    };
    let Some((pipe, token)) = existing else {
        return Ok(IpcStatusSnapshot::default());
    };
    match send_pipe_request(
        &pipe,
        &IpcRequest::UpdateTunOptions {
            token,
            direct_apps_enabled,
            direct_apps,
            split_tunnel_mode: Some(split_tunnel_mode),
        },
    )
    .await?
    {
        IpcResponse::Ok { snapshot } => Ok(snapshot),
        IpcResponse::Err { message } => Err(message),
    }
}

pub async fn remote_disconnect_tun() -> Result<IpcStatusSnapshot, String> {
    let existing = {
        let g = helper_lock().lock().unwrap();
        match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        }
    };
    let Some((pipe, token)) = existing else {
        return Ok(IpcStatusSnapshot::default());
    };
    match send_pipe_request(&pipe, &IpcRequest::DisconnectTun { token }).await? {
        IpcResponse::Ok { snapshot } => Ok(snapshot),
        IpcResponse::Err { message } => Err(message),
    }
}

pub async fn remote_status_tun() -> Option<IpcStatusSnapshot> {
    let existing = {
        let g = helper_lock().lock().unwrap();
        match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        }
    }?;
    match send_pipe_request(&existing.0, &IpcRequest::Status { token: existing.1 }).await {
        Ok(IpcResponse::Ok { snapshot }) => Some(snapshot),
        _ => None,
    }
}

pub async fn remote_shutdown_helper() {
    let existing = {
        let mut g = helper_lock().lock().unwrap();
        let res = match (&g.pipe_name, &g.token) {
            (Some(p), Some(t)) => Some((p.clone(), t.clone())),
            _ => None,
        };
        g.pipe_name = None;
        g.token = None;
        res
    };
    if let Some((pipe, token)) = existing {
        if pipe == SERVICE_PIPE_NAME {
            let _ = send_pipe_request(&pipe, &IpcRequest::DisconnectTun { token }).await;
        } else {
            let _ = send_pipe_request(&pipe, &IpcRequest::Shutdown { token }).await;
        }
    }
}
