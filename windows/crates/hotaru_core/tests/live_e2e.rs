use std::path::PathBuf;
use std::process::{Child, Command};
use std::time::Duration;

use hotaru_core::ipc::{send_pipe_request, IpcRequest, IpcResponse};
use hotaru_core::proxy_win::{current_system_proxy, disable_system_proxy};
use hotaru_core::storage::TunnelMode;
use hotaru_core::{HotaruEngine};

fn win_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap()
        .parent()
        .unwrap()
        .to_path_buf()
}

struct ChildGuard(Option<Child>);
impl Drop for ChildGuard {
    fn drop(&mut self) {
        if let Some(mut c) = self.0.take() {
            let _ = c.kill();
            let _ = c.wait();
        }
    }
}

struct ProxyRestoreGuard;
impl Drop for ProxyRestoreGuard {
    fn drop(&mut self) {
        let _ = disable_system_proxy();
    }
}

#[tokio::test]
#[ignore = "Live IPC test spawning hotaru_service.exe"]
async fn live_pipe_ipc_service_auth_and_shutdown() {
    let root = win_root();
    let svc_bin = root.join("bin").join("hotaru_service.exe");
    assert!(
        svc_bin.exists(),
        "hotaru_service.exe not found at {}",
        svc_bin.display()
    );

    let pipe_name = format!(r"\\.\pipe\HotaruE2E_{}", std::process::id());
    let token = "e2e-test-session-token-0123456789abcdef";

    let child = Command::new(&svc_bin)
        .args(["--elevated-pipe", &pipe_name, "--token", token])
        .spawn()
        .expect("spawn hotaru_service.exe");
    let mut guard = ChildGuard(Some(child));

    // Wait briefly for the Named Pipe server to initialize.
    let mut ready = false;
    for _ in 0..30 {
        match send_pipe_request(
            &pipe_name,
            &IpcRequest::Ping {
                token: "wrong-token".to_string(),
            },
        )
        .await
        {
            Ok(IpcResponse::Err { message }) => {
                assert!(
                    message.to_ascii_lowercase().contains("unauthorized"),
                    "expected Unauthorized error, got: {message}"
                );
                ready = true;
                break;
            }
            Ok(other) => panic!("unexpected response for invalid token: {other:?}"),
            Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
        }
    }
    assert!(ready, "Named Pipe server did not become ready in time");

    let ping_ok = send_pipe_request(
        &pipe_name,
        &IpcRequest::Ping {
            token: token.to_string(),
        },
    )
    .await
    .expect("valid token Ping");
    match ping_ok {
        IpcResponse::Ok { snapshot } => {
            assert_eq!(snapshot.state, "idle");
            assert!(!snapshot.is_running);
        }
        other => panic!("unexpected Ping response: {other:?}"),
    }

    let status_ok = send_pipe_request(
        &pipe_name,
        &IpcRequest::Status {
            token: token.to_string(),
        },
    )
    .await
    .expect("Status IPC");
    assert!(matches!(status_ok, IpcResponse::Ok { .. }));

    let shutdown_ok = send_pipe_request(
        &pipe_name,
        &IpcRequest::Shutdown {
            token: token.to_string(),
        },
    )
    .await
    .expect("Shutdown IPC");
    assert!(matches!(shutdown_ok, IpcResponse::Ok { .. }));

    let mut exited = false;
    if let Some(child_ref) = guard.0.as_mut() {
        for _ in 0..20 {
            if let Ok(Some(st)) = child_ref.try_wait() {
                assert!(st.success(), "hotaru_service.exe exited with {st:?}");
                exited = true;
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    }
    assert!(exited, "hotaru_service.exe did not exit after Shutdown");
    guard.0.take();
}

#[tokio::test]
#[ignore = "Live network test connecting System Proxy and verifying HTTP traffic + clean restore"]
async fn live_system_proxy_connect_traffic_and_restore() {
    let root = win_root();
    let dll = root.join("bin").join("libhotarucore.dll");
    assert!(dll.exists(), "libhotarucore.dll missing at {}", dll.display());
    std::env::set_var("HOTARU_CORE_DLL", &dll);

    let _restore_guard = ProxyRestoreGuard;
    let (init_enable, init_srv, _) = current_system_proxy().expect("read initial registry proxy");
    assert_eq!(init_enable, 0, "Registry ProxyEnable must start cleanly at 0");

    let engine = HotaruEngine::new();
    let snap_before = engine.snapshot().await;
    println!(
        "[E2E] Network: {} | MTU={} | initial pool={}",
        snap_before.network_summary_en, snap_before.mtu, snap_before.pool_count
    );

    let connected = engine
        .connect(TunnelMode::SystemProxy, false)
        .await
        .expect("HotaruEngine SystemProxy connect");
    assert!(connected.is_running, "expected engine to be running");
    assert_eq!(connected.state, "connected");
    println!(
        "[E2E] Connected! pool={} ping_ms={} mode={:?} socks={} http={}",
        connected.pool_count, connected.ping_ms, connected.mode, connected.socks_port, connected.http_port
    );

    let (enabled, server, _) = current_system_proxy().expect("read active registry proxy");
    assert_eq!(enabled, 1, "ProxyEnable should be 1 while connected");
    assert_eq!(
        server.as_deref(),
        Some(format!("127.0.0.1:{}", connected.http_port).as_str()),
        "ProxyServer mismatch"
    );

    // Send real HTTP/HTTPS traffic through HotaruNet's local HTTP proxy port
    let proxy_url = format!("http://127.0.0.1:{}", connected.http_port);
    let client = reqwest::Client::builder()
        .proxy(reqwest::Proxy::all(&proxy_url).expect("proxy builder"))
        .timeout(Duration::from_secs(15))
        .build()
        .expect("reqwest proxy client");

    let resp = client
        .get("https://cp.cloudflare.com/generate_204")
        .send()
        .await
        .expect("proxied HTTPS generate_204");
    assert!(
        resp.status().as_u16() == 204 || resp.status().is_success(),
        "unexpected proxied HTTP status: {}",
        resp.status()
    );
    println!("[E2E] Proxied HTTP check status={}", resp.status());

    tokio::time::sleep(Duration::from_millis(500)).await;
    let snap_after = engine.snapshot().await;
    println!(
        "[E2E] Traffic counters: down={} B, up={} B",
        snap_after.down_bytes, snap_after.up_bytes
    );

    engine.disconnect().await.expect("clean disconnect");
    let (restored_enable, restored_srv, _) =
        current_system_proxy().expect("read restored registry proxy");
    assert_eq!(restored_enable, 0, "ProxyEnable must be restored to 0");
    assert!(
        restored_srv == init_srv || restored_srv.is_none(),
        "ProxyServer should be restored or cleaned up, got: {restored_srv:?} (init={init_srv:?})"
    );
}

#[tokio::test]
#[ignore = "Live network test connecting NoProxy mode and verifying local SOCKS5/HTTP traffic with untouched system proxy"]
async fn live_no_proxy_connect_leaves_registry_clean_and_proxies_traffic() {
    let root = win_root();
    let dll = root.join("bin").join("libhotarucore.dll");
    assert!(dll.exists(), "libhotarucore.dll missing at {}", dll.display());
    std::env::set_var("HOTARU_CORE_DLL", &dll);

    let (init_enable, init_srv, _) = current_system_proxy().expect("read initial registry proxy");

    let engine = HotaruEngine::new();
    let connected = engine
        .connect(TunnelMode::NoProxy, false)
        .await
        .expect("HotaruEngine NoProxy connect");
    assert!(connected.is_running, "expected engine to be running in NoProxy");
    assert_eq!(connected.mode, TunnelMode::NoProxy);
    assert_eq!(connected.listen_ip, "127.0.0.1");
    assert!(connected.socks_port >= 10808);
    assert!(connected.http_port > 0);
    println!(
        "[E2E NoProxy] Active endpoints: socks={}:{} http={}:{} pool={} ping={}ms",
        connected.listen_ip,
        connected.socks_port,
        connected.listen_ip,
        connected.http_port,
        connected.pool_count,
        connected.ping_ms
    );

    let (during_enable, during_srv, _) = current_system_proxy().expect("read registry during NoProxy");
    assert_eq!(during_enable, init_enable, "NoProxy must leave ProxyEnable untouched");
    assert_eq!(during_srv, init_srv, "NoProxy must leave ProxyServer untouched");

    // 1. Verify external tool (curl.exe) works via SOCKS5 local IP & port
    let socks_arg = format!("127.0.0.1:{}", connected.socks_port);
    let curl_out = Command::new("curl.exe")
        .args([
            "-sS",
            "-o",
            "NUL",
            "-w",
            "%{http_code}",
            "--max-time",
            "15",
            "--socks5-hostname",
            &socks_arg,
            "https://cp.cloudflare.com/generate_204",
        ])
        .output()
        .expect("run curl.exe via SOCKS5");
    let curl_code = String::from_utf8_lossy(&curl_out.stdout).trim().to_string();
    assert!(
        curl_out.status.success() && (curl_code == "204" || curl_code == "200"),
        "curl SOCKS5 check failed: status={:?}, http_code={curl_code}, stderr={}",
        curl_out.status,
        String::from_utf8_lossy(&curl_out.stderr)
    );
    println!("[E2E NoProxy] SOCKS5 ({socks_arg}) curl HTTP status={curl_code}");

    // 2. Verify HTTP CONNECT local IP & port works via reqwest
    let http_url = format!("http://127.0.0.1:{}", connected.http_port);
    let http_client = reqwest::Client::builder()
        .proxy(reqwest::Proxy::all(&http_url).expect("http proxy builder"))
        .timeout(Duration::from_secs(15))
        .build()
        .expect("reqwest http client");
    let resp2 = http_client
        .get("https://cp.cloudflare.com/generate_204")
        .send()
        .await
        .expect("HTTP proxy HTTPS generate_204");
    assert!(
        resp2.status().as_u16() == 204 || resp2.status().is_success(),
        "unexpected HTTP proxy status: {}",
        resp2.status()
    );
    println!("[E2E NoProxy] HTTP ({http_url}) check status={}", resp2.status());

    engine.disconnect().await.expect("clean disconnect");
    let (after_enable, after_srv, _) = current_system_proxy().expect("read registry after disconnect");
    assert_eq!(after_enable, init_enable);
    assert_eq!(after_srv, init_srv);
}

#[tokio::test]
#[ignore = "Live v2.3.45 E2E test verifying live Per-App Direct routing, Switch Route, and fast Warm Reconnect"]
async fn live_v2345_warm_reconnect_and_switch_route() {
    let root = win_root();
    let dll = root.join("bin").join("libhotarucore.dll");
    assert!(dll.exists(), "libhotarucore.dll missing at {}", dll.display());
    std::env::set_var("HOTARU_CORE_DLL", &dll);

    let engine = HotaruEngine::new();
    let prev_gaming = engine.settings().gaming_mode;
    println!("[v2.3.45 E2E] initial persisted gaming_mode={prev_gaming}");
    if prev_gaming {
        engine.set_gaming_mode(false);
    }
    let _ = engine.set_direct_apps(false, Vec::new()).await;

    // 1. Initial connect (NoProxy so host system proxy is completely untouched)
    let c1 = engine
        .connect(TunnelMode::NoProxy, false)
        .await
        .expect("initial NoProxy connect");
    assert!(c1.is_running);
    println!(
        "[v2.3.45 E2E] Initial connect: remark='{}' ping={}ms",
        c1.active_remark,
        c1.ping_ms,
    );

    // 2. Live Per-App Direct Bypass proof (`curl.exe` -> `direct` vs `proxy`)
    let socks_c1 = format!("127.0.0.1:{}", c1.socks_port);
    let ip_via_vpn = Command::new("curl.exe")
        .args(["-sS", "--max-time", "10", "--socks5-hostname", &socks_c1, "https://api.country.is"])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default();
    let s_direct = engine
        .set_direct_apps(true, vec!["curl.exe".to_string()])
        .await
        .expect("set_direct_apps on");
    assert!(s_direct.direct_apps_enabled);
    let ip_via_direct_app = Command::new("curl.exe")
        .args(["-sS", "--max-time", "10", "--socks5-hostname", &socks_c1, "https://api.country.is"])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default();
    println!(
        "[v2.3.45 E2E] Per-App Direct check via Xray: normal={ip_via_vpn} | curl.exe bypassed={ip_via_direct_app}"
    );
    if !ip_via_vpn.is_empty() && !ip_via_direct_app.is_empty() {
        assert_ne!(
            ip_via_vpn, ip_via_direct_app,
            "curl.exe in Direct Apps must exit via direct ISP IP rather than VPN egress IP"
        );
    }
    let s_off = engine
        .set_direct_apps(false, Vec::new())
        .await
        .expect("set_direct_apps off");
    assert!(!s_off.direct_apps_enabled);

    // 3. Live Switch Route in-place without dropping tunnel
    let c2 = engine.switch_route().await.expect("live switch_route");
    assert!(c2.is_running);
    assert_ne!(
        c1.active_remark, c2.active_remark,
        "switch_route should move to a different verified server"
    );
    println!(
        "[v2.3.45 E2E] Switched route in-place: '{}' -> '{}' ({}ms)",
        c1.active_remark, c2.active_remark, c2.ping_ms
    );

    // Verify SOCKS5 still routes real HTTPS traffic after in-place switch_route
    let socks_arg = format!("127.0.0.1:{}", c2.socks_port);
    let curl_out = Command::new("curl.exe")
        .args([
            "-sS",
            "-o",
            "NUL",
            "-w",
            "%{http_code}",
            "--max-time",
            "15",
            "--socks5-hostname",
            &socks_arg,
            "https://cp.cloudflare.com/generate_204",
        ])
        .output()
        .expect("curl after switch_route");
    let code = String::from_utf8_lossy(&curl_out.stdout).trim().to_string();
    assert!(
        curl_out.status.success() && (code == "204" || code == "200"),
        "SOCKS5 after switch_route failed: code={code}"
    );

    // 4. Disconnect and test Warm Fast-Reconnect speed
    engine.disconnect().await.expect("disconnect before warm reconnect");
    let t_warm = std::time::Instant::now();
    let c3 = engine
        .connect(TunnelMode::NoProxy, false)
        .await
        .expect("warm reconnect");
    let warm_ms = t_warm.elapsed().as_millis();
    assert!(c3.is_running);
    println!(
        "[v2.3.45 E2E] Warm Fast-Reconnect completed in {} ms (remark='{}', ping={}ms)",
        warm_ms, c3.active_remark, c3.ping_ms
    );
    assert!(
        warm_ms < 4500,
        "Warm Fast-Reconnect took too long: {warm_ms} ms"
    );

    engine.disconnect().await.expect("final clean disconnect");
    if prev_gaming {
        engine.set_gaming_mode(true);
    }
}
