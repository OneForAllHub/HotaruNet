# HotaruNet for Windows

Autonomous, censorship-resistant Windows client mirroring the Android **HotaruNet Smart Auto-Pilot** architecture (`System Proxy` + `Wintun TUN Mode`), hardened against reverse engineering and network sniffing.

## Architecture Overview

- **`go_core/` (`libhotarucore.dll`)**: Go `xray-core` + `Wintun` + `gVisor` TUN engine compiled with `garble` obfuscation (`-buildmode=c-shared -trimpath -ldflags="-s -w"`). Receives Xray configuration **strictly in RAM** and zeroes buffers immediately—never writes `config.json` or launches an external `xray.exe`.
- **`crates/hotaru_guard/`**: Build-time scrambled 12-entry secret vault (`build.rs` reads `HOTARU_TELEMETRY_SECRET` at compile time), Win32 anti-debug/anti-inject checks (`IsDebuggerPresent`, `CheckRemoteDebuggerPresent`, `NtQueryInformationProcess`, `K32EnumProcessModules`), `zeroize` memory wiping, and AES-256-GCM feed decryption. The encrypted feed is read from the public, Iran-accessible jsDelivr/raw GitHub CDN; there is no GitHub token in the client.
- **`crates/hotaru_core/`**:
  - **Anti-Sniff HTTP (`crypto_http.rs`)**: `reqwest` + `rustls` + embedded Mozilla `webpki-roots` (`no_proxy`, ignores Windows OS Root Certificate Store) so tools like Fiddler, Charles, or mitmproxy cannot intercept feeds or telemetry.
  - **Smart Auto-Pilot (`smart_engine.rs`)**: Stage 1 concurrent TCP sweep (`IP_UNICAST_IF` physical-NIC binding during TUN failover), stratified transport waves (`REALITY_VISION`, `XHTTP`, `WS_TLS`, `HYSTERIA2`, `GRPC`, `MULTI_PROTO`), in-memory 32 KiB Xray throughput verification, and `CloudRecovery`. WireGuard/WARP, MASQUE and Outline were removed; Hysteria2 is supported.
  - **Live Watchdog (`watchdog.rs` & `health_policy.rs`)**: 5s 204 checks, 35s 32 KiB download speed checks (`64 KB/s` threshold), seamless in-memory `reload_core` failover.
  - **System Proxy (`proxy_win.rs`)**: Zero-UAC `HKCU` Internet Settings + `InternetSetOptionW`, with DPAPI-encrypted state backup and crash recovery.
  - **TUN Mode (`tun_win.rs` & `ipc.rs`)**: Wintun + Xray WFP DNS/IPv6 leak blocking (`autoSystemWfpBlockLeak`), launched via `hotaru_service.exe` over an ACL-restricted + 256-bit token-authenticated Named Pipe.
- **`crates/hotaru_desktop/` (`HotaruNet.exe`)**: Tauri 2 Cyber-Anime UI matching Android `MinimalVpnHome` (bilingual `FA / EN` RTL & LTR, Cyber Torii Gate, floating fireflies, System Proxy / TUN switcher, System Tray icon, DevTools disabled in Release, zero raw server IPs or secrets exposed to WebView).

## Build Instructions

```powershell
# Ensure HOTARU_TELEMETRY_SECRET is set in the environment.
# It must match Supabase APP_HMAC_SECRET. The feed is public/encrypted and needs
# no client token. Do not put secrets in tracked files.
cd windows
.\build_windows.ps1
```

Outputs staged in `windows/bin/`:
- `HotaruNet.exe`
- `hotaru_service.exe`
- `libhotarucore.dll`
- `WebView2Loader.dll`
- `wintun.dll`
- `assets/geoip.dat`, `assets/geosite.dat`

## Unsigned Windows Builds & SmartScreen

HotaruNet is an open-source, community-maintained project without a commercial EV code-signing certificate. Windows Defender SmartScreen may display *"Windows protected your PC / Unknown publisher"* on first launch. Users can verify binary integrity via the SHA-256 checksums published on GitHub Releases and click **More info** → **Run anyway**.
