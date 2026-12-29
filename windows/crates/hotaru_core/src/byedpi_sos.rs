//! Isolated Emergency-Mode (`SOS`) ByeDPI (`ciadpi.exe`) local SOCKS5 DPI-split process manager.
//! Runs strictly in userspace on loopback (`127.0.0.1:<port>`) without WinDivert, admin rights,
//! or TUN modification, and is ONLY started when Emergency Mode (`SOS`) is explicitly enabled.

use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

pub const DEFAULT_BYEDPI_PORT: u16 = 10889;

/// Calibrated ByeDPI desync strategy for Iranian & TLS-SNI DPI:
/// pure RFC-compliant TLS ClientHello record split (`-r1+s -d1`) FIRST so Go/Xray DoH to
/// 8.8.8.8/1.1.1.1 never hits TCP OOB (`-o1+s`) `tls: handshake failure` alerts, falling back
/// to `-s1 -o1+s` only on timeout/RST (`-At`).
pub const BYEDPI_DEFAULT_ARGS: &[&str] = &["-r1+s", "-d1", "-At", "-s1", "-o1+s", "-An"];

struct ByeDpiState {
    child: Option<Child>,
    port: u16,
}

static BYEDPI_STATE: OnceLock<Mutex<ByeDpiState>> = OnceLock::new();

fn state_lock() -> &'static Mutex<ByeDpiState> {
    BYEDPI_STATE.get_or_init(|| {
        Mutex::new(ByeDpiState {
            child: None,
            port: DEFAULT_BYEDPI_PORT,
        })
    })
}

/// Locate `ciadpi.exe` next to the running executable or in `windows/bin/ciadpi.exe`.
pub fn find_ciadpi_binary() -> Option<PathBuf> {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let direct = dir.join("ciadpi.exe");
            if direct.is_file() {
                return Some(direct);
            }
            let in_bin = dir.join("bin").join("ciadpi.exe");
            if in_bin.is_file() {
                return Some(in_bin);
            }
        }
    }
    let cwd = std::env::current_dir().ok()?;
    for rel in [
        "ciadpi.exe",
        "bin/ciadpi.exe",
        "windows/bin/ciadpi.exe",
    ] {
        let cand = cwd.join(rel);
        if cand.is_file() {
            return Some(cand);
        }
    }
    None
}

fn pick_free_loopback_port(preferred: u16) -> u16 {
    if TcpListener::bind(("127.0.0.1", preferred)).is_ok() {
        return preferred;
    }
    TcpListener::bind(("127.0.0.1", 0))
        .and_then(|l| l.local_addr())
        .map(|a| a.port())
        .unwrap_or(preferred)
}

/// Start isolated `ciadpi.exe` on `127.0.0.1:<port>`. Returns the bound SOCKS5 port on success.
pub fn start_byedpi_sos(preferred_port: Option<u16>) -> Result<u16, String> {
    let bin = find_ciadpi_binary()
        .ok_or_else(|| "ciadpi.exe not found next to HotaruNet binary".to_string())?;

    let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
    if let Some(ref mut child) = st.child {
        if child.try_wait().ok().flatten().is_none() {
            return Ok(st.port);
        }
    }

    let port = pick_free_loopback_port(preferred_port.unwrap_or(DEFAULT_BYEDPI_PORT));
    let mut cmd = Command::new(&bin);
    cmd.arg("-i")
        .arg("127.0.0.1")
        .arg("-p")
        .arg(port.to_string())
        .args(BYEDPI_DEFAULT_ARGS)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    #[cfg(windows)]
    {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let child = cmd
        .spawn()
        .map_err(|e| format!("failed to spawn ciadpi.exe: {e}"))?;
    st.child = Some(child);
    st.port = port;
    drop(st);

    // Wait briefly until the loopback SOCKS5 listener is accepting connections.
    for _ in 0..15 {
        if std::net::TcpStream::connect_timeout(
            &std::net::SocketAddr::from(([127, 0, 0, 1], port)),
            Duration::from_millis(80),
        )
        .is_ok()
        {
            return Ok(port);
        }
        std::thread::sleep(Duration::from_millis(40));
    }
    Ok(port)
}

/// Stop the isolated `ciadpi.exe` SOS process if running.
pub fn stop_byedpi_sos() {
    let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
    if let Some(mut child) = st.child.take() {
        let _ = child.kill();
        let _ = child.wait();
    }
}

pub fn active_byedpi_port() -> Option<u16> {
    let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
    if let Some(ref mut child) = st.child {
        if child.try_wait().ok().flatten().is_none() {
            return Some(st.port);
        }
        st.child = None;
    }
    None
}

#[cfg(test)]
mod tests {
    use crate::config::{
        build_probe_config_json, build_runtime_config_json, create_byedpi_sos_profile,
    };
    use crate::storage::TunnelMode;

    #[test]
    fn byedpi_sos_profile_builds_loopback_socks5_config_with_doh() {
        let p = create_byedpi_sos_profile(10889);
        assert_eq!(p.guid, "hotaru_byedpi_sos");
        assert_eq!(p.server, "127.0.0.1");
        assert_eq!(p.server_port, 10889);
        let cfg = build_probe_config_json(&p, None).expect("probe json");
        assert!(cfg.contains(r#""protocol":"socks""#));
        assert!(cfg.contains("10889"));
        assert!(cfg.contains("https://1.1.1.1/dns-query"));
        assert!(cfg.contains(r#""inboundTag":["dns-module"]"#));
        assert!(cfg.contains(r#""outboundTag":"proxy""#));
        assert!(!cfg.contains(r#""localhost""#));

        let rt = build_runtime_config_json(
            &p,
            TunnelMode::SystemProxy,
            10808,
            10809,
            1500,
            None,
        )
        .expect("runtime json");
        assert!(rt.contains("https://1.1.1.1/dns-query"));
        assert!(rt.contains("https://1.0.0.1/dns-query"));
        assert!(!rt.contains("tcp://1.1.1.1"));
    }

    #[test]
    fn byedpi_sos_is_isolated_from_primary_protocol_locks() {
        let p = create_byedpi_sos_profile(10889);
        assert_eq!(
            crate::smart_engine::normalize_protocol_lock("sos_byedpi"),
            crate::smart_engine::PROTOCOL_LOCK_SOS_BYEDPI
        );
        let ws_only =
            crate::smart_engine::filter_pool_by_protocol_lock(vec![p.clone()], "ws_grpc_tls");
        assert!(ws_only.is_empty());

        let sos_only = crate::smart_engine::filter_pool_by_protocol_lock(
            vec![p],
            crate::smart_engine::PROTOCOL_LOCK_SOS_BYEDPI,
        );
        assert_eq!(sos_only.len(), 1);
        assert!(sos_only[0].is_byedpi_sos());
    }
}
