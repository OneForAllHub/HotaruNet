#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

#[cfg(windows)]
use std::sync::Arc;
#[cfg(windows)]
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

#[cfg(windows)]
use hotaru_core::ipc::{
    build_restricted_pipe_server, IpcRequest, IpcResponse, SERVICE_PIPE_NAME,
    SERVICE_PROTOCOL_VERSION,
};
#[cfg(windows)]
use hotaru_core::storage::{SplitTunnelMode, TunnelMode};
#[cfg(windows)]
use hotaru_core::tun_win::WINDOWS_SERVICE_NAME;
#[cfg(windows)]
use hotaru_core::HotaruEngine;

#[cfg(windows)]
#[derive(Default)]
struct CliOptions {
    pipe: String,
    token: String,
    parent_pid: Option<u32>,
    service_mode: bool,
    install_service: bool,
    uninstall_service: bool,
    auto_install_service: bool,
}

#[cfg(windows)]
fn parse_args() -> CliOptions {
    let args: Vec<String> = std::env::args().collect();
    let mut opts = CliOptions {
        pipe: SERVICE_PIPE_NAME.to_string(),
        ..Default::default()
    };
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--elevated-pipe" if i + 1 < args.len() => {
                opts.pipe = args[i + 1].clone();
                i += 2;
            }
            "--token" if i + 1 < args.len() => {
                opts.token = args[i + 1].clone();
                i += 2;
            }
            "--parent-pid" if i + 1 < args.len() => {
                opts.parent_pid = args[i + 1].parse::<u32>().ok();
                i += 2;
            }
            "--service" => {
                opts.service_mode = true;
                i += 1;
            }
            "--install-service" => {
                opts.install_service = true;
                i += 1;
            }
            "--uninstall-service" => {
                opts.uninstall_service = true;
                i += 1;
            }
            "--auto-install-service" => {
                opts.auto_install_service = true;
                i += 1;
            }
            _ => i += 1,
        }
    }
    opts
}

#[cfg(windows)]
fn spawn_parent_liveness_watch(
    parent_pid: Option<u32>,
    engine: Arc<HotaruEngine>,
    shutdown_notify: Arc<tokio::sync::Notify>,
) {
    let Some(pid) = parent_pid.filter(|p| *p > 0) else {
        return;
    };
    tokio::spawn(async move {
        let exited =
            tokio::task::spawn_blocking(move || hotaru_core::tun_win::wait_for_process_exit(pid))
                .await
                .unwrap_or(false);
        if exited {
            let _ = engine.disconnect().await;
            shutdown_notify.notify_one();
        }
    });
}

fn verify_token(expected: &str, provided: &str, allow_empty_expected: bool) -> bool {
    if expected.is_empty() {
        return allow_empty_expected;
    }
    if expected.len() != provided.len() {
        return false;
    }
    let mut diff = 0u8;
    for (a, b) in expected.bytes().zip(provided.bytes()) {
        diff |= a ^ b;
    }
    diff == 0
}

#[cfg(windows)]
mod scm {
    use super::*;
    use std::ffi::c_void;
    use std::ptr;
    use std::sync::OnceLock;

    #[repr(C)]
    struct ServiceTableEntryW {
        lp_service_name: *mut u16,
        lp_service_proc: Option<unsafe extern "system" fn(u32, *mut *mut u16)>,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct ServiceStatus {
        dw_service_type: u32,
        dw_current_state: u32,
        dw_controls_accepted: u32,
        dw_win32_exit_code: u32,
        dw_service_specific_exit_code: u32,
        dw_check_point: u32,
        dw_wait_hint: u32,
    }

