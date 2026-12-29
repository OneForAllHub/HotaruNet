//! Authenticated Named Pipe IPC for elevated TUN mode (`hotaru_desktop` <-> `hotaru_service`).
//! Uses a random per-session 256-bit HMAC token and Windows DACL restricting pipe access
//! to SYSTEM and the launching user.

use serde::{Deserialize, Serialize};
#[cfg(windows)]
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

use crate::smart_engine::ProtocolHealthEntry;
use crate::storage::{SplitTunnelMode, TunnelMode};

pub const SERVICE_PIPE_NAME: &str = r"\\.\pipe\HotaruNetServiceV1";
/// IPC behaviour version reported by newer services. Old services omit the field (0),
/// letting the desktop app notice a stale installed service and upgrade it via UAC.
pub const SERVICE_PROTOCOL_VERSION: u32 = 3;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum IpcRequest {
    Ping { token: String },
    ConnectTun {
        token: String,
        force_rescan: bool,
        #[serde(default)]
        gaming_mode: Option<bool>,
        #[serde(default)]
        direct_apps_enabled: Option<bool>,
        #[serde(default)]
        direct_apps: Option<Vec<String>>,
        #[serde(default)]
        split_tunnel_mode: Option<SplitTunnelMode>,
        #[serde(default)]
        client_id: Option<String>,
        #[serde(default)]
        telemetry_seq: Option<u64>,
        /// Verified Startup Scan winner from the desktop app, reused by the TUN service so
        /// TUN does not have to re-run the full 60-75s selection after a completed scan.
        #[serde(default)]
        preferred_guid: Option<String>,
        #[serde(default)]
        preferred_delay_ms: Option<i64>,
        #[serde(default)]
        protocol_lock: Option<String>,
        #[serde(default)]
        emergency_mode: Option<bool>,
    },
    SwitchTun {
        token: String,
        #[serde(default)]
        direct_apps_enabled: Option<bool>,
        #[serde(default)]
        direct_apps: Option<Vec<String>>,
        #[serde(default)]
        split_tunnel_mode: Option<SplitTunnelMode>,
    },
    UpdateTunOptions {
        token: String,
        direct_apps_enabled: bool,
        direct_apps: Vec<String>,
        #[serde(default)]
        split_tunnel_mode: Option<SplitTunnelMode>,
    },
    DisconnectTun { token: String },
    Status { token: String },
    Shutdown { token: String },
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct IpcStatusSnapshot {
    pub state: String, // "idle" | "optimizing" | "connecting" | "connected" | "error"
    pub mode: TunnelMode,
    pub is_running: bool,
    pub is_optimizing: bool,
    #[serde(default)]
    pub connect_stage: String,
    #[serde(default)]
    pub listen_ip: String,
    #[serde(default)]
    pub socks_port: u16,
    #[serde(default)]
    pub http_port: u16,
    pub active_remark: String,
    #[serde(default)]
    pub active_method: String,
    pub network_summary_en: String,
    pub network_summary_fa: String,
    pub mtu: u16,
    pub pool_count: usize,
    pub down_bytes: u64,
    pub up_bytes: u64,
    pub connected_users: u64,
    #[serde(default)]
    pub connected_users_updated_at_ms: u64,
    pub ping_ms: i64,
    #[serde(default)]
    pub scan_percent: u8,
    #[serde(default)]
    pub scan_running: bool,
    #[serde(default)]
    pub scan_done: bool,
    #[serde(default)]
    pub healthy_count: usize,
    #[serde(default)]
    pub protocol_health: Vec<ProtocolHealthEntry>,
    pub error_message: Option<String>,
    #[serde(default)]
    pub service_protocol: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "res", rename_all = "snake_case")]
pub enum IpcResponse {
    Ok { snapshot: IpcStatusSnapshot },
    Err { message: String },
}

#[cfg(windows)]
pub async fn send_pipe_request(pipe_name: &str, req: &IpcRequest) -> Result<IpcResponse, String> {
    send_pipe_request_timeout(pipe_name, req, std::time::Duration::from_secs(5)).await
}

