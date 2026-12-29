<div dir="rtl" align="center">

<img src="v2rayNG/V2rayNG/app/src/main/ic_launcher-web.png" alt="لوگوی فیلترشکن هوتارو نت برای اندروید، ویندوز و لینوکس" width="112" height="112" />

# ⚡ HotaruNet (هوتارو نت) — فیلترشکن هوشمند و رایگان اندروید، ویندوز و لینوکس

**کلاینت مولتی‌پروتکل خودکار، پرسرعت، کم‌مصرف و بدون نیاز به کانفیگ برای اندروید، ویندوز ۱۰/۱۱ و لینوکس**  
*(Cloudflare WARP / MASQUE • VLESS REALITY • XHTTP • WS+TLS • Hysteria 2 • TUIC v5 • AnyTLS • ShadowTLS v3 • Trojan • Shadowsocks • ByeDPI SOS • Xray-core + sing-box)*

🌐 **زبان صفحه:** [🇬🇧 English](README.md) | **🇮🇷 فارسی (Persian)** | [🇷🇺 Русский (روسی)](README.ru.md) | [🇨🇳 简体中文 (چینی)](README.zh.md)

[![Latest Release](https://img.shields.io/github/v/release/OneForAllHub/HotaruNet?style=for-the-badge&color=00F5D4&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011%20(x64)-0078D6?style=for-the-badge&logo=windows)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Linux](https://img.shields.io/badge/Linux-x86__64%20(.deb%20%2F%20.tar.gz)-FCC624?style=for-the-badge&logo=linux&logoColor=black)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024--35)-3DDC84?style=for-the-badge&logo=android)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/OneForAllHub/HotaruNet/total?style=for-the-badge&color=00E5FF&logo=github)](https://github.com/OneForAllHub/HotaruNet/releases/latest)
[![Telegram](https://img.shields.io/badge/Telegram-@OneForAllHub-26A5E4?style=for-the-badge&logo=telegram)](https://t.me/OneForAllHub)
[![License](https://img.shields.io/badge/License-GPL--3.0-A855F7?style=for-the-badge)](LICENSE)

[📥 **دانلود مستقیم نسخه ویندوز**](#-دانلود-نسخه-ویندوز-کامپیوتر-و-لپتاپ) • [📥 **دانلود فایل نصبی اندروید (APK)**](#-دانلود-مستقیم-نسخه-اندروید-apk) • [📱 **تصاویر برنامه**](#-تصاویر-محیط-برنامه-فارسی-و-انگلیسی) • [✨ **امکانات**](#-ویژگی‌های-کلیدی-hotarunet) • [🔔 **سیستم اعلان آپدیت**](#-سیستم-اعلان-هوشمند-آپدیت-یکسان-با-اندروید) • [🏗️ **معماری**](ARCHITECTURE.fa.md) • [❓ **سوالات متداول**](#-سوالات-متداول-faq)

</div>

---

<div dir="rtl">

> ⭐ **حمایت از پروژه:** اگر HotaruNet به دسترسی آزاد، پایدار و پرسرعت شما کمک کرده است، لطفاً با **ستاره دادن (Star) به این مخزن در گیت‌هاب** و عضویت در کانال تلگرام **[@OneForAllHub](https://t.me/OneForAllHub)** از توسعهٔ مداوم و رایگان این پروژه حمایت کنید!

---

## 📥 دانلود مستقیم آخرین نسخه (`v2.3.52`)

HotaruNet به‌صورت کاملاً نیتیو برای **ویندوز (کامپیوتر و لپ‌تاپ)**، **لینوکس** و **اندروید (گوشی و تبلت)** در دسترس است — بدون نیاز به خرید اشتراک، وارد کردن دستی کانفیگ یا ساخت اکانت.

> 🆕 **تغییرات مهم نسخه `v2.3.52`:**
> - **🪟 رفع کامل مشکل System Proxy ویندوز و لینوکس:** اتصال همیشه انتخاب کامل و تأییدشده انجام می‌دهد (هرگز از برنده ضعیف Startup Scan استفاده نمی‌کند)، دیگر نود تأییدنشده و مرده را «متصل» اعلام نمی‌کند، PAC (`AutoConfigURL`) را موقتاً پاک و دقیقاً برمی‌گرداند، پروکسی قبلی کاربر را بکاپ/بازگردانی می‌کند و در صورت خطای Registry فوراً Rollback می‌زند.
> - **🛡️ اتصال و قطع پایدارتر:** رفع Race بین Connect/Disconnect، اصلاح اعلان‌های Watchdog در تعویض مسیر/Failover، تست مجدد YouTube بعد از Failover، تشخیص قطعی سرویس TUN از راه دور و رفع Deadlock منوی Tray.
> - **🐧 بهبود پایدار لینوکس:** بکاپ/بازگردانی دقیق پروکسی GNOME و KDE، کار کردن KDE بدون Schemaهای GNOME، اجرای برنامه بدون AppIndicator، بازشدن پنجره مخفی با اجرای دوباره، بازگردانی پروکسی هنگام SIGTERM/Logout و مخفی/غیرفعال‌شدن TUN در لینوکس.
> - **⚙️ رفع باگ‌های هسته:** مسیر DNS صحیح در Split Tunnel، پارس درست پهنای باند عددی Hysteria2، جلوگیری از پنیک UTF-8 در مسیر پردازش‌ها و اصلاح وابستگی‌های `.deb`.

### 🪟 دانلود نسخه ویندوز (کامپیوتر و لپ‌تاپ)

<table align="center">
  <thead>
    <tr>
      <th align="center">🪟 ویندوز — صفحه اصلی و انتخاب حالت</th>
      <th align="center">🔌 ویندوز — حالت بدون پروکسی (فارسی)</th>
      <th align="center">🇬🇧 Windows — No Proxy Local Ports</th>
      <th align="center">🤖 ویندوز — اتصال رباتی ۴ مرحله‌ای</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/windows-home-en.png" alt="فیلترشکن ویندوز هوتارو نت v2.3.52 – انتخاب بین System Proxy، No Proxy و Wintun TUN" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-connected-noproxy-fa.png" alt="هوتارو نت ویندوز v2.3.52 متصل در حالت بدون پروکسی با نمایش آی‌پی و پورت کپی‌پذیر" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-connected-noproxy-en.png" alt="HotaruNet Windows v2.3.52 connected in No Proxy mode displaying SOCKS5 and HTTP ports" width="210" /></td>
      <td align="center"><img src="assets/screenshots/windows-stage-robot-en.png" alt="نمایش ربات متحرک مراحل اتصال هوتارو نت ویندوز v2.3.52" width="210" /></td>
    </tr>
  </tbody>
</table>

کلاینت پرسرعت، کم‌حجم و بدون نیاز به نصب (Portable) با **۳ حالت اتصال انعطاف‌پذیر**: **پروکسی سیستم (System Proxy)**، حالت جدید **بدون پروکسی (No Proxy)** (اجرای تونل محلی روی پورت آزاد خودکار با نمایش و کپی فوری `IP / SOCKS5 / HTTP` بدون دست‌زدن به تنظیمات ویندوز) و **حالت TUN با درایور Wintun** برای تونل کل ترافیک سیستم.

| بسته دانلودی | سیستم‌عامل و معماری | حجم | مشخصات و کد اعتبارسنجی (SHA-256) |
| --- | --- | --- | --- |
| [**`HotaruNet_v2.3.52_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_windows_x64.zip) | **ویندوز ۱۰ و ۱۱ (۶۴ بیتی)** | **پرتابل** | **نسخه پرتابل و آماده اجرا** (شامل نرم‌افزار اصلی `HotaruNet.exe`، سرویس پیشرفته TUN، کتابخانه بهینه‌شده Xray-core و درایور رسمی Wintun).<br/>`SHA-256: E025824F90D633BAB8666E9ED159CD5BD68D701955F36BB587F5477FDB4C94C4` |

#### 🚀 راهنمای سریع استفاده در ویندوز:
1. فایل [**`HotaruNet_v2.3.52_windows_x64.zip`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_windows_x64.zip) را دانلود کرده و **کل پوشه را کامل از حالت فشرده خارج (Extract) کنید** *(مستقیم از داخل پنجره WinRAR یا فایل ZIP اجرا نکنید تا فایل‌های کنار برنامه شامل `libhotarucore.dll`، `WebView2Loader.dll`، `wintun.dll` و پوشه `assets` به‌درستی بارگذاری شوند)*.
2. روی فایل **`HotaruNet.exe`** کلیک کنید تا اجرا شود.
3. حالت دلخواه را انتخاب کنید:
   - **System Proxy (پیش‌فرض):** بدون نیاز به دسترسی Administrator فوراً متصل می‌شود و پروکسی سیستم را تنظیم و هنگام خروج ریست می‌کند.
   - **بدون پروکسی / No Proxy *(جدید در v2.3.45)*:** پروکسی ویندوز را تغییر نمی‌دهد؛ فقط سرویس محلی (`SOCKS5` و `HTTP` روی اولین پورت آزاد از `10808/10809`) را روشن کرده و آی‌پی و پورت را با دکمه کپی برای تنظیم دستی در مرورگر، تلگرام یا ابزارها نمایش می‌دهد.
   - **حالت TUN:** کارت شبکه مجازی امن ایجاد می‌کند تا کل ترافیک ویندوز از تونل رد شود. برای فعال‌سازی کافی است یک‌بار برنامه را با *Run as administrator* اجرا نمایید.
4. دکمهٔ دایره‌ای **اتصال (CONNECT)** را بزنید تا ربات هوشمند ۴ مرحله‌ای بهترین مسیر را قفل کند!

> 💡 **پرتابل و بدون نیاز به نصب پیش‌نیاز:** روی **ویندوز ۱۱** و **ویندوز ۱۰ استاندارد (۶۴ بیتی)** بلافاصله اجرا می‌شود و به هیچ پیش‌نیازی مثل `.NET`، `VC++ Redistributable` یا نصب درایور جداگانه نیاز ندارد. تنها روی ویندوزهای دست‌کاری‌شده یا خیلی سبک (*Windows 10 LTSC / Lite* که مرورگر Edge کامل حذف شده است) نصب یک‌باره پیش‌نیاز ۲ مگابایتی رسمی مایکروسافت ([Microsoft Edge WebView2 Runtime](https://developer.microsoft.com/en-us/microsoft-edge/webview2/)) لازم است و دسترسی Administrator هم صرفاً برای **حالت TUN** نیاز می‌شود.

> 🛡️ **توضیح درباره هشدار ویندوز (Windows protected your PC / Unknown publisher):** هوتارو نت یک پروژهٔ کاملاً رایگان و متن‌باز است و گواهی تجاری گران‌قیمت امضای کد مایکروسافت (EV Code Signing) ندارد؛ به همین دلیل ممکن است Windows SmartScreen در اولین اجرا پیام «ناشر ناشناس» نمایش دهد. این هشدار به معنی ناامن بودن برنامه **نیست**! تمام کد منبع با مجوز GPL-3.0 در گیت‌هاب عمومی است، بیلدها به‌صورت شفاف توسط GitHub Actions ساخته می‌شوند و هش SHA-256 همه فایل‌ها منتشر می‌شود. پس از دانلود از صفحه رسمی Releases، روی **More info** و سپس **Run anyway** کلیک کنید.

---

### 🐧 دانلود نسخه لینوکس (x86_64)

| بسته دانلودی | توزیع هدف | توضیحات و کد اعتبارسنجی (SHA-256) |
| --- | --- | --- |
| [**`HotaruNet_v2.3.52_linux_amd64.deb`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_linux_amd64.deb) | **اوبونتو / دبیان (۶۴ بیتی)** | پکیج نصب مستقیم `.deb` با پشتیبانی از پروکسی سیستم در GNOME (`gsettings`) و KDE Plasma (`kwriteconfig5/6`) + حالت بدون پروکسی.<br/>`SHA-256: E025824F90D633BAB8666E9ED159CD5BD68D701955F36BB587F5477FDB4C94C4` |
| [**`HotaruNet_v2.3.52_linux_x86_64.tar.gz`**](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_v2.3.52_linux_x86_64.tar.gz) | **تمام توزیع‌های لینوکس** | آرشیو پرتابل (`hotarunet`، `libhotarucore.so`، `assets/`) برای Arch، Fedora، openSUSE و...<br/>`SHA-256: 61D9CC28CFB251D59E26FE4916B78D8ACD59B40BCEEC212E4EB92B277EC1A6EC` |

---

### 📱 دانلود مستقیم نسخه اندروید (APK)

فایل‌های نصبی رسمی و امضاشده (APK) مستقیماً از [**صفحه Releases گیت‌هاب (`v2.3.52`)**](https://github.com/OneForAllHub/HotaruNet/releases/latest):

| نام فایل APK | پردازنده / دستگاه هدف | پیشنهاد برای چه گوشی‌هایی؟ |
| --- | --- | --- |
| [`HotaruNet_2.3.52_arm64-v8a.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_arm64-v8a.apk) | **ARM64 (64 بیتی)** | مناسب برای تمام گوشی‌های جدید سامسونگ، شیائومی و... (توصیه‌شده) |
| [`HotaruNet_2.3.52_armeabi-v7a.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_armeabi-v7a.apk) | **ARMv7 (32 بیتی)** | گوشی‌ها و تبلت‌های قدیمی‌تر |
| [`HotaruNet_2.3.52_x86_64.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_x86_64.apk) | **x86_64** | شبیه‌سازهای اندروید روی کامپیوتر و کروم‌بوک |
| [`HotaruNet_2.3.52_x86.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_x86.apk) | **x86** | شبیه‌سازهای ۳۲ بیتی |
| [`HotaruNet_2.3.52_universal.apk`](https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.52/HotaruNet_2.3.52_universal.apk) | **همه‌کاره (Universal)** | قابل نصب روی تمام دستگاه‌ها |

> 💡 هش SHA-256 همهٔ فایل‌ها در صفحهٔ [Releases](https://github.com/OneForAllHub/HotaruNet/releases/latest) قرار دارد و روی اندروید ۷ تا ۱۵ (API 24–35) پشتیبانی می‌شود.

---

## 🔔 سیستم اعلان هوشمند آپدیت (یکسان با اندروید)

در هر دو نسخهٔ **ویندوز و اندروید**، سیستم بررسی نسخه جدید به‌صورت هوشمند عمل می‌کند:
- **بررسی کاملاً بی‌صدا:** هنگام اجرای برنامه و ۱.۵ ثانیه پس از برقراری اتصال، نسخهٔ جدید در پس‌زمینه بدون مصرف پهنای باند اضافی چک می‌شود.
- **اعلان پنجره‌ای برجسته (Modal Dialog):** به محض اینکه نسخه جدیدی منتشر شود، دقیقاً مشابه اندروید، یک پنجرهٔ مدرن با نمایش تغییرات (`v2.3.47 ➔ v2.3.52`)، لیست بهبودها و دکمهٔ دریافت مستقیم نمایش داده می‌شود.
- تا زمانی که نسخهٔ شما به‌روز باشد، برنامه کاملاً ساکت و بدون مزاحمت عمل می‌کند.

---

## 📱 تصاویر محیط برنامه (فارسی و انگلیسی)

رابط کاربری هوتارو نت دارای دکمهٔ تغییر آنی زبان **`FA / EN`** است و به‌صورت کامل از چیدمان راست‌به‌چپ (**فارسی RTL**) و **انگلیسی (LTR)** در صفحه اصلی، وضعیت اتصال، ترافیک لحظه‌ای و بخش درباره ما پشتیبانی می‌کند:

<table align="center">
  <thead>
    <tr>
      <th align="center">🇮🇷 فارسی — وضعیت متصل</th>
      <th align="center">🇬🇧 English — وضعیت متصل</th>
      <th align="center">🇮🇷 فارسی — صفحه آماده اتصال</th>
      <th align="center">🇬🇧 English — صفحه آماده اتصال</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/connected-fa.png" alt="اسکرین‌شات محیط متصل هوتارو نت به زبان فارسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/connected-en.png" alt="اسکرین‌شات محیط متصل هوتارو نت به زبان انگلیسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/home-fa.png" alt="اسکرین‌شات صفحه اصلی هوتارو نت به زبان فارسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/home-en.png" alt="اسکرین‌شات صفحه اصلی هوتارو نت به زبان انگلیسی" width="210" /></td>
    </tr>
  </tbody>
</table>

<details>
<summary>🖼️ مشاهدهٔ تصاویر ربات ۴ مرحله‌ای اتصال و بخش درباره ما / ارتباط با سازنده (فارسی / English)</summary>
<br />
<table align="center">
  <thead>
    <tr>
      <th align="center">🤖 مراحل اتصال رباتی (فارسی)</th>
      <th align="center">🤖 مراحل اتصال رباتی (English)</th>
      <th align="center">🇮🇷 درباره ما و ربات سازنده</th>
      <th align="center">🇬🇧 درباره ما و پشتیبانی (English)</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><img src="assets/screenshots/android-stage-fa.png" alt="نمایش ربات متحرک مراحل اتصال در اندروید هوتارو نت v2.3.52 فارسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/android-stage-en.png" alt="نمایش ربات متحرک مراحل اتصال در اندروید هوتارو نت v2.3.52 انگلیسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/about-fa.png" alt="پنجره درباره ما و دکمه ارتباط با سازنده در هوتارو نت فارسی" width="210" /></td>
      <td align="center"><img src="assets/screenshots/about-en.png" alt="پنجره درباره ما و دکمه ارتباط با سازنده در هوتارو نت انگلیسی" width="210" /></td>
    </tr>
  </tbody>
</table>
</details>

---

## ✨ ویژگی‌های کلیدی HotaruNet

HotaruNet با رابط کاربری اختصاصی و موتور هوشمند **Auto-Pilot** برای عبور پایدار از محدودیت‌های شبکه و اختلالات شدید اینترنت ایران (همراه اول، ایرانسل، رایتل، مخابرات، شاتل، زیتل، آسیاتک و فیبر نوری) طراحی شده است:

- **اتصال هوشمند تک‌کلیک + مسابقه موازی میرورهای فید:** هنگام باز کردن برنامه و هر اتصال، لیست سرورها از میرورهای موازی کلود به‌صورت آنی به‌روزرسانی می‌شود و نودها بر اساس RTT اندازه‌گیری‌شده روی اینترنت خودتان رتبه‌بندی می‌شوند.
- **سنجش سرعت واقعی دانلود + پایش هیبریدی ایران (`Globalping + check-host`):** پاسخ خالی `HTTP 204` معیار سرعت نیست؛ Cloud Hub نودها را از نظر دانلود واقعی و دسترسی اپراتورهای ایران می‌سنجد و کلاینت استخر نهایی را بر اساس RTT واقعی روی اینترنت شما رتبه‌بندی می‌کند.
- **ربات متحرک ۴ مرحله‌ای و دکمهٔ مستقیم ارتباط با سازنده:** پیگیری لحظه‌ای مراحل Sync، پینگ، تست سرعت و قفل مسیر همراه با دکمهٔ انتقال مستقیم به ربات تلگرامی **[@OneForAllHubBot](https://t.me/OneForAllHubBot)** (با باز کردن مستقیم اپلیکیشن تلگرام روی ویندوز و اندروید).
- **شیلد ۵گانه پروتکل‌های ضد‌فیلتر مدرن:**
  1. **`VLESS + REALITY`** (پورت 443 با شناسه واقعی و جریان Vision)
  2. **`Hysteria 2`** (پروتکل QUIC / UDP ضد‌اختلال با کنترل ازدحام BBR)
  3. **`Shadowsocks 2022`** (AEAD با سربار کم و پایداری بالا)
  4. **`VMess + TLS`** (روی WebSocket/TLS با پشتیبانی CDN)
  5. **`Trojan + TLS`** (با ظاهر ترافیک HTTPS عادی)
- **۳ حالت تونل‌سازی در ویندوز (`v2.3.52`):**
  - **پروکسی سیستم (System Proxy):** تنظیم سریع پروکسی مرورگر با قابلیت پاکسازی و بازیابی خودکار ریجستری ویندوز هنگام بستن برنامه.
  - **بدون پروکسی (`No Proxy`):** روشن شدن سرویس محلی `SOCKS5` و `HTTP` روی پورت آزاد بدون دستکاری پروکسی ویندوز، مناسب برای مرورگر، تلگرام، ابزارهای برنامه‌نویسی و تنظیم دستی هر برنامه.
  - **کارت شبکه مجازی Wintun:** تونل‌سازی سراسری و فوق‌سریع در سطح هسته ویندوز برای تمام برنامه‌ها، بازی‌ها و ترمینال.
- **نگهبان زنده کم‌مصرف (Watchdog) و سوییچ خودکار:** در طول اتصال با حداقل حجم مصرفی (تست ۳۲ کیلوبایت هر ۳۵ ثانیه) کیفیت مسیر پایش می‌شود و در صورت افت سرعت (زیر ۶۴ کیلوبایت بر ثانیه) یا قطعی، برنامه خودکار و بدون قطعی کاربر را به سرور پرسرعت بعدی منتقل می‌کند.
- **بدون فیلتر ناعادلانه جغرافیایی:** سرورهای اروپا، آمریکا و آسیا بر اساس RTT و پایداری اندازه‌گیری‌شده روی اینترنت شما رقابت می‌کنند؛ بدون سوگیری کشور یا جریمه تأخیر فراآتلانتیک.

---

## 📚 مستندات پروژه (فارسی / English)

| سند | فارسی | English |
| --- | --- | --- |
| معرفی کامل و اسکرین‌شات‌ها | [README.fa.md](README.fa.md) | [README.md](README.md) |
| معماری کلاینت و موتور هوشمند | [ARCHITECTURE.fa.md](ARCHITECTURE.fa.md) | [ARCHITECTURE.md](ARCHITECTURE.md) |
| سیاست حفظ حریم خصوصی | [PRIVACY.fa.md](PRIVACY.fa.md) | [PRIVACY.md](PRIVACY.md) |
| خط‌مشی امنیت | [SECURITY.md](SECURITY.md) | [SECURITY.md](SECURITY.md) |

---

## ❓ سوالات متداول (FAQ)

<details>
<summary><b>آیا نسخه ویندوز هنگام انتشار آپدیت به من اعلان می‌دهد؟</b></summary>
<p>بله، دقیقاً مشابه نسخه اندروید. هر دو نسخه به محض انتشار تگ جدید در گیت‌هاب، یک پنجرهٔ اختصاصی نمایش می‌دهند که تغییرات نسخه جدید و دکمهٔ دانلود مستقیم را در اختیارتان می‌گذارد.</p>
</details>

<details>
<summary><b>کدام نسخه ویندوز پشتیبانی می‌شود و آیا نیاز به نصب پیش‌نیاز خاصی از قبل دارد؟</b></summary>
<p>ویندوز ۱۰ و ۱۱ (نسخه‌های ۶۴ بیتی) پشتیبانی می‌شوند و <b>هیچ پیش‌نیازی</b> (نه <code>.NET</code>، نه <code>VC++ Redistributable</code> و نه نصب درایور جداگانه) لازم نیست؛ همه فایل‌ها داخل خود آرشیو پرتابل قرار دارند. فقط دقت کنید ابتدا کل فایل ZIP را کامل در یک پوشه <b>Extract (استخراج)</b> کنید و مستقیم از داخل پنجره WinRAR اجرا نکنید. تنها استثنا روی ویندوزهای دست‌کاری‌شده یا خیلی سبک (مثل <i>Windows 10 LTSC / Lite</i> که مرورگر Edge کامل حذف شده) است که کافی است یک‌بار پیش‌نیاز ۲ مگابایتی رسمی مایکروسافت (<a href="https://developer.microsoft.com/en-us/microsoft-edge/webview2/">Microsoft Edge WebView2 Runtime</a>) را نصب کنید؛ همچنین دسترسی Administrator صرفاً برای <b>حالت TUN</b> نیاز است.</p>
</details>

<details>
<summary><b>تفاوت حالت System Proxy، No Proxy و TUN Mode در ویندوز چیست؟</b></summary>
<p>حالت <b>System Proxy</b> بدون نیاز به دسترسی ادمین بلافاصله مرورگرها و برنامه‌های سازگار با پروکسی سیستم را متصل می‌کند. حالت جدید <b>No Proxy</b> بدون تغییر در تنظیمات پروکسی ویندوز فقط سرویس محلی <code>SOCKS5</code> و <code>HTTP</code> را روی اولین پورت آزاد روشن می‌کند تا آی‌پی و پورت را در هر برنامه دلخواه تنظیم کنید. حالت <b>TUN</b> نیز یک کارت شبکه اختصاصی Wintun ایجاد کرده و کل ترافیک کامپیوتر (از جمله بازی‌ها و ترمینال) را از تونل رد می‌کند.</p>
</details>

<details>
<summary><b>آیا برای استفاده از هوتارو نت به لینک سابسکریپشن یا کانفیگ جداگانه نیاز دارم؟</b></summary>
<p>خیر! کافی است فایل زیپ ویندوز یا فایل APK اندروید را دانلود کنید، زبان را انتخاب کرده و دکمه اتصال را بزنید.</p>
</details>

<details>
<summary><b>آیا تست‌های پس‌زمینه حجم اینترنت زیادی مصرف می‌کنند؟</b></summary>
<p>خیر؛ تست سرعت زنده فقط با پیلود ۳۲ کیلوبایتی و هر ۳۵ ثانیه انجام می‌شود و زمان‌بندی رفرش پس‌زمینه به ۳۰ تا ۶۰ دقیقه بهینه‌سازی شده تا کمترین مصرف بسته اینترنت را داشته باشد.</p>
</details>

<details>
<summary><b>آیا هوتارو نت اطلاعات وب‌گردی کاربران را ذخیره می‌کند؟</b></summary>
<p>خیر؛ هیچ‌گونه لاگ از تاریخچه وب‌گردی، آی‌پی‌ها یا شناسه‌های سخت‌افزاری جمع‌آوری نمی‌شود (سند <a href="PRIVACY.fa.md">PRIVACY.fa.md</a> را بخوانید).</p>
</details>

---

## 🔒 توضیح دربارهٔ مخزن عمومی (Showcase Source)

این مخزن عمومی شامل **طراحی رابط کاربری (UI)، معماری کلاینت اندروید و ویندوز، سرویس پیشرفته Wintun، الگوریتم هوشمند انتخاب مسیر و سازوکار امنیتی برنامه** است.

برای جلوگیری از مسدودسازی زیرساخت و حفظ امنیت کاربران:
- هیچ **سرور، کانفیگ، لینک سابسکریپشن یا آدرس سرور جمع‌آوری** در این مخزن عمومی قرار نگرفته است (`assets/subscription.dat` خالی است).
- هیچ **توکن، کلید رمزنگاری، کوکی، پسورد یا فایل کلید** در کدهای عمومی وجود ندارد و مقادیر حساس صرفاً هنگام بیلد رسمی در باینری‌های نیتیو محافظت‌شده تزریق می‌شوند.

---

## 🙏 قدردانی از پروژه‌های متن‌باز و سازندگان الهام‌بخش

هوتارو نت بدون زحمات ارزشمند جامعهٔ متن‌باز و توسعه‌دهندگان مستقل آزادی اینترنت ممکن نبود. سپاس و احترام فراوان برای تمام این پروژه‌ها و سازندگان:

- [**2dust / v2rayNG**](https://github.com/2dust/v2rayNG) — معماری پایه کلاینت اندروید و اکوسیستم پروفایل‌ها.
- [**XTLS / Xray-core**](https://github.com/XTLS/Xray-core) — هسته نسل جدید ضد‌فیلتر `VLESS`، `REALITY`، `Vision` و `XHTTP`.
- [**SagerNet / sing-box**](https://github.com/SagerNet/sing-box) — پلتفرم جامع پروکسی برای `Hysteria2`، `TUIC v5`، `AnyTLS` و `ShadowTLS v3`.
- **Cloudflare WARP / MASQUE و Aether** — تانل بدون سرور MASQUE روی HTTP/3 و HTTP/2 با دورزدن DPI/GFW.
- [**AmneziaVPN / AmneziaWG**](https://github.com/amnezia-vpn/amneziawg-go) — الهام‌بخش مبهم‌سازی WireGuard برای شبکه‌های محدود.
- [**hufrea / ByeDPI (`ciadpi`)**](https://github.com/hufrea/byedpi) — موتور سبک دور زدن محلی DPI در حالت اضطراری ایزوله (SOS).
- [**heiher / hev-socks5-tunnel**](https://github.com/heiher/hev-socks5-tunnel) — موتور پرسرعت و کم‌مصرف TUN2SOCKS اندروید.
- [**Wintun (WireGuard)**](https://www.wintun.net) و [**Tauri 2**](https://v2.tauri.app) — درایور لایه ۳ ویندوز و فریم‌ورک سبک دسکتاپ ویندوز و لینوکس.
- [**IRCF (`ircfspace`)**](https://github.com/ircfspace) و جوامع متن‌باز آزادی اینترنت در ایران، روسیه و چین.

---

## 📲 ارتباط و حمایت از پروژه

- **دانلود آخرین نسخه:** [صفحه Releases گیت‌هاب](https://github.com/OneForAllHub/HotaruNet/releases/latest)
- **کانال رسمی تلگرام:** [@OneForAllHub](https://t.me/OneForAllHub)
- **ارتباط با سازنده:** [@OneForAllHubBot](https://t.me/OneForAllHubBot)
- **گزارش باگ و پیشنهادها:** [بخش Issues گیت‌هاب](https://github.com/OneForAllHub/HotaruNet/issues)

---

## 🏷️ هشتگ‌ها و کلیدواژه‌های جستجو (فارسی • English • Русский • 中文)

`#HotaruNet` `#فیلترشکن_رایگان` `#فیلترشکن_پرسرعت` `#فیلترشکن_اندروید` `#فیلترشکن_ویندوز` `#فیلترشکن_لینوکس` `#فیلترشکن_بدون_کانفیگ` `#وارپ` `#ریالیتی` `#دور_زدن_فیلترینگ` `#FreeVPN` `#OpenSourceVPN` `#AntiCensorship` `#CloudflareWARP` `#MASQUE` `#XrayCore` `#SingBox` `#VLESS` `#REALITY` `#Hysteria2` `#TUIC` `#AnyTLS` `#ShadowTLS` `#ByeDPI` `#БесплатныйVPN` `#ОбходБлокировок` `#ОбходDPI` `#VPNдляРоссии` `#免费VPN` `#开源VPN` `#科学上网` `#翻墙工具` `#抗审查`

</div>