    #[link(name = "advapi32")]
    extern "system" {
        fn OpenSCManagerW(
            lpMachineName: *const u16,
            lpDatabaseName: *const u16,
            dwDesiredAccess: u32,
        ) -> *mut c_void;
        fn CreateServiceW(
            hSCManager: *mut c_void,
            lpServiceName: *const u16,
            lpDisplayName: *const u16,
            dwDesiredAccess: u32,
            dwServiceType: u32,
            dwStartType: u32,
            dwErrorControl: u32,
            lpBinaryPathName: *const u16,
            lpLoadOrderGroup: *const u16,
            lpdwTagId: *mut u32,
            lpDependencies: *const u16,
            lpServiceStartName: *const u16,
            lpPassword: *const u16,
        ) -> *mut c_void;
        fn OpenServiceW(
            hSCManager: *mut c_void,
            lpServiceName: *const u16,
            dwDesiredAccess: u32,
        ) -> *mut c_void;
        fn ChangeServiceConfigW(
            hService: *mut c_void,
            dwServiceType: u32,
            dwStartType: u32,
            dwErrorControl: u32,
            lpBinaryPathName: *const u16,
            lpLoadOrderGroup: *const u16,
            lpdwTagId: *mut u32,
            lpDependencies: *const u16,
            lpServiceStartName: *const u16,
            lpPassword: *const u16,
            lpDisplayName: *const u16,
        ) -> i32;
        fn StartServiceW(
            hService: *mut c_void,
            dwNumServiceArgs: u32,
            lpServiceArgVectors: *const *const u16,
        ) -> i32;
        fn QueryServiceStatus(
            hService: *mut c_void,
            lpServiceStatus: *mut ServiceStatus,
        ) -> i32;
        fn ControlService(
            hService: *mut c_void,
            dwControl: u32,
            lpServiceStatus: *mut ServiceStatus,
        ) -> i32;
        fn DeleteService(hService: *mut c_void) -> i32;
        fn CloseServiceHandle(hSCObject: *mut c_void) -> i32;
        fn StartServiceCtrlDispatcherW(lpServiceStartTable: *const ServiceTableEntryW) -> i32;
        fn RegisterServiceCtrlHandlerExW(
            lpServiceName: *const u16,
            lpHandlerProc: unsafe extern "system" fn(u32, u32, *mut c_void, *mut c_void) -> u32,
            lpContext: *mut c_void,
        ) -> *mut c_void;
        fn SetServiceStatus(hServiceStatus: *mut c_void, lpServiceStatus: *mut ServiceStatus) -> i32;
    }

    const SC_MANAGER_ALL_ACCESS: u32 = 0xF003F;
    const SERVICE_ALL_ACCESS: u32 = 0xF01FF;
    const SERVICE_WIN32_OWN_PROCESS: u32 = 0x00000010;
    const SERVICE_AUTO_START: u32 = 0x00000002;
    const SERVICE_ERROR_NORMAL: u32 = 0x00000001;
    const SERVICE_STOPPED: u32 = 0x00000001;
    const SERVICE_START_PENDING: u32 = 0x00000002;
    const SERVICE_STOP_PENDING: u32 = 0x00000003;
    const SERVICE_RUNNING: u32 = 0x00000004;
    const SERVICE_ACCEPT_STOP: u32 = 0x00000001;
    const SERVICE_ACCEPT_SHUTDOWN: u32 = 0x00000004;
    const SERVICE_CONTROL_STOP: u32 = 0x00000001;
    const SERVICE_CONTROL_INTERROGATE: u32 = 0x00000004;
    const SERVICE_CONTROL_SHUTDOWN: u32 = 0x00000005;

