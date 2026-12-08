# HotaruNet 2.3.48 — Release Notes (2026-12-08)

`v2.3.48` eliminates route-selection stalls, false speed readings, disconnect/reconnect races, and JSON/URI parser failures across both **Android** and **Windows**, delivering sub-5s cold connect, instant hot-backup route switching, and accurate sustained-throughput monitoring.

---

## Android (`versionCode 791` → `4000791`)

- **Zero-Stall Finalist Probing (`Channel` + Grace Window):** Replaced blocking `awaitAll()` across finalist sweeps in `HotaruSmartEngine` with non-blocking channel collection + a tight grace window (`1100–1900ms`), cutting cold selection from ~19s stalls down to ~4–5s and ensuring interrupted loser probes never pollute the blacklist (`CancellationException` preserved).
- **Accurate Tunnel Speed Probing (`HotaruTunnelProbe`):** Raised initial connectivity timeout to `4200ms`, capped per-session sustained probing at `6000ms` to avoid double-stalls, rejected truncated chunked/Content-Length reads (`partialFailure`), and prevented coalesced small-packet reads from inflating wire throughput (`floorSmallWireMs`).
- **Clean Multi-Protocol Parsing & Config Building:**
  - Enforced strict V2Ray-only policy in `ShadowsocksFmt` (explicitly rejecting `ssconf://` and Outline parameters).
  - Fixed `VlessFmt` / `VmessFmt` / `TrojanFmt` port validation and safe `XHTTP` `extra={"xmux":{...}}` URI preservation (`URI_REGEX`, `trimExtractedUriSuffix`, `Utils.fixIllegalUrl`) — eliminating `EOFException` errors on XHTTP+REALITY nodes.
  - Replaced `fakedns` entries inside speedtest DNS configs, fixed `JsonParser` handling for `extra` / `finalMask`, and removed forced `tcpFastOpen` in Gaming Mode.
- **Instant Failover, HotPrewarm & UI State Sync:**
  - Serialized `Switch Route`, failover, and watchdog switching under `failoverMutex`; made `stopCoreLoop()` non-blocking; synchronized session blacklist and `runtimeSocksPort` across processes via MMKV; preserved matching GUIDs on subscription commits; fixed `prewarmHotBackupQueue` rerun & empty-queue hydration; and reset connecting spinner cleanly on VPN cancel/permission denial.

---

## Windows (`v2.3.48`)

- **Atomic Go Core Reload & Exact Payload Verification (`core_manager.go`):**
  - Serialized `ReloadCore` teardown + restart + counter restoration atomically under `m.mu` via `startCoreLocked`, eliminating leaked zombie cores/Wintun adapters on rapid disconnect.
  - Fixed shared asset-reader race with `sync.Once` + `atomic.Value` and rejected incomplete `< maxBytes` / `< Content-Length` probe reads.
- **No-Deadlock IPC & Safe Concurrency (`ipc.rs`, `hotaru_service`, `lib.rs`, `watchdog.rs`):**
  - Pre-created the next `NamedPipeServer` listener immediately upon client accept and added client retry backoff on `ERROR_FILE_NOT_FOUND`.
  - Synchronized connect/disconnect operations with `op_epoch` + `switch_mutex`, protected `ReloadCore` rollback & proxy cleanup on switch failures, synced remote TUN ports in `snapshot()`, woke the Watchdog cleanly via `tokio::select!`, raised live connectivity probe timeout to `4200ms`, and added IPv4 gateway detection to network identity hashing (`network.rs`).
- **Config, Feed Race & Smart Engine Polish (`config.rs`, `crypto_http.rs`, `smart_engine.rs`, Desktop UI):**
  - Fixed empty Hysteria2 userinfo (`raw_userinfo`), single-query `vmess://` parsing, `XHTTP` JSON brace trimming, IP-literal SNI guards, `tlshello`/KCP finalmask isolation, and put `"localhost"` first in probe DNS servers.
  - Added a `700ms` CDN race grace window in `fetch_primary_feed`, tuned sustained probing (`65,536` bytes + `JSDELIVR_SUSTAINED_URL`), ranked candidates by empirical `speed_bps`/`score`, aligned HotBackup TTL re-prewarming, removed stale WARP/MASQUE blacklist exemptions and UI text, and enabled in-app switch error visibility.

---

## Upgrading Over Previous Versions

- **Android (`2.3.44 / 2.3.45 / 2.3.46 / 2.3.47 → 2.3.48`):** Install directly over the existing app with `versionCode 4000791 (> 4000790)` and APK Signature Scheme v3 key rotation (`Hub VPN → HotaruNet`). Users on Android 7–8 upgrading from `2.3.46/2.3.47` should use `HotaruNet_2.3.48_universal_hotarunet_only.apk`.
- **Windows:** Extract `HotaruNet_v2.3.48_windows_x64.zip` into a folder (your local DPAPI preferences in `%LOCALAPPDATA%\HotaruNet` are preserved automatically).
