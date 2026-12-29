<div align="center">

<img src="v2rayNG/V2rayNG/app/src/main/ic_launcher-web.png" alt="HotaruNet VPN 图标" width="112" height="112" />

# ⚡ HotaruNet — 全自动跨平台开源抗审查 VPN（Android / Windows / Linux）

**100% 免费、开源、零配置的多协议科学上网客户端，支持 Android、Windows 10/11 与 Linux**  
*(Cloudflare WARP / MASQUE • VLESS REALITY • XHTTP • WS+TLS • Hysteria 2 • TUIC v5 • AnyTLS • ShadowTLS v3 • Trojan • Shadowsocks • ByeDPI SOS • Xray-core + sing-box)*

🌐 **语言:** [🇬🇧 English](README.md) | [🇮🇷 فارسی](README.fa.md) | [🇷🇺 Русский](README.ru.md) | **🇨🇳 简体中文**

[![Latest Release](https://img.shields.io/github/v/release/OneForAllHub/HotaruNet?style=for-the-badge&color=00F5D4&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011%20(x64)-0078D6?style=for-the-badge&logo=windows)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Linux](https://img.shields.io/badge/Linux-x86__64%20(.deb%20%2F%20.tar.gz)-FCC624?style=for-the-badge&logo=linux&logoColor=black)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024--35)-3DDC84?style=for-the-badge&logo=android)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Telegram](https://img.shields.io/badge/Telegram-@OneForAllHub-26A5E4?style=for-the-badge&logo=telegram)](https://t.me/OneForAllHub)
[![License](https://img.shields.io/badge/License-GPL--3.0-A855F7?style=for-the-badge)](LICENSE)

</div>

---

> ⭐ **免费支持项目：** HotaruNet 完全免费、开源且无广告。欢迎在 GitHub 点亮 **⭐ Star**，并加入 Telegram 频道 **[@OneForAllHub](https://t.me/OneForAllHub)** 获取最新更新！

---

## 📥 下载最新版本 (`v2.3.52`)

无需订阅链接、无需注册账号、无需手动导入配置——下载打开后点击 **连接** 即可自动优选最快线路。

### 🪟 Windows (10 / 11 64 位绿色便携版)
- [**`HotaruNet_v2.3.52_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_windows_x64.zip)  
  请先完整解压整个 ZIP 压缩包后运行 `HotaruNet.exe`。支持 **系统代理**、**无代理（本地 SOCKS5/HTTP 端口）** 与 **Wintun TUN 全局模式**。

### 📱 Android (7.0+ • API 24–35)
- [**`HotaruNet_2.3.52_arm64-v8a.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_arm64-v8a.apk) — **推荐**（绝大多数现代安卓手机）
- [**`HotaruNet_2.3.52_armeabi-v7a.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_armeabi-v7a.apk) — 适用于旧款 32 位安卓设备
- [**`HotaruNet_2.3.52_universal.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_universal.apk) — 全架构通用安装包

### 🐧 Linux (x86_64)
- 请前往 [**GitHub Releases**](https://github.com/OneForAllHub/HotaruNet/releases/latest) 获取 `.deb` 与 `.tar.gz`。

---

## ✨ 核心特性

- **☁️ 第一优先级 Cloudflare WARP / MASQUE (`Aether`)**：`AUTO` 模式下优先通过无服务器 `MASQUE`（H3 QUIC 自动降级 H2）极速连接；若当前网络封锁 UDP/MASQUE，则在 2–4 秒内无缝切换至全协议高速节点池。
- **🚀 `Xray-core` + `sing-box` 双核引擎**：全面支持 `VLESS REALITY`、`XHTTP`、`WS+TLS`、`Hysteria2`、`TUIC v5`、`AnyTLS`、`ShadowTLS v3`、`Trojan`、`Shadowsocks` 及独立隔离的 `ByeDPI SOS` 应急模式。
- **🛡️ 抗 DPI 实测（`192 KiB`）与实时看门狗（`128 KiB`）**：实测真实下载吞吐、YouTube 与 Telegram 直连可用性，线路降速或断流时自动无感切换。
- **🎮 游戏模式（测试版）与分应用代理（Split Tunneling）**：按应用精准分流且防止 DNS 泄露。
- **🌐 原生 4 国语言界面**：English、فارسی、Русский、**简体中文**。

---

## 🙏 开源项目致谢

衷心感谢所有为网络自由做出卓越贡献的开源项目与开发者：
- [**2dust / v2rayNG**](https://github.com/2dust/v2rayNG) • [**XTLS / Xray-core**](https://github.com/XTLS/Xray-core) • [**SagerNet / sing-box**](https://github.com/SagerNet/sing-box) • **Cloudflare WARP / MASQUE (Aether)** • [**AmneziaWG**](https://github.com/amnezia-vpn/amneziawg-go) • [**hufrea / ByeDPI**](https://github.com/hufrea/byedpi) • [**heiher / hev-socks5-tunnel**](https://github.com/heiher/hev-socks5-tunnel) • [**Wintun**](https://www.wintun.net) • [**Tauri 2**](https://v2.tauri.app) • [**IRCF**](https://github.com/ircfspace)。

---

## 📲 社区与搜索标签
- **正式发布页：** [GitHub Releases](https://github.com/OneForAllHub/HotaruNet/releases/latest) • **Telegram：** [@OneForAllHub](https://t.me/OneForAllHub) • **联系作者：** [@OneForAllHubBot](https://t.me/OneForAllHubBot)

`#HotaruNet` `#免费VPN` `#开源VPN` `#科学上网` `#翻墙工具` `#抗审查` `#一键连接` `#CloudflareWARP` `#MASQUE` `#VLESS` `#REALITY` `#XHTTP` `#Hysteria2` `#TUIC` `#AnyTLS` `#ShadowTLS` `#XrayCore` `#SingBox`