    static SVC_STOP_NOTIFY: OnceLock<Arc<tokio::sync::Notify>> = OnceLock::new();
    static SVC_STATUS_HANDLE: std::sync::atomic::AtomicIsize =
        std::sync::atomic::AtomicIsize::new(0);

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    pub fn install_and_start_service() -> bool {
        let Ok(exe) = std::env::current_exe() else {
            return false;
        };
        let exe_str = exe.to_string_lossy().to_string();
        let lower = exe_str.to_ascii_lowercase();
        if lower.contains("\\temp\\") || lower.contains("\\tmp\\") {
            return false;
        }
        let file_name = exe
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();
        let canonical = exe.with_file_name("hotaru_service.exe");
        let svc_name = wide(WINDOWS_SERVICE_NAME);
        let disp_name = wide("HotaruNet TUN Tunnel Service");

        unsafe {
            let scm = OpenSCManagerW(ptr::null(), ptr::null(), SC_MANAGER_ALL_ACCESS);
            if scm.is_null() {
                return false;
            }
            // Look for an existing service first so we can stop it before replacing the binary.
            let mut svc = OpenServiceW(scm, svc_name.as_ptr(), SERVICE_ALL_ACCESS);
            let existed = !svc.is_null();
            if existed {
                let mut st = ServiceStatus {
                    dw_service_type: SERVICE_WIN32_OWN_PROCESS,
                    dw_current_state: 0,
                    dw_controls_accepted: 0,
                    dw_win32_exit_code: 0,
                    dw_service_specific_exit_code: 0,
                    dw_check_point: 0,
                    dw_wait_hint: 0,
                };
                if QueryServiceStatus(svc, &mut st) != 0 && st.dw_current_state != SERVICE_STOPPED {
                    let _ = ControlService(svc, SERVICE_CONTROL_STOP, &mut st);
                    for _ in 0..300 {
                        if QueryServiceStatus(svc, &mut st) != 0
                            && st.dw_current_state == SERVICE_STOPPED
                        {
                            break;
                        }
                        std::thread::sleep(std::time::Duration::from_millis(50));
                    }
                }
            }

            // When launched from a staged alias (hotaru_service.exe.new / _upgrade.exe), install
            // it under the canonical hotaru_service.exe name now that the old service is stopped.
            let mut effective_exe = exe.clone();
            if !file_name.eq_ignore_ascii_case("hotaru_service.exe")
                && std::fs::copy(&exe, &canonical).is_ok()
            {
                effective_exe = canonical;
            }
            let eff_str = effective_exe.to_string_lossy().to_string();
            let bin_cmd = format!("\"{eff_str}\" --service");
            let bin_w = wide(&bin_cmd);

            if !existed {
                svc = CreateServiceW(
                    scm,
                    svc_name.as_ptr(),
                    disp_name.as_ptr(),
                    SERVICE_ALL_ACCESS,
                    SERVICE_WIN32_OWN_PROCESS,
                    SERVICE_AUTO_START,
                    SERVICE_ERROR_NORMAL,
                    bin_w.as_ptr(),
                    ptr::null(),
                    ptr::null_mut(),
                    ptr::null(),
                    ptr::null(),
                    ptr::null(),
                );
                if svc.is_null() {
                    svc = OpenServiceW(scm, svc_name.as_ptr(), SERVICE_ALL_ACCESS);
                }
            } else {
                let _ = ChangeServiceConfigW(
                    svc,
                    SERVICE_WIN32_OWN_PROCESS,
                    SERVICE_AUTO_START,
                    SERVICE_ERROR_NORMAL,
                    bin_w.as_ptr(),
                    ptr::null(),
                    ptr::null_mut(),
                    ptr::null(),
                    ptr::null(),
                    ptr::null(),
                    disp_name.as_ptr(),
                );
            }
            let ok = if !svc.is_null() {
                let mut started = false;
                for _ in 0..120 {
                    if StartServiceW(svc, 0, ptr::null()) != 0 {
                        started = true;
                        break;
                    }
                    let mut st = ServiceStatus {
                        dw_service_type: SERVICE_WIN32_OWN_PROCESS,
                        dw_current_state: 0,
                        dw_controls_accepted: 0,
                        dw_win32_exit_code: 0,
                        dw_service_specific_exit_code: 0,
                        dw_check_point: 0,
                        dw_wait_hint: 0,
                    };
                    if QueryServiceStatus(svc, &mut st) != 0 && st.dw_current_state == SERVICE_RUNNING
                    {
                        started = true;
                        break;
                    }
                    std::thread::sleep(std::time::Duration::from_millis(50));
                }
                CloseServiceHandle(svc);
                started
            } else {
                false
            };
            CloseServiceHandle(scm);
            ok
        }
    }

