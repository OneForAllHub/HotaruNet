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
        "HotaruNet is a free, open-source autonomous anti-censorship client. Its Smart Auto-Pilot updates fresh nodes first, probes multiple censorship-resistant protocols (REALITY, XHTTP, WS+TLS, Trojan & Hysteria2), and seamlessly fails over if a node degrades.",
      aboutSupport:
        "⭐ Your support keeps this project alive! Please give HotaruNet a Star on GitHub, message the creator on Telegram if you have feedback, and join our Telegram channel for updates.",
      starAction: "⭐ Give a Star on GitHub",
      creatorAction: "💬 Contact Creator (@OneForAllHubBot)",
      tgAction: "📢 Telegram @OneForAllHub",
      close: "Close",
      firstBadge: "✨ FIRST CONNECTION",
      firstTitle: "Welcome to HotaruNet!",
      firstBody:
        "You're securely connected! HotaruNet continuously monitors route throughput and automatically switches to the next fastest verified node if your connection slows down or drops.\n\n⭐ To support keeping this project alive and free, please star our GitHub repository, contact the creator for support, or join our Telegram channel:",
      firstClose: "Got It",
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
        "HotaruNet یک پروژهٔ رایگان و هوشمند برای دسترسی آزاد به اینترنت است. موتور خودکار برنامه ابتدا لیست نودها را آپدیت کرده و سریع‌ترین مسیر بین پروتکل‌های ضد‌فیلتر (REALITY، XHTTP، WS+TLS، Trojan و Hysteria2) را انتخاب می‌کند و هنگام افت سرعت یا قطعی به‌صورت خودکار جابه‌جا می‌شود.",
      aboutSupport:
        "⭐ حمایت شما باعث ادامهٔ پروژه می‌شود! برای تداوم و رایگان ماندن HotaruNet در گیت‌هاب به ما ستاره (Star) بدهید و برای ارتباط مستقیم با سازنده یا دریافت نسخه‌های جدید به تلگرام بپیوندید.",
      starAction: "⭐ حمایت و ستاره در گیت‌هاب",
      creatorAction: "💬 ارتباط با سازنده (@OneForAllHubBot)",
      tgAction: "📢 کانال تلگرام @OneForAllHub",
      close: "بستن",
      firstBadge: "✨ اولین اتصال موفق",
      firstTitle: "به HotaruNet خوش آمدید!",
      firstBody:
        "اتصال شما با موفقیت برقرار شد. برنامه همیشه سرعت و پایداری مسیر را زیر نظر دارد و در صورت قطعی یا افت سرعت، خودکار شما را به سرور پرسرعت بعدی منتقل می‌کند.\n\n⭐ برای حمایت و ادامهٔ رایگان این پروژه، لطفاً در GitHub ستاره بدهید و از طریق تلگرام با سازنده و کانال ما همراه باشید:",
      firstClose: "عالیه، متوجه شدم",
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
    el("orbLabel").textContent = isRunning ? t.orbConnected : isOpt ? t.orbOptimizing : t.orbConnect;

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
        ? Date.now() >= countUpdatedAt && Date.now() - countUpdatedAt <= 150_000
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
      const countryStr = (status.active_country || "").trim();
      const methodPill = el("activeMethodPill");
      if (methodStr.length > 0 || countryStr.length > 0) {
        el("activeMethodVal").textContent =
          [methodStr, countryStr].filter(Boolean).join(" • ");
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

      if (!settings.first_connect_guide_shown) {
        settings.first_connect_guide_shown = true;
        invoke("mark_first_connect_shown");
        el("firstConnectModal").classList.remove("hidden");
      }
    } else {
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

    if (typeof stModalOpen !== "undefined" && stModalOpen && !isRunning && !stState.done) {
      closeSpeedtestModal();
    }
    el("speedtestBtnText").textContent = t.speedtestBtn;
    el("speedtestTitle").textContent = t.speedtestTitle;
    el("stPingLbl").textContent = t.stPingLbl;
    el("stDownLbl").textContent = t.stDownLbl;
    el("stUpLbl").textContent = t.stUpLbl;
    el("speedtestCloseBtn").textContent = t.close;
    el("stPromptTitle").textContent = t.stPromptTitle;
    el("stPromptBody").textContent = t.stPromptBody;
    el("stPromptCloseBtn").textContent = t.close;
    el("stPromptConnectBtn").textContent = t.stPromptConnect;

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
    proxyBtn.textContent = t.modeProxy;
    noProxyBtn.textContent = t.modeNoProxy;
    tunBtn.textContent = t.modeTun;
    proxyBtn.classList.toggle("active", mode === "system_proxy");
    noProxyBtn.classList.toggle("active", mode === "no_proxy");
    tunBtn.classList.toggle("active", mode === "tun");
    proxyBtn.disabled = isRunning || isOpt;
    noProxyBtn.disabled = isRunning || isOpt;
    tunBtn.disabled = isRunning || isOpt;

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
    el("aboutVer").textContent = `v${settings.version} • Windows • OneForAllHub`;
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
    el("firstConnStarBtn").textContent = t.starAction;
    el("firstConnCreatorBtn").textContent = t.creatorAction;
    el("firstConnTgBtn").textContent = t.tgAction;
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
    const fastMode = !status.is_running && (status.is_optimizing || toggleBusy);
    pollTimer = setTimeout(refreshStatus, fastMode ? 220 : 800);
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
    settings = await invoke("set_language", { lang: next });
    render();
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
    settings = await invoke("set_language", { lang: modalPromptLang });
    el("langModal").classList.add("hidden");
    render();
    if (!settings.security_notice_shown && settings.platform === "windows") {
      el("securityNoticeModal").classList.remove("hidden");
    }
  });

  async function selectMode(targetMode) {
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
    listEl.innerHTML = "";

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

  const openRepo = () => invoke("open_external_url", { url: settings.repo_url });
  const openTg = () => invoke("open_external_url", { url: settings.telegram_url });
  const openCreator = () =>
    invoke("open_external_url", {
      url: settings.creator_telegram_url || "https://t.me/OneForAllHubBot",
    });

  el("btnTelegram").addEventListener("click", openTg);
  el("btnCreator").addEventListener("click", openCreator);
  el("btnStar").addEventListener("click", openRepo);
  el("aboutStarBtn").addEventListener("click", openRepo);
  el("aboutCreatorBtn").addEventListener("click", openCreator);
  el("aboutUpdateBtn").addEventListener("click", () => {
    const target = (updateResult && updateResult.release_page_url) || settings.repo_url;
    invoke("open_external_url", { url: target });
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
    invoke("open_external_url", { url: target });
    el("updateModal").classList.add("hidden");
    updateDismissed = true;
  });
  el("updateDismissBtn").addEventListener("click", () => {
    el("updateModal").classList.add("hidden");
    updateDismissed = true;
  });
  el("updateLangToggle").addEventListener("click", async () => {
    const nextLang = settings.language === "fa" ? "en" : "fa";
    settings = await invoke("set_language", { lang: nextLang });
    render();
  });

  // Cyber-Anime Torii Gate & Floating Hotaru Fireflies Backdrop
  const canvas = el("backdrop");
  const ctx = canvas.getContext("2d");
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
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.floor(window.innerWidth * dpr);
    canvas.height = Math.floor(window.innerHeight * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }
  window.addEventListener("resize", resizeCanvas);
  resizeCanvas();

  function drawBackdrop(ts) {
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

    requestAnimationFrame(drawBackdrop);
  }
  requestAnimationFrame(drawBackdrop);

  // In-App Tunnel Speedtest Modal & Firefly Ring Canvas
  let stState = {
    phase: "ping",
    progress: 0.05,
    live_mbps: 0,
    ping_ms: 0,
    download_mbps: 0,
    upload_mbps: 0,
    done: true,
    error: null,
  };
  let stModalOpen = false;
  let stAnimId = null;

  const stSparkles = [
    { a: 22, r: 1.07, s: 2.2, p: 0.0, c: "#00F0FF" },
    { a: 68, r: 0.90, s: 1.8, p: 1.1, c: "#8B7FFF" },
    { a: 118, r: 1.09, s: 2.5, p: 2.4, c: "#00F0FF" },
    { a: 164, r: 0.88, s: 2.0, p: 0.7, c: "#8B7FFF" },
    { a: 212, r: 1.06, s: 2.3, p: 3.3, c: "#00F0FF" },
    { a: 258, r: 0.91, s: 1.9, p: 1.9, c: "#8B7FFF" },
    { a: 305, r: 1.08, s: 2.4, p: 4.1, c: "#00F0FF" },
    { a: 342, r: 0.92, s: 1.7, p: 2.8, c: "#8B7FFF" },
  ];

  function formatMbpsVal(v) {
    const n = Number(v || 0);
    return n < 10 ? n.toFixed(2) : n.toFixed(1);
  }

  function updateSpeedtestUi() {
    const t = STRINGS[settings.language === "fa" ? "fa" : "en"];
    const badge = el("speedtestPhaseBadge");
    badge.className = "speedtest-phase-badge phase-" + stState.phase;
    if (stState.phase === "ping") badge.textContent = t.stPhasePing;
    else if (stState.phase === "download") badge.textContent = t.stPhaseDown;
    else if (stState.phase === "upload") badge.textContent = t.stPhaseUp;
    else if (stState.phase === "done") badge.textContent = t.stPhaseDone;
    else badge.textContent = t.stPhaseError;

    const mainVal = el("speedtestMainVal");
    const mainUnit = el("speedtestMainUnit");
    if (stState.phase === "ping") {
      mainVal.textContent = stState.ping_ms > 0 ? String(stState.ping_ms) : "...";
      mainUnit.textContent = "ms";
    } else if (stState.phase === "download" || stState.phase === "upload") {
      mainVal.textContent = formatMbpsVal(stState.live_mbps);
      mainUnit.textContent = "Mbps";
    } else if (stState.phase === "done") {
      mainVal.textContent = formatMbpsVal(stState.download_mbps);
      mainUnit.textContent = "↓ Mbps";
    } else {
      mainVal.textContent = "!";
      mainUnit.textContent = "";
    }

    el("stPingVal").textContent = stState.ping_ms > 0 ? String(stState.ping_ms) : "—";
    el("stDownVal").textContent = stState.download_mbps > 0 ? formatMbpsVal(stState.download_mbps) : "—";
    el("stUpVal").textContent = stState.upload_mbps > 0 ? formatMbpsVal(stState.upload_mbps) : "—";

    const errEl = el("speedtestError");
    if (stState.phase === "error") {
      errEl.textContent = t.stErrorText;
      errEl.classList.remove("hidden");
    } else {
      errEl.classList.add("hidden");
    }

    const retryBtn = el("speedtestRetryBtn");
    const running = !stState.done;
    retryBtn.disabled = running;
    retryBtn.textContent = running ? t.stTesting : t.stRunAgain;

    if (stModalOpen && !status.is_running && !stState.done) {
      closeSpeedtestModal();
    }

    const methodPill = el("speedtestMethodPill");
    if (status.active_method) {
      el("speedtestMethodVal").textContent = status.active_method;
      methodPill.classList.remove("hidden");
    } else {
      methodPill.classList.add("hidden");
    }
  }

  function drawSpeedtestRing(ts) {
    if (!stModalOpen) {
      stAnimId = null;
      return;
    }
    const c = el("speedtestCanvas");
    const dpr = window.devicePixelRatio || 1;
    const size = 244;
    if (c.width !== Math.floor(size * dpr)) {
      c.width = Math.floor(size * dpr);
      c.height = Math.floor(size * dpr);
    }
    const g = c.getContext("2d");
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.clearRect(0, 0, size, size);

    const cx = size / 2;
    const cy = size / 2;
    const r = size * 0.40;
    const running = !stState.done;
    const period = running ? 2600 : 6500;
    const orbitRad = ((ts % period) / period) * Math.PI * 2;
    const pulse = ((ts % 3200) / 3200) * Math.PI * 2;

    const amb = g.createRadialGradient(cx, cy, r * 0.4, cx, cy, r * 1.35);
    amb.addColorStop(0, "rgba(0, 240, 255, 0.14)");
    amb.addColorStop(0.55, "rgba(139, 127, 255, 0.08)");
    amb.addColorStop(1, "rgba(0, 0, 0, 0)");
    g.fillStyle = amb;
    g.beginPath();
    g.arc(cx, cy, r * 1.35, 0, Math.PI * 2);
    g.fill();

    const ringGrad = g.createLinearGradient(cx - r, cy + r, cx + r, cy - r);
    ringGrad.addColorStop(0, "rgba(139, 127, 255, 0.78)");
    ringGrad.addColorStop(0.5, "rgba(0, 240, 255, 0.78)");
    ringGrad.addColorStop(1, "rgba(0, 245, 212, 0.72)");
    g.strokeStyle = ringGrad;
    g.lineWidth = 6;
    g.lineCap = "round";
    g.beginPath();
    g.arc(cx, cy, r, 0, Math.PI * 2);
    g.stroke();

    const prog = Math.max(0, Math.min(1, stState.progress || 0));
    if (prog > 0.01) {
      const pColor =
        stState.phase === "ping"
          ? "rgba(184, 174, 255, 0.92)"
          : stState.phase === "upload" || stState.phase === "done"
          ? "rgba(0, 245, 212, 0.94)"
          : stState.phase === "error"
          ? "rgba(255, 42, 133, 0.92)"
          : "rgba(0, 240, 255, 0.95)";
      g.strokeStyle = pColor;
      g.lineWidth = 6.8;
      g.beginPath();
      g.arc(cx, cy, r, -Math.PI / 2, -Math.PI / 2 + Math.PI * 2 * prog);
      g.stroke();
    }

    for (const sp of stSparkles) {
      const rad = (sp.a * Math.PI) / 180 + orbitRad * 0.15;
      const sx = cx + Math.cos(rad) * (r * sp.r);
      const sy = cy + Math.sin(rad) * (r * sp.r);
      const alpha = Math.max(0.15, Math.min(0.95, 0.35 + 0.55 * ((Math.sin(pulse + sp.p) + 1) * 0.5)));
      g.globalAlpha = alpha;
      g.fillStyle = sp.c;
      g.beginPath();
      g.arc(sx, sy, sp.s, 0, Math.PI * 2);
      g.fill();
    }
    g.globalAlpha = 1;

    for (let idx = 0; idx < 2; idx++) {
      const headRad = orbitRad + idx * Math.PI;
      const trailSpan = running ? (105 * Math.PI) / 180 : (65 * Math.PI) / 180;
      const segs = 14;
      const segAngle = trailSpan / segs;

      for (let s = 0; s < segs; s++) {
        const frac = (segs - s) / segs;
        const aEnd = headRad - s * segAngle;
        const aStart = aEnd - segAngle - 0.015;
        g.strokeStyle = `rgba(0, 240, 255, ${(0.68 * frac * frac).toFixed(3)})`;
        g.lineWidth = 2.2 + 3.2 * frac;
        g.beginPath();
        g.arc(cx, cy, r + 2, aStart, aEnd);
        g.stroke();
      }

      const hx = cx + Math.cos(headRad) * (r + 2);
      const hy = cy + Math.sin(headRad) * (r + 2);

      const fg = g.createRadialGradient(hx, hy, 0, hx, hy, 15);
      fg.addColorStop(0, "rgba(255, 255, 255, 0.96)");
      fg.addColorStop(0.35, "rgba(0, 240, 255, 0.78)");
      fg.addColorStop(1, "rgba(0, 240, 255, 0)");
      g.fillStyle = fg;
      g.beginPath();
      g.arc(hx, hy, 15, 0, Math.PI * 2);
      g.fill();

      const tangent = headRad + Math.PI / 2;
      const wLen = 9;
      g.strokeStyle = "rgba(189, 249, 255, 0.9)";
      g.lineWidth = 2.6;
      g.lineCap = "round";
      g.beginPath();
      g.moveTo(hx, hy);
      g.lineTo(hx + Math.cos(tangent - 2.35) * wLen, hy + Math.sin(tangent - 2.35) * wLen);
      g.moveTo(hx, hy);
      g.lineTo(hx + Math.cos(tangent + 2.35) * wLen, hy + Math.sin(tangent + 2.35) * wLen);
      g.stroke();

      g.fillStyle = "#ffffff";
      g.beginPath();
      g.arc(hx, hy, 3.4, 0, Math.PI * 2);
      g.fill();
    }

    stAnimId = requestAnimationFrame(drawSpeedtestRing);
  }

  async function launchSpeedtest() {
    if (!status.is_running) {
      el("speedtestPromptModal").classList.remove("hidden");
      return;
    }
    stState = {
      phase: "ping",
      progress: 0.05,
      live_mbps: 0,
      ping_ms: 0,
      download_mbps: 0,
      upload_mbps: 0,
      done: false,
      error: null,
    };
    stModalOpen = true;
    el("speedtestModal").classList.remove("hidden");
    updateSpeedtestUi();
    if (!stAnimId) {
      stAnimId = requestAnimationFrame(drawSpeedtestRing);
    }
    try {
      await invoke("start_speedtest");
    } catch (e) {
      const msg = String(e || "");
      if (msg.includes("NOT_CONNECTED")) {
        closeSpeedtestModal();
        el("speedtestPromptModal").classList.remove("hidden");
      } else {
        stState = { ...stState, phase: "error", done: true, error: msg };
        updateSpeedtestUi();
      }
    }
  }

  function closeSpeedtestModal() {
    stModalOpen = false;
    el("speedtestModal").classList.add("hidden");
    invoke("cancel_speedtest").catch(() => {});
  }

  if (window.__TAURI__ && window.__TAURI__.event) {
    window.__TAURI__.event.listen("speedtest-progress", (ev) => {
      if (!stModalOpen || !ev || !ev.payload) return;
      stState = ev.payload;
      updateSpeedtestUi();
    });
  }

  el("btnSpeedtest").addEventListener("click", launchSpeedtest);
  el("speedtestRetryBtn").addEventListener("click", launchSpeedtest);
  el("speedtestCloseBtn").addEventListener("click", closeSpeedtestModal);
  el("stPromptCloseBtn").addEventListener("click", () => {
    el("speedtestPromptModal").classList.add("hidden");
  });
  el("stPromptConnectBtn").addEventListener("click", () => {
    el("speedtestPromptModal").classList.add("hidden");
    el("btnConnect").click();
  });

  init();
})();
