(() => {
  const invoke = window.__TAURI__.core.invoke;

  // Harden WebView UI against accidental inspection shortcuts
  document.addEventListener("contextmenu", (e) => e.preventDefault());
  document.addEventListener("keydown", (e) => {
    if (
      e.key === "F12" ||
      (e.ctrlKey && e.shiftKey && ["I", "J", "C", "i", "j", "c"].includes(e.key)) ||
      (e.ctrlKey && ["U", "u"].includes(e.key))
    ) {
      e.preventDefault();
    }
  });

  const STAGE_MAP = {
    updating_nodes: {
      step: 1,
      gif: "assets/stage1_sync.gif",
      badge: "1/4 • SYNC",
      enTitle: "Robot is hunting fresh servers! 🔍",
      faTitle: "ربات دنبال سرورهای تازه می‌گرده! 🔍",
      enSub: "Stage 1: Always updating latest nodes from cloud mirrors",
      faSub: "مرحله ۱: اول دریافت و آپدیت سریع نودهای تازه از کلود",
    },
    priority_warp_masque: {
      step: 2,
      gif: "assets/stage2_ping.gif",
      badge: "PRIORITY #1 • MASQUE",
      enTitle: "Testing Priority #1 WARP / MASQUE ⚡",
      faTitle: "تست اولویت ۱: WARP / MASQUE ⚡",
      enSub: "Connecting directly via Cloudflare MASQUE (auto-fallback if ISP blocks UDP)",
      faSub: "اتصال مستقیم با Cloudflare MASQUE (در صورت مسدودی، انتخاب خودکار سایر پروتکل‌ها)",
    },
    tcp_sweep: {
      step: 2,
      gif: "assets/stage2_ping.gif",
      badge: "2/4 • PING",
      enTitle: "Checking pings & checkpoints! 📡",
      faTitle: "چک کردن پینگ و سلامت مسیرها! 📡",
      enSub: "Stage 2: Parallel TCP reachability & smart candidate sweep",
      faSub: "مرحله ۲: پینگ‌گیری موازی و غربالگری نودهای در دسترس",
    },
    gaming_shortlist: {
      step: 2,
      gif: "assets/stage2_ping.gif",
      badge: "🎮 LOW PING",
      enTitle: "🎮 Shortlisting lowest-latency nodes (Beta)...",
      faTitle: "🎮 غربالگری سرورهای کم‌پینگ (بتا)...",
      enSub: "Finding configs with the lowest latency on your network",
      faSub: "پیدا کردن کانفیگ‌های با کمترین Latency روی اینترنت شما",
    },
    gaming_stability_1: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "BETA • 1/3",
      enTitle: "🎮 10s Stability Ping Test (Node 1)...",
      faTitle: "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۱)...",
      enSub: "Continuous 10s ping check for lowest jitter & zero loss",
      faSub: "پینگ مستمر ۱۰ ثانیه برای سنجش نوسان و پکت‌لاس • صبور باشید",
    },
    gaming_stability_2: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "BETA • 2/3",
      enTitle: "🎮 10s Stability Ping Test (Node 2)...",
      faTitle: "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۲)...",
      enSub: "Comparing stability across low-latency routes (takes longer)",
      faSub: "مقایسه پایداری و Jitter مسیرهای کم‌پینگ • کمی طول می‌کشد",
    },
    gaming_stability_3: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "BETA • 3/3",
      enTitle: "🎮 10s Stability Ping Test (Node 3)...",
      faTitle: "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۳)...",
      enSub: "Finalizing most stable low-ping gaming tunnel",
      faSub: "بررسی نهایی استیبل‌ترین سرور گیمینگ برای شما",
    },
    speed_test_wave_1: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "3/4 • SPEED",
      enTitle: "Plugging in & testing real speed! ⚡",
      faTitle: "وصل کردن کابل و تست سرعت واقعی! ⚡",
      enSub: "Stage 3: Downloading 32 KiB payload to verify real bandwidth",
      faSub: "مرحله ۳: سنجش سرعت واقعی دانلود برای انتخاب بهترین نود",
    },
    speed_test_wave_2: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "3/4 • WAVE 2",
      enTitle: "Testing Wave 2 fast backup nodes... ⚡",
      faTitle: "آزمایش موج دوم سرورهای پرسرعت... ⚡",
      enSub: "Stage 3: Probing stratified multi-protocol backups",
      faSub: "مرحله ۳: بررسی موج دوم با پروتکل‌های ضد‌فیلتر",
    },
    speed_test_wave_3: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "3/4 • WAVE 3",
      enTitle: "Scanning deep high-speed routes... ✨",
      faTitle: "کاوش عمیق مسیرهای پرسرعت جایگزین... ✨",
      enSub: "Stage 3: Finding best high-bandwidth server for your ISP",
      faSub: "مرحله ۳: جستجوی عمیق سریع‌ترین مسیر روی شبکه شما",
    },
    cloud_recovery: {
      step: 3,
      gif: "assets/stage3_speed.gif",
      badge: "3/4 • RECOVERY",
      enTitle: "Searching backup high-speed routes... 🛡️",
      faTitle: "جستجوی مسیرهای پشتیبان پرسرعت... 🛡️",
      enSub: "Stage 3: Refreshing verified backup routes for your ISP",
      faSub: "مرحله ۳: بررسی و بازیابی مسیرهای پشتیبان تاییدشده",
    },
    locking_tunnel: {
      step: 4,
      gif: "assets/stage4_locked.gif",
      badge: "4/4 • LOCKED",
      enTitle: "Yay! Locking fastest tunnel! 🎉",
      faTitle: "آخجون! قفل روی سریع‌ترین تانل! 🎉",
      enSub: "Stage 4: Activating core & securing verified fastest route",
      faSub: "مرحله ۴: راه‌اندازی هسته و تثبیت سریع‌ترین مسیر",
    },
  };

  const STRINGS = {
    en: {
      brandSub: "SMART AUTO-PILOT",
      ready: "SMART AUTO-PILOT READY",
      optimizing: "OPTIMIZING ROUTE...",
      connected: "CONNECTED",
      connectedNoProxy: "CONNECTED (NO PROXY)",
      orbConnect: "CONNECT",
      orbOptimizing: "OPTIMIZING",
      orbConnected: "CONNECTED",
      orbScanLocked: "LOCKED",
      scanReadyPrefix: "Scanning best stable server",
      scanUnlockSuffix: "Connect unlocks at 100%",
      idleHint: "Click once for autonomous fastest connection",
      idleHintNoProxy: "No Proxy mode: starts local tunnel only (manual app setup)",
      scanningHint: "Running 4-stage robot optimization...",
      modeProxy: "System Proxy",
      modeNoProxy: "No Proxy",
      modeTun: "TUN Mode",
      autoPilot: "AUTO-PILOT",
      shield: "5-RULE SHIELD",
      headIdle: "Zero-Config Adaptive Tunnel",
      headIdleNoProxy: "Local Proxy Service Only (Untouched System)",
      headOpt: "Scanning Fresh Nodes & Real Speed...",
      headConn: "Optimal Secure Route Active",
      headConnNoProxy: "Local Proxy Active (System Proxy Untouched)",
      localProxyTitleActive: "LOCAL PORTS ACTIVE • SYSTEM PROXY UNCHANGED",
      localProxyTitleSys: "LOCAL PROXY ENDPOINTS RUNNING",
      copyLabel: "COPY",
      copiedLabel: "COPIED ✓",
      aboutBtn: "About",
      creatorBtn: "Contact Creator",
      starBtn: "Star ⭐",
      aboutTitle: "About HotaruNet",
      aboutBody:
        "HotaruNet is a free, open-source autonomous anti-censorship client. Its Smart Auto-Pilot updates fresh nodes first, probes multiple censorship-resistant protocols (REALITY, XHTTP, WS+TLS, Trojan, Hysteria v1/v2, TUIC v5, AnyTLS, ShadowTLS v3 & Serverless Cloudflare WARP/MASQUE), and seamlessly fails over if a node degrades.",
      aboutSupport:
        "⭐ Your support keeps this project alive! Please give HotaruNet a Star on GitHub, message the creator on Telegram if you have feedback, and join our Telegram channel for updates.",
      starAction: "⭐ Give a Star on GitHub",
      creatorAction: "💬 Contact Creator (@OneForAllHubBot)",
      tgAction: "📢 Telegram @OneForAllHub",
      close: "Close",
      firstBadge: "💛 FREE WAY TO SUPPORT US",
      firstTitle: "Glad HotaruNet is working for you!",
      firstBody:
        "HotaruNet is 100% free, open-source, and ad-free — built with care so you can enjoy fast, effortless, unrestricted internet.\n\nYou never need to pay a cent to support this project. Giving us a ⭐ Star on GitHub is completely free and means the world to the creator — it keeps updates and fast servers alive 💛",
      firstGuideTitle: "📌 How to Star on GitHub (10 seconds)",
      firstStep1: "Click the gold button below to open our GitHub page.",
      firstStep2: "Sign in to GitHub (or create a free account in 30 seconds).",
      firstStep3: "Click the ⭐ Star button at the top-right until it turns gold!",
      firstStarCta: "⭐ Open GitHub & Give a Star",
      firstTgShort: "📢 Telegram",
      firstCreatorShort: "💬 Creator",
      firstClose: "Maybe later, thanks 💛",
      updateBadge: "🚀 NEW RELEASE",
      updateTitle: "A New Version of HotaruNet Is Available!",
      updateSummaryFallback:
        "Improved auto-pilot speed, animated 4-stage connect, No Proxy mode, and core updates are ready on the GitHub Releases page.",
      updateAction: "⬇️ DOWNLOAD UPDATE",
      updateRemind: "Remind Me Later",
      switchRoute: "Switch Route",
      switchingRoute: "Switching...",
      connectedMethodPrefix: "Method:",
      gamingBtn: "Gaming Mode",
      gamingBetaChip: "BETA",
      protoMatrixTitle: "PROTOCOLS",
      protoHubTitle: "Protocol Health & Anti-Fake Hub",
      protoHubSub: "Zero-skip Web + YouTube access test across all protocols",
      protoHubLegend: "Tap any protocol to lock/unlock • Web✓ = real payload • YT✓ = YouTube verified • FAKE = hollow 204",
      protoDeepScanBtn: "🔍 Deep Scan",
      protoDeepScanningBtn: "⏳ Scanning...",
      protoCatStealth: "Stealth & TLS Camouflage",
      protoCatQuic: "High-Speed QUIC & UDP",
      protoCatClassic: "Classic Encrypted",
      protoCatEmergency: "Emergency / DPI Bypass (Isolated)",
      protoSosSub: "Opt-in local DPI bypass • Isolated from primary 1+ MB/s pool",
      protoSosOn: "ON",
      protoSosOff: "OPT-IN",
      protoAutoBtn: "AUTO",
      protoEmergencyOff: "SOS",
      protoEmergencyOn: "SOS ON",
      protoLockHint: "LOCKED",
      protoStatusWorking: "OK",
      protoStatusTesting: "SCAN",
      protoStatusDegraded: "SLOW",
      protoStatusFake: "FAKE",
      protoStatusBlocked: "BLOCKED",
      protoStatusIdle: "READY",
      protoStatusUnavailable: "N/A",
      protoNodesSuffix: "nodes",
      gamingIdleHint: "🎮 Gaming Mode (Beta) ON • 10s ping stability check per node (takes longer)",
      gamingModalTitle: "🎮 Gaming Mode",
      gamingModalBadge: "🧪 EXPERIMENTAL BETA",
      gamingModalBody:
        "Hotaru first shortlists configs with the lowest latency on your network, then pings each candidate continuously for 10 seconds to connect to the server with the highest stability and lowest jitter.",
      gamingModalWarn:
        "⏱ Heads up: Because each low-latency candidate is tested for 10 seconds to ensure peak stability, connecting may take longer (~30–40 seconds). This feature is currently in Beta.",
      gamingEnableBtn: "Enable Gaming Mode",
      gamingEnableNextBtn: "Enable (Next Connect)",
      directAppsBtn: "Split tunneling",
      directAppsModalTitle: "Split tunneling",
      directAppsModalSub:
        "Rules for specific apps. An app's route and DNS queries always take the same path, so the address never leaks outside the tunnel.",
      splitOff: "Off",
      splitOnly: "Only selected",
      splitExcept: "All except selected",
      splitDescOff: "Split tunneling is off. All apps go through the VPN tunnel.",
      splitDescOnly: "Only selected apps go through the VPN tunnel. All other traffic goes directly.",
      splitDescExcept: "Selected apps bypass VPN and go directly. All other traffic goes through the tunnel.",
      appsCountPrefix: "APPS",
      browseExe: "📂 Browse...",
      clearApps: "Clear",
      searchPlaceholder: "Search apps or enter app name...",
      cancel: "Cancel",
      saveApps: "Save Rules",
      loadingApps: "Scanning installed apps...",
      noAppsFound: "No matching apps found. Type an app name above and click +.",
      aboutSecurityBtn: "🛡️ Why Windows SmartScreen Warns?",
      secNoticeBadge: "🛡️ OPEN-SOURCE VERIFIED",
      secNoticeTitle: "Why Windows May Show \"Unknown Publisher\"",
      secNoticeBody:
        "HotaruNet is 100% free, open-source anti-censorship software. Because we do not purchase expensive commercial EV code-signing certificates, Windows Defender SmartScreen may show an \"Unknown publisher\" prompt on first launch.\n\nThis does NOT mean the app is unsafe. Every release is compiled transparently on GitHub Actions from public source code.",
      secNoticeVerifyBox:
        "✓ 100% Open-Source: github.com/OneForAllHub/HotaruNet\n✓ Verify SHA-256 checksum on GitHub Releases\n✓ If SmartScreen appears: Click \"More info\" → \"Run anyway\"",
      secNoticeGithubBtn: "🔍 View Source & SHA-256 on GitHub",
      secNoticeCloseBtn: "Got It, Continue",
      speedtestBtn: "Speedtest",
      speedtestTitle: "LIVE TUNNEL SPEEDTEST",
      stPhasePing: "PING",
      stPhaseDown: "DOWNLOAD",
      stPhaseUp: "UPLOAD",
      stPhaseDone: "COMPLETE",
      stPhaseError: "ERROR",
      stPingLbl: "PING",
      stDownLbl: "DOWNLOAD",
      stUpLbl: "UPLOAD",
      stRunAgain: "Run Again",
      stTesting: "Testing...",
      stPromptTitle: "Tunnel Speedtest",
      stPromptBody: "Please connect to HotaruNet first so the speedtest measures your active tunnel configuration.",
      stPromptConnect: "Connect",
      stErrorText: "Speedtest could not reach the test server through your active tunnel. Please check your connection and try again.",
    },
    fa: {
      brandSub: "اتصال هوشمند خودکار",
      ready: "آماده اتصال هوشمند",
      optimizing: "در حال بهینه‌سازی ۴ مرحله‌ای...",
      connected: "متصل",
      connectedNoProxy: "متصل (بدون پروکسی سیستم)",
      orbConnect: "اتصال",
      orbOptimizing: "انتخاب خودکار",
      orbConnected: "قطع اتصال",
      orbScanLocked: "قفل تا ۱۰۰٪",
      scanReadyPrefix: "در حال اسکن بهترین سرور پایدار",
      scanUnlockSuffix: "اتصال در ۱۰۰٪ فعال می‌شود",
      idleHint: "برای انتخاب خودکار سریع‌ترین سرور کلیک کنید",
      idleHintNoProxy: "حالت بدون پروکسی: فقط سرویس فعال می‌شود بدون تغییر پروکسی ویندوز",
      scanningHint: "آپدیت نودها و تست سرعت واقعی...",
      modeProxy: "پروکسی سیستم",
      modeNoProxy: "بدون پروکسی",
      modeTun: "حالت TUN",
      autoPilot: "هوش مصنوعی مسیر",
      shield: "شیلد ۵گانه فعال",
      headIdle: "انتخاب تمام‌خودکار سرور بر اساس شبکه شما",
      headIdleNoProxy: "سرویس محلی آماده تنظیم دستی روی برنامه‌ها",
      headOpt: "آپدیت نودها و تست سرعت واقعی...",
      headConn: "مسیر هوشمند و ایمن فعال است",
      headConnNoProxy: "سرویس فعال است (پروکسی سیستم ست نشده)",
      localProxyTitleActive: "سرویس فعال است • پورت و آی‌پی برای تنظیم دستی",
      localProxyTitleSys: "پورت‌های فعال پروکسی محلی",
      copyLabel: "کپی",
      copiedLabel: "کپی شد ✓",
      aboutBtn: "درباره ما",
      creatorBtn: "ارتباط با سازنده",
      starBtn: "ستاره ⭐",
      aboutTitle: "درباره HotaruNet",
      aboutBody:
        "HotaruNet یک پروژهٔ رایگان و هوشمند برای دسترسی آزاد به اینترنت است. موتور خودکار برنامه ابتدا لیست نودها را آپدیت کرده و سریع‌ترین مسیر بین پروتکل‌های ضد‌فیلتر (REALITY، XHTTP، WS+TLS، Trojan، Hysteria v1/v2، TUIC v5، AnyTLS، ShadowTLS v3 و Cloudflare WARP/MASQUE) را انتخاب می‌کند و هنگام افت سرعت یا قطعی به‌صورت خودکار جابه‌جا می‌شود.",
      aboutSupport:
        "⭐ حمایت شما باعث ادامهٔ پروژه می‌شود! برای تداوم و رایگان ماندن HotaruNet در گیت‌هاب به ما ستاره (Star) بدهید و برای ارتباط مستقیم با سازنده یا دریافت نسخه‌های جدید به تلگرام بپیوندید.",
      starAction: "⭐ حمایت و ستاره در گیت‌هاب",
      creatorAction: "💬 ارتباط با سازنده (@OneForAllHubBot)",
      tgAction: "📢 کانال تلگرام @OneForAllHub",
      close: "بستن",
      firstBadge: "💛 حمایت رایگان از پروژه",
      firstTitle: "خوشحالیم که HotaruNet همراه شماست!",
      firstBody:
        "HotaruNet کاملاً رایگان، متن‌باز و بدون تبلیغات است و فقط با هدف راحتی شما و دسترسی آزاد و بی‌دردسر به اینترنت ساخته شده.\n\nبرای حمایت از سازنده و ادامهٔ آپدیت‌ها و سرورهای پرسرعت، اصلاً نیازی به پرداخت هیچ هزینه‌ای نیست — تنها یک ستاره (⭐ Star) در گیت‌هاب بزرگ‌ترین انرژی و دلگرمی برای ادامهٔ این مسیر است 💛",
      firstGuideTitle: "📌 آموزش تصویری ستاره دادن در گیت‌هاب (۱۰ ثانیه)",
      firstStep1: "دکمه طلایی پایین را بزنید تا صفحه گیت‌هاب باز شود.",
      firstStep2: "وارد حساب گیت‌هاب شوید (یا در ۳۰ ثانیه رایگان بسازید).",
      firstStep3: "در بالای صفحه روی دکمه ⭐ Star کلیک کنید تا طلایی شود!",
      firstStarCta: "⭐ رفتن به گیت‌هاب و دادن ستاره",
      firstTgShort: "📢 کانال تلگرام",
      firstCreatorShort: "💬 ارتباط با سازنده",
      firstClose: "شاید بعداً، ممنون 💛",
      updateBadge: "🚀 نسخه جدید",
      updateTitle: "آپدیت جدید HotaruNet منتشر شد!",
      updateSummaryFallback:
        "بهبود سرعت انتخاب خودکار، نمایش مراحل انیمیشنی اتصال و اضافه شدن حالت No Proxy در نسخه جدید آماده دانلود است.",
      updateAction: "⬇️ دریافت نسخه جدید",
      updateRemind: "بعداً یادآوری کن",
      switchRoute: "تعویض مسیر",
      switchingRoute: "در حال تعویض...",
      connectedMethodPrefix: "متود متصل:",
      gamingBtn: "حالت گیمینگ",
      gamingBetaChip: "بتا",
      protoMatrixTitle: "پروتکل‌ها",
      protoHubTitle: "مرکز سلامت و تست واقعی پروتکل‌ها",
      protoHubSub: "اسکن بدون اسکیپ + تست واقعی یوتیوب و وب (ضد فیک)",
      protoHubLegend: "برای قفل روی هر پروتکل لمس کنید • Web✓ = دانلود واقعی • YT✓ = یوتیوب تاییدشده • FAKE = اتصال فیک",
      protoDeepScanBtn: "🔍 اسکن کامل",
      protoDeepScanningBtn: "⏳ در حال اسکن...",
      protoCatStealth: "ضد‌فیلتر و استتار TLS",
      protoCatQuic: "پرسرعت QUIC و UDP",
      protoCatClassic: "رمزنگاری کلاسیک",
      protoCatEmergency: "حالت اضطراری / دور زدن DPI (ایزوله)",
      protoSosSub: "دور زدن محلی DPI (اختیاری) • جدا از لیست سرورهای اصلی",
      protoSosOn: "فعال",
      protoSosOff: "خاموش",
      protoAutoBtn: "خودکار",
      protoEmergencyOff: "اضطراری",
      protoEmergencyOn: "اضطراری فعال",
      protoLockHint: "قفل",
      protoStatusWorking: "سالم",
      protoStatusTesting: "اسکن",
      protoStatusDegraded: "کند",
      protoStatusFake: "فیک",
      protoStatusBlocked: "مسدود",
      protoStatusIdle: "آماده",
      protoStatusUnavailable: "ناموجود",
      protoNodesSuffix: "نود",
      gamingIdleHint: "🎮 حالت گیمینگ (بتا) فعال • تست پینگ ۱۰ ثانیه‌ای هر سرور (اتصال کمی طول می‌کشد)",
      gamingModalTitle: "🎮 حالت گیمینگ",
      gamingModalBadge: "🧪 آزمایشی (بتا)",
      gamingModalBody:
        "در این حالت، هوتارو ابتدا کانفیگ‌هایی که کمترین پینگ (Latency) را روی اینترنت شما دارند لیست می‌کند و سپس با هرکدام به مدت ۱۰ ثانیه پینگ مستمر می‌گیرد تا پایدارترین سرور (کمترین نوسان و بدون پکت‌لاس) را انتخاب کند.",
      gamingModalWarn:
        "⏱ توجه: به دلیل تست پایداری ۱۰ ثانیه‌ای روی هر سرور و انتخاب بهترین پینگ و استیبلی، زمان اتصال بیشتر از حالت عادی طول می‌کشد (حدود ۳۰ تا ۴۰ ثانیه). همچنین این قابلیت فعلاً در نسخه بتا (آزمایشی) قرار دارد.",
      gamingEnableBtn: "فعال‌سازی حالت گیمینگ",
      gamingEnableNextBtn: "فعال‌سازی (اتصال بعدی)",
      directAppsBtn: "تونل انتخابی",
      directAppsModalTitle: "تونل‌سازی انتخابی (Split Tunneling)",
      directAppsModalSub:
        "قوانین برای برنامه‌های مشخص. مسیر و درخواست‌های DNS هر برنامه همیشه از یک مسیر می‌روند تا آی‌پی لو نرود.",
      splitOff: "خاموش",
      splitOnly: "فقط انتخابی‌ها",
      splitExcept: "همه به‌جز انتخابی‌ها",
      splitDescOff: "تونل‌سازی انتخابی خاموش است. ترافیک تمام برنامه‌ها از تونل VPN عبور می‌کند.",
      splitDescOnly: "فقط برنامه‌های انتخاب‌شده از VPN عبور می‌کنند و بقیه مستقیم وصل می‌شوند.",
      splitDescExcept: "برنامه‌های انتخاب‌شده مستقیم و بدون VPN وصل می‌شوند و بقیه از تونل عبور می‌کنند.",
      appsCountPrefix: "برنامه‌ها",
      browseExe: "📂 انتخاب فایل...",
      clearApps: "پاکسازی",
      searchPlaceholder: "جستجوی برنامه یا وارد کردن نام برنامه...",
      cancel: "انصراف",
      saveApps: "ذخیره قوانین",
      loadingApps: "در حال اسکن برنامه‌های نصب‌شده...",
      noAppsFound: "برنامه‌ای یافت نشد. نام برنامه را بالا نوشته و دکمه + را بزنید.",
      aboutSecurityBtn: "🛡️ چرا ویندوز هشدار امنیتی می‌دهد؟",
      secNoticeBadge: "🛡️ متن‌باز و تاییدشده",
      secNoticeTitle: "چرا ویندوز ممکن است هشدار «ناشر ناشناس» بدهد؟",
      secNoticeBody:
        "HotaruNet یک پروژهٔ کاملاً رایگان و متن‌باز برای دسترسی آزاد به اینترنت است. چون گواهی تجاری گران‌قیمت امضای کد مایکروسافت (EV Code Signing) خریداری نشده، ممکن است ویندوز در اولین اجرا پیام SmartScreen یا «Unknown publisher» نمایش دهد.\n\nاین هشدار به معنی ناامن بودن برنامه نیست! تمام نسخه‌ها مستقیماً از کد منبع عمومی در GitHub Actions ساخته می‌شوند.",
      secNoticeVerifyBox:
        "✓ کد کاملاً باز در GitHub: OneForAllHub/HotaruNet\n✓ امکان بررسی هش SHA-256 در صفحه Releases\n✓ در پنجره هشدار ویندوز: More info ← Run anyway را بزنید",
      secNoticeGithubBtn: "🔍 مشاهده کد منبع و SHA-256 در گیت‌هاب",
      secNoticeCloseBtn: "متوجه شدم، ادامه",
      speedtestBtn: "تست سرعت",
      speedtestTitle: "تست سرعت تونل فعال",
      stPhasePing: "پینگ",
      stPhaseDown: "دانلود",
      stPhaseUp: "آپلود",
      stPhaseDone: "نتیجه نهایی",
      stPhaseError: "خطا",
      stPingLbl: "پینگ",
      stDownLbl: "دانلود",
      stUpLbl: "آپلود",
      stRunAgain: "تست مجدد",
      stTesting: "در حال تست...",
      stPromptTitle: "تست سرعت تونل",
      stPromptBody: "لطفاً ابتدا به HotaruNet متصل شوید تا تست سرعت روی همان کانفیگ فعال انجام شود.",
      stPromptConnect: "اتصال",
      stErrorText: "تست سرعت با خطا مواجه شد. لطفاً اتصال تونل را بررسی کنید و دوباره امتحان کنید.",
    },
  };

  let settings = {
    language: "en",
    first_run_language_chosen: true,
    first_connect_guide_shown: true,
    tunnel_mode: "system_proxy",
    direct_apps_enabled: false,
    direct_apps: [],
    split_tunnel_mode: "off",
    security_notice_shown: false,
    platform: "windows",
    close_to_tray: true,
    tun_service_installed: false,
    autostart: false,
    repo_url: "https://github.com/OneForAllHub/HotaruNet",
    telegram_url: "https://t.me/OneForAllHub",
    creator_telegram_url: "https://t.me/OneForAllHubBot",
    version: "2.3.45",
  };
  let status = {
    state: "idle",
    mode: "system_proxy",
    is_running: false,
    is_optimizing: false,
    connect_stage: "idle",
    listen_ip: "127.0.0.1",
    socks_port: 10808,
    http_port: 10809,
    ping_ms: 0,
    scan_percent: 0,
    scan_running: false,
    scan_done: false,
    healthy_count: 0,
    network_summary_en: "Auto Network • MTU 1380",
    network_summary_fa: "شبکه خودکار • MTU 1380",
    mtu: 1380,
    pool_count: 0,
    down_bytes: 0,
    up_bytes: 0,
    connected_users: 0,
    error_message: null,
  };
  let discoveredApps = [];
  let draftSplitMode = "off";
  let draftSelectedApps = new Set();
  let loadingDirectApps = false;
  let switchRouteBusy = false;
  let connectedAtMs = null;
  let prevRunningForStarCount = false;
  let modalPromptLang = "en";
  let toggleBusy = false;
  let lastToggleClickMs = 0;
  let toggleEpoch = 0;
  let updateResult = null;
  let updateDismissed = false;
  let updateCheckCompleted = false;
  let previousRunning = false;
  let lastMascotSrc = "";
  let socksCopiedUntil = 0;
  let httpCopiedUntil = 0;
  let pollTimer = null;

  const el = (id) => document.getElementById(id);

  function cleanReleaseNotes(raw, isFa) {
    if (!raw || !raw.trim()) {
      return isFa ? STRINGS.fa.updateSummaryFallback : STRINGS.en.updateSummaryFallback;
    }
    const cleaned = raw
      .replace(/\*\*/g, "")
      .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
      .replace(/^[ \t]*-[ \t]+/gm, "• ")
      .trim();
    return cleaned.length > 0
      ? cleaned
      : isFa
      ? STRINGS.fa.updateSummaryFallback
      : STRINGS.en.updateSummaryFallback;
  }

  function toPersianDigits(str) {
    const map = { "0": "۰", "1": "۱", "2": "۲", "3": "۳", "4": "۴", "5": "۵", "6": "۶", "7": "۷", "8": "۸", "9": "۹", ",": "،" };
    return String(str).replace(/[0-9,]/g, (c) => map[c] || c);
  }

  function formatDuration(sec) {
    const h = String(Math.floor(sec / 3600)).padStart(2, "0");
    const m = String(Math.floor((sec % 3600) / 60)).padStart(2, "0");
    const s = String(sec % 60).padStart(2, "0");
    return `${h}:${m}:${s}`;
  }

  function formatTraffic(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  function resolveStageMeta() {
    const key = status.connect_stage && STAGE_MAP[status.connect_stage]
      ? status.connect_stage
      : "updating_nodes";
    return STAGE_MAP[key];
  }

  function render() {
    const isFa = settings.language === "fa";
    const t = STRINGS[isFa ? "fa" : "en"];
    document.documentElement.lang = isFa ? "fa" : "en";
    document.documentElement.dir = isFa ? "rtl" : "ltr";

    el("langFa").classList.toggle("active", isFa);
    el("langEn").classList.toggle("active", !isFa);
    el("brandSub").textContent = t.brandSub;

    const isRunning = status.is_running;
    const isOpt = !isRunning && (status.is_optimizing || toggleBusy);
    const mode = status.mode || settings.tunnel_mode || "system_proxy";
    const isNoProxy = mode === "no_proxy";

    const statusPill = el("statusPill");
    statusPill.classList.toggle("connected", isRunning);
    statusPill.classList.toggle("optimizing", isOpt);
    const pingSuffix = isRunning && status.ping_ms > 0 ? ` • ${status.ping_ms}ms` : "";
    el("statusText").textContent = isRunning
      ? `${isNoProxy ? t.connectedNoProxy : t.connected}${pingSuffix}`
      : isOpt
      ? t.optimizing
      : t.ready;

    const orbBtn = el("btnConnect");
    orbBtn.classList.toggle("connected", isRunning);
    orbBtn.classList.toggle("optimizing", isOpt);
    orbBtn.classList.remove("scan-locked");
    orbBtn.disabled = false;
    el("orbLabel").textContent = isRunning ? t.orbConnected : isOpt ? t.orbOptimizing : t.orbConnect;

    const scanWrap = el("orbScanWrap");
    if (scanWrap) {
      scanWrap.classList.add("hidden");
    }
    const scanTrack = el("scanProgressTrack");
    if (scanTrack) {
      scanTrack.classList.add("hidden");
    }

    // Animated stage robot GIF inside orb & 4-stage card below orb
    const mascotWrap = el("orbMascotWrap");
    const stageCard = el("stageCard");
    if (isOpt) {
      const stageMeta = resolveStageMeta();
      mascotWrap.classList.remove("hidden");
      stageCard.classList.remove("hidden");

      if (lastMascotSrc !== stageMeta.gif) {
        lastMascotSrc = stageMeta.gif;
        el("orbMascotGif").src = stageMeta.gif;
      }
      el("orbStageBadge").textContent = stageMeta.badge;

      const stagePillTxt = isFa
        ? `مرحله ${toPersianDigits(stageMeta.step)}/۴`
        : `STAGE ${stageMeta.step}/4`;
      el("stagePill").textContent = stagePillTxt;
      el("stageTitle").textContent = isFa ? stageMeta.faTitle : stageMeta.enTitle;
      el("stageSub").textContent = isFa ? stageMeta.faSub : stageMeta.enSub;

      for (let i = 1; i <= 4; i++) {
        const bar = el(`stageBar${i}`);
        bar.classList.toggle("done", i < stageMeta.step);
        bar.classList.toggle("active", i === stageMeta.step);
      }
    } else {
      mascotWrap.classList.add("hidden");
      stageCard.classList.add("hidden");
      lastMascotSrc = "";
    }

    const count = status.connected_users || 0;
    const countUpdatedAt = status.connected_users_updated_at_ms || 0;
    // Same 150s window as HotaruCommunityCounter / telemetry.rs. A cached value
    // from an earlier session is labelled "last known", never as live. Legacy
    // services that don't send a timestamp yet keep the previous display (their
    // count is still refreshed by beats every 60s).
    const countIsFresh =
      countUpdatedAt > 0
        ? Date.now() >= countUpdatedAt && Date.now() - countUpdatedAt <= 180_000
        : true;
    const badge = el("fireflyBadge");
    badge.classList.toggle("connected", isRunning);
    let badgeMsg;
    if (isRunning) {
      if (isFa) {
        if (!countIsFresh) {
          badgeMsg = "شما هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید";
        } else {
          badgeMsg = count <= 1
            ? "۱ نفر (شما) هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید"
            : `شما و ${toPersianDigits((count - 1).toLocaleString("en-US"))} نفر دیگر هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید`;
        }
      } else {
        if (!countIsFresh) {
          badgeMsg = "You are watching the fireflies tonight";
        } else {
          badgeMsg = count <= 1
            ? "1 soul (You) watching the fireflies tonight"
            : `You and ${(count - 1).toLocaleString("en-US")} others watching the fireflies tonight`;
        }
      }
    } else if (isFa) {
      if (count <= 0) {
        badgeMsg = "کرم‌های شب‌تاب در انتظار شما هستند";
      } else if (countIsFresh) {
        badgeMsg = `${toPersianDigits(count.toLocaleString("en-US"))} نفر هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنند`;
      } else {
        badgeMsg = `آخرین آمار: ${toPersianDigits(count.toLocaleString("en-US"))} نفر در حال تماشای کرم‌های شب‌تاب`;
      }
    } else {
      if (count <= 0) {
        badgeMsg = "The fireflies are waiting for you";
      } else if (countIsFresh) {
        badgeMsg = `${count.toLocaleString("en-US")} people watching the fireflies tonight`;
      } else {
        badgeMsg = `Last known: ${count.toLocaleString("en-US")} people watching the fireflies`;
      }
    }
    el("fireflyText").textContent = `✨ ${badgeMsg}`;

    if (isRunning) {
      if (!connectedAtMs) connectedAtMs = Date.now();
      el("heroSubIdle").classList.add("hidden");
      el("heroSubConnected").classList.remove("hidden");
      const elapsedSec = Math.max(0, Math.floor((Date.now() - connectedAtMs) / 1000));
      el("durationText").textContent = formatDuration(elapsedSec);
      const methodStr = (status.active_method || "").trim();
      const methodPill = el("activeMethodPill");
      if (methodStr.length > 0) {
        el("activeMethodVal").textContent = methodStr;
        methodPill.classList.remove("hidden");
      } else {
        methodPill.classList.add("hidden");
      }
      el("downText").textContent = formatTraffic(status.down_bytes || 0);
      el("upText").textContent = formatTraffic(status.up_bytes || 0);
      const swBtn = el("btnSwitchRoute");
      swBtn.disabled = switchRouteBusy;
      swBtn.classList.toggle("spinning", switchRouteBusy);
      el("switchRouteText").textContent = switchRouteBusy ? t.switchingRoute : t.switchRoute;

      if (!prevRunningForStarCount) {
        prevRunningForStarCount = true;
        if (!settings.first_connect_guide_shown) {
          invoke("record_successful_connect")
            .then((count) => {
              if (Number(count) >= 3 && !settings.first_connect_guide_shown) {
                settings.first_connect_guide_shown = true;
                invoke("mark_first_connect_shown").catch(() => {});
                el("firstConnectModal").classList.remove("hidden");
              }
            })
            .catch(() => {});
        }
      }
    } else {
      prevRunningForStarCount = false;
      connectedAtMs = null;
      if (isOpt) {
        el("heroSubIdle").classList.add("hidden");
      } else {
        el("heroSubIdle").classList.remove("hidden");
        el("idleHint").textContent = settings.gaming_mode
          ? t.gamingIdleHint
          : isNoProxy
          ? t.idleHintNoProxy
          : t.idleHint;
      }
      el("heroSubConnected").classList.add("hidden");
    }

    // Local Proxy IP & Port card (prominently shown in No Proxy mode when connected, and also visible in System Proxy)
    const localProxyCard = el("localProxyCard");
    if (isRunning && (isNoProxy || mode === "system_proxy")) {
      const ip = status.listen_ip || "127.0.0.1";
      const socks = status.socks_port || 10808;
      const http = status.http_port || 10809;
      localProxyCard.classList.remove("hidden");
      localProxyCard.classList.toggle("no-proxy-active", isNoProxy);
      el("localProxyTitle").textContent = isNoProxy ? t.localProxyTitleActive : t.localProxyTitleSys;
      el("localIpPill").textContent = `IP: ${ip}`;
      el("socksEndpointText").textContent = `${ip}:${socks}`;
      el("httpEndpointText").textContent = `${ip}:${http}`;

      const nowMs = Date.now();
      const sCopied = nowMs < socksCopiedUntil;
      const hCopied = nowMs < httpCopiedUntil;
      el("copySocksBtn").classList.toggle("copied", sCopied);
      el("copyHttpBtn").classList.toggle("copied", hCopied);
      el("socksCopyHint").textContent = sCopied ? t.copiedLabel : t.copyLabel;
      el("httpCopyHint").textContent = hCopied ? t.copiedLabel : t.copyLabel;
    } else {
      localProxyCard.classList.add("hidden");
    }

    const errBox = el("errorBanner");
    if (status.error_message && !isOpt) {
      errBox.textContent = status.error_message;
      errBox.classList.remove("hidden");
    } else {
      errBox.classList.add("hidden");
    }

    const proxyBtn = el("modeProxy");
    const noProxyBtn = el("modeNoProxy");
    const tunBtn = el("modeTun");
    const isLinux = settings.platform === "linux";
    proxyBtn.textContent = t.modeProxy;
    noProxyBtn.textContent = t.modeNoProxy;
    tunBtn.textContent = t.modeTun;
    proxyBtn.classList.toggle("active", mode === "system_proxy");
    noProxyBtn.classList.toggle("active", mode === "no_proxy");
    tunBtn.classList.toggle("active", mode === "tun" && !isLinux);
    tunBtn.classList.toggle("hidden", isLinux);
    proxyBtn.disabled = isRunning || isOpt;
    noProxyBtn.disabled = isRunning || isOpt;
    tunBtn.disabled = isLinux || isRunning || isOpt;

    // Gaming Mode (Beta) + Per-App Direct Bypass pills
    const gamingPill = el("btnGamingMode");
    gamingPill.classList.toggle("active", Boolean(settings.gaming_mode));
    el("gamingModeText").textContent = t.gamingBtn;
    el("gamingBetaChip").textContent = t.gamingBetaChip;
    el("gamingModalTitle").textContent = t.gamingModalTitle;
    el("gamingModalBadge").textContent = t.gamingModalBadge;
    el("gamingModalBody").textContent = t.gamingModalBody;
    el("gamingModalWarn").textContent = t.gamingModalWarn;
    el("gamingCancelBtn").textContent = t.cancel;
    el("gamingConfirmBtn").textContent = isRunning ? t.gamingEnableNextBtn : t.gamingEnableBtn;

    const splitMode = settings.split_tunnel_mode || (settings.direct_apps_enabled ? "all_except_selected" : "off");
    const activeAppsCount =
      splitMode !== "off" && Array.isArray(settings.direct_apps)
        ? settings.direct_apps.length
        : 0;
    const directPill = el("btnDirectApps");
    directPill.classList.toggle("active", activeAppsCount > 0);
    const countSuffix =
      activeAppsCount > 0
        ? ` (${isFa ? toPersianDigits(activeAppsCount) : activeAppsCount})`
        : "";
    el("directAppsText").textContent = `${t.directAppsBtn}${countSuffix}`;

    el("directModalTitle").textContent = t.directAppsModalTitle;
    el("directModalSub").textContent = t.directAppsModalSub;
    el("splitModeOff").textContent = t.splitOff;
    el("splitModeOnly").textContent = t.splitOnly;
    el("splitModeExcept").textContent = t.splitExcept;
    el("btnBrowseExe").textContent = t.browseExe;
    el("btnClearDirectApps").textContent = t.clearApps;
    el("directSearchInput").placeholder = t.searchPlaceholder;
    el("directCancelBtn").textContent = t.cancel;
    el("directSaveBtn").textContent = t.saveApps;

    el("aboutSecurityBtn").textContent = t.aboutSecurityBtn;
    el("aboutSecurityBtn").classList.toggle("hidden", settings.platform !== "windows");
    el("secNoticeBadge").textContent = t.secNoticeBadge;
    el("secNoticeTitle").textContent = t.secNoticeTitle;
    el("secNoticeBody").textContent = t.secNoticeBody;
    el("secNoticeVerifyBox").textContent = t.secNoticeVerifyBox;
    el("secNoticeGithubBtn").textContent = t.secNoticeGithubBtn;
    el("secNoticeCloseBtn").textContent = t.secNoticeCloseBtn;

    const smartCard = el("smartCard");
    smartCard.classList.toggle("connected", isRunning);
    smartCard.classList.toggle("optimizing", isOpt);
    el("cardAutoPilot").textContent = t.autoPilot;
    el("shieldPill").textContent = t.shield;
    renderProtocolMatrix(t);
    const activeMethodStr = (status.active_method || "").trim();
    el("cardHeadline").textContent = isRunning
      ? activeMethodStr.length > 0
        ? isFa
          ? `${t.connectedMethodPrefix} \u2066${activeMethodStr}\u2069`
          : `${t.connectedMethodPrefix} ${activeMethodStr}`
        : isNoProxy
        ? t.headConnNoProxy
        : t.headConn
      : isOpt
      ? t.headOpt
      : (isNoProxy ? t.headIdleNoProxy : t.headIdle);

    const netSum = isFa ? status.network_summary_fa : status.network_summary_en;
    const pool = status.pool_count || 0;
    if (pool > 0) {
      el("cardDetail").textContent = isFa
        ? `${netSum} (شامل ${toPersianDigits(pool)} گره فعال)`
        : `${netSum} • ${pool} nodes`;
    } else {
      el("cardDetail").textContent = netSum;
    }

    el("aboutBtnText").textContent = t.aboutBtn;
    el("creatorBtnText").textContent = t.creatorBtn;
    el("starBtnText").textContent = t.starBtn;

    // Update About & FirstConnect modal texts
    el("aboutTitle").textContent = t.aboutTitle;
    el("aboutVer").textContent = `v${settings.version} • ${settings.platform === 'linux' ? 'Linux' : 'Windows'} • OneForAllHub`;
    el("aboutBody").textContent = t.aboutBody;
    el("aboutSupportBox").textContent = t.aboutSupport;
    el("aboutStarBtn").textContent = t.starAction;
    el("aboutCreatorBtn").textContent = t.creatorAction;
    el("aboutTgBtn").textContent = t.tgAction;
    el("aboutCloseBtn").textContent = t.close;

    const upBtn = el("aboutUpdateBtn");
    if (updateResult && updateResult.has_update) {
      upBtn.textContent = isFa
        ? `⬇️ نسخه جدید v${updateResult.latest_version} منتشر شد`
        : `⬇️ Update Available: v${updateResult.latest_version}`;
      upBtn.classList.remove("hidden");
    } else {
      upBtn.classList.add("hidden");
    }

    el("firstConnBadge").textContent = t.firstBadge;
    el("firstConnTitle").textContent = t.firstTitle;
    el("firstConnBody").textContent = t.firstBody;
    if (el("firstConnGuideTitle")) el("firstConnGuideTitle").textContent = t.firstGuideTitle;
    if (el("firstConnStep1Num")) el("firstConnStep1Num").textContent = isFa ? "۱" : "1";
    if (el("firstConnStep2Num")) el("firstConnStep2Num").textContent = isFa ? "۲" : "2";
    if (el("firstConnStep3Num")) el("firstConnStep3Num").textContent = isFa ? "۳" : "3";
    if (el("firstConnStep1Text")) el("firstConnStep1Text").textContent = t.firstStep1;
    if (el("firstConnStep2Text")) el("firstConnStep2Text").textContent = t.firstStep2;
    if (el("firstConnStep3Text")) el("firstConnStep3Text").textContent = t.firstStep3;
    el("firstConnStarBtn").textContent = t.firstStarCta;
    el("firstConnCreatorBtn").textContent = t.firstCreatorShort;
    el("firstConnTgBtn").textContent = t.firstTgShort;
    el("firstConnCloseBtn").textContent = t.firstClose;

    // HotaruUpdateDialog rendering (mirrors Android parity)
    el("updateBadge").textContent = t.updateBadge;
    el("updateTitle").textContent = t.updateTitle;
    el("updateVerCurr").textContent = `v${settings.version}`;
    el("updateVerNext").textContent = updateResult ? `v${updateResult.latest_version}` : `v${settings.version}`;
    el("updateNotes").textContent = cleanReleaseNotes(updateResult ? updateResult.release_notes : "", isFa);
    el("updateDownloadBtn").textContent = t.updateAction;
    el("updateDismissBtn").textContent = t.updateRemind;

    if (updateResult && updateResult.has_update && !updateDismissed) {
      el("updateModal").classList.remove("hidden");
    }
  }

  async function triggerUpdateCheck() {
    try {
      const up = await invoke("check_update");
      if (up && up.checked_ok) {
        updateCheckCompleted = true;
      }
      if (up && up.has_update && up.latest_version) {
        updateResult = up;
        render();
      }
    } catch (_) {}
  }

  function scheduleNextPoll() {
    if (pollTimer) clearTimeout(pollTimer);
    if (document.visibilityState === "hidden") {
      // Dramatically reduce idle IPC polling while hidden in tray or minimized.
      pollTimer = setTimeout(refreshStatus, 5000);
      return;
    }
    const scanPending = !status.is_running && (!status.scan_done || Number(status.scan_percent || 0) < 100);
    const fastMode = !status.is_running && (status.is_optimizing || toggleBusy || scanPending);
    pollTimer = setTimeout(refreshStatus, fastMode ? 260 : 800);
  }

  async function refreshStatus() {
    try {
      const nextStatus = await invoke("get_status");
      const justConnected = nextStatus.is_running && !previousRunning;
      previousRunning = nextStatus.is_running;
      status = nextStatus;
      render();

      if (justConnected && !updateCheckCompleted && !updateResult) {
        setTimeout(triggerUpdateCheck, 1500);
      }
    } catch (_) {
    } finally {
      scheduleNextPoll();
    }
  }

  async function init() {
    try {
      settings = await invoke("get_settings");
      status = await invoke("get_status");
      previousRunning = status.is_running;
    } catch (_) {}
    render();
    if (!settings.first_run_language_chosen) {
      modalPromptLang = settings.language || "en";
      el("chooseEn").classList.toggle("selected", modalPromptLang === "en");
      el("chooseFa").classList.toggle("selected", modalPromptLang === "fa");
      el("langModal").classList.remove("hidden");
    } else if (!settings.security_notice_shown && settings.platform === "windows") {
      el("securityNoticeModal").classList.remove("hidden");
    }
    if (window.__TAURI__ && window.__TAURI__.event && window.__TAURI__.event.listen) {
      window.__TAURI__.event.listen("open-direct-apps", () => {
        openDirectAppsModal();
      });
    }
    // App start is already covered by the Rust silent_warmup (forced fetch).
    // Fetch again only when the window becomes visible after being hidden.
    document.addEventListener("visibilitychange", () => {
      if (document.visibilityState === "visible") {
        invoke("refresh_feed").catch(() => {});
        refreshStatus();
        startBackdropLoop();
      } else {
        stopBackdropLoop();
      }
    });
    setTimeout(triggerUpdateCheck, 3500);
    scheduleNextPoll();
  }

  el("btnConnect").addEventListener("click", async () => {
    const now = Date.now();
    if (now - lastToggleClickMs < 350) return;
    lastToggleClickMs = now;

    const myEpoch = ++toggleEpoch;
    const cancellingOptimizing = status.is_optimizing || toggleBusy;
    const wasRunning = status.is_running;
    toggleBusy = !cancellingOptimizing && !wasRunning;
    if (cancellingOptimizing) {
      status.is_optimizing = false;
      status.connect_stage = "idle";
      status.state = "idle";
    } else if (!wasRunning) {
      status.is_optimizing = true;
      status.connect_stage = "updating_nodes";
      status.error_message = null;
    }
    render();
    scheduleNextPoll();
    try {
      const nextStatus = await invoke("toggle_connection");
      if (myEpoch === toggleEpoch) {
        status = nextStatus;
      }
    } catch (e) {
      if (myEpoch === toggleEpoch) {
        const msg = String(e);
        if (!msg.toLowerCase().includes("cancel")) {
          status.error_message = msg;
        }
      }
    } finally {
      if (myEpoch === toggleEpoch) {
        toggleBusy = false;
      }
      render();
      scheduleNextPoll();
    }
  });

  async function copyEndpoint(text, kind) {
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement("textarea");
        ta.value = text;
        ta.style.position = "fixed";
        ta.style.opacity = "0";
        document.body.appendChild(ta);
        ta.select();
        document.execCommand("copy");
        ta.remove();
      }
      if (kind === "socks") {
        socksCopiedUntil = Date.now() + 1800;
      } else {
        httpCopiedUntil = Date.now() + 1800;
      }
      render();
      setTimeout(render, 1850);
    } catch (_) {}
  }

  el("copySocksBtn").addEventListener("click", () => {
    const ip = status.listen_ip || "127.0.0.1";
    const socks = status.socks_port || 10808;
    copyEndpoint(`${ip}:${socks}`, "socks");
  });
  el("copyHttpBtn").addEventListener("click", () => {
    const ip = status.listen_ip || "127.0.0.1";
    const http = status.http_port || 10809;
    copyEndpoint(`${ip}:${http}`, "http");
  });

  async function switchLanguage() {
    const next = settings.language === "fa" ? "en" : "fa";
    try {
      settings = await invoke("set_language", { lang: next });
      render();
    } catch (_) {}
  }

  el("btnLang").addEventListener("click", switchLanguage);
  el("aboutLangToggle").addEventListener("click", switchLanguage);
  el("firstConnLangToggle").addEventListener("click", switchLanguage);

  el("chooseEn").addEventListener("click", () => {
    modalPromptLang = "en";
    el("chooseEn").classList.add("selected");
    el("chooseFa").classList.remove("selected");
    el("confirmLangBtn").textContent = "CONTINUE / ادامه";
  });
  el("chooseFa").addEventListener("click", () => {
    modalPromptLang = "fa";
    el("chooseFa").classList.add("selected");
    el("chooseEn").classList.remove("selected");
    el("confirmLangBtn").textContent = "ادامه / CONTINUE";
  });
  el("confirmLangBtn").addEventListener("click", async () => {
    try {
      settings = await invoke("set_language", { lang: modalPromptLang });
    } catch (_) {}
    el("langModal").classList.add("hidden");
    render();
    if (!settings.security_notice_shown && settings.platform === "windows") {
      el("securityNoticeModal").classList.remove("hidden");
    }
  });

  async function selectMode(targetMode) {
    if (targetMode === "tun" && settings.platform === "linux") return;
    try {
      settings = await invoke("set_tunnel_mode", { mode: targetMode });
      status.mode = targetMode;
      render();
    } catch (_) {}
  }

  el("modeProxy").addEventListener("click", () => selectMode("system_proxy"));
  el("modeNoProxy").addEventListener("click", () => selectMode("no_proxy"));
  el("modeTun").addEventListener("click", () => selectMode("tun"));

  el("btnSwitchRoute").addEventListener("click", async () => {
    if (!status.is_running || switchRouteBusy) return;
    switchRouteBusy = true;
    status.error_message = null;
    render();
    try {
      const nextSnap = await invoke("switch_route");
      status = nextSnap;
    } catch (e) {
      status.error_message = String(e);
    } finally {
      switchRouteBusy = false;
      render();
    }
  });

  function normalizeAppKey(val) {
    return String(val || "").trim().replace(/\\/g, "/");
  }

  function appExeLower(val) {
    const clean = normalizeAppKey(val);
    const fname = clean.split("/").pop() || clean;
    const lower = fname.toLowerCase();
    if (settings.platform === "linux") return lower;
    return lower.endsWith(".exe") ? lower : `${lower}.exe`;
  }

  function hasSelectedExe(exeOrPath) {
    const targetLower = appExeLower(exeOrPath);
    for (const item of draftSelectedApps) {
      if (appExeLower(item) === targetLower) return true;
    }
    return false;
  }

  function removeSelectedExe(exeOrPath) {
    const targetLower = appExeLower(exeOrPath);
    for (const item of Array.from(draftSelectedApps)) {
      if (appExeLower(item) === targetLower) {
        draftSelectedApps.delete(item);
      }
    }
  }

  function renderDirectAppsModal() {
    const isFa = settings.language === "fa";
    const t = STRINGS[isFa ? "fa" : "en"];
    el("splitModeOff").classList.toggle("active", draftSplitMode === "off");
    el("splitModeOnly").classList.toggle("active", draftSplitMode === "only_selected");
    el("splitModeExcept").classList.toggle("active", draftSplitMode === "all_except_selected");

    el("splitModeDesc").textContent =
      draftSplitMode === "only_selected"
        ? t.splitDescOnly
        : draftSplitMode === "all_except_selected"
        ? t.splitDescExcept
        : t.splitDescOff;

    const selCount = draftSelectedApps.size;
    el("splitAppsCountLabel").textContent = `${t.appsCountPrefix} (${isFa ? toPersianDigits(selCount) : selCount})`;
    el("btnClearDirectApps").classList.toggle("hidden", selCount === 0);

    const listEl = el("directAppsList");
    listEl.replaceChildren();

    if (loadingDirectApps) {
      const msg = document.createElement("div");
      msg.className = "modal-muted";
      msg.textContent = t.loadingApps;
      listEl.appendChild(msg);
      return;
    }

    // Merge discovered apps with any custom selected apps not in discoveredApps
    const mergedMap = new Map();
    for (const app of discoveredApps) {
      mergedMap.set(appExeLower(app.exe_name), app);
    }
    for (const sel of draftSelectedApps) {
      const k = appExeLower(sel);
      if (!mergedMap.has(k)) {
        const fname = normalizeAppKey(sel).split("/").pop() || sel;
        const isWin = settings.platform !== "linux";
        mergedMap.set(k, {
          display_name: fname.replace(/\.exe$/i, ""),
          exe_name: isWin && !fname.toLowerCase().endsWith(".exe") ? `${fname}.exe` : fname,
          path: sel,
          is_domestic: false,
        });
      }
    }

    const q = (el("directSearchInput").value || "").trim().toLowerCase();
    const allItems = Array.from(mergedMap.values())
      .filter((a) => {
        if (!q) return true;
        return (
          a.display_name.toLowerCase().includes(q) ||
          a.exe_name.toLowerCase().includes(q) ||
          (a.path || "").toLowerCase().includes(q)
        );
      })
      .sort((a, b) => {
        const ca = hasSelectedExe(a.exe_name) ? 1 : 0;
        const cb = hasSelectedExe(b.exe_name) ? 1 : 0;
        if (ca !== cb) return cb - ca;
        const da = a.is_domestic ? 1 : 0;
        const db = b.is_domestic ? 1 : 0;
        if (da !== db) return db - da;
        return a.display_name.localeCompare(b.display_name);
      });

    if (allItems.length === 0) {
      const empty = document.createElement("div");
      empty.className = "modal-muted";
      empty.textContent = t.noAppsFound;
      listEl.appendChild(empty);
      return;
    }

    for (const item of allItems) {
      const checked = hasSelectedExe(item.exe_name);
      const row = document.createElement("button");
      row.type = "button";
      row.className = "direct-app-row" + (checked ? " checked" : "");

      const meta = document.createElement("div");
      meta.className = "direct-app-meta";
      const nameDiv = document.createElement("div");
      nameDiv.className = "direct-app-name";
      nameDiv.textContent = item.display_name;
      const exeDiv = document.createElement("div");
      exeDiv.className = "direct-app-exe";
      exeDiv.dir = "ltr";
      exeDiv.textContent = item.exe_name;
      meta.appendChild(nameDiv);
      meta.appendChild(exeDiv);

      const box = document.createElement("span");
      box.className = "check-box-pill";
      box.textContent = checked ? "✓" : "";

      row.appendChild(meta);
      row.appendChild(box);

      row.addEventListener("click", () => {
        if (hasSelectedExe(item.exe_name)) {
          removeSelectedExe(item.exe_name);
        } else {
          draftSelectedApps.add(item.path || item.exe_name);
          if (draftSplitMode === "off") {
            draftSplitMode = "all_except_selected";
          }
        }
        renderDirectAppsModal();
      });
      listEl.appendChild(row);
    }
  }

  async function openDirectAppsModal() {
    draftSplitMode = settings.split_tunnel_mode || (settings.direct_apps_enabled ? "all_except_selected" : "off");
    draftSelectedApps = new Set(Array.isArray(settings.direct_apps) ? settings.direct_apps : []);
    el("directSearchInput").value = "";
    el("directAppsModal").classList.remove("hidden");
    loadingDirectApps = discoveredApps.length === 0;
    renderDirectAppsModal();
    try {
      discoveredApps = await invoke("list_windows_apps");
    } catch (_) {}
    loadingDirectApps = false;
    renderDirectAppsModal();
  }

  el("btnDirectApps").addEventListener("click", openDirectAppsModal);
  el("splitModeOff").addEventListener("click", () => {
    draftSplitMode = "off";
    renderDirectAppsModal();
  });
  el("splitModeOnly").addEventListener("click", () => {
    draftSplitMode = "only_selected";
    renderDirectAppsModal();
  });
  el("splitModeExcept").addEventListener("click", () => {
    draftSplitMode = "all_except_selected";
    renderDirectAppsModal();
  });
  el("directSearchInput").addEventListener("input", renderDirectAppsModal);

  function addTypedCustomExe() {
    let raw = (el("directSearchInput").value || "").trim().replace(/^["']|["']$/g, "");
    if (!raw) return;
    if (settings.platform !== "linux" && !raw.toLowerCase().endsWith(".exe")) raw = `${raw}.exe`;
    const lower = raw.toLowerCase();
    if (lower.includes("hotarunet") || lower.includes("hotaru_service") || lower.includes("hotaru_desktop")) return;
    if (!hasSelectedExe(raw)) {
      draftSelectedApps.add(raw);
      if (draftSplitMode === "off") {
        draftSplitMode = "all_except_selected";
      }
    }
    el("directSearchInput").value = "";
    renderDirectAppsModal();
  }

  el("btnAddCustomExe").addEventListener("click", addTypedCustomExe);
  el("directSearchInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      addTypedCustomExe();
    }
  });

  el("btnBrowseExe").addEventListener("click", async () => {
    try {
      const picked = await invoke("pick_windows_exe");
      if (picked && picked.exe_name) {
        if (!discoveredApps.some((a) => appExeLower(a.exe_name) === appExeLower(picked.exe_name))) {
          discoveredApps.unshift(picked);
        }
        removeSelectedExe(picked.exe_name);
        draftSelectedApps.add(picked.path || picked.exe_name);
        if (draftSplitMode === "off") {
          draftSplitMode = "all_except_selected";
        }
        renderDirectAppsModal();
      }
    } catch (_) {}
  });

  function formatProtoSpeed(bps) {
    const n = Number(bps || 0);
    if (n <= 0) return "";
    if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)} MB/s`;
    return `${Math.round(n / 1024)} KB/s`;
  }

  let deepScanBusy = false;

  function defaultProtocolEntries() {
    return [
      { family: "vless_reality", label: "VLESS REALITY", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "vless_xhttp", label: "VLESS XHTTP", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "ws_grpc_tls", label: "WS/gRPC+TLS", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "anytls", label: "AnyTLS", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "shadowtls", label: "ShadowTLS v3", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "hysteria2", label: "Hysteria v1/v2", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "tuic", label: "TUIC v5", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "warp_masque", label: "WARP / MASQUE", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "trojan", label: "Trojan", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
      { family: "shadowsocks", label: "Shadowsocks", status: "idle", available_nodes: 0, tested_nodes: 0, working_nodes: 0, best_speed_bps: 0, best_delay_ms: 0, web_ok: false, youtube_ok: false, fake_detected: false },
    ];
  }

  function renderProtocolMatrix(t) {
    const isFa = settings.language === "fa";
    const lock = (settings.protocol_lock || "auto").toLowerCase();
    const emOn = Boolean(settings.emergency_mode);
    const entries =
      Array.isArray(status.protocol_health) && status.protocol_health.length > 0
        ? status.protocol_health
        : defaultProtocolEntries();

    const byFam = new Map(entries.map((e) => [e.family, e]));
    const totalCount = entries.length;
    const workingCount = entries.filter((e) => e.status === "working").length;
    const ytCount = entries.filter((e) => e.youtube_ok).length;
    const testingCount = entries.filter((e) => e.status === "testing").length;

    // 1) Compact Summary Bar on Home Screen
    const titleEl = el("protoSummaryTitle");
    const subEl = el("protoSummarySub");
    const dotEl = el("protoSummaryDot");
    const autoBtn = el("protoAutoBtn");

    if (titleEl) {
      const lockedEntry = lock !== "auto" ? byFam.get(lock) : null;
      const baseTitle = lockedEntry
        ? `${t.protoMatrixTitle} • 🔒 ${lockedEntry.label}`
        : t.protoMatrixTitle;
      titleEl.textContent = emOn
        ? `${baseTitle} • ⚠ ${t.protoEmergencyOff}`
        : baseTitle;
    }
    if (subEl) {
      if (deepScanBusy || testingCount > 0) {
        subEl.textContent = isFa
          ? `در حال اسکن ${toPersianDigits(totalCount)} پروتکل بدون اسکیپ...`
          : `Scanning ${totalCount} protocols (zero-skip)...`;
      } else if (workingCount > 0) {
        subEl.textContent = isFa
          ? `${toPersianDigits(workingCount)}/${toPersianDigits(totalCount)} سالم • YT✓ (${toPersianDigits(ytCount)})`
          : `${workingCount}/${totalCount} Verified • YT✓ (${ytCount})`;
      } else {
        subEl.textContent = isFa
          ? `مشاهده و تست واقعی ${toPersianDigits(totalCount)} پروتکل`
          : `Inspect & test ${totalCount} protocols (Web + YT)`;
      }
    }
    if (dotEl) {
      dotEl.className = `proto-dot ${
        deepScanBusy || testingCount > 0
          ? "testing"
          : workingCount > 0
          ? "working"
          : entries.some((e) => e.status === "degraded")
          ? "degraded"
          : "idle"
      }`;
    }
    if (autoBtn) {
      autoBtn.textContent = lock === "auto" ? `✓ ${t.protoAutoBtn}` : t.protoAutoBtn;
      autoBtn.classList.toggle("active", lock === "auto");
    }

    // 2) Full Protocol Health & Anti-Fake Hub Modal
    const hubTitle = el("protoHubTitle");
    const hubSub = el("protoHubSub");
    const hubLegend = el("protoHubLegend");
    const hubAutoBtn = el("protoHubAutoBtn");
    const deepBtn = el("btnDeepScanProtocols");
    const listEl = el("protoHubList");

    if (hubTitle) hubTitle.textContent = t.protoHubTitle;
    if (hubSub) hubSub.textContent = t.protoHubSub;
    if (hubLegend) hubLegend.textContent = t.protoHubLegend;
    if (hubAutoBtn) {
      hubAutoBtn.textContent = lock === "auto" ? `✓ ${t.protoAutoBtn}` : t.protoAutoBtn;
      hubAutoBtn.classList.toggle("active", lock === "auto");
    }
    if (deepBtn) {
      deepBtn.disabled = deepScanBusy;
      deepBtn.textContent = deepScanBusy ? t.protoDeepScanningBtn : t.protoDeepScanBtn;
    }

    if (!listEl) return;
    const modal = el("protocolHubModal");
    if (modal && modal.classList.contains("hidden")) return;

    const categories = [
      { title: t.protoCatStealth, families: ["vless_reality", "vless_xhttp", "ws_grpc_tls", "anytls", "shadowtls"] },
      { title: t.protoCatQuic, families: ["hysteria2", "tuic", "warp_masque"] },
      { title: t.protoCatClassic, families: ["trojan", "shadowsocks"] },
    ];

    listEl.replaceChildren();
    for (const cat of categories) {
      const sec = document.createElement("div");
      sec.className = "proto-cat-section";

      const lbl = document.createElement("div");
      lbl.className = "proto-cat-label";
      lbl.textContent = cat.title;
      sec.appendChild(lbl);

      for (const fam of cat.families) {
        const item = byFam.get(fam);
        if (!item) continue;
        const isLocked = lock === item.family;
        const st = item.status || "idle";

        const row = document.createElement("button");
        row.type = "button";
        row.className = `proto-row${isLocked ? " locked" : ""}`;
        row.addEventListener("click", async () => {
          const cur = (settings.protocol_lock || "auto").toLowerCase();
          const next = cur === item.family ? "auto" : item.family;
          try {
            settings = await invoke("set_protocol_lock", { protocol: next });
            render();
          } catch (_) {}
        });

        const left = document.createElement("div");
        left.className = "proto-row-left";
        const dot = document.createElement("span");
        dot.className = `proto-dot ${st}`;
        const info = document.createElement("div");
        info.className = "proto-row-info";

        const nameDiv = document.createElement("div");
        nameDiv.className = "proto-row-name";
        nameDiv.textContent = `${isLocked ? "🔒 " : ""}\u2066${item.label}\u2069`;

        const metaDiv = document.createElement("div");
        metaDiv.className = "proto-row-meta";
        const spd = formatProtoSpeed(item.best_speed_bps);
        const ping = item.best_delay_ms > 0 ? `${item.best_delay_ms}ms` : "";
        const avail = Number(item.available_nodes || 0);
        const nodesTxt = avail > 0
          ? (isFa ? `${toPersianDigits(avail)} ${t.protoNodesSuffix}` : `${avail} ${avail === 1 ? "node" : t.protoNodesSuffix}`)
          : t.protoStatusUnavailable;
        const iso = (s) => (s ? `\u2066${s}\u2069` : "");
        metaDiv.textContent = [nodesTxt, iso(spd), iso(ping)].filter(Boolean).join(" • ");

        info.appendChild(nameDiv);
        info.appendChild(metaDiv);
        left.appendChild(dot);
        left.appendChild(info);

        const badges = document.createElement("div");
        badges.className = "proto-row-badges";
        badges.dir = "ltr";

        const mkBadge = (text, cls) => {
          const b = document.createElement("span");
          b.className = `proto-badge ${cls}`;
          b.textContent = text;
          return b;
        };

        if (st === "working" || st === "degraded") {
          badges.appendChild(mkBadge(item.web_ok ? "Web✓" : "Web✗", item.web_ok ? "ok" : "warn"));
          badges.appendChild(mkBadge(item.youtube_ok ? "YT✓" : "YT✗", item.youtube_ok ? "ok" : "warn"));
        } else if (st === "fake") {
          badges.appendChild(mkBadge(t.protoStatusFake, "fake"));
        } else if (st === "blocked") {
          badges.appendChild(mkBadge(t.protoStatusBlocked, "bad"));
        } else if (st === "testing") {
          badges.appendChild(mkBadge(t.protoStatusTesting, "scan"));
        } else if (st === "unavailable") {
          badges.appendChild(mkBadge(t.protoStatusUnavailable, ""));
        } else {
          badges.appendChild(mkBadge(t.protoStatusIdle, ""));
        }

        row.appendChild(left);
        row.appendChild(badges);
        sec.appendChild(row);
      }
      listEl.appendChild(sec);
    }

    // Isolated Emergency / DPI-Bypass method row (opt-in, strictly separate from >= 1 MB/s pool)
    const emSec = document.createElement("div");
    emSec.className = "proto-cat-section";
    const emLbl = document.createElement("div");
    emLbl.className = "proto-cat-label emergency";
    emLbl.textContent = t.protoCatEmergency;
    emSec.appendChild(emLbl);

    const emRow = document.createElement("button");
    emRow.type = "button";
    emRow.id = "protoMethodSosByedpi";
    emRow.className = `proto-row${emOn ? " emergency-active" : ""}`;
    emRow.addEventListener("click", toggleEmergencyMode);

    const emLeft = document.createElement("div");
    emLeft.className = "proto-row-left";
    const emDot = document.createElement("span");
    emDot.className = `proto-dot ${emOn ? "degraded" : "idle"}`;
    const emInfo = document.createElement("div");
    emInfo.className = "proto-row-info";
    const emName = document.createElement("div");
    emName.className = "proto-row-name";
    emName.textContent = `${emOn ? "⚠ " : ""}\u2066SOS (ByeDPI)\u2069`;
    const emMeta = document.createElement("div");
    emMeta.className = "proto-row-meta";
    emMeta.textContent = t.protoSosSub;
    emInfo.appendChild(emName);
    emInfo.appendChild(emMeta);
    emLeft.appendChild(emDot);
    emLeft.appendChild(emInfo);

    const emBadges = document.createElement("div");
    emBadges.className = "proto-row-badges";
    const emBadge = document.createElement("span");
    emBadge.className = `proto-badge${emOn ? " warn" : ""}`;
    emBadge.textContent = emOn ? t.protoSosOn : t.protoSosOff;
    emBadges.appendChild(emBadge);

    emRow.appendChild(emLeft);
    emRow.appendChild(emBadges);
    emSec.appendChild(emRow);
    listEl.appendChild(emSec);
  }

  function openProtocolHubModal() {
    el("protocolHubModal")?.classList.remove("hidden");
    render();
  }

  el("protoSummaryBar")?.addEventListener("click", (e) => {
    if (e.target.closest("button")) return;
    openProtocolHubModal();
  });
  el("protoSummaryBar")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      openProtocolHubModal();
    }
  });
  el("protoHubCloseBtn")?.addEventListener("click", () => {
    el("protocolHubModal")?.classList.add("hidden");
  });
  el("protocolHubModal")?.addEventListener("click", (e) => {
    if (e.target === el("protocolHubModal")) {
      el("protocolHubModal").classList.add("hidden");
    }
  });

  async function setAutoProtocolLock(e) {
    if (e) e.stopPropagation();
    try {
      settings = await invoke("set_protocol_lock", { protocol: "auto" });
      render();
    } catch (_) {}
  }

  async function toggleEmergencyMode(e) {
    if (e) e.stopPropagation();
    try {
      const next = !Boolean(settings.emergency_mode);
      settings = await invoke("set_emergency_mode", { enabled: next });
      render();
    } catch (_) {}
  }

  el("protoAutoBtn")?.addEventListener("click", setAutoProtocolLock);
  el("protoHubAutoBtn")?.addEventListener("click", setAutoProtocolLock);

  el("btnDeepScanProtocols")?.addEventListener("click", async () => {
    if (deepScanBusy) return;
    deepScanBusy = true;
    render();
    try {
      const updated = await invoke("deep_scan_protocols");
      if (Array.isArray(updated) && updated.length > 0) {
        status.protocol_health = updated;
      }
    } catch (_) {
    } finally {
      deepScanBusy = false;
      render();
    }
  });

  el("btnGamingMode").addEventListener("click", async () => {
    if (settings.gaming_mode) {
      try {
        settings = await invoke("set_gaming_mode", { enabled: false });
      } catch (_) {}
      render();
    } else {
      el("gamingBetaModal").classList.remove("hidden");
    }
  });

  el("gamingCancelBtn").addEventListener("click", () => {
    el("gamingBetaModal").classList.add("hidden");
  });

  el("gamingConfirmBtn").addEventListener("click", async () => {
    try {
      settings = await invoke("set_gaming_mode", { enabled: true });
    } catch (_) {}
    el("gamingBetaModal").classList.add("hidden");
    render();
  });

  el("btnClearDirectApps").addEventListener("click", () => {
    draftSelectedApps.clear();
    renderDirectAppsModal();
  });

  el("directCancelBtn").addEventListener("click", () => {
    el("directAppsModal").classList.add("hidden");
  });

  el("directSaveBtn").addEventListener("click", async () => {
    const list = Array.from(draftSelectedApps);
    const effMode = list.length === 0 ? "off" : draftSplitMode;
    try {
      settings = await invoke("set_split_tunnel", { mode: effMode, apps: list });
    } catch (_) {}
    el("directAppsModal").classList.add("hidden");
    render();
  });

  el("aboutSecurityBtn").addEventListener("click", () => {
    el("aboutModal").classList.add("hidden");
    el("securityNoticeModal").classList.remove("hidden");
  });
  el("secNoticeLangToggle").addEventListener("click", switchLanguage);
  el("secNoticeGithubBtn").addEventListener("click", () => {
    invoke("open_external_url", { url: settings.repo_url + "/releases/latest" });
  });
  el("secNoticeCloseBtn").addEventListener("click", async () => {
    el("securityNoticeModal").classList.add("hidden");
    settings.security_notice_shown = true;
    try {
      await invoke("mark_security_notice_shown");
    } catch (_) {}
  });

  const openExternal = (url) => invoke("open_external_url", { url }).catch(() => {});
  const openRepo = () => openExternal(settings.repo_url);
  const openTg = () => openExternal(settings.telegram_url);
  const openCreator = () => openExternal(settings.creator_telegram_url || "https://t.me/OneForAllHubBot");

  el("btnTelegram").addEventListener("click", openTg);
  el("btnCreator").addEventListener("click", openCreator);
  el("btnStar").addEventListener("click", openRepo);
  el("aboutStarBtn").addEventListener("click", openRepo);
  el("aboutCreatorBtn").addEventListener("click", openCreator);
  el("aboutUpdateBtn").addEventListener("click", () => {
    const target = (updateResult && updateResult.release_page_url) || settings.repo_url;
    openExternal(target);
  });
  el("aboutTgBtn").addEventListener("click", openTg);
  el("firstConnStarBtn").addEventListener("click", openRepo);
  el("firstConnCreatorBtn").addEventListener("click", openCreator);
  el("firstConnTgBtn").addEventListener("click", openTg);

  el("btnAbout").addEventListener("click", () => el("aboutModal").classList.remove("hidden"));
  el("aboutCloseBtn").addEventListener("click", () => el("aboutModal").classList.add("hidden"));
  el("firstConnCloseBtn").addEventListener("click", () => el("firstConnectModal").classList.add("hidden"));

  el("updateDownloadBtn").addEventListener("click", () => {
    const target = (updateResult && updateResult.release_page_url) || (settings.repo_url + "/releases/latest");
    openExternal(target);
    el("updateModal").classList.add("hidden");
    updateDismissed = true;
  });
  el("updateDismissBtn").addEventListener("click", () => {
    el("updateModal").classList.add("hidden");
    updateDismissed = true;
  });
  el("updateLangToggle").addEventListener("click", async () => {
    const nextLang = settings.language === "fa" ? "en" : "fa";
    try {
      settings = await invoke("set_language", { lang: nextLang });
      render();
    } catch (_) {}
  });

  // Cyber-Anime Torii Gate & Floating Hotaru Fireflies Backdrop
  const canvas = el("backdrop");
  const ctx = canvas ? canvas.getContext("2d") : null;
  const fireflies = [
    { x: 0.12, y: 0.85, r: 3.5, s: 0.7, p: 0.0, c: "#00F5D4" },
    { x: 0.24, y: 0.62, r: 2.2, s: 1.1, p: 1.1, c: "#00E5FF" },
    { x: 0.38, y: 0.90, r: 4.0, s: 0.6, p: 2.3, c: "#00F5D4" },
    { x: 0.52, y: 0.78, r: 2.6, s: 0.9, p: 0.7, c: "#FF2A85" },
    { x: 0.68, y: 0.88, r: 3.2, s: 0.8, p: 3.1, c: "#00E5FF" },
    { x: 0.84, y: 0.72, r: 2.8, s: 1.0, p: 1.8, c: "#00F5D4" },
    { x: 0.91, y: 0.50, r: 2.4, s: 0.75, p: 4.2, c: "#FF2A85" },
    { x: 0.18, y: 0.35, r: 2.5, s: 0.95, p: 2.8, c: "#00E5FF" },
    { x: 0.76, y: 0.28, r: 3.0, s: 0.65, p: 5.0, c: "#00F5D4" },
    { x: 0.45, y: 0.22, r: 2.0, s: 1.2, p: 3.6, c: "#00E5FF" },
    { x: 0.60, y: 0.42, r: 3.4, s: 0.55, p: 1.4, c: "#00F5D4" },
    { x: 0.08, y: 0.58, r: 2.3, s: 0.85, p: 4.7, c: "#FF2A85" },
  ];

  function resizeCanvas() {
    if (!canvas || !ctx) return;
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.floor(window.innerWidth * dpr);
    canvas.height = Math.floor(window.innerHeight * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }
  window.addEventListener("resize", resizeCanvas);
  resizeCanvas();

  let backdropRafId = null;
  const reducedMotionMq = window.matchMedia
    ? window.matchMedia("(prefers-reduced-motion: reduce)")
    : null;

  function stopBackdropLoop() {
    if (backdropRafId !== null) {
      cancelAnimationFrame(backdropRafId);
      backdropRafId = null;
    }
  }

  function startBackdropLoop() {
    if (!ctx || document.visibilityState === "hidden") return;
    if (reducedMotionMq && reducedMotionMq.matches) {
      drawBackdrop(0, false);
      return;
    }
    if (backdropRafId === null) {
      backdropRafId = requestAnimationFrame((ts) => drawBackdrop(ts, true));
    }
  }

  function drawBackdrop(ts, scheduleNext = true) {
    backdropRafId = null;
    if (!ctx) return;
    const w = window.innerWidth;
    const h = window.innerHeight;
    ctx.clearRect(0, 0, w, h);

    const isRunning = status.is_running;
    const isConn = status.is_optimizing || (toggleBusy && !isRunning);
    const accentRgb = isRunning ? "0, 245, 212" : isConn ? "168, 85, 247" : "255, 42, 133";
    const pulse = 0.65 + 0.35 * (0.5 + 0.5 * Math.sin((ts / 2800) * Math.PI * 2));
    const cx = w / 2;
    const cy = h * 0.44;

    // Radial nebula glow
    const neb = ctx.createRadialGradient(cx, cy, 0, cx, cy, w * 0.9);
    neb.addColorStop(0, `rgba(${accentRgb}, ${0.14 * pulse})`);
    neb.addColorStop(0.5, "rgba(26, 16, 56, 0.20)");
    neb.addColorStop(1, "rgba(13, 14, 21, 0)");
    ctx.fillStyle = neb;
    ctx.beginPath();
    ctx.arc(cx, cy, w * 0.9, 0, Math.PI * 2);
    ctx.fill();

    // Cyber Torii Gate
    const gateTopY = h * 0.22;
    const gateBotY = h * 0.64;
    const gateW = Math.min(w * 0.72, 320);
    const pillarOff = gateW * 0.30;

    ctx.lineCap = "round";
    ctx.beginPath();
    ctx.moveTo(cx - gateW * 0.52, gateTopY - 8);
    ctx.quadraticCurveTo(cx, gateTopY + 12, cx + gateW * 0.52, gateTopY - 8);
    ctx.strokeStyle = `rgba(${accentRgb}, ${0.20 * pulse})`;
    ctx.lineWidth = 14;
    ctx.stroke();
    ctx.strokeStyle = `rgba(${accentRgb}, ${0.42 * pulse})`;
    ctx.lineWidth = 4;
    ctx.stroke();

    const nukiY = gateTopY + 34;
    ctx.beginPath();
    ctx.moveTo(cx - gateW * 0.40, nukiY);
    ctx.lineTo(cx + gateW * 0.40, nukiY);
    ctx.strokeStyle = `rgba(${accentRgb}, ${0.20 * pulse})`;
    ctx.lineWidth = 10;
    ctx.stroke();
    ctx.strokeStyle = `rgba(${accentRgb}, ${0.40 * pulse})`;
    ctx.lineWidth = 3;
    ctx.stroke();

    for (const sign of [-1, 1]) {
      const grad = ctx.createLinearGradient(0, gateTopY, 0, gateBotY);
      grad.addColorStop(0, `rgba(${accentRgb}, ${0.40 * pulse})`);
      grad.addColorStop(0.65, `rgba(${accentRgb}, ${0.08 * pulse})`);
      grad.addColorStop(1, "rgba(0, 0, 0, 0)");
      ctx.strokeStyle = grad;
      ctx.lineWidth = 5;
      ctx.beginPath();
      ctx.moveTo(cx + sign * pillarOff, gateTopY + 4);
      ctx.lineTo(cx + sign * pillarOff * 1.07, gateBotY);
      ctx.stroke();
    }

    const drift = (ts % 11000) / 11000;
    for (const f of fireflies) {
      const cyc = f.y - drift * f.s;
      const wy = ((cyc % 1) + 1) % 1;
      const sway = Math.sin(drift * 2 * Math.PI + f.p) * 14;
      const px = Math.max(0, Math.min(w, f.x * w + sway));
      const py = wy * h;
      const flicker = 0.45 + 0.55 * (0.5 + 0.5 * Math.cos(drift * 4 * Math.PI + f.p));

      const g = ctx.createRadialGradient(px, py, 0, px, py, f.r * 4.5);
      g.addColorStop(0, f.c + Math.round(flicker * 165).toString(16).padStart(2, "0"));
      g.addColorStop(0.4, f.c + Math.round(flicker * 40).toString(16).padStart(2, "0"));
      g.addColorStop(1, "rgba(0,0,0,0)");
      ctx.fillStyle = g;
      ctx.beginPath();
      ctx.arc(px, py, f.r * 4.5, 0, Math.PI * 2);
      ctx.fill();

      ctx.fillStyle = `rgba(255, 255, 255, ${0.85 * flicker})`;
      ctx.beginPath();
      ctx.arc(px, py, f.r * 0.65, 0, Math.PI * 2);
      ctx.fill();
    }

    if (scheduleNext && document.visibilityState !== "hidden" && !(reducedMotionMq && reducedMotionMq.matches)) {
      backdropRafId = requestAnimationFrame((nextTs) => drawBackdrop(nextTs, true));
    }
  }
  startBackdropLoop();

  init();
})();