    pub fn uninstall_service() -> bool {
        let svc_name = wide(WINDOWS_SERVICE_NAME);
        unsafe {
            let scm = OpenSCManagerW(ptr::null(), ptr::null(), SC_MANAGER_ALL_ACCESS);
            if scm.is_null() {
                return false;
            }
            let svc = OpenServiceW(scm, svc_name.as_ptr(), SERVICE_ALL_ACCESS);
            if svc.is_null() {
                CloseServiceHandle(scm);
                return false;
            }
            let mut st = ServiceStatus {
                dw_service_type: SERVICE_WIN32_OWN_PROCESS,
                dw_current_state: 0,
                dw_controls_accepted: 0,
                dw_win32_exit_code: 0,
                dw_service_specific_exit_code: 0,
                dw_check_point: 0,
                dw_wait_hint: 0,
            };
            let _ = ControlService(svc, SERVICE_CONTROL_STOP, &mut st);
            let ok = DeleteService(svc) != 0;
            CloseServiceHandle(svc);
            CloseServiceHandle(scm);
            ok
        }
    }

    fn report_status(state: u32, wait_hint: u32) {
        let raw = SVC_STATUS_HANDLE.load(std::sync::atomic::Ordering::SeqCst);
        if raw == 0 {
            return;
        }
        let controls = if state == SERVICE_RUNNING {
            SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN
        } else {
            0
        };
        let mut st = ServiceStatus {
            dw_service_type: SERVICE_WIN32_OWN_PROCESS,
            dw_current_state: state,
            dw_controls_accepted: controls,
            dw_win32_exit_code: 0,
            dw_service_specific_exit_code: 0,
            dw_check_point: 0,
            dw_wait_hint: wait_hint,
        };
        unsafe {
            let _ = SetServiceStatus(raw as *mut c_void, &mut st);
        }
    }

    unsafe extern "system" fn service_ctrl_handler(
        control: u32,
        _event_type: u32,
        _event_data: *mut c_void,
        _context: *mut c_void,
    ) -> u32 {
        match control {
            SERVICE_CONTROL_STOP | SERVICE_CONTROL_SHUTDOWN => {
                report_status(SERVICE_STOP_PENDING, 5000);
                if let Some(n) = SVC_STOP_NOTIFY.get() {
                    // notify_one stores a permit when no waiter is currently registered,
                    // so a stop arriving between loop iterations cannot be lost.
                    n.notify_one();
                }
                0
            }
            SERVICE_CONTROL_INTERROGATE => 0,
            _ => 120,
        }
    }

    unsafe extern "system" fn service_main(_argc: u32, _argv: *mut *mut u16) {
        let svc_name = wide(WINDOWS_SERVICE_NAME);
        let handle =
            RegisterServiceCtrlHandlerExW(svc_name.as_ptr(), service_ctrl_handler, ptr::null_mut());
        if handle.is_null() {
            return;
        }
        SVC_STATUS_HANDLE.store(handle as isize, std::sync::atomic::Ordering::SeqCst);
        report_status(SERVICE_START_PENDING, 3000);

        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                let _ = std::env::set_current_dir(dir);
            }
        }

        let stop_notify = Arc::new(tokio::sync::Notify::new());
        let _ = SVC_STOP_NOTIFY.set(stop_notify.clone());

        if let Ok(rt) = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
        {
            report_status(SERVICE_RUNNING, 0);
            rt.block_on(async move {
                run_ipc_server(SERVICE_PIPE_NAME.to_string(), String::new(), None, true, stop_notify)
                    .await;
            });
        }
        report_status(SERVICE_STOPPED, 0);
    }

    pub fn dispatch_service() -> bool {
        let mut name = wide(WINDOWS_SERVICE_NAME);
        let table = [
            ServiceTableEntryW {
                lp_service_name: name.as_mut_ptr(),
                lp_service_proc: Some(service_main),
            },
            ServiceTableEntryW {
                lp_service_name: ptr::null_mut(),
                lp_service_proc: None,
            },
        ];
        unsafe { StartServiceCtrlDispatcherW(table.as_ptr()) != 0 }
    }
}

