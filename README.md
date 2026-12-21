<div align="center">

<img src="V2rayNG/app/src/main/ic_launcher-web.png" alt="HotaruNet Autonomous VPN Logo" width="112" height="112" />

# ⚡ HotaruNet — Autonomous Android, Windows & Linux VPN Client

**Free, Open-Source, Zero-Config Anti-Censorship VPN Client for Android, Windows 10/11 & Linux**  
*(VLESS REALITY • VMess • Trojan • Shadowsocks • Hysteria 2 • XHTTP • Wintun TUN • Linux .deb/.tar.gz)*

🌐 **Language:** **English** | [🇮🇷 فارسی (Persian)](README.fa.md)

[![Latest Release](https://img.shields.io/github/v/release/OneForAllHub/HotaruNet?style=for-the-badge&color=00F5D4&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011%20(x64)-0078D6?style=for-the-badge&logo=windows)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Linux](https://img.shields.io/badge/Linux-x86__64%20(.deb%20%2F%20.tar.gz)-FCC624?style=for-the-badge&logo=linux&logoColor=black)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024--35)-3DDC84?style=for-the-badge&logo=android)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/OneForAllHub/HotaruNet/total?style=for-the-badge&color=00E5FF&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Telegram](https://img.shields.io/badge/Telegram-@OneForAllHub-26A5E4?style=for-the-badge&logo=telegram)](https://t.me/OneForAllHub)
[![License](https://img.shields.io/badge/License-GPL--3.0-A855F7?style=for-the-badge)](LICENSE)

[📥 **Download for Windows**](#-download-for-windows-pc--laptop) • [📥 **Download APK for Android**](#-download-for-android-smartphones--tablets) • [📱 **UI & Screenshots**](#-screenshots--bilingual-ui) • [✨ **Features**](#-what-makes-hotarunet-different) • [🔔 **Update Alerts**](#-instant-release-notifications-android--windows-parity) • [🏗️ **Architecture**](ARCHITECTURE.md) • [❓ **FAQ**](#-frequently-asked-questions-faq)

</div>

---

> ⭐ **Support Open Internet Access:** If HotaruNet helps you stay connected reliably, please **Star this repository** on GitHub and join **[@OneForAllHub](https://t.me/OneForAllHub)** on Telegram for instant release alerts and updates.

---

## 📥 Download Latest Releases (`v2.3.50`)

HotaruNet is available natively for **Windows (PC/Laptop)**, **Linux**, and **Android**. No subscription URLs, manual config imports, or account registration needed.

> 🆕 **What's New in `v2.3.50`:**
> - **🎬 Fixed YouTube Loading, Slow Speeds & Half-Loaded Pages:** All inbound `udp:443` (QUIC/HTTP3) is now blocked cleanly (preventing browser/YouTube stalls on TCP-based V2Ray nodes without affecting outbound Hysteria2), DNS upgraded to DoH (`https://1.1.1.1/dns-query`) + TCP DNS + FakeDNS (`198.18.0.0/15`).
> - **📈 Contiguous 64 KiB Probing & Dual YouTube Check:** Replaced micro-chunk range tests with contiguous single-stream **64 KiB** downloads + **3.5s mid-body stall guard** (above Iranian DPI 30–50 KiB cuts) and dual `youtube.com` + `i.ytimg.com` reachability checks on both Android and Desktop.
> - **🧹 Reverted `2.3.50` Experimental Bloat (Split Tunnel Kept):** Removed the 45s `PostConnectGate` delay, in-app Speedtest modal, and warm-winner micro-caches while keeping **Split Tunnel** intact on Android, Windows, and Linux.
> - **🔄 Automatic Xray Core & Geo Updates + KDE Support:** Weekly on-device `geoip.dat` / `geosite.dat` auto-updater via active tunnel or jsDelivr CDN, scheduled CI workflows for Android & Desktop Xray-core updates, and **KDE Plasma** system proxy support on Linux.

### 🪟 Download for Windows (PC / Laptop)

<table align="center">
  <thead>
    <tr>
      <th align="center">🪟 Windows — Ready &amp; Mode Selector</th>
      <th align="center">🔌 Windows — No Proxy (Local Ports)</th>
      <th align="center">🇮🇷 ویندوز — حالت بدون پروکسی (فارسی)</th>
      <th align="center">🤖 Windows — Animated 4-Stage Connect</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/windows-home-en.png" alt="HotaruNet v2.3.50 Windows VPN home screen with System Proxy, No Proxy, and Wintun TUN mode" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-connected-noproxy-en.png" alt="HotaruNet v2.3.50 Windows No Proxy mode showing local SOCKS5 and HTTP proxy ports with copy buttons" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-connected-noproxy-fa.png" alt="اسکرین‌شات ویندوز هوتارو نت v2.3.50 در حالت بدون پروکسی فارسی با نمایش پورت محلی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-stage-robot-en.png" alt="HotaruNet v2.3.50 Windows 4-stage animated Cyber Robot connection progress" width="210" /></td>
    </tr>
  </tbody>
</table>

High-performance portable client featuring **3 flexible routing modes**: **System Proxy**, **No Proxy** (local `SOCKS5` + `HTTP` listener on dynamic free ports with 1-click copy, leaving Windows proxy untouched for IDEs/browsers/tools), and **Wintun TUN Mode** (system-wide routing for games, terminal, and desktop apps).

| Release Package | Architecture & OS | Size | Description & SHA-256 Checksum |
| --- | --- | --- | --- |
| [**`HotaruNet_v2.3.50_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_v2.3.50_windows_x64.zip) | **Windows 10 / 11 (64-bit)** | **Portable** | **Standalone Portable Archive** (Zero-Install). Includes `HotaruNet.exe`, privileged TUN service, hardened Xray-core DLL, and official Wintun driver. |

#### 🚀 Quick Start for Windows:
1. Download [**`HotaruNet_v2.3.50_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_v2.3.50_windows_x64.zip) and **extract the entire ZIP archive** to a folder first *(do not double-click `HotaruNet.exe` directly inside WinRAR / 7-Zip / ZIP preview, so `libhotarucore.dll`, `WebView2Loader.dll`, `wintun.dll`, and `assets/` load side-by-side)*.
2. Run **`HotaruNet.exe`**.
3. Choose your mode:
   - **System Proxy Mode** (Default): Works immediately without Administrator rights. Automatically configures and restores Windows system proxy.
   - **No Proxy Mode** *(New in v2.3.45)*: Starts the fast autonomous local tunnel (`127.0.0.1` `SOCKS5` + `HTTP` on conflict-free dynamic ports) without touching Windows Registry proxy settings, displaying live copy buttons for manual app/IDE/terminal setup.
   - **TUN Mode**: Full virtual network adapter routing. Right-click `HotaruNet.exe` and select *Run as administrator* to enable system-wide Wintun routing.
4. Click **CONNECT** to watch the 4-stage animated Cyber Robot sync fresh cloud mirrors, sweep speeds, and lock onto the fastest route!

> 💡 **Zero-Prerequisite Portable Build:** Runs out-of-the-box on 64-bit Windows 11 and standard Windows 10 — **no `.NET`, no `VC++ Redistributable`, and no separate driver installer required**. Only stripped custom OS editions (*Windows 10 LTSC / Lite* where Edge was completely removed) require Microsoft's 2 MB [Edge WebView2 Evergreen Runtime](https://developer.microsoft.com/en-us/microsoft-edge/webview2/), and Administrator rights are only needed for optional **TUN Mode**.

> 🛡️ **Windows SmartScreen ("Windows protected your PC" / "Unknown publisher"):** HotaruNet is a free, community-funded open-source project without a commercial EV code-signing certificate. Because the `.exe` is unsigned, Windows Defender SmartScreen may show a warning on first launch — this does **not** mean the app is unsafe. All source code is public under GPL-3.0, binaries are built transparently via GitHub Actions, and SHA-256 checksums are published on every release. When downloaded from official GitHub Releases, click **More info** → **Run anyway**.

---

### 🐧 Download for Linux (x86_64)

| Release Package | Target Distros | Description & SHA-256 Checksum |
| --- | --- | --- |
| [**`HotaruNet_v2.3.50_linux_amd64.deb`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_v2.3.50_linux_amd64.deb) | **Ubuntu / Debian (64-bit)** | Native `.deb` package with GNOME (`gsettings`) & KDE Plasma (`kwriteconfig5/6`) system proxy support + No Proxy mode.<br/>`SHA-256: 9238F47B77C51623A59F1A8930D250A45046ECF9FA61824AB580AFD57CC7212C` |
| [**`HotaruNet_v2.3.50_linux_x86_64.tar.gz`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_v2.3.50_linux_x86_64.tar.gz) | **All Linux x86_64** | Portable archive (`hotarunet`, `libhotarucore.so`, `assets/`) for Arch, Fedora, openSUSE, etc.<br/>`SHA-256: 643CD8C22DD0CE8A70A97ED25F2DEC030D47F613420230EE584E8588DE0CB140` |

---

### 📱 Download for Android (Smartphones & Tablets)

Official signed APK packages directly from [**GitHub Releases (`v2.3.50`)**](https://github.com/OneForAllHub/HotaruNet/releases/latest):

| File Name | Target Devices / CPU Architecture | Recommended For |
| --- | --- | --- |
| [`HotaruNet_2.3.50_arm64-v8a.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_2.3.50_arm64-v8a.apk) | **ARM64 (64-bit)** | Almost all modern Android smartphones (Recommended) |
| [`HotaruNet_2.3.50_armeabi-v7a.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_2.3.50_armeabi-v7a.apk) | **ARMv7 (32-bit)** | Older Android phones & tablets |
| [`HotaruNet_2.3.50_x86_64.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_2.3.50_x86_64.apk) | **x86_64** | Chromebooks & PC Android emulators |
| [`HotaruNet_2.3.50_x86.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_2.3.50_x86.apk) | **x86** | Legacy 32-bit x86 emulators |
| [`HotaruNet_2.3.50_universal.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.50/HotaruNet_2.3.50_universal.apk) | **Universal (All ABIs)** | Unsure which CPU your phone uses |

> 💡 All release packages carry SHA-256 verification checksums on the [Releases page](https://github.com/OneForAllHub/HotaruNet/releases/latest) and work out-of-the-box on Android 7.0 through Android 15 (API 24–35).

---

## 🔔 Instant Release Notifications (Android & Windows Parity)

HotaruNet implements a unified silent update checker across both Android and Windows clients:
- **Silent Background Probing:** On launch and 1.5s after connection, HotaruNet checks GitHub releases quietly.
- **Prominent Update Dialog:** Whenever a new version is published, the app pops up an immediate Cyber-Anime modal displaying:
  - Exact version transition (`vCurrent ➔ vLatest`)
  - Formatted release notes and speed improvements
  - Direct 1-click download button opening GitHub Releases
  - Remind me later option
- Stays completely silent when you are already running the latest version.

---

## 📱 Screenshots — Bilingual UI (English & فارسی)

HotaruNet ships with an instant in-app **`FA / EN`** switcher supporting full **English (LTR)** and **Persian / فارسی (RTL)** layouts across every dialog, live traffic telemetry card, and status indicator.

<table align="center">
  <thead>
    <tr>
      <th align="center">🇬🇧 English — Connected VPN</th>
      <th align="center">🇮🇷 فارسی — وضعیت متصل</th>
      <th align="center">🇬🇧 English — Smart Home</th>
      <th align="center">🇮🇷 فارسی — صفحه اصلی</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/connected-en.png" alt="HotaruNet Android VPN Connected Screen in English UI" width="210" /></td>
      <td align="center"><img src="assets/screenshots/connected-fa.png" alt="HotaruNet Android VPN Connected Screen in Persian RTL UI" width="210" /></td>
      <td align="center"><img src="assets/screenshots/home-en.png" alt="HotaruNet Android VPN Home Screen in English UI" width="210" /></td>
      <td align="center"><img src="assets/screenshots/home-fa.png" alt="HotaruNet Android VPN Home Screen in Persian UI" width="210" /></td>
    </tr>
  </tbody>
</table>

<details>
<summary>🖼️ View 4-Stage Animated Cyber Robot, About & Creator Bot Screens (EN / فارسی)</summary>
<br />
<table align="center">
  <thead>
    <tr>
      <th align="center">🤖 Stage Progress (English)</th>
      <th align="center">🤖 پیشرفت مرحله‌ای (فارسی)</th>
      <th align="center">🇬🇧 About &amp; Creator Bot</th>
      <th align="center">🇮🇷 درباره ما و ربات سازنده</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/android-stage-en.png" alt="HotaruNet v2.3.50 Android 4-Stage Animated Robot Connection Screen (English)" width="210" /></td>
      <td align="center"><img src="assets/screenshots/android-stage-fa.png" alt="HotaruNet v2.3.50 Android 4-Stage Animated Robot Connection Screen (Persian)" width="210" /></td>
      <td align="center"><img src="assets/screenshots/about-en.png" alt="HotaruNet About & Contact Creator Dialog in English" width="210" /></td>
      <td align="center"><img src="assets/screenshots/about-fa.png" alt="HotaruNet About & Contact Creator Dialog in Persian" width="210" /></td>
    </tr>
  </tbody>
</table>
</details>

---

## ✨ What Makes HotaruNet Different?

HotaruNet combines a **Zero-Config Cyber-Anime UI** with an **Autonomous Multi-Stage Auto-Pilot Engine** built specifically for high-DPI throttling networks, Iranian telecom carriers (MCI, MTN Irancell, Rightel, Shatel, Mokhaberat), and restricted environments:

- **One-Tap Zero-Config Auto-Pilot & Always-Fresh Feed Racing:** On app open and every Connect, HotaruNet races resilient cloud CDN mirrors in parallel with SHA-256 deduplication and ranks the healthy pool by the RTT measured on your own connection across Wi-Fi, Cellular, ADSL, and Fiber.
- **Real Download Throughput Over Empty Pings:** The Cloud Hub verifies sustained **~32 KiB** download throughput and server-side health, while the client ranks the final live pool by empirical RTT — backed by a serverless **Globalping IR Eyeball + check-host.net** hybrid verification pipeline.
- **4-Stage Animated Cyber Robot Feedback & Direct Creator Support:** Track live sync, port sweep, speed test, and route lock across 4 interactive animated robot stages, or launch Telegram directly to **[@OneForAllHubBot](https://t.me/OneForAllHubBot)** with the built-in **Contact Creator** button.
- **5-Protocol Anti-Censorship Shield:** Dynamically probes across stratified transports to route around ISP-specific throttling:
  1. **`VLESS + REALITY`** (TCP 443 + XTLS Vision flow)
  2. **`Hysteria 2`** (QUIC / UDP congestion-controlled transport)
  3. **`Shadowsocks 2022`** (AEAD, low overhead, steady throughput)
  4. **`VMess + TLS`** (WebSocket/TLS with CDN support)
  5. **`Trojan + TLS`** (looks like ordinary HTTPS traffic)
- **Three Windows Routing Modes (`v2.3.50`):**
  - **System Proxy Mode:** Fast HTTP/SOCKS system proxy toggle with safe automatic registry cleanup on exit.
  - **No Proxy Mode (`SOCKS5` + `HTTP` Local Ports):** Runs the tunnel strictly on conflict-free local ports (`127.0.0.1:10808/10809` or next free port) without modifying Windows system proxy settings, with 1-click copy badges for browsers, IDEs, or CLI tools.
  - **Wintun TUN Adapter Mode:** Full kernel-level network tunneling utilizing the official signed Wintun driver.
- **Lightweight Live Watchdog & Seamless Auto-Failover:** Checks tunnel health with minimal background data usage (`~32 KiB` HTTP Range checks every `35s`, single-CDN alternating checks). If throughput falls below `64 KB/s` for 3 consecutive samples or fails 3 times, HotaruNet silently switches to the next fastest route.
- **No Artificial Geographic Locks:** Nodes across Europe, North America, and Asia compete on the RTT and stability measured on your own connection — no country bias, no transatlantic penalty.

---

## 📚 Documentation (English / فارسی)

| Document | English | فارسی |
| --- | --- | --- |
| Project Overview & Screenshots | [README.md](README.md) | [README.fa.md](README.fa.md) |
| Client Architecture & Failover Engine | [ARCHITECTURE.md](ARCHITECTURE.md) | [ARCHITECTURE.fa.md](ARCHITECTURE.fa.md) |
| Privacy Policy (Zero-Log Architecture) | [PRIVACY.md](PRIVACY.md) | [PRIVACY.fa.md](PRIVACY.fa.md) |
| Security Policy | [SECURITY.md](SECURITY.md) | [SECURITY.md](SECURITY.md) |

---

## ❓ Frequently Asked Questions (FAQ)

<details>
<summary><b>How do I use HotaruNet? Do I need a V2Ray subscription or config?</b></summary>
<p>No configuration is required. Install the APK on Android or extract the ZIP on Windows, launch the app, choose your language (English or فارسی), and tap <b>CONNECT</b>. The Smart Auto-Pilot handles discovery, throughput verification, and automatic failover for you.</p>
</details>

<details>
<summary><b>Does Windows notify me when an update is released?</b></summary>
<p>Yes, exactly like Android. Both clients check GitHub releases silently in the background and pop up a dedicated update notification modal whenever a new version is published.</p>
</details>

<details>
<summary><b>Which Windows version is supported? Do I need to install any prerequisites first?</b></summary>
<p>HotaruNet supports 64-bit Windows 10 and Windows 11 with <b>zero installation and zero prerequisites</b> — no <code>.NET</code>, no <code>VC++ Redistributable</code>, and no separate Wintun driver setup are needed. Always <b>extract the entire ZIP archive</b> to a folder before running <code>HotaruNet.exe</code> (do not launch it directly inside WinRAR/7-Zip). Only heavily stripped custom OS builds (such as <i>Windows 10 LTSC / Lite</i> with Microsoft Edge removed) require installing Microsoft's 2 MB <a href="https://developer.microsoft.com/en-us/microsoft-edge/webview2/">Edge WebView2 Evergreen Runtime</a>, and Administrator rights are only needed if you select <b>TUN Mode</b>.</p>
</details>

<details>
<summary><b>Which APK file should I download for my Android phone?</b></summary>
<p>Most phones from the last 7+ years use <code>HotaruNet_2.3.50_arm64-v8a.apk</code>. If you are unsure or installing across multiple devices, choose <code>HotaruNet_2.3.50_universal.apk</code> (or <code>HotaruNet_2.3.50_universal_hotarunet_only.apk</code> if updating from 2.3.46/2.3.47 on Android 7–8).</p>
</details>

<details>
<summary><b>Does the background speed check waste mobile data?</b></summary>
<p>No. Watchdog throughput validation uses compact <code>32 KiB</code> HTTP Range probes every <code>35 seconds</code> while connected (~3.2 MB/hour) with alternating single-target reachability checks and reduced background refresh cadence when healthy.</p>
</details>

<details>
<summary><b>Does HotaruNet log browsing activity or personal data?</b></summary>
<p>Never. See <a href="PRIVACY.md">PRIVACY.md</a> — no browsing history, DNS queries, IPs, or hardware IDs are collected. Only an anonymous random session UUID is used for aggregate online user counts.</p>
</details>

---

## 🔒 Public Showcase Repository Notice

This public repository publishes the **client UI, auto-pilot routing engine, health policy, failover state machine, Windows service & TUN adapter bindings, and cryptographic verification architecture**.

To protect infrastructure resilience and user security:
- **No servers, node URIs, or proxy configs** are committed (`assets/subscription.dat` is an empty placeholder).
- **No private feed URLs, API tokens, cookies, signing keystores, or telemetry credentials** are present in source control. The publisher GitHub credential is server-side only; clients read the AES-encrypted feed from the public, Iran-accessible jsDelivr/raw GitHub CDN.
- Client-side material (`HOTARU_TELEMETRY_SECRET`, custom AES keys) is injected at build time into compiled native binaries (`libhotaruguard.so` on Android and the obfuscated Rust vault on Windows). These are obfuscation/request-signing values, not server credentials.

---

## 🔏 Code Signing Policy

Free code signing provided by [SignPath.io](https://signpath.io/), certificate by [SignPath Foundation](https://signpath.org/).

- **Committers, Reviewers, and Approvers:** Project maintainer(s) of [OneForAllHub](https://github.com/OneForAllHub).
- **Build & Signing Pipeline:** Official Windows release binaries (`HotaruNet.exe`, `hotaru_service.exe`, `libhotarucore.dll`) are built reproducibly on GitHub-hosted runners via [windows-release.yml](.github/workflows/windows-release.yml).
- **Privacy Policy:** See [PRIVACY.md](PRIVACY.md). HotaruNet never logs browsing history, DNS queries, or user IP addresses; only an anonymous random session UUID is used for aggregate active-client counts.

---

## 📲 Community & Credits

- **Official Releases:** [GitHub Releases](https://github.com/OneForAllHub/HotaruNet/releases/latest)
- **Telegram Community:** [@OneForAllHub](https://t.me/OneForAllHub)
- **Bug Reports & Feature Requests:** [GitHub Issues](https://github.com/OneForAllHub/HotaruNet/issues)

Built with Jetpack Compose & Tauri 2, grounded on open-source [Xray-core](https://github.com/XTLS/Xray-core), [Wintun](https://www.wintun.net), and [2dust/v2rayNG](https://github.com/2dust/v2rayNG) under GPL-3.0.
