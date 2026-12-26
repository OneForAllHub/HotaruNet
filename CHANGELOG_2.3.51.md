# HotaruNet v2.3.51

## Highlights
- **Desktop Core Compatibility**: Migrated VLESS, VMess, Trojan, and Shadowsocks outbounds to flat `settings` for Xray-core v26.12.22 (`patterniha/xray-core`).
- **Startup 0% → 100% Smart Network Scan**: Locks Connect until initial verification completes and connects immediately to a verified healthy server.
- **Faster Multi-Threaded Speed Probing**: 6-worker staged download probing (`128 KB → 256 KB → 512 KB`), unfragmented-first TLS probing, and YouTube reachability verification.
- **Windows Proxy & Service Stability**:
  - Removed unverified fallback connections that set System Proxy on dead routes.
  - Proper PAC (`AutoConfigURL`) backup and restore on connect/disconnect.
  - Preserves existing user local proxies (`127.0.0.1`) during disconnect and recovery.
  - IPC protocol versioning and handoff of verified startup-scan winner to TUN service.
- **Linux Desktop Proxy**: Accurate GNOME/KDE backup & restore and clean error messaging when desktop proxy schemas are unavailable.
- **Android Compatibility**: Restored `minSdkVersion 24` (`patterniha/xray-core v26.12.22`) native library to prevent startup crashes on Android 7–9 devices.

## Bug Fixes & Stability Improvements
- **Android Fresh-Install `geoip-only-cn-private.dat` Fix (`CoreConfigManager.kt`)**: Guarded `ext:geoip-only-cn-private.dat:*` and `geoip:*` rewrites on asset existence; expands `geoip:private` to inline RFC1918/private CIDRs (`10.0.0.0/8`, `127.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.168.0.0/16`, `::1/128`, `fc00::/7`, `fe80::/10`) when `.dat` files are not yet downloaded, preventing `rc=23` startup errors on fresh installs.
- **GitHub Scanner Xray 26.12.22 Outbound Migration (`server_hub/xray_probe.py`)**: Migrated VLESS, VMess, Trojan, and Shadowsocks outbounds from removed `settings.vnext`/`settings.servers` to flat `settings`, fixing the `rc=23` startup crash that previously dropped the feed to only 3 `hysteria2` nodes and restoring 80+ verified multi-protocol nodes (`VLESS`, `Shadowsocks`, `Hysteria2`). Added single-pass `stderr` outbound-tag eviction in `run_xray_batch_probe` and ephemeral-runner `previous_feed_count` overwrite protection in `server_hub/collector.py`.
- **Android Failover Clock-Domain Fix (`HotaruSmartEngine.kt`)**: Unified `monotonicNowMs()` onto `android.os.SystemClock.elapsedRealtime()` so device deep sleep no longer triggers immediate 8–30ms cancellation of failover probe batches.
- **Android & Desktop Variant Preservation on Failover**: `switchToNextVerifiedServer` (Android) and `reverify_candidates_for_failover` / `commit_winners` (Windows/Linux `smart_engine.rs`) now preserve and apply winning Stage-2 variants (`fp=random`, `frag`, Clean-IP override) instead of dropping them on failover.
- **Android & Desktop Scoped TLS Fragmentation**: Auto-enabled `frag` (`finalmask.tcp`) is strictly scoped to winning `frag` variants and automatically cleared when switching to non-fragment nodes, without overriding manual user settings.
- **Android Stage-2 Scanner Fixes (`HotaruSmartEngine.kt`)**: Added `frag` (`finalmask.tcp`) variant to `TLS_VARIANTS`, fixed Cloudflare Clean-IP detection/patching for Xray 26.12.22 flat `settings.address`, and added `cdn.jsdelivr.net` fallback in `runStagedProbeOnPort`.
- **Cross-Platform UI Cleanup**: Removed connected country / flag display from the active connection pill across Android, Windows, and Linux (`VLESS REALITY • Vision` only).
- **Security & Leak Hardening**: Redacted SOCKS5 credentials in `TProxyService.kt` logcat, added SOCKS5 domain-length bounds checks in `HotaruTunnelProbe.kt`, null-safe `builder.establish()` in `CoreVpnService.kt`, reused `NetworkMonitor` coroutine scope with lock guards, and added `RLock` around `StateDB` operations in `server_hub/state_db.py`.
- **AllowInsecure URI Compatibility**: Preserved `allowInsecure=1`/`true` URI acceptance across Android, Rust, and Python hub while omitting the removed JSON key for Xray 26 compatibility, and added `allowInsecureCount` reporting to Telegram status (`V2RAYMMSBOT`).
- **Windows Release Packaging & Dead-Code Cleanup**: Removed obsolete dead code from `smart_engine.rs` (0 compiler warnings in `hotaru_core`), cleaned stale artifacts from `windows/bin/`, and added `windows/build_release.ps1` for deterministic single-step staging.