#[cfg(windows)]
async fn run_ipc_server(
    pipe_name: String,
    expected_token: String,
    parent_pid: Option<u32>,
    persistent_service: bool,
    shutdown_notify: Arc<tokio::sync::Notify>,
) {
    if !persistent_service && expected_token.is_empty() {
        return;
    }
    let engine = Arc::new(HotaruEngine::new());
    spawn_parent_liveness_watch(parent_pid, engine.clone(), shutdown_notify.clone());
    let mut current_server = match build_restricted_pipe_server(&pipe_name, true) {
        Ok(s) => Some(s),
        Err(_) => None,
    };

    loop {
        let server = match current_server.take() {
            Some(s) => s,
            None => match build_restricted_pipe_server(&pipe_name, false) {
                Ok(s) => s,
                Err(_) => {
                    tokio::select! {
                        _ = shutdown_notify.notified() => break,
                        _ = tokio::time::sleep(std::time::Duration::from_millis(120)) => continue,
                    }
                }
            },
        };

        let accepted = tokio::select! {
            _ = shutdown_notify.notified() => break,
            res = server.connect() => res.is_ok(),
        };
        if !accepted {
            continue;
        }
        // Immediately create the next listening instance before spawning the handler so
        // concurrent clients never hit ERROR_FILE_NOT_FOUND between requests.
        current_server = build_restricted_pipe_server(&pipe_name, false).ok();

        let engine_c = engine.clone();
        let token_c = expected_token.clone();
        let shutdown_c = shutdown_notify.clone();

        tokio::spawn(async move {
            const MAX_IPC_LINE_BYTES: u64 = 64 * 1024;
            let (reader, mut writer) = tokio::io::split(server);
            let mut lines = BufReader::new(reader.take(MAX_IPC_LINE_BYTES));
            let mut line = String::new();
            let mut should_shutdown = false;
            if lines.read_line(&mut line).await.unwrap_or(0) > 0 {
                let mut response = match serde_json::from_str::<IpcRequest>(line.trim()) {
                    Ok(req) => match req {
                        IpcRequest::Ping { token } => {
                            if verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Ok {
                                    snapshot: engine_c.snapshot().await,
                                }
                            } else {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            }
                        }
                        IpcRequest::ConnectTun {
                            token,
                            force_rescan,
                            gaming_mode,
                            direct_apps_enabled,
                            direct_apps,
                            split_tunnel_mode,
                            client_id,
                            telemetry_seq,
                            preferred_guid,
                            preferred_delay_ms,
                            protocol_lock,
                            emergency_mode,
                        } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                hotaru_core::telemetry::adopt_client_identity(client_id, telemetry_seq);
                                if let Some(gm) = gaming_mode {
                                    let _ = engine_c.set_gaming_mode(gm);
                                }
                                if let Some(pl) = protocol_lock {
                                    let _ = engine_c.set_protocol_lock(&pl);
                                }
                                if let Some(em) = emergency_mode {
                                    let _ = engine_c.set_emergency_mode(em);
                                }
                                if split_tunnel_mode.is_some()
                                    || direct_apps_enabled.is_some()
                                    || direct_apps.is_some()
                                {
                                    let cur = engine_c.settings();
                                    let eff_mode = split_tunnel_mode.unwrap_or_else(|| {
                                        if let Some(en) = direct_apps_enabled {
                                            if en {
                                                SplitTunnelMode::AllExceptSelected
                                            } else {
                                                SplitTunnelMode::Off
                                            }
                                        } else {
                                            cur.split_tunnel_mode
                                        }
                                    });
                                    engine_c
                                        .apply_tun_options_with_mode(
                                            eff_mode,
                                            direct_apps.unwrap_or(cur.direct_apps),
                                        )
                                        .await;
                                }
                                let res = engine_c
                                    .connect_local_with_preferred(
                                        TunnelMode::Tun,
                                        force_rescan,
                                        preferred_guid,
                                        preferred_delay_ms,
                                    )
                                    .await;
                                match res {
                                    Ok(snapshot) => IpcResponse::Ok { snapshot },
                                    Err(message) => IpcResponse::Err { message },
                                }
                            }
                        }
                        IpcRequest::SwitchTun {
                            token,
                            direct_apps_enabled,
                            direct_apps,
                            split_tunnel_mode,
                        } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                if split_tunnel_mode.is_some()
                                    || direct_apps_enabled.is_some()
                                    || direct_apps.is_some()
                                {
                                    let cur = engine_c.settings();
                                    let eff_mode = split_tunnel_mode.unwrap_or_else(|| {
                                        if let Some(en) = direct_apps_enabled {
                                            if en {
                                                SplitTunnelMode::AllExceptSelected
                                            } else {
                                                SplitTunnelMode::Off
                                            }
                                        } else {
                                            cur.split_tunnel_mode
                                        }
                                    });
                                    engine_c
                                        .apply_tun_options_with_mode(
                                            eff_mode,
                                            direct_apps.unwrap_or(cur.direct_apps),
                                        )
                                        .await;
                                }
                                match engine_c.switch_route_local().await {
                                    Ok(snapshot) => IpcResponse::Ok { snapshot },
                                    Err(message) => IpcResponse::Err { message },
                                }
                            }
                        }
                        IpcRequest::UpdateTunOptions {
                            token,
                            direct_apps_enabled,
                            direct_apps,
                            split_tunnel_mode,
                        } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                let eff_mode = split_tunnel_mode.unwrap_or(if direct_apps_enabled {
                                    SplitTunnelMode::AllExceptSelected
                                } else {
                                    SplitTunnelMode::Off
                                });
                                engine_c
                                    .apply_tun_options_with_mode(eff_mode, direct_apps)
                                    .await;
                                IpcResponse::Ok {
                                    snapshot: engine_c.snapshot().await,
                                }
                            }
                        }
                        IpcRequest::DisconnectTun { token } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                let _ = engine_c.disconnect().await;
                                IpcResponse::Ok {
                                    snapshot: engine_c.snapshot().await,
                                }
                            }
                        }
                        IpcRequest::Status { token } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                IpcResponse::Ok {
                                    snapshot: engine_c.snapshot().await,
                                }
                            }
                        }
                        IpcRequest::Shutdown { token } => {
                            if !verify_token(&token_c, &token, persistent_service) {
                                IpcResponse::Err {
                                    message: "Unauthorized".to_string(),
                                }
                            } else {
                                let _ = engine_c.disconnect().await;
                                should_shutdown = !persistent_service;
                                IpcResponse::Ok {
                                    snapshot: engine_c.snapshot().await,
                                }
                            }
                        }
                    },
                    Err(e) => IpcResponse::Err {
                        message: format!("Invalid IPC request: {e}"),
                    },
                };

                if let IpcResponse::Ok { snapshot } = &mut response {
                    snapshot.service_protocol = SERVICE_PROTOCOL_VERSION;
                }
                if let Ok(mut out) = serde_json::to_string(&response) {
                    out.push('\n');
                    let _ = writer.write_all(out.as_bytes()).await;
                    let _ = writer.flush().await;
                }
                if should_shutdown {
                    shutdown_c.notify_one();
                }
            }
        });
    }

    let _ = engine.disconnect().await;
}

#[cfg(windows)]
fn main() {
    let opts = parse_args();
    if opts.install_service {
        std::process::exit(if scm::install_and_start_service() { 0 } else { 1 });
    }
    if opts.uninstall_service {
        std::process::exit(if scm::uninstall_service() { 0 } else { 1 });
    }
    if opts.service_mode {
        let _ = scm::dispatch_service();
        return;
    }

    if opts.auto_install_service {
        std::thread::spawn(|| {
            let _ = scm::install_and_start_service();
        });
    }

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime");
    rt.block_on(async move {
        let shutdown_notify = Arc::new(tokio::sync::Notify::new());
        run_ipc_server(opts.pipe, opts.token, opts.parent_pid, false, shutdown_notify).await;
    });
}

#[cfg(not(windows))]
fn main() {}

#[cfg(test)]
mod tests {
    use super::verify_token;

    #[test]
    fn constant_time_token_check_works() {
        assert!(!verify_token("", "anything", false));
        assert!(verify_token("", "anything", true));
        assert!(verify_token("abc123", "abc123", false));
        assert!(!verify_token("abc123", "abc124", false));
        assert!(!verify_token("abc123", "abc", false));
    }
}
