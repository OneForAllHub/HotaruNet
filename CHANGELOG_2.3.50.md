# HotaruNet v2.3.50 Release Notes

**Release Date:** 2026-12-21  
**Platforms:** Android 7.0–15 (`API 24–35`), Windows 10/11 (x64 Portable), Linux (x86_64 `.deb` / `.tar.gz`)

---

## Highlights (Android, Windows & Linux Parity)

### 🚀 Fixed YouTube Loading, Slow Speeds & Half-Loaded Pages
- **Block All Inbound QUIC (`udp:443`):** Previously only 6 DNS IPs were blocked on `udp:443`, allowing browsers and YouTube to switch to HTTP/3 over UDP which stalls mid-page on TCP-based V2Ray nodes. All inbound `udp:443` is now blocked cleanly so HTTP/2 over TCP runs reliably without affecting outbound Hysteria2 QUIC connections.
- **Contiguous 64 KiB Throughput Probing + 3.5s Mid-Body Stall Guard:** Replaced micro-chunk range tests (which hid Iranian ISP 30–50 KiB DPI cuts) with contiguous single-stream **64 KiB** downloads and a **3.5-second mid-body stall timeout** on Android (`HotaruTunnelProbe.kt`) and Windows/Linux (`go_core/core_manager.go`).
- **Dual YouTube Reachability Verification:** Candidate selection and live watchdogs verify both `www.youtube.com/generate_204` and `i.ytimg.com/generate_204` (fallback `redirector.googlevideo.com/report_mapping`), triggering immediate failover if YouTube is blocked or restricted.
- **DoH + TCP DNS & FakeDNS:** Upgraded DNS to `https://1.1.1.1/dns-query`, `tcp://1.1.1.1`, `tcp://8.8.8.8` and enabled FakeDNS (`198.18.0.0/15`) for Android VPN and desktop TUN modes.

### 🧹 Reverted `2.3.49` Experimental Bloat (Split Tunnel Preserved)
- Removed the 45s `PostConnectGate` delay, in-app Speedtest modal, `WarmWinnerEntry` caches, and experimental multi-range micro-chunk selectors on **both Android and Desktop**.
- **Kept Split Tunnel intact** across Android (`Off` / `Only selected` / `All except selected` + soft-apply) and Desktop (`System Proxy` / `No Proxy` / `TUN`).
- Enforced strict **V2Ray-only** protocol policy (`VLESS`, `VMess`, `Trojan`, `Shadowsocks AEAD/2022`, `Hysteria2`) across Android and Desktop (rejected `WireGuard/WARP`, `AmneziaWG`, `MASQUE`, `Outline/ssconf`).

### 🔄 Automatic Xray Core & Geo Routing Asset Updates
- **On-Device Weekly Geo Updater:** Android (`HotaruCoreAutoUpdater.kt`) and Desktop (`geo_updater.rs`) automatically download updated `geoip.dat` / `geosite.dat` weekly via the active tunnel or Iran-accessible jsDelivr CDN using atomic temp-file replacement.
- **Scheduled CI Core Workflows:** Added `.github/workflows/update-android-core.yml` (Android `libv2ray.aar` + geo assets) and `.github/workflows/update-desktop-core.yml` (Desktop `github.com/xtls/xray-core`).

### 🐧 Linux System Proxy Improvement
- Added **KDE Plasma** (`kwriteconfig6` / `kwriteconfig5`) support alongside GNOME (`gsettings`) in `proxy_win.rs`.

### ⏱ Scan Budget & MEmu Verification
- Increased `SCAN_TOTAL_BUDGET_MS` to **75s** and stopped `RealPingSweep` early once 8 real-responsive nodes are found; placed **Cloudflare 32 KiB** first in Wave 1.
- Verified live on **MEmu (`x86_64`)**: connected to `VLESS REALITY • Vision`, contiguous 64 KiB stream (`65536 bytes` in `420ms`, `~156 KB/s`), `yt=true`, live geo asset sync (`geoip.dat` 16.7 MB, `geosite.dat` 11.9 MB), and clean Split Tunnel dialog.
