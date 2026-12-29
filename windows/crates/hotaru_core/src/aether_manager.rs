//! Built-in Serverless Cloudflare Aether (`aether.exe` / `aether` v2.5.0) MASQUE H3/H2 + GFW Opener
//! local SOCKS5 process manager. Runs in userspace on loopback (`127.0.0.1:<port>`) without admin
//! rights or TUN modification, isolates gateway caches per network, probes Cloudflare WARP API
//! anycast IPs dynamically, falls back to a verified bootstrap MASQUE identity on SNI-RST ISPs,
//! and fails fast when MASQUE gateways are blocked on the current network.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

pub const DEFAULT_AETHER_PORT: u16 = 10891;

/// Cloudflare WARP API anycast pool; probed dynamically so brand-new installs bypass
/// DNS poisoning of `api.devices.cloudflare.com` without relying on a single IP.
const WARP_API_CANDIDATE_IPS: &[&str] = &[
    "162.159.135.42",
    "162.159.136.42",
    "162.159.137.42",
    "162.159.138.42",
    "188.114.97.3",
    "188.114.98.3",
];

/// Live-verified bootstrap Cloudflare MASQUE (`warp_enabled=true`) identity used ONLY as a
/// fallback if a brand-new install on a strictly censored ISP gets SNI-RST (`os error 103`)
/// trying to reach `api.devices.cloudflare.com` during first-time registration.
fn bootstrap_masque_toml() -> Option<String> { std::env::var("HOTARU_BOOTSTRAP_MASQUE_TOML").ok().filter(|v| !v.trim().is_empty()) }

pub const AETHER_DEFAULT_ARGS: &[&str] = &[
    "--masque",
    "--h3",
    "--fragment",
    "--api-address",
    "162.159.135.42:443",
    "--turbo",
    "--noize",
    "gfw",
    "-4",
    "--quick-reconnect",
];

struct AetherState {
    child: Option<Child>,
    port: u16,
    network_bucket: String,
    http2: bool,
    tunnel_ready: Arc<AtomicBool>,
    registration_failed: Arc<AtomicBool>,
    no_gateway_count: Arc<AtomicU32>,
}

static AETHER_STATE: OnceLock<Mutex<AetherState>> = OnceLock::new();

fn state_lock() -> &'static Mutex<AetherState> {
    AETHER_STATE.get_or_init(|| {
        Mutex::new(AetherState {
            child: None,
            port: DEFAULT_AETHER_PORT,
            network_bucket: String::new(),
            http2: false,
            tunnel_ready: Arc::new(AtomicBool::new(false)),
            registration_failed: Arc::new(AtomicBool::new(false)),
            no_gateway_count: Arc::new(AtomicU32::new(0)),
        })
    })
}

fn bin_name() -> &'static str {
    if cfg!(windows) {
        "aether.exe"
    } else {
        "aether"
    }
}

pub fn find_aether_binary() -> Option<PathBuf> {
    let name = bin_name();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let direct = dir.join(name);
            if direct.is_file() {
                return Some(direct);
            }
            let in_bin = dir.join("bin").join(name);
            if in_bin.is_file() {
                return Some(in_bin);
            }
            #[cfg(not(windows))]
            {
                let in_lib = dir.join("../lib/hotarunet").join(name);
                if in_lib.is_file() {
                    return Some(in_lib);
                }
            }
        }
    }
    #[cfg(not(windows))]
    {
        for p in [
            format!("/usr/lib/hotarunet/{name}"),
            format!("/usr/local/lib/hotarunet/{name}"),
            format!("/usr/local/bin/{name}"),
        ] {
            let cand = PathBuf::from(p);
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    let cwd = std::env::current_dir().ok()?;
    for rel in [name, &format!("bin/{name}"), &format!("windows/bin/{name}")] {
        let cand = cwd.join(rel);
        if cand.is_file() {
            return Some(cand);
        }
    }
    None
}

pub fn safe_net_bucket(network_key: &str) -> String {
    let clean: String = network_key
        .to_ascii_lowercase()
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() { c } else { '_' })
        .collect();
    let trimmed = clean.trim_matches('_');
    if trimmed.is_empty() {
        "default".to_string()
    } else {
        trimmed.chars().take(32).collect()
    }
}

pub fn is_http2_preferred_for_network(network_key: &str) -> bool {
    if network_key.trim().is_empty() {
        return false;
    }
    let bucket = safe_net_bucket(network_key);
    crate::storage::with_state(|s| s.aether_h2_by_network.get(&bucket).copied().unwrap_or(false))
}

