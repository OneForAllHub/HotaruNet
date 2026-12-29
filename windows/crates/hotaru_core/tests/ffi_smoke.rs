use hotaru_core::config::{build_probe_config_json, parse_uri};
use hotaru_core::ffi_core::CoreLibrary;
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

#[test]
fn loads_go_xray_dll_and_starts_stops_in_memory() {
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let win_root = manifest.parent().unwrap().parent().unwrap();
    let dll_path = win_root.join("bin").join("libhotarucore.dll");
    if !dll_path.exists() {
        // Fallback path if not yet staged in bin/
        let fallback = win_root.join("go_core").join("build").join("libhotarucore.dll");
        assert!(fallback.exists(), "libhotarucore.dll should exist for FFI smoke test");
        run_smoke(&fallback, win_root);
        return;
    }
    run_smoke(&dll_path, win_root);
}

fn run_smoke(dll_path: &Path, win_root: &Path) {
    let lib = CoreLibrary::load_from(dll_path).expect("load libhotarucore.dll");
    let assets_dir = win_root.join("bin").join("assets");
    if assets_dir.exists() {
        lib.init_env(&assets_dir).expect("init_env");
    }

    let (_, _, running_before) = lib.query_traffic();
    assert!(!running_before);

    // Ephemeral loopback SOCKS + freedom outbound entirely in RAM
    let cfg = Zeroizing::new(
        r#"{
            "log": {"loglevel": "none"},
            "stats": {},
            "inbounds": [{
                "tag": "socks",
                "listen": "127.0.0.1",
                "port": 28088,
                "protocol": "socks",
                "settings": {"auth": "noauth", "udp": false}
            }],
            "outbounds": [{
                "tag": "proxy",
                "protocol": "freedom"
            }]
        }"#
        .to_string(),
    );

    lib.start_core(cfg).expect("start_core in memory");
    let (_, _, running_after) = lib.query_traffic();
    assert!(running_after, "core should report running");

    // Failed reload must not kill the currently active Xray instance.
    assert!(lib.reload_core(Zeroizing::new("{invalid-json".to_string())).is_err());
    let (_, _, still_running) = lib.query_traffic();
    assert!(still_running, "failed reload must preserve running core");

    // Verify excluded Outline/ssconf remain rejected, while Universal Multi-Protocol accepts WG/AWG/Hy2/VLESS/Trojan/SS.
    assert!(
        parse_uri("ssconf://example.com/key.json#Outline").is_none(),
        "ssconf URI must be rejected"
    );

    // Verify real Xray 26 JSON acceptance via StartCore (start+stop cleanly, no network needed).
    for uri in [
        "wireguard://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D@162.159.192.1:2408?address=172.16.0.2/32&publickey=bmXOC%2BF1FxEMF9dyiK2H5%2F1SUtzH0JuVo51h2wPfgyo%3D&mtu=1280#Warp",
        "hy2://user:pass@203.0.113.20:8443?sni=example.com&obfs=salamander&obfs-password=ssec&mport=20000-20050#Hy2",
        "trojan://user:pw@203.0.113.21:443?sni=example.com&flow=xtls-rprx-vision#Trojan",
        "vless://11111111-1111-1111-1111-111111111111@203.0.113.22:443?security=reality&sni=www.google.com&fp=chrome&pbk=bmXOC-F1FxEMF9dyiK2H5_1SUtzH0JuVo51h2wPfgyo&sid=01&type=xhttp&path=%2Fapi#Xhttp",
        "ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpzZWNyZXQ=@203.0.113.23:8388#ShadowsocksAEAD",
    ] {
        let item = parse_uri(uri).expect("parse protocol URI");
        let probe_cfg = build_probe_config_json(&item, None).expect("build outbound json");
        lib.start_core(probe_cfg)
            .unwrap_or_else(|e| panic!("Xray 26 failed to load outbound for {uri}: {e}"));
    }

    lib.stop_core();
    let (_, _, running_stopped) = lib.query_traffic();
    assert!(!running_stopped, "core should report stopped after stop_core");

    // Verify FFI HotaruProbeOutboundTwoPhase end-to-end across Rust -> Go DLL -> HTTP keep-alive
    let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind loopback test http");
    let addr = listener.local_addr().unwrap();
    let accept_count = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let accept_c = accept_count.clone();
    let srv_handle = std::thread::spawn(move || {
        use std::io::{Read, Write};
        if let Ok((mut stream, _)) = listener.accept() {
            accept_c.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let _ = stream.set_read_timeout(Some(std::time::Duration::from_secs(4)));
            let mut buf = [0u8; 4096];
            for (path_tag, size) in [("wave", 16384usize), ("sustained", 32768usize)] {
                let mut filled = 0usize;
                while filled < buf.len() {
                    match stream.read(&mut buf[filled..]) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            filled += n;
                            if buf[..filled].windows(4).any(|w| w == b"\r\n\r\n") {
                                break;
                            }
                        }
                    }
                }
                let _ = path_tag;
                let hdr = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {size}\r\nConnection: keep-alive\r\n\r\n"
                );
                let _ = stream.write_all(hdr.as_bytes());
                let body = vec![b'X'; size];
                let _ = stream.write_all(&body);
                let _ = stream.flush();
            }
        }
    });

    let probe_cfg = Zeroizing::new(
        r#"{"log":{"loglevel":"none"},"outbounds":[{"tag":"proxy","protocol":"freedom"}]}"#
            .to_string(),
    );
    let url_w = format!("http://127.0.0.1:{}/wave", addr.port());
    let url_s = format!("http://127.0.0.1:{}/sustained", addr.port());
    let two = lib
        .probe_outbound_two_phase(probe_cfg, &url_w, 16_384, 4000, &url_s, 32_768, 4000)
        .expect("HotaruProbeOutboundTwoPhase symbol must exist in rebuilt libhotarucore.dll");
    assert!(two.wave.valid_payload && two.wave.bytes == 16_384);
    assert!(two.sustained.valid_payload && two.sustained.bytes == 32_768);
    let _ = srv_handle.join();
    assert_eq!(
        accept_count.load(std::sync::atomic::Ordering::SeqCst),
        1,
        "two-phase probe must reuse 1 TCP socket over keep-alive"
    );
}