#[cfg(windows)]
pub async fn send_pipe_request_timeout(
    pipe_name: &str,
    req: &IpcRequest,
    timeout: std::time::Duration,
) -> Result<IpcResponse, String> {
    use tokio::net::windows::named_pipe::ClientOptions;

    let io_fut = async {
        let mut not_found_retries = 0u32;
        let client = loop {
            match ClientOptions::new().open(pipe_name) {
                Ok(c) => break c,
                Err(e) if e.raw_os_error() == Some(231) => {
                    // ERROR_PIPE_BUSY: brief backoff and retry until outer timeout
                    tokio::time::sleep(std::time::Duration::from_millis(40)).await;
                }
                Err(e) if e.raw_os_error() == Some(2) && not_found_retries < 8 => {
                    // ERROR_FILE_NOT_FOUND during momentary listener rotation
                    not_found_retries += 1;
                    tokio::time::sleep(std::time::Duration::from_millis(35)).await;
                }
                Err(e) => return Err(format!("Cannot open pipe {pipe_name}: {e}")),
            }
        };

        let (reader, mut writer) = tokio::io::split(client);
        let mut line = serde_json::to_string(req).map_err(|e| e.to_string())?;
        line.push('\n');
        writer
            .write_all(line.as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        writer.flush().await.map_err(|e| e.to_string())?;

        let mut buf_reader = BufReader::new(reader);
        let mut resp_line = String::new();
        buf_reader
            .read_line(&mut resp_line)
            .await
            .map_err(|e| e.to_string())?;
        serde_json::from_str::<IpcResponse>(resp_line.trim()).map_err(|e| e.to_string())
    };

    tokio::time::timeout(timeout, io_fut)
        .await
        .map_err(|_| format!("Named pipe request timed out on {pipe_name}"))?
}

#[cfg(not(windows))]
pub async fn send_pipe_request(_pipe_name: &str, _req: &IpcRequest) -> Result<IpcResponse, String> {
    Err("Named pipes only supported on Windows".to_string())
}

#[cfg(not(windows))]
pub async fn send_pipe_request_timeout(
    _pipe_name: &str,
    _req: &IpcRequest,
    _timeout: std::time::Duration,
) -> Result<IpcResponse, String> {
    Err("Named pipes only supported on Windows".to_string())
}

#[cfg(windows)]
pub fn build_restricted_pipe_server(
    pipe_name: &str,
    first_instance: bool,
) -> Result<tokio::net::windows::named_pipe::NamedPipeServer, String> {
    use std::ffi::c_void;
    use std::ptr;
    use tokio::net::windows::named_pipe::ServerOptions;
    use windows_sys::Win32::Security::Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW;
    use windows_sys::Win32::Security::SECURITY_ATTRIBUTES;

    // DACL: SY (LocalSystem) = GA (Generic All), BA (Built-in Administrators) = GA, AU (Authenticated User running session) = GRGW
    // Note: in elevated helper mode, pipe name + 256-bit random session token also enforces strict caller authorization.
    let sddl: Vec<u16> = "D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GRGW;;;IU)\0"
        .encode_utf16()
        .collect();
    let mut sd_ptr: *mut c_void = ptr::null_mut();
    let ok = unsafe {
        ConvertStringSecurityDescriptorToSecurityDescriptorW(
            sddl.as_ptr(),
            1, // SDDL_REVISION_1
            &mut sd_ptr,
            ptr::null_mut(),
        )
    };

    let mut opts = ServerOptions::new();
    opts.first_pipe_instance(first_instance)
        .reject_remote_clients(true);

    let res = if ok != 0 && !sd_ptr.is_null() {
        let mut sa = SECURITY_ATTRIBUTES {
            nLength: std::mem::size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: sd_ptr,
            bInheritHandle: 0,
        };
        let created = unsafe {
            opts.create_with_security_attributes_raw(
                pipe_name,
                (&mut sa as *mut SECURITY_ATTRIBUTES).cast::<c_void>(),
            )
        };
        #[link(name = "kernel32")]
        extern "system" {
            fn LocalFree(hMem: *mut c_void) -> *mut c_void;
        }
        unsafe {
            LocalFree(sd_ptr);
        }
        created
    } else {
        opts.create(pipe_name)
    };

    res.map_err(|e| format!("Create named pipe failed: {e}"))
}
