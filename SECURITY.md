# Security & Transparency Policy — HotaruNet

HotaruNet is 100% free, open-source anti-censorship software for Android, Windows, and Linux.

## What You Can Verify in This Repository
- **Zero Backdoors / Zero Hidden Binaries**: This repository contains 100% readable source code (`Kotlin`, `Rust`, `Go`, `HTML/CSS/JS`) with no precompiled binaries, no obfuscated payloads, and no embedded private keys or servers.
- **Minimal Permissions**:
  - Android (`android/app/src/main/AndroidManifest.xml`): Only `INTERNET`, `BIND_VPN_SERVICE`, and `POST_NOTIFICATIONS`. No access to camera, microphone, contacts, SMS, location, or personal storage.
  - Desktop (`desktop/crates/hotaru_desktop/capabilities/default.json`): Scoped Tauri commands only.
- **No User Tracking / Zero Traffic Logging**: HotaruNet never logs browsing history, DNS queries, personal IPs, or user identities.
- **Open-Source Engines**: Uses official upstream `Xray-core`, `sing-box`, `Aether` (Cloudflare MASQUE), and `ByeDPI` (`ciadpi`) binaries built cleanly from public sources.
- **Windows SmartScreen Notice**: Because HotaruNet is free open-source software without a commercial EV code-signing certificate, Windows SmartScreen may display an "Unknown publisher" notice on first run. Always verify the `SHA-256` checksum published on the official GitHub Releases page (`https://github.com/OneForAllHub/HotaruNet/releases`).

## Reporting a Security Vulnerability
Please report security issues privately via `@OneForAllHubBot` on Telegram or GitHub Security Advisories before public disclosure.
