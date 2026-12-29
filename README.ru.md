<div align="center">

<img src="v2rayNG/V2rayNG/app/src/main/ic_launcher-web.png" alt="Логотип HotaruNet VPN" width="112" height="112" />

# ⚡ HotaruNet — Автономный VPN-клиент для Android, Windows и Linux

**Бесплатный, открытый (Open-Source) мультипротокольный VPN без ручной настройки для Android, Windows 10/11 и Linux**  
*(Cloudflare WARP / MASQUE • VLESS REALITY • XHTTP • WS+TLS • Hysteria 2 • TUIC v5 • AnyTLS • ShadowTLS v3 • Trojan • Shadowsocks • ByeDPI SOS • Xray-core + sing-box)*

🌐 **Язык:** [🇬🇧 English](README.md) | [🇮🇷 فارسی](README.fa.md) | **🇷🇺 Русский** | [🇨🇳 简体中文](README.zh.md)

[![Latest Release](https://img.shields.io/github/v/release/OneForAllHub/HotaruNet?style=for-the-badge&color=00F5D4&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011%20(x64)-0078D6?style=for-the-badge&logo=windows)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Linux](https://img.shields.io/badge/Linux-x86__64%20(.deb%20%2F%20.tar.gz)-FCC624?style=for-the-badge&logo=linux&logoColor=black)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024--35)-3DDC84?style=for-the-badge&logo=android)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Telegram](https://img.shields.io/badge/Telegram-@OneForAllHub-26A5E4?style=for-the-badge&logo=telegram)](https://t.me/OneForAllHub)
[![License](https://img.shields.io/badge/License-GPL--3.0-A855F7?style=for-the-badge)](LICENSE)

</div>

---

> ⭐ **Поддержите свободный интернет:** HotaruNet на 100% бесплатен и без рекламы. Поставьте **звезду (⭐ Star)** этому репозиторию на GitHub и подпишитесь на **[@OneForAllHub](https://t.me/OneForAllHub)** в Telegram!

---

## 📥 Скачать последнюю версию (`v2.3.52`)

Никаких подписок, ключей, регистрации или ручного импорта конфигов — просто скачайте, откройте и нажмите **ПОДКЛЮЧИТЬ**.

### 🪟 Windows (10 / 11 x64 — Портативный)
- [**`HotaruNet_v2.3.52_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_windows_x64.zip)  
  Распакуйте весь архив в папку и запустите `HotaruNet.exe`. Поддерживает **Системный прокси**, **Без прокси (локальные порты SOCKS5/HTTP)** и **Режим Wintun TUN**.

### 📱 Android (7.0+ • API 24–35)
- [**`HotaruNet_2.3.52_arm64-v8a.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_arm64-v8a.apk) — **Рекомендуется** для почти всех современных смартфонов
- [**`HotaruNet_2.3.52_armeabi-v7a.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_armeabi-v7a.apk) — для более старых 32-битных устройств
- [**`HotaruNet_2.3.52_universal.apk`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_universal.apk) — универсальный APK для всех архитектур

### 🐧 Linux (x86_64)
- См. страницу [**GitHub Releases**](https://github.com/OneForAllHub/HotaruNet/releases/latest) для `.deb` и `.tar.gz`.

---

## ✨ Ключевые возможности

- **☁️ Приоритет №1: Cloudflare WARP / MASQUE (`Aether`)**: в режиме `AUTO` сначала пробует быстрый бессерверный туннель `MASQUE` (H3 QUIC с автопереходом на H2). Если у вашего провайдера UDP/MASQUE заблокирован, за 2–4 секунды автоматически переключается на пул мультипротокольных серверов.
- **🚀 Двухъядерная архитектура (`Xray-core` + `sing-box`)**: поддержка `VLESS REALITY`, `XHTTP`, `WS+TLS`, `Hysteria2`, `TUIC v5`, `AnyTLS`, `ShadowTLS v3`, `Trojan`, `Shadowsocks` и изолированного аварийного режима `ByeDPI SOS`.
- **🛡️ Анти-DPI проверка (`192 KiB`) и Watchdog (`128 KiB`)**: проверяет реальную скорость загрузки, доступность YouTube и прямое подключение к Telegram DC2, автоматически переключая маршрут при замедлении или обрыве.
- **🎮 Игровой режим (Бета) и Раздельное туннелирование (Split Tunneling)**: выбор приложений, идущих через VPN или напрямую, без утечек DNS.
- **🌐 Интерфейс на 4 языках**: English, فارسی, **Русский**, 简体中文.

---

## 🙏 Благодарность Open-Source проектам

Огромное спасибо открытым проектам и разработчикам, на которых основан HotaruNet:
- [**2dust / v2rayNG**](https://github.com/2dust/v2rayNG) • [**XTLS / Xray-core**](https://github.com/XTLS/Xray-core) • [**SagerNet / sing-box**](https://github.com/SagerNet/sing-box) • **Cloudflare WARP / MASQUE (Aether)** • [**AmneziaWG**](https://github.com/amnezia-vpn/amneziawg-go) • [**hufrea / ByeDPI**](https://github.com/hufrea/byedpi) • [**heiher / hev-socks5-tunnel**](https://github.com/heiher/hev-socks5-tunnel) • [**Wintun**](https://www.wintun.net) • [**Tauri 2**](https://v2.tauri.app) • [**IRCF**](https://github.com/ircfspace).

---

## 📲 Сообщество и теги
- **Релизы:** [GitHub Releases](https://github.com/OneForAllHub/HotaruNet/releases/latest) • **Telegram:** [@OneForAllHub](https://t.me/OneForAllHub) • **Автор:** [@OneForAllHubBot](https://t.me/OneForAllHubBot)

`#HotaruNet` `#БесплатныйVPN` `#ОбходБлокировок` `#ОбходDPI` `#VPNдляРоссии` `#YouTubeБезЗамедления` `#VLESS` `#REALITY` `#CloudflareWARP` `#MASQUE` `#Hysteria2` `#TUIC` `#ByeDPI` `#XrayCore` `#SingBox`