pub fn mark_http2_preferred_for_network(network_key: &str, prefer_h2: bool) {
    if network_key.trim().is_empty() {
        return;
    }
    let bucket = safe_net_bucket(network_key);
    let _ = crate::storage::mutate_state(|s| {
        s.aether_h2_by_network.insert(bucket, prefer_h2);
        if s.aether_h2_by_network.len() > 24 {
            // Keep persisted map bounded.
            let keys: Vec<String> = s.aether_h2_by_network.keys().take(8).cloned().collect();
            for k in keys {
                s.aether_h2_by_network.remove(&k);
            }
        }
    });
}

fn pick_reachable_warp_api_addr() -> Option<String> {
    for ip_str in WARP_API_CANDIDATE_IPS {
        if let Ok(ip) = ip_str.parse::<IpAddr>() {
            let sa = SocketAddr::new(ip, 443);
            if TcpStream::connect_timeout(&sa, Duration::from_millis(650)).is_ok() {
                return Some(format!("{ip_str}:443"));
            }
        }
    }
    None
}

fn build_aether_args(want_h2: bool, api_addr: Option<&str>) -> Vec<String> {
    let mut args = vec![
        "--masque".to_string(),
        if want_h2 { "--h2" } else { "--h3" }.to_string(),
        "--fragment".to_string(),
    ];
    if let Some(addr) = api_addr.filter(|a| !a.trim().is_empty()) {
        args.push("--api-address".to_string());
        args.push(addr.to_string());
    }
    args.extend(
        [
            "--turbo",
            "--noize",
            "gfw",
            "-4",
            "--quick-reconnect",
        ]
        .iter()
        .map(|s| s.to_string()),
    );
    args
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

fn aether_work_dir_for_bucket(bucket: &str) -> PathBuf {
    let base = crate::storage::app_data_dir().join("hotaru_aether");
    let _ = std::fs::create_dir_all(&base);
    let dir = base.join(bucket);
    let _ = std::fs::create_dir_all(&dir);
    // Migrate legacy identity from base dir into per-network bucket if missing.
    let legacy_id = base.join("aether-masque.toml");
    let bucket_id = dir.join("aether-masque.toml");
    if !bucket_id.exists() && legacy_id.exists() {
        let _ = std::fs::copy(&legacy_id, &bucket_id);
    }
    dir
}

fn spawn_output_watcher<R: Read + Send + 'static>(
    reader: R,
    tunnel_ready: Arc<AtomicBool>,
    registration_failed: Arc<AtomicBool>,
    no_gateway_count: Arc<AtomicU32>,
) {
    std::thread::spawn(move || {
        let br = BufReader::new(reader);
        for line in br.lines().map_while(Result::ok) {
            let low = line.to_ascii_lowercase();
            if low.contains("error: api: registration")
                || low.contains("os error 103")
                || low.contains("connection reset")
            {
                registration_failed.store(true, Ordering::Relaxed);
            }
            if low.contains("no usable masque gateway found") {
                no_gateway_count.fetch_add(1, Ordering::Relaxed);
            }
            if low.contains("socks5 server listening")
                || low.contains("masque tunnel validated")
                || low.contains("selected masque gateway")
                || low.contains("tunnel established")
                || low.contains("gateway ready")
            {
                no_gateway_count.store(0, Ordering::Relaxed);
                tunnel_ready.store(true, Ordering::Relaxed);
            }
        }
    });
}

fn start_aether_inner(
    preferred_port: Option<u16>,
    network_key: &str,
    want_h2: bool,
    ready_timeout: Duration,
    allow_bootstrap_retry: bool,
) -> Result<u16, String> {
    let bin = find_aether_binary()
        .ok_or_else(|| format!("{} not found next to HotaruNet binary", bin_name()))?;
    let bucket = safe_net_bucket(network_key);

    let (port, work_dir, is_first_reg, ready_flag, reg_fail_flag, no_gw_counter) = {
        let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
        let alive = st
            .child
            .as_mut()
            .map(|c| c.try_wait().ok().flatten().is_none())
            .unwrap_or(false);
        let same_net = st.network_bucket == bucket || bucket == "default";
        let same_h2 = st.http2 == want_h2;
        if alive && same_net && same_h2 && st.tunnel_ready.load(Ordering::Relaxed) {
            return Ok(st.port);
        }
        if let Some(mut old) = st.child.take() {
            let _ = old.kill();
            let _ = old.wait();
        }

        let port = pick_free_loopback_port(preferred_port.unwrap_or(DEFAULT_AETHER_PORT));
        let work_dir = aether_work_dir_for_bucket(&bucket);
        let identity_file = work_dir.join("aether-masque.toml");
        let is_first_reg = !identity_file.exists();
        let api_addr = if is_first_reg {
            pick_reachable_warp_api_addr()
        } else {
            Some(format!("{}:443", WARP_API_CANDIDATE_IPS[0]))
        };
        let args = build_aether_args(want_h2, api_addr.as_deref());

        let ready_flag = Arc::new(AtomicBool::new(false));
        let reg_fail_flag = Arc::new(AtomicBool::new(false));
        let no_gw_counter = Arc::new(AtomicU32::new(0));

        let mut cmd = Command::new(&bin);
        cmd.current_dir(&work_dir)
            .env("HOME", &work_dir)
            .arg("--bind")
            .arg(format!("127.0.0.1:{port}"))
            .args(&args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        #[cfg(windows)]
        {
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("failed to spawn {}: {e}", bin_name()))?;
        if let Some(stdout) = child.stdout.take() {
            spawn_output_watcher(
                stdout,
                ready_flag.clone(),
                reg_fail_flag.clone(),
                no_gw_counter.clone(),
            );
        }
        if let Some(stderr) = child.stderr.take() {
            spawn_output_watcher(
                stderr,
                ready_flag.clone(),
                reg_fail_flag.clone(),
                no_gw_counter.clone(),
            );
        }

        st.child = Some(child);
        st.port = port;
        st.network_bucket = bucket.clone();
        st.http2 = want_h2;
        st.tunnel_ready = ready_flag.clone();
        st.registration_failed = reg_fail_flag.clone();
        st.no_gateway_count = no_gw_counter.clone();
        (
            port,
            work_dir,
            is_first_reg,
            ready_flag,
            reg_fail_flag,
            no_gw_counter,
        )
    };

    let started = Instant::now();
    let deadline = started + ready_timeout;
    let mut socks_bound = false;
    while Instant::now() < deadline {
        if !socks_bound {
            if TcpStream::connect_timeout(
                &SocketAddr::from(([127, 0, 0, 1], port)),
                Duration::from_millis(120),
            )
            .is_ok()
            {
                socks_bound = true;
            }
        }
        if socks_bound && ready_flag.load(Ordering::Relaxed) {
            return Ok(port);
        }
        // Fail fast if Aether repeatedly reports no usable MASQUE gateway on this ISP (~2s).
        if no_gw_counter.load(Ordering::Relaxed) >= 2 && started.elapsed() >= Duration::from_secs(2)
        {
            stop_aether();
            return Err("no usable masque gateway found on this network".to_string());
        }
        // Brand-new install SNI-RST fallback: seed bootstrap identity and retry once.
        if allow_bootstrap_retry
            && is_first_reg
            && (reg_fail_flag.load(Ordering::Relaxed)
                || (!ready_flag.load(Ordering::Relaxed)
                    && started.elapsed() >= Duration::from_millis(5_500)
                    && !work_dir.join("aether-masque.toml").exists()))
        {
            stop_aether();
            if let Some(toml) = bootstrap_masque_toml() { let _ = std::fs::write(work_dir.join("aether-masque.toml"), toml); }
            return start_aether_inner(
                Some(port),
                network_key,
                want_h2,
                Duration::from_secs(10),
                false,
            );
        }
        // Check if process exited prematurely.
        {
            let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
            if let Some(ref mut c) = st.child {
                if c.try_wait().ok().flatten().is_some() {
                    st.child = None;
                    return Err("aether process exited before becoming ready".to_string());
                }
            }
        }
        std::thread::sleep(Duration::from_millis(180));
    }

    if socks_bound {
        // SOCKS5 is bound; allow caller's live probe to verify whether traffic passes.
        return Ok(port);
    }
    stop_aether();
    Err("aether SOCKS5 listener did not become ready in time".to_string())
}

/// Start `aether` for a specific network key with optional HTTP/2 preference and fast-fail timeout.
pub fn start_aether_for_network(
    preferred_port: Option<u16>,
    network_key: &str,
    use_http2: Option<bool>,
    ready_timeout_ms: u64,
) -> Result<u16, String> {
    let want_h2 = use_http2.unwrap_or_else(|| is_http2_preferred_for_network(network_key));
    start_aether_inner(
        preferred_port,
        network_key,
        want_h2,
        Duration::from_millis(ready_timeout_ms.max(4_000)),
        true,
    )
}

/// Backward-compatible entry point using default network bucket.
pub fn start_aether(preferred_port: Option<u16>) -> Result<u16, String> {
    start_aether_for_network(preferred_port, "", None, 12_000)
}

pub fn stop_aether() {
    let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
    st.tunnel_ready.store(false, Ordering::Relaxed);
    if let Some(mut child) = st.child.take() {
        let _ = child.kill();
        let _ = child.wait();
    }
}

pub fn active_aether_port() -> Option<u16> {
    let mut st = state_lock().lock().unwrap_or_else(|p| p.into_inner());
    if let Some(ref mut child) = st.child {
        if child.try_wait().ok().flatten().is_none() {
            return Some(st.port);
        }
        st.child = None;
    }
    None
}

pub fn is_http2_active() -> bool {
    state_lock()
        .lock()
        .map(|s| s.http2)
        .unwrap_or(false)
}

/// Verify direct TCP/443 reachability to Telegram DC2 IPv4 (`149.154.167.51:443`) over a local
/// SOCKS5 proxy using `ATYP=0x01` (raw IPv4). Rejects Cloudflare Worker / XHTTP tunnels that allow
/// `api.telegram.org` HTTPS but silently block raw MTProto DC IPv4 (causing "Updating...").
pub fn probe_telegram_dc2_via_socks5(socks_port: u16, timeout_ms: u64) -> bool {
    let timeout = Duration::from_millis(timeout_ms.clamp(1_500, 6_000));
    let Ok(mut stream) =
        TcpStream::connect_timeout(&SocketAddr::from(([127, 0, 0, 1], socks_port)), timeout)
    else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));
    // SOCKS5 greeting: VER=5, NMETHODS=1, NO_AUTH=0
    if stream.write_all(&[0x05, 0x01, 0x00]).is_err() {
        return false;
    }
    let mut resp = [0u8; 2];
    if stream.read_exact(&mut resp).is_err() || resp != [0x05, 0x00] {
        return false;
    }
    // SOCKS5 CONNECT to 149.154.167.51:443 (Telegram DC2) with ATYP=0x01 (IPv4)
    let dc2 = Ipv4Addr::new(149, 154, 167, 51).octets();
    let port_be = 443u16.to_be_bytes();
    let req = [
        0x05, 0x01, 0x00, 0x01, dc2[0], dc2[1], dc2[2], dc2[3], port_be[0], port_be[1],
    ];
    if stream.write_all(&req).is_err() {
        return false;
    }
    let mut hdr = [0u8; 4];
    if stream.read_exact(&mut hdr).is_err() || hdr[0] != 0x05 || hdr[1] != 0x00 {
        return false;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{build_probe_config_json, create_aether_masque_profile};

    #[test]
    fn aether_masque_profile_builds_loopback_socks5_config() {
        let p = create_aether_masque_profile(10891);
        assert_eq!(p.guid, "hotaru_aether_masque");
        assert!(p.is_aether_masque());
        assert_eq!(p.server, "127.0.0.1");
        assert_eq!(p.server_port, 10891);
        let cfg = build_probe_config_json(&p, Some("Ethernet")).expect("probe json");
        let parsed: serde_json::Value = serde_json::from_str(&cfg).expect("valid json");
        let out0 = &parsed["outbounds"][0];
        assert_eq!(out0["protocol"], "socks");
        assert_eq!(out0["settings"]["address"], "127.0.0.1");
        assert_eq!(out0["settings"]["port"], 10891);
        assert!(
            out0["settings"].get("servers").is_none(),
            "Xray-core v26 rejects legacy socks settings.servers"
        );
        assert!(
            out0.get("streamSettings").is_none(),
            "loopback SOCKS5 outbound must never bind to a physical NIC"
        );
    }

    #[test]
    fn safe_net_bucket_sanitizes_and_defaults() {
        assert_eq!(safe_net_bucket(""), "default");
        assert_eq!(safe_net_bucket("Wi-Fi / Home:5G"), "wi_fi___home_5g");
        assert!(safe_net_bucket(&"a".repeat(64)).len() <= 32);
    }

    #[test]
    fn build_aether_args_switches_h3_and_h2_with_fragment() {
        let h3 = build_aether_args(false, Some("162.159.135.42:443"));
        assert!(h3.contains(&"--h3".to_string()));
        assert!(h3.contains(&"--fragment".to_string()));
        assert!(h3.contains(&"162.159.135.42:443".to_string()));
        let h2 = build_aether_args(true, None);
        assert!(h2.contains(&"--h2".to_string()));
        assert!(!h2.contains(&"--api-address".to_string()));
    }
}
