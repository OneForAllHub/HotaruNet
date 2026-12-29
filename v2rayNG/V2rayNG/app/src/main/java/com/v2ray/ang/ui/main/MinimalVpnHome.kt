package com.v2ray.ang.ui.main

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import android.content.ClipboardManager
import android.content.Context
import com.v2ray.ang.handler.AngConfigManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.CheckUpdateResult
import com.v2ray.ang.enums.Language
import com.v2ray.ang.extension.concatUrl
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.HotaruApkUpdater
import com.v2ray.ang.handler.HotaruCommunityCounter
import com.v2ray.ang.handler.HotaruSmartEngine
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.UpdateCheckerManager
import com.v2ray.ang.helper.MessageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val VoidGalaxyBg = Color(0xFF0D0E15)
private val DeepCyberSurface = Color(0xFF151828)
private val NeonCyan = Color(0xFF00E5FF)
private val HotaruMint = Color(0xFF00F5D4)
private val CyberMagenta = Color(0xFFFF2A85)
private val SakuraPink = Color(0xFFFF6EC7)
private val ConnectingViolet = Color(0xFFB366FF)
private val LocalHotaruLang = androidx.compose.runtime.staticCompositionLocalOf { "en" }

@Composable
private fun tr(en: String, fa: String, ru: String, zh: String): String = when (LocalHotaruLang.current) {
    "fa" -> fa
    "ru" -> ru
    "zh" -> zh
    else -> en
}

private fun hotaruLangBadge(lang: String): String = when (lang) {
    "fa" -> "🌐 FA"
    "ru" -> "🌐 RU"
    "zh" -> "🌐 中文"
    else -> "🌐 EN"
}
private val WarmAmber = Color(0xFFFFB703)
private val MutedText = Color(0xFF8B93B3)
private val TelegramBlue = Color(0xFF38BDF8)

private data class FireflySeed(
    val xFraction: Float,
    val startYFraction: Float,
    val radiusDp: Float,
    val speedFactor: Float,
    val phase: Float,
    val color: Color,
)

private val DefaultFireflies = listOf(
    FireflySeed(0.12f, 0.85f, 3.5f, 0.7f, 0.0f, HotaruMint),
    FireflySeed(0.24f, 0.62f, 2.2f, 1.1f, 1.1f, NeonCyan),
    FireflySeed(0.38f, 0.90f, 4.0f, 0.6f, 2.3f, HotaruMint),
    FireflySeed(0.52f, 0.78f, 2.6f, 0.9f, 0.7f, CyberMagenta),
    FireflySeed(0.68f, 0.88f, 3.2f, 0.8f, 3.1f, NeonCyan),
    FireflySeed(0.84f, 0.72f, 2.8f, 1.0f, 1.8f, HotaruMint),
    FireflySeed(0.91f, 0.50f, 2.4f, 0.75f, 4.2f, CyberMagenta),
    FireflySeed(0.18f, 0.35f, 2.5f, 0.95f, 2.8f, NeonCyan),
    FireflySeed(0.76f, 0.28f, 3.0f, 0.65f, 5.0f, HotaruMint),
    FireflySeed(0.45f, 0.22f, 2.0f, 1.2f, 3.6f, NeonCyan),
    FireflySeed(0.60f, 0.42f, 3.4f, 0.55f, 1.4f, HotaruMint),
    FireflySeed(0.08f, 0.58f, 2.3f, 0.85f, 4.7f, CyberMagenta),
)

@Composable
fun MinimalVpnHome(
    mainViewModel: MainViewModel,
    onAction: (MainAction) -> Unit,
    @Suppress("UNUSED_PARAMETER") onNavigate: (MainDestination) -> Unit,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()

    val isRunning = uiState.isRunning
    val isOptimizing = uiState.isOptimizing
    val livePing = uiState.livePing

    val hotaruServers by mainViewModel.serversForGroup(AppConfig.HOTARU_SUB_ID).collectAsStateWithLifecycle()
    var activeServersCount by remember { mutableIntStateOf(hotaruServers.size) }
    LaunchedEffect(hotaruServers, uiState.selectedGuid) {
        activeServersCount = withContext(Dispatchers.IO) {
            val mmkvCount = MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).size
            if (mmkvCount > 0) mmkvCount
            else if (hotaruServers.isNotEmpty()) hotaruServers.size
            else MmkvManager.decodeAllServerList().size
        }
    }

    val connectedUsersCount by HotaruCommunityCounter.countFlow.collectAsStateWithLifecycle()
    val connectedUsersUpdatedAt by HotaruCommunityCounter.lastOnlineUpdateFlow.collectAsStateWithLifecycle()

    LaunchedEffect(isRunning) {
        if (!isRunning) {
            HotaruCommunityCounter.syncUiState(false)
            delay(2500L)
        }
        while (true) {
            HotaruCommunityCounter.syncUiState(isRunning)
            // Poll /v1/stats at 60s connected / 120s idle to cut edge invocations while keeping counter current.
            delay(if (isRunning) 60_000L else 120_000L)
        }
    }

    val context = LocalContext.current.applicationContext
    // Refresh the node pool on every app resume, not on a 10/30-minute timer.
    // The feed proxy is small and the UI stays responsive because this runs in
    // the composition scope.
    val feedLifecycleOwner = LocalLifecycleOwner.current
    val feedRefreshScope = rememberCoroutineScope()
    DisposableEffect(feedLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                feedRefreshScope.launch {
                    val imported = HotaruSmartEngine.refreshSubscriptionSilently(context, force = true)
                    if (imported > 0) {
                        mainViewModel.reloadServerList()
                    }
                    HotaruSmartEngine.scanHealthyServersForCurrentNetwork(context, force = false)
                }
            }
        }
        feedLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { feedLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val connectStage by HotaruSmartEngine.connectStageFlow.collectAsStateWithLifecycle()
    val networkScanPercent by HotaruSmartEngine.networkScanPercentFlow.collectAsStateWithLifecycle()
    val networkScanRunning by HotaruSmartEngine.networkScanRunningFlow.collectAsStateWithLifecycle()
    val protocolMatrix by HotaruSmartEngine.protocolHealthMatrixFlow.collectAsStateWithLifecycle()
    val protocolLock by HotaruSmartEngine.protocolLockFlow.collectAsStateWithLifecycle()
    val emergencyMode by HotaruSmartEngine.emergencyModeFlow.collectAsStateWithLifecycle()
    val deepProtocolScanRunning by HotaruSmartEngine.deepProtocolScanRunningFlow.collectAsStateWithLifecycle()
    var showProtocolHubDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        HotaruSmartEngine.getProtocolLock()
    }
    val networkScanDone by HotaruSmartEngine.networkScanDoneFlow.collectAsStateWithLifecycle()
    val healthyServers by HotaruSmartEngine.networkHealthyServersFlow.collectAsStateWithLifecycle()
    val isBusy = !isRunning && isOptimizing
    LaunchedEffect(isBusy, isRunning) {
        if (!isBusy && !isRunning) {
            HotaruSmartEngine.resetConnectStage()
        }
    }
    val effectiveConnectStage = if (connectStage != HotaruSmartEngine.ConnectStage.IDLE) {
        connectStage
    } else {
        HotaruSmartEngine.ConnectStage.UPDATING_NODES
    }

    var connectionDurationSeconds by remember { mutableLongStateOf(0L) }
    var sessionDownBytes by remember { mutableLongStateOf(0L) }
    var sessionUpBytes by remember { mutableLongStateOf(0L) }
    var liveNetChangeTick by remember { mutableStateOf(0) }
    val netObserverScope = rememberCoroutineScope()

    // Live physical network observer: auto-tunes MTU, hevTimeout, fragment, and Aether transport
    // immediately whenever the user switches between Wi-Fi and Mobile Data while the UI is open.
    // Deduplicated by physical network signature so RSSI/bandwidth jitter never spams CPU/battery.
    DisposableEffect(context) {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val lastNetSig = java.util.concurrent.atomic.AtomicReference("")
        fun onPhysicalNetworkChanged(caps: android.net.NetworkCapabilities?) {
            if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return
            val transport = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETH"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
                else -> "OTHER"
            }
            val validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            netObserverScope.launch(Dispatchers.IO) {
                val netKey = HotaruSmartEngine.currentPhysicalNetworkKey(context)
                val sig = "$transport:$validated:$netKey"
                if (lastNetSig.getAndSet(sig) != sig) {
                    HotaruSmartEngine.optimizeForClientNetwork(context)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        liveNetChangeTick++
                    }
                }
            }
        }
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                onPhysicalNetworkChanged(cm?.getNetworkCapabilities(network))
            }

            override fun onCapabilitiesChanged(
                network: android.net.Network,
                networkCapabilities: android.net.NetworkCapabilities,
            ) {
                onPhysicalNetworkChanged(networkCapabilities)
            }

            override fun onLost(network: android.net.Network) {
                lastNetSig.set("")
                netObserverScope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(400L)
                    HotaruSmartEngine.optimizeForClientNetwork(context)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        liveNetChangeTick++
                    }
                }
            }
        }
        val req = android.net.NetworkRequest.Builder()
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val registered = runCatching {
            cm?.registerNetworkCallback(req, callback)
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) {
                runCatching { cm?.unregisterNetworkCallback(callback) }
            }
        }
    }

    LaunchedEffect(isRunning) {
        if (isRunning) {
            val startTime = System.currentTimeMillis()
            val myUid = android.os.Process.myUid()
            val initRx = android.net.TrafficStats.getUidRxBytes(myUid).takeIf { it != android.net.TrafficStats.UNSUPPORTED.toLong() } ?: 0L
            val initTx = android.net.TrafficStats.getUidTxBytes(myUid).takeIf { it != android.net.TrafficStats.UNSUPPORTED.toLong() } ?: 0L
            while (true) {
                mainViewModel.refreshSelectedGuid()
                val daemonStart = MmkvManager.decodeSettingsLong(AppConfig.PREF_HOTARU_LIVE_START_ELAPSED_MS, 0L)
                connectionDurationSeconds = if (daemonStart > 0L) {
                    ((SystemClock.elapsedRealtime() - daemonStart) / 1000L).coerceAtLeast(0L)
                } else {
                    TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis() - startTime)
                }
                val daemonDown = MmkvManager.decodeSettingsLong(AppConfig.PREF_HOTARU_LIVE_DOWN_BYTES, 0L)
                val daemonUp = MmkvManager.decodeSettingsLong(AppConfig.PREF_HOTARU_LIVE_UP_BYTES, 0L)
                if ((daemonDown + daemonUp) > 0L) {
                    sessionDownBytes = daemonDown
                    sessionUpBytes = daemonUp
                } else {
                    val curRx = android.net.TrafficStats.getUidRxBytes(myUid).takeIf { it != android.net.TrafficStats.UNSUPPORTED.toLong() } ?: 0L
                    val curTx = android.net.TrafficStats.getUidTxBytes(myUid).takeIf { it != android.net.TrafficStats.UNSUPPORTED.toLong() } ?: 0L
                    sessionDownBytes = maxOf(0L, curRx - initRx)
                    sessionUpBytes = maxOf(0L, curTx - initTx)
                }
                delay(1000L)
            }
        } else {
            connectionDurationSeconds = 0L
            sessionDownBytes = 0L
            sessionUpBytes = 0L
        }
    }

    val config = LocalConfiguration.current
    val resolvedLang = remember(config) {
        val appLocale = AppCompatDelegate.getApplicationLocales().get(0)?.language
        val mmkvLang = MmkvManager.decodeSettingsString(AppConfig.PREF_LANGUAGE)
        val sysLang = config.locales.get(0)?.language
        when {
            appLocale == "fa" -> "fa"
            appLocale == "ru" -> "ru"
            appLocale == "zh" -> "zh"
            appLocale == "en" -> "en"
            mmkvLang == Language.PERSIAN.code -> "fa"
            mmkvLang == Language.RUSSIAN.code -> "ru"
            mmkvLang == Language.CHINA.code || mmkvLang == Language.TRADITIONAL_CHINESE.code -> "zh"
            mmkvLang == Language.ENGLISH.code -> "en"
            sysLang == "fa" -> "fa"
            sysLang == "ru" -> "ru"
            sysLang == "zh" -> "zh"
            else -> "en"
        }
    }
    val isPersian = resolvedLang == "fa"

    val networkSummary = remember(isRunning, isOptimizing, isPersian, uiState.selectedGuid, liveNetChangeTick) {
        HotaruSmartEngine.getLastNetworkProfileSummary(isPersian)
    }

    val activeMethodLabel = remember(isRunning, uiState.selectedGuid) {
        if (isRunning) HotaruSmartEngine.describeActiveMethod(uiState.selectedGuid) else ""
    }

    val onToggleConnection = remember(onAction) {
        { onAction(MainAction.ToggleService) }
    }
    val onToggleLanguage = remember(resolvedLang) {
        {
            val targetCode = when (resolvedLang) {
                "en" -> Language.PERSIAN.code
                "fa" -> Language.RUSSIAN.code
                "ru" -> Language.CHINA.code
                else -> Language.ENGLISH.code
            }
            AppLocaleManager.setApplicationLanguage(targetCode)
        }
    }
    val onOpenTelegram = remember(onAction) {
        { onAction(MainAction.OpenSubscriptionLink(AppConfig.TG_CHANNEL_URL)) }
    }
    val onOpenCreatorBot = remember(onAction) {
        { onAction(MainAction.OpenSubscriptionLink(AppConfig.TG_CREATOR_BOT_URL)) }
    }
    val onOpenUrl = remember(onAction) {
        { url: String -> onAction(MainAction.OpenSubscriptionLink(url)) }
    }
    val repoUrl = remember {
        AppConfig.APP_URL.ifBlank { "https://github.com/OneForAllHub/HotaruNet" }
    }

    var showLanguagePrompt by remember {
        mutableStateOf(!MmkvManager.decodeSettingsBool(AppConfig.PREF_FIRST_RUN_LANGUAGE_CHOSEN, false))
    }
    var showAboutDialog by rememberSaveable { mutableStateOf(false) }
    var showPerAppDialog by rememberSaveable { mutableStateOf(false) }
    var showGamingBetaDialog by rememberSaveable { mutableStateOf(false) }
    val scanLocked = false
    var gamingModeEnabled by remember {
        mutableStateOf(MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_GAMING_MODE, false))
    }
    var bypassedAppsCount by remember {
        mutableStateOf(
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY, false)) {
                MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)?.size ?: 0
            } else 0
        )
    }
    var savedUpdateVersion by rememberSaveable { mutableStateOf<String?>(null) }
    var savedUpdateNotes by rememberSaveable { mutableStateOf("") }
    var savedUpdateUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var savedUpdateDownloadUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var savedUpdateSha256 by rememberSaveable { mutableStateOf<String?>(null) }
    var lastStoppedAtMs by rememberSaveable { mutableLongStateOf(0L) }
    var updateCheckCompleted by rememberSaveable { mutableStateOf(false) }
    var showFirstConnectDialog by rememberSaveable { mutableStateOf(false) }

    val applyUpdateResult = { result: CheckUpdateResult ->
        if (result.checkedOk) {
            updateCheckCompleted = true
        }
        if (result.hasUpdate && !result.latestVersion.isNullOrBlank()) {
            savedUpdateVersion = result.latestVersion
            savedUpdateNotes = result.releaseNotes.orEmpty()
            savedUpdateUrl = result.releasePageUrl ?: repoUrl.concatUrl("releases/latest")
            savedUpdateDownloadUrl = result.downloadUrl
            savedUpdateSha256 = result.expectedSha256
        } else if (result.checkedOk) {
            savedUpdateVersion = null
            savedUpdateDownloadUrl = null
            savedUpdateSha256 = null
        }
    }

    // Check GitHub releases on fresh launch, on resume after > 15s background, or if prior check was cancelled by language switch.
    LaunchedEffect(Unit) {
        if (!updateCheckCompleted && savedUpdateVersion == null) {
            applyUpdateResult(UpdateCheckerManager.checkForUpdateSilently())
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val uiCoroutineScope = rememberCoroutineScope()
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    lastStoppedAtMs = android.os.SystemClock.elapsedRealtime()
                }
                Lifecycle.Event.ON_START -> {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val resumedFromBg = lastStoppedAtMs > 0L && (now - lastStoppedAtMs > 15_000L)
                    if (resumedFromBg && savedUpdateVersion == null && !showAboutDialog && !showFirstConnectDialog) {
                        uiCoroutineScope.launch {
                            applyUpdateResult(UpdateCheckerManager.checkForUpdateSilently())
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Retry silently once after VPN connects if pre-VPN direct check could not reach GitHub.
    LaunchedEffect(isRunning) {
        if (isRunning && !updateCheckCompleted && savedUpdateVersion == null) {
            delay(1500L)
            applyUpdateResult(UpdateCheckerManager.checkForUpdateSilently())
        }
    }

    // Count each new successful connection (false -> true) and show the one-time friendly
    // GitHub Star support guide after the 3rd successful connection.
    var prevRunningForStarPrompt by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isRunning, showLanguagePrompt, savedUpdateVersion) {
        if (isRunning && !prevRunningForStarPrompt) {
            prevRunningForStarPrompt = true
            val nextCount = MmkvManager.decodeSettingsLong(AppConfig.PREF_SUCCESSFUL_CONNECT_COUNT, 0L) + 1L
            MmkvManager.encodeSettings(AppConfig.PREF_SUCCESSFUL_CONNECT_COUNT, nextCount)
        } else if (!isRunning) {
            prevRunningForStarPrompt = false
        }
        val connectCount = MmkvManager.decodeSettingsLong(AppConfig.PREF_SUCCESSFUL_CONNECT_COUNT, 0L)
        if (isRunning &&
            connectCount >= 3L &&
            !showLanguagePrompt &&
            savedUpdateVersion == null &&
            !MmkvManager.decodeSettingsBool(AppConfig.PREF_FIRST_CONNECT_GUIDE_SHOWN, false)
        ) {
            delay(750L)
            if (isRunning && !showLanguagePrompt && savedUpdateVersion == null) {
                MmkvManager.encodeSettings(AppConfig.PREF_FIRST_CONNECT_GUIDE_SHOWN, true)
                showFirstConnectDialog = true
            }
        }
    }

    CompositionLocalProvider(LocalHotaruLang provides resolvedLang) {
    if (showLanguagePrompt) {
        FirstRunLanguageDialog(
            onConfirmLanguage = { chosenLang ->
                MmkvManager.encodeSettings(AppConfig.PREF_FIRST_RUN_LANGUAGE_CHOSEN, true)
                AppLocaleManager.setApplicationLanguage(chosenLang)
                showLanguagePrompt = false
            }
        )
    } else if (savedUpdateVersion != null) {
        val targetVer = savedUpdateVersion!!
        val releasesUrl = savedUpdateUrl ?: repoUrl.concatUrl("releases/latest")
        HotaruUpdateDialog(
            isPersian = isPersian,
            currentVersion = BuildConfig.VERSION_NAME,
            latestVersion = targetVer,
            releaseNotes = savedUpdateNotes,
            directApkUrl = savedUpdateDownloadUrl,
            expectedSha256 = savedUpdateSha256,
            isVpnRunning = isRunning,
            onToggleLanguage = onToggleLanguage,
            onOpenBrowserClick = {
                savedUpdateVersion = null
                onOpenUrl(releasesUrl)
            },
            onDismiss = {
                savedUpdateVersion = null
            },
        )
    } else if (showFirstConnectDialog) {
        HotaruFirstConnectDialog(
            isPersian = isPersian,
            onToggleLanguage = onToggleLanguage,
            onOpenGitHub = { onOpenUrl(repoUrl) },
            onOpenTelegram = onOpenTelegram,
            onOpenCreatorBot = onOpenCreatorBot,
            onDismiss = { showFirstConnectDialog = false },
        )
    }

    if (showAboutDialog) {
        HotaruAboutDialog(
            isPersian = isPersian,
            appVersion = BuildConfig.VERSION_NAME,
            onToggleLanguage = onToggleLanguage,
            onOpenGitHub = { onOpenUrl(repoUrl) },
            onOpenTelegram = onOpenTelegram,
            onOpenCreatorBot = onOpenCreatorBot,
            onDismiss = { showAboutDialog = false },
        )
    }

    if (showPerAppDialog) {
        HotaruPerAppBypassDialog(
            isPersian = isPersian,
            isVpnRunning = isRunning,
            onSaved = { count ->
                bypassedAppsCount = count
                showPerAppDialog = false
            },
            onDismiss = { showPerAppDialog = false },
        )
    }

    if (showGamingBetaDialog) {
        HotaruGamingBetaDialog(
            isPersian = isPersian,
            isVpnRunning = isRunning,
            onConfirmEnable = { reconnectNow ->
                MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_GAMING_MODE, true)
                gamingModeEnabled = true
                uiCoroutineScope.launch(Dispatchers.IO) {
                    HotaruSmartEngine.optimizeForClientNetwork(context)
                }
                showGamingBetaDialog = false
                if (reconnectNow && isRunning) {
                    onToggleConnection()
                }
            },
            onDismiss = { showGamingBetaDialog = false },
        )
    }

    if (showProtocolHubDialog) {
        HotaruProtocolHubDialog(
            isPersian = isPersian,
            entries = protocolMatrix,
            activeLock = protocolLock,
            emergencyMode = emergencyMode,
            isScanning = deepProtocolScanRunning || networkScanRunning,
            isConnected = isRunning,
            onToggleEmergencyMode = { next ->
                HotaruSmartEngine.setEmergencyModeEnabled(next)
            },
            onSelectLock = { nextKey ->
                HotaruSmartEngine.setProtocolLock(nextKey)
            },
            onDeepScan = {
                uiCoroutineScope.launch(Dispatchers.IO) {
                    HotaruSmartEngine.scanAllProtocolFamiliesZeroSkip(context, force = true)
                }
            },
            onDismiss = { showProtocolHubDialog = false },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(VoidGalaxyBg)
    ) {
        CyberAnimeBackdrop(
            isRunning = isRunning,
            isConnecting = isBusy,
            modifier = Modifier.fillMaxSize()
        )

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            val isWideLandscape = maxWidth >= 520.dp && (maxHeight < 600.dp || maxWidth > maxHeight)
            val isCompactPortrait = !isWideLandscape && maxHeight < 620.dp
            val orbSize = when {
                isWideLandscape -> ((maxHeight - 130.dp) * 0.68f).coerceIn(148.dp, 212.dp)
                isCompactPortrait -> (maxHeight * 0.32f).coerceIn(160.dp, 196.dp)
                else -> 212.dp
            }

            val heroContent: @Composable () -> Unit = {
                val statusLabel = when {
                    isRunning -> {
                        val pingPart = if (livePing > 0) {
                            val num = if (isPersian) toPersianDigits(livePing.toString()) else livePing.toString()
                            " • ${num}ms"
                        } else ""
                        tr("CONNECTED", "متصل", "ПОДКЛЮЧЕНО", "已连接") + pingPart
                    }
                    isOptimizing -> tr(
                        "OPTIMIZING ROUTE...",
                        "در حال انتخاب خودکار مسیر...",
                        "ПОИСК МАРШРУТА...",
                        "正在优选线路...",
                    )
                    else -> tr(
                        "SMART AUTO-PILOT READY",
                        "آماده اتصال هوشمند",
                        "АВТОПИЛОТ ГОТОВ",
                        "智能自动驾驶就绪",
                    )
                }
                val statusColor by animateColorAsState(
                    targetValue = when {
                        isRunning -> HotaruMint
                        isBusy -> ConnectingViolet
                        else -> MutedText
                    },
                    animationSpec = tween(400),
                    label = "statusColor",
                )

                Surface(
                    shape = RoundedCornerShape(50),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Text(
                            text = statusLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = if (isPersian) 0.sp else 1.2.sp,
                            )
                        )
                    }
                }

                FireflyCommunityBadge(
                    isPersian = isPersian,
                    isRunning = isRunning,
                    connectedUsersCount = connectedUsersCount,
                    countUpdatedAtMs = connectedUsersUpdatedAt,
                )

                NeonConnectButton(
                    isRunning = isRunning,
                    isOptimizing = isOptimizing,
                    isConnecting = isBusy,
                    isPersian = isPersian,
                    scanLocked = scanLocked,
                    scanPercent = networkScanPercent,
                    connectStage = effectiveConnectStage,
                    orbSize = orbSize,
                    onClick = {
                        if (!isRunning && !isBusy) {
                            val activeLock = HotaruSmartEngine.getProtocolLock()
                            val verifiedHealthy = healthyServers.filter {
                                it.stableOk && it.youtubeOk && it.stableBytes >= 65_536
                            }
                            val best = if (activeLock == "auto") {
                                // Always let selectBestServer try Priority #1 WARP / MASQUE (Aether) first in AUTO mode.
                                null
                            } else if (activeLock == HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI) {
                                verifiedHealthy.firstOrNull { server ->
                                    val cfg = MmkvManager.decodeServerConfig(server.guid)
                                    cfg != null && HotaruSmartEngine.isByeDpiSosProfile(cfg)
                                }
                            } else {
                                verifiedHealthy.firstOrNull { server ->
                                    val cfg = MmkvManager.decodeServerConfig(server.guid)
                                    cfg != null && !HotaruSmartEngine.isByeDpiSosProfile(cfg) &&
                                        HotaruSmartEngine.classifyProtocolFamily(cfg).key == activeLock
                                }
                            }
                            if (best != null) {
                                HotaruSmartEngine.applyWinningVariantToProfile(best.guid)
                                MmkvManager.setSelectServer(best.guid)
                                mainViewModel.updateSelectedGuid(best.guid)
                                onAction(MainAction.SelectServer(best.guid))
                                return@NeonConnectButton
                            }
                        }
                        onToggleConnection()
                    },
                )

                if (isRunning) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = formatDuration(connectionDurationSeconds),
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 1.5.sp,
                                    color = Color.White.copy(alpha = 0.92f),
                                )
                            )
                            if (activeMethodLabel.isNotBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = HotaruMint.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.44f)),
                                ) {
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            Text(
                                                text = "⚡",
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                            Text(
                                                text = activeMethodLabel,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = HotaruMint,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (isBusy) {
                    HotaruConnectingStageCard(
                        stage = effectiveConnectStage,
                        isPersian = isPersian,
                    )
                } else if (scanLocked) {
                    val pct = networkScanPercent.coerceIn(0, 100)
                    val pctTxt = if (isPersian) "${toPersianDigits(pct.toString())}٪" else "$pct%"
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.White.copy(alpha = 0.12f)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction = (pct / 100f).coerceIn(0.04f, 1f))
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(Brush.horizontalGradient(listOf(NeonCyan, HotaruMint))),
                            )
                        }
                        Text(
                            text = tr(
                                "Scanning best stable server ($pctTxt) • Connect unlocks at 100%",
                                "در حال بررسی و انتخاب بهترین سرور ($pctTxt) • پس از ۱۰۰٪ دکمه اتصال فعال می‌شود",
                                "Поиск стабильного сервера ($pctTxt) • Готово на 100%",
                                "正在扫描最佳稳定节点 ($pctTxt) • 100% 后解锁",
                            ),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = NeonCyan.copy(alpha = 0.95f),
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                } else if (gamingModeEnabled) {
                    Text(
                        text = tr(
                            "🎮 Gaming Mode (Beta) ON • 10s ping stability check per node (takes longer)",
                            "🎮 حالت گیمینگ (بتا) فعال • تست پینگ ۱۰ ثانیه‌ای هر سرور (اتصال کمی طول می‌کشد)",
                            "🎮 Игровой режим (Бета) ВКЛ • 10с тест стабильности пинга",
                            "🎮 游戏模式（测试版）已开启 • 每节点 10 秒稳定性检测",
                        ),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = WarmAmber.copy(alpha = 0.95f),
                            fontWeight = FontWeight.SemiBold,
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                } else {
                    Text(
                        text = tr(
                            "Tap once for autonomous fastest connection",
                            "برای انتخاب خودکار سریع‌ترین سرور لمس کنید",
                            "Нажмите один раз для быстрого автоподключения",
                            "一键自动连接当前网络最快节点",
                        ),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = MutedText.copy(alpha = 0.9f),
                        )
                    )
                }
            }

            val controlsContent: @Composable () -> Unit = {
                HotaruQuickControlsRow(
                    isPersian = isPersian,
                    gamingModeEnabled = gamingModeEnabled,
                    bypassedAppsCount = bypassedAppsCount,
                    onToggleGamingMode = {
                        if (gamingModeEnabled) {
                            MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_GAMING_MODE, false)
                            gamingModeEnabled = false
                            uiCoroutineScope.launch(Dispatchers.IO) {
                                HotaruSmartEngine.optimizeForClientNetwork(context)
                            }
                        } else {
                            showGamingBetaDialog = true
                        }
                    },
                    onOpenPerAppBypass = { showPerAppDialog = true },
                )

                HotaruProtocolSummaryBar(
                    isPersian = isPersian,
                    entries = protocolMatrix,
                    activeLock = protocolLock,
                    emergencyMode = emergencyMode,
                    isScanning = deepProtocolScanRunning || networkScanRunning,
                    onSelectAuto = {
                        HotaruSmartEngine.setProtocolLock("auto")
                    },
                    onOpenHub = { showProtocolHubDialog = true },
                )

                HotaruSmartStatusCard(
                    isRunning = isRunning,
                    isOptimizing = isOptimizing,
                    isPersian = isPersian,
                    networkSummary = networkSummary,
                    activeMethodLabel = activeMethodLabel,
                    activeServersCount = activeServersCount,
                    livePing = livePing,
                    sessionDownBytes = sessionDownBytes,
                    sessionUpBytes = sessionUpBytes,
                )

                HotaruFooterActionsBar(
                    isPersian = isPersian,
                    onOpenAbout = { showAboutDialog = true },
                    onOpenCreatorBot = onOpenCreatorBot,
                    onOpenGitHub = { onOpenUrl(repoUrl) },
                )
            }

            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(if (isWideLandscape) 8.dp else 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HotaruTopBar(
                    isPersian = isPersian,
                    onToggleLanguage = onToggleLanguage,
                    onOpenTelegram = onOpenTelegram,
                    modifier = Modifier
                        .widthIn(max = if (isWideLandscape) 1040.dp else 560.dp)
                        .fillMaxWidth(),
                )

                if (isWideLandscape) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = 1040.dp)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.92f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                        ) {
                            heroContent()
                        }

                        Column(
                            modifier = Modifier
                                .weight(1.08f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            controlsContent()
                        }
                    }
                } else if (isCompactPortrait) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            heroContent()
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            controlsContent()
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    ) {
                        heroContent()
                    }

                    Column(
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        controlsContent()
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun HotaruProtocolSummaryBar(
    isPersian: Boolean,
    entries: List<HotaruSmartEngine.ProtocolHealthEntry>,
    activeLock: String,
    emergencyMode: Boolean,
    isScanning: Boolean,
    onSelectAuto: () -> Unit,
    onOpenHub: () -> Unit,
) {
    val isAuto = activeLock == "auto"
    val totalCount = entries.size.coerceAtLeast(10)
    val workingCount = entries.count { it.status == "working" }
    val ytCount = entries.count { it.youtubeOk }
    val testingCount = entries.count { it.status == "testing" }
    val lockedEntry = if (!isAuto) entries.firstOrNull { it.family.key == activeLock } else null

    val dotColor = when {
        isScanning || testingCount > 0 -> Color(0xFF38BDF8)
        workingCount > 0 -> Color(0xFF22C55E)
        entries.any { it.status == "degraded" } -> WarmAmber
        else -> Color.White.copy(alpha = 0.28f)
    }

    val isSosLocked = activeLock == HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI
    val protoLabel = tr("PROTOCOLS", "پروتکل‌ها", "ПРОТОКОЛЫ", "协议中心")
    val baseTitle = when {
        isSosLocked -> "$protoLabel • 🔒 SOS (ByeDPI)"
        lockedEntry != null -> "$protoLabel • 🔒 ${lockedEntry.family.label}"
        else -> protoLabel
    }
    val titleText = if (emergencyMode && !isSosLocked) {
        "$baseTitle • ⚠ ${tr("SOS", "اضطراری", "SOS", "SOS")}"
    } else {
        baseTitle
    }

    val subText = when {
        isScanning || testingCount > 0 -> when (LocalHotaruLang.current) {
            "fa" -> "در حال اسکن ${toPersianDigits(totalCount.toString())} پروتکل بدون اسکیپ..."
            "ru" -> "Сканирование $totalCount протоколов без пропусков..."
            "zh" -> "正在无跳过检测 $totalCount 种协议..."
            else -> "Scanning $totalCount protocols (zero-skip)..."
        }
        workingCount > 0 -> when (LocalHotaruLang.current) {
            "fa" -> "${toPersianDigits(workingCount.toString())}/${toPersianDigits(totalCount.toString())} سالم • YT✓ (${toPersianDigits(ytCount.toString())})"
            "ru" -> "$workingCount/$totalCount работают • YT✓ ($ytCount)"
            "zh" -> "$workingCount/$totalCount 可用 • YT✓ ($ytCount)"
            else -> "$workingCount/$totalCount Verified • YT✓ ($ytCount)"
        }
        else -> when (LocalHotaruLang.current) {
            "fa" -> "مشاهده و تست واقعی ${toPersianDigits(totalCount.toString())} پروتکل (وب + یوتیوب)"
            "ru" -> "Проверка $totalCount протоколов (Web + YT)"
            "zh" -> "查看并实测 $totalCount 种协议 (网页 + YT)"
            else -> "Inspect & test $totalCount protocols (Web + YT)"
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenHub),
        shape = RoundedCornerShape(15.dp),
        color = DeepCyberSurface.copy(alpha = 0.86f),
        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.26f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = titleText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = Color.White.copy(alpha = 0.92f),
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = if (isPersian) 0.sp else 0.7.sp,
                        ),
                    )
                    Text(
                        text = subText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = MutedText.copy(alpha = 0.92f),
                            fontSize = 10.sp,
                        ),
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isAuto) HotaruMint.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f),
                    border = BorderStroke(
                        1.dp,
                        if (isAuto) HotaruMint.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.16f),
                    ),
                    modifier = Modifier.clickable(onClick = onSelectAuto),
                ) {
                    Text(
                        text = if (isAuto) {
                            tr("✓ AUTO", "✓ خودکار", "✓ АВТО", "✓ 自动")
                        } else {
                            tr("AUTO", "خودکار", "АВТО", "自动")
                        },
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = if (isAuto) HotaruMint else Color.White.copy(alpha = 0.74f),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 9.5.sp,
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = if (isPersian) "‹" else "›",
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = NeonCyan.copy(alpha = 0.85f),
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }
        }
    }
}

private data class ProtocolCategoryGroup(
    val id: String,
    val titleEn: String,
    val titleFa: String,
    val titleRu: String,
    val titleZh: String,
    val families: List<HotaruSmartEngine.ProtocolFamily>,
)

private val ProtocolCategories = listOf(
    ProtocolCategoryGroup(
        id = "stealth",
        titleEn = "STEALTH & TLS CAMOUFLAGE",
        titleFa = "ضد‌فیلتر و استتار TLS",
        titleRu = "СКРЫТНОСТЬ И TLS-МАСКИРОВКА",
        titleZh = "隐蔽与 TLS 伪装",
        families = listOf(
            HotaruSmartEngine.ProtocolFamily.VLESS_REALITY,
            HotaruSmartEngine.ProtocolFamily.VLESS_XHTTP,
            HotaruSmartEngine.ProtocolFamily.WS_GRPC_TLS,
            HotaruSmartEngine.ProtocolFamily.ANYTLS,
            HotaruSmartEngine.ProtocolFamily.SHADOWTLS,
        ),
    ),
    ProtocolCategoryGroup(
        id = "quic",
        titleEn = "HIGH-SPEED QUIC & UDP",
        titleFa = "پرسرعت QUIC و UDP",
        titleRu = "ВЫСОКОСКОРОСТНОЙ QUIC И UDP",
        titleZh = "高速 QUIC 与 UDP",
        families = listOf(
            HotaruSmartEngine.ProtocolFamily.HYSTERIA2,
            HotaruSmartEngine.ProtocolFamily.TUIC,
            HotaruSmartEngine.ProtocolFamily.WARP_MASQUE,
        ),
    ),
    ProtocolCategoryGroup(
        id = "classic",
        titleEn = "CLASSIC ENCRYPTED",
        titleFa = "رمزنگاری کلاسیک",
        titleRu = "КЛАССИЧЕСКОЕ ШИФРОВАНИЕ",
        titleZh = "经典加密协议",
        families = listOf(
            HotaruSmartEngine.ProtocolFamily.TROJAN,
            HotaruSmartEngine.ProtocolFamily.SHADOWSOCKS,
        ),
    ),
)

@Composable
private fun HotaruProtocolHubDialog(
    isPersian: Boolean,
    entries: List<HotaruSmartEngine.ProtocolHealthEntry>,
    activeLock: String,
    emergencyMode: Boolean,
    isScanning: Boolean,
    isConnected: Boolean,
    onToggleEmergencyMode: (Boolean) -> Unit,
    onSelectLock: (String) -> Unit,
    onDeepScan: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isAuto = activeLock == "auto"
    val byFam = remember(entries) { entries.associateBy { it.family } }
    val byoContext = LocalContext.current
    val byoScope = rememberCoroutineScope()
    var byoFeedback by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            shape = RoundedCornerShape(22.dp),
            color = Color(0xFF121626),
            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.35f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = tr(
                                "Protocol Health & Anti-Fake Hub",
                                "مرکز سلامت و تست واقعی پروتکل‌ها",
                                "Центр протоколов и Anti-Fake",
                                "协议健康与反虚假测试中心",
                            ),
                            style = MaterialTheme.typography.titleSmall.copy(
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                            ),
                        )
                        Text(
                            text = tr(
                                "Zero-skip Web + YouTube access test across all protocols",
                                "اسکن بدون اسکیپ + تست واقعی یوتیوب و وب (ضد فیک)",
                                "Полная проверка Web + YouTube по всем протоколам",
                                "全协议无跳过实测网页与 YouTube 连通性",
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = MutedText,
                                fontSize = 10.sp,
                            ),
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.08f),
                        modifier = Modifier
                            .size(30.dp)
                            .clickable(onClick = onDismiss),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("✕", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            shape = CircleShape,
                            color = if (isAuto) HotaruMint.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f),
                            border = BorderStroke(
                                1.dp,
                                if (isAuto) HotaruMint.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.16f),
                            ),
                            modifier = Modifier.clickable { onSelectLock("auto") },
                        ) {
                            Text(
                                text = if (isAuto) {
                                    tr("✓ AUTO", "✓ خودکار", "✓ АВТО", "✓ 自动")
                                } else {
                                    tr("AUTO", "خودکار", "АВТО", "自动")
                                },
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = if (isAuto) HotaruMint else Color.White.copy(alpha = 0.76f),
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 10.sp,
                                ),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }

                    val scanDisabled = isScanning || isConnected
                    Surface(
                        shape = CircleShape,
                        color = NeonCyan.copy(alpha = if (scanDisabled) 0.08f else 0.18f),
                        border = BorderStroke(1.dp, NeonCyan.copy(alpha = if (scanDisabled) 0.30f else 0.6f)),
                        modifier = Modifier.clickable(enabled = !scanDisabled, onClick = onDeepScan),
                    ) {
                        Text(
                            text = when {
                                isScanning -> tr("⏳ Scanning...", "⏳ اسکن...", "⏳ Сканирование...", "⏳ 扫描中...")
                                isConnected -> tr("🔒 Disconnect to Scan", "🔒 قطع برای اسکن", "🔒 Откл. для скана", "🔒 请先断开再扫描")
                                else -> tr("🔍 Deep Scan", "🔍 اسکن کامل", "🔍 Полный скан", "🔍 深度扫描")
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = if (scanDisabled) MutedText else NeonCyan,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 10.sp,
                            ),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (cat in ProtocolCategories) {
                        item(key = "cat_${cat.id}") {
                            Text(
                                text = tr(cat.titleEn, cat.titleFa, cat.titleRu, cat.titleZh),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = NeonCyan.copy(alpha = 0.85f),
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 9.5.sp,
                                    letterSpacing = if (isPersian) 0.sp else 0.7.sp,
                                ),
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                            )
                        }
                        items(
                            items = cat.families,
                            key = { fam -> fam.key },
                        ) { fam ->
                            val item = byFam[fam] ?: HotaruSmartEngine.ProtocolHealthEntry(family = fam)
                            val isLocked = activeLock == fam.key
                            val dotColor = when (item.status) {
                                "working" -> Color(0xFF22C55E)
                                "testing" -> Color(0xFF38BDF8)
                                "degraded" -> WarmAmber
                                "fake" -> Color(0xFFFB7185)
                                "blocked" -> Color(0xFFEF4444)
                                else -> Color.White.copy(alpha = 0.25f)
                            }
                            val speedLabel = when {
                                item.bestSpeedBps >= 1024L * 1024L ->
                                    String.format(Locale.US, "%.1f MB/s", item.bestSpeedBps / (1024.0 * 1024.0))
                                item.bestSpeedBps > 0L -> "${item.bestSpeedBps / 1024L} KB/s"
                                else -> ""
                            }
                            val pingLabel = if (item.bestDelayMs > 0L) "${item.bestDelayMs}ms" else ""
                            val nodesLabel = if (item.availableNodes > 0) {
                                when (LocalHotaruLang.current) {
                                    "fa" -> "${toPersianDigits(item.availableNodes.toString())} نود"
                                    "ru" -> "${item.availableNodes} узлов"
                                    "zh" -> "${item.availableNodes} 个节点"
                                    else -> "${item.availableNodes} ${if (item.availableNodes == 1) "node" else "nodes"}"
                                }
                            } else {
                                tr("N/A", "ناموجود", "Н/Д", "无节点")
                            }
                            val iso = { s: String -> if (s.isNotEmpty()) "\u2066$s\u2069" else "" }
                            val metaLine = listOf(nodesLabel, iso(speedLabel), iso(pingLabel))
                                .filter { it.isNotEmpty() }
                                .joinToString(" • ")

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectLock(if (isLocked) "auto" else fam.key) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (isLocked) NeonCyan.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.04f),
                                border = BorderStroke(
                                    1.dp,
                                    if (isLocked) NeonCyan else Color.White.copy(alpha = 0.09f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(dotColor),
                                        )
                                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                Text(
                                                    text = (if (isLocked) "🔒 " else "") + fam.label,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        color = Color.White.copy(alpha = 0.94f),
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 11.5.sp,
                                                    ),
                                                )
                                            }
                                            Text(
                                                text = metaLine,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = MutedText,
                                                    fontSize = 9.5.sp,
                                                ),
                                            )
                                        }
                                    }

                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            when (item.status) {
                                                "working", "degraded" -> {
                                                    ProtocolStatusChip(
                                                        text = if (item.webOk) "Web✓" else "Web✗",
                                                        tint = if (item.webOk) Color(0xFF4ADE80) else WarmAmber,
                                                    )
                                                    ProtocolStatusChip(
                                                        text = if (item.youtubeOk) "YT✓" else "YT✗",
                                                        tint = if (item.youtubeOk) Color(0xFF4ADE80) else WarmAmber,
                                                    )
                                                }
                                                "fake" -> ProtocolStatusChip(
                                                    text = tr("FAKE", "فیک", "ФЕЙК", "虚假"),
                                                    tint = Color(0xFFFB7185),
                                                )
                                                "blocked" -> ProtocolStatusChip(
                                                    text = tr("BLOCKED", "مسدود", "БЛОК", "受阻"),
                                                    tint = Color(0xFFF87171),
                                                )
                                                "testing" -> ProtocolStatusChip(
                                                    text = tr("SCAN", "اسکن", "СКАН", "检测"),
                                                    tint = Color(0xFF38BDF8),
                                                )
                                                "unavailable" -> ProtocolStatusChip(
                                                    text = tr("N/A", "ناموجود", "Н/Д", "无"),
                                                    tint = MutedText,
                                                )
                                                else -> ProtocolStatusChip(
                                                    text = tr("READY", "آماده", "ГОТОВ", "就绪"),
                                                    tint = MutedText,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Isolated Emergency / DPI-Bypass method (opt-in, strictly separate from >= 1 MB/s pool)
                    item(key = "cat_emergency") {
                        Text(
                            text = tr(
                                "EMERGENCY / DPI BYPASS (ISOLATED)",
                                "حالت اضطراری / دور زدن DPI (ایزوله)",
                                "АВАРИЙНЫЙ ОБХОД DPI (ИЗОЛИРОВАН)",
                                "应急 DPI 绕过（独立隔离）",
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = WarmAmber.copy(alpha = 0.88f),
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 9.5.sp,
                                letterSpacing = if (isPersian) 0.sp else 0.7.sp,
                            ),
                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                        )
                    }
                    item(key = "method_sos_byedpi") {
                        val sosLocked = emergencyMode && activeLock == HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleEmergencyMode(!emergencyMode) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (emergencyMode) WarmAmber.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.04f),
                            border = BorderStroke(
                                1.dp,
                                if (emergencyMode) WarmAmber else Color.White.copy(alpha = 0.09f),
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (emergencyMode) WarmAmber else Color.White.copy(alpha = 0.28f)),
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Text(
                                                text = (if (sosLocked) "🔒 " else if (emergencyMode) "⚠ " else "") + "SOS (ByeDPI)",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    color = if (emergencyMode) WarmAmber else Color.White.copy(alpha = 0.94f),
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.5.sp,
                                                ),
                                            )
                                        }
                                        Text(
                                            text = tr(
                                                "Opt-in local DPI bypass • Isolated from primary 1+ MB/s pool",
                                                "دور زدن محلی DPI (اختیاری) • جدا از لیست سرورهای اصلی",
                                                "Локальный обход DPI • Изолирован от основного пула",
                                                "可选本地 DPI 绕过 • 与主力高速池严格隔离",
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = MutedText,
                                                fontSize = 9.5.sp,
                                            ),
                                        )
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (emergencyMode) {
                                        Surface(
                                            modifier = Modifier.clickable {
                                                onSelectLock(if (sosLocked) "auto" else HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI)
                                            },
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (sosLocked) NeonCyan.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                            border = BorderStroke(
                                                1.dp,
                                                if (sosLocked) NeonCyan else Color.White.copy(alpha = 0.18f),
                                            ),
                                        ) {
                                            Text(
                                                text = if (sosLocked) {
                                                    tr("LOCKED", "قفل‌شده", "ФИКС.", "已锁")
                                                } else {
                                                    tr("LOCK", "قفل", "ФИКС", "锁定")
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = if (sosLocked) NeonCyan else Color.White.copy(alpha = 0.9f),
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 9.5.sp,
                                                ),
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                    ProtocolStatusChip(
                                        text = if (emergencyMode) {
                                            tr("ON", "فعال", "ВКЛ", "开启")
                                        } else {
                                            tr("OPT-IN", "خاموش", "ОПЦИЯ", "可选")
                                        },
                                        tint = if (emergencyMode) WarmAmber else MutedText,
                                    )
                                }
                            }
                        }
                    }
                    item(key = "cat_byo") {
                        Text(
                            text = tr(
                                "PERSONAL / FREE SERVERLESS (BYO)",
                                "سرور شخصی / کلودفلر رایگان (BYO)",
                                "ЛИЧНЫЙ СЕРВЕР / WORKER (BYO)",
                                "自建节点 / 免费 Worker (BYO)",
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = NeonCyan,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 10.sp,
                                letterSpacing = 0.6.sp,
                            ),
                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                        )
                    }
                    item(key = "action_byo_paste") {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val cm = byoContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(byoContext)?.toString()?.trim().orEmpty()
                                    if (clipText.isBlank()) {
                                        byoFeedback = if (isPersian) {
                                            "ابتدا لینک VLESS/Worker/TUIC/AnyTLS را کپی کنید"
                                        } else {
                                            "Copy a VLESS / CF Worker / TUIC / AnyTLS URI first"
                                        }
                                    } else {
                                        byoScope.launch(Dispatchers.IO) {
                                            val imported = runCatching {
                                                AngConfigManager.importBatchConfig(clipText, AppConfig.HOTARU_SUB_ID, true).first
                                            }.getOrDefault(0)
                                            if (imported > 0) {
                                                HotaruSmartEngine.refreshProtocolMatrixSnapshot()
                                            }
                                            withContext(Dispatchers.Main) {
                                                byoFeedback = if (imported > 0) {
                                                    if (isPersian) {
                                                        "✓ $imported نود اضافه شد (اسکن کامل را بزنید)"
                                                    } else {
                                                        "✓ Imported $imported node(s) — tap Deep Scan"
                                                    }
                                                } else {
                                                    if (isPersian) "لینک معتبر در کلیپ‌بورد پیدا نشد" else "No valid proxy URI found in clipboard"
                                                }
                                            }
                                        }
                                    }
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = NeonCyan.copy(alpha = 0.08f),
                            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.32f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = tr(
                                            "+ Paste Personal / CF Worker Node",
                                            "+ افزودن نود شخصی / Worker از کلیپ‌بورد",
                                            "+ Вставить свой узел / Worker",
                                            "+ 从剪贴板粘贴个人 / Worker 节点",
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            color = NeonCyan,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.5.sp,
                                        ),
                                    )
                                    Text(
                                        text = byoFeedback ?: tr(
                                            "Supports BPB Worker, Deno, VLESS, Trojan, TUIC, AnyTLS + Clean CF IP",
                                            "پشتیبانی از BPB Worker، Deno، VLESS، Trojan، TUIC، AnyTLS با آی‌پی تمیز",
                                            "Поддержка BPB Worker, Deno, VLESS, Trojan, TUIC, AnyTLS",
                                            "支持 BPB Worker、Deno、VLESS、Trojan、TUIC、AnyTLS",
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            color = if (byoFeedback?.startsWith("✓") == true) Color(0xFF10B981) else MutedText,
                                            fontSize = 9.5.sp,
                                        ),
                                    )
                                }
                                ProtocolStatusChip(
                                    text = tr("PASTE", "افزودن", "ВСТАВИТЬ", "粘贴"),
                                    tint = NeonCyan,
                                )
                            }
                        }
                    }
                    item(key = "footer_legend") {
                        Text(
                            text = tr(
                                "Tap any protocol to lock/unlock • Web✓ = real payload • YT✓ = YouTube verified • FAKE = hollow 204",
                                "برای قفل روی هر پروتکل لمس کنید • Web✓ = دانلود واقعی • YT✓ = یوتیوب تاییدشده • فیک = اتصال توخالی",
                                "Нажмите на протокол для фиксации • Web✓ = реальный трафик • YT✓ = YouTube OK • ФЕЙК = пустой 204",
                                "点击协议锁定/解锁 • Web✓ = 真实流量 • YT✓ = YouTube 可达 • 虚假 = 空响应",
                            ),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = MutedText.copy(alpha = 0.85f),
                                fontSize = 9.5.sp,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProtocolStatusChip(
    text: String,
    tint: Color,
) {
    Surface(
        shape = CircleShape,
        color = tint.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.55f)),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                color = tint,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 9.sp,
            ),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun HotaruTopBar(
    isPersian: Boolean,
    onToggleLanguage: () -> Unit,
    onOpenTelegram: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "HotaruNet",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    color = Color.White,
                )
            )
            Text(
                text = tr(
                    "SMART AUTO-PILOT",
                    "اتصال هوشمند خودکار",
                    "УМНЫЙ АВТОПИЛОТ",
                    "智能自动驾驶",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall.copy(
                    letterSpacing = if (isPersian) 0.sp else 0.5.sp,
                    color = HotaruMint.copy(alpha = 0.88f),
                    fontWeight = FontWeight.SemiBold,
                )
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(50),
                color = TelegramBlue.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, TelegramBlue.copy(alpha = 0.42f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onOpenTelegram),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_telegram_24dp),
                        contentDescription = "@OneForAllHub",
                        tint = TelegramBlue,
                        modifier = Modifier.size(15.dp),
                    )
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = "@OneForAllHub",
                            maxLines = 1,
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = Color.White.copy(alpha = 0.94f),
                                fontWeight = FontWeight.SemiBold,
                            )
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(50),
                color = DeepCyberSurface.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.35f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onToggleLanguage),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = hotaruLangBadge(LocalHotaruLang.current),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = NeonCyan,
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun CyberAnimeBackdrop(
    isRunning: Boolean,
    isConnecting: Boolean,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "hotaruBackdrop")
    val driftProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 11000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "fireflyDrift",
    )
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.65f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "toriiPulse",
    )

    val accentColor by animateColorAsState(
        targetValue = when {
            isRunning -> HotaruMint
            isConnecting -> ConnectingViolet
            else -> CyberMagenta
        },
        animationSpec = tween(700),
        label = "backdropAccent",
    )

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val center = Offset(w / 2f, h * 0.45f)

        // Deep galactic nebula glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = 0.14f * pulse),
                    Color(0xFF1A1038).copy(alpha = 0.20f),
                    Color.Transparent,
                ),
                center = center,
                radius = w * 0.95f,
            ),
            radius = w * 0.95f,
            center = center,
        )

        // Glowing Cyber Torii Gate behind the center ring
        val gateCenterX = w / 2f
        val gateTopY = h * 0.24f
        val gateBottomY = h * 0.65f
        val gateWidth = w * 0.72f
        val pillarOffset = gateWidth * 0.30f
        val toriiGlow = accentColor.copy(alpha = 0.22f * pulse)
        val toriiStroke = accentColor.copy(alpha = 0.40f * pulse)

        val kasagiPath = Path().apply {
            moveTo(gateCenterX - gateWidth * 0.52f, gateTopY - 12f)
            quadraticTo(gateCenterX, gateTopY + 14f, gateCenterX + gateWidth * 0.52f, gateTopY - 12f)
        }
        drawPath(
            path = kasagiPath,
            color = toriiGlow,
            style = Stroke(width = 22f, cap = StrokeCap.Round),
        )
        drawPath(
            path = kasagiPath,
            color = toriiStroke,
            style = Stroke(width = 6f, cap = StrokeCap.Round),
        )

        val nukiY = gateTopY + 46f
        drawLine(
            color = toriiGlow,
            start = Offset(gateCenterX - gateWidth * 0.40f, nukiY),
            end = Offset(gateCenterX + gateWidth * 0.40f, nukiY),
            strokeWidth = 14f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = toriiStroke,
            start = Offset(gateCenterX - gateWidth * 0.40f, nukiY),
            end = Offset(gateCenterX + gateWidth * 0.40f, nukiY),
            strokeWidth = 4f,
            cap = StrokeCap.Round,
        )

        val pillarBrush = Brush.verticalGradient(
            colors = listOf(
                toriiStroke,
                toriiGlow.copy(alpha = 0.08f),
                Color.Transparent,
            ),
            startY = gateTopY,
            endY = gateBottomY,
        )
        drawLine(
            brush = pillarBrush,
            start = Offset(gateCenterX - pillarOffset, gateTopY + 4f),
            end = Offset(gateCenterX - pillarOffset * 1.07f, gateBottomY),
            strokeWidth = 8f,
            cap = StrokeCap.Round,
        )
        drawLine(
            brush = pillarBrush,
            start = Offset(gateCenterX + pillarOffset, gateTopY + 4f),
            end = Offset(gateCenterX + pillarOffset * 1.07f, gateBottomY),
            strokeWidth = 8f,
            cap = StrokeCap.Round,
        )

        // Floating Hotaru (Firefly) bioluminescent particles
        DefaultFireflies.forEach { seed ->
            val cycle = (seed.startYFraction - driftProgress * seed.speedFactor)
            val wrappedY = ((cycle % 1f) + 1f) % 1f
            val sway = sin(driftProgress * 2f * PI + seed.phase).toFloat() * 18f
            val pos = Offset(
                x = (seed.xFraction * w + sway).coerceIn(0f, w),
                y = wrappedY * h,
            )
            val flicker = 0.45f + 0.55f * (0.5f + 0.5f * cos(driftProgress * 4f * PI + seed.phase).toFloat())
            val rPx = seed.radiusDp.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        seed.color.copy(alpha = 0.65f * flicker),
                        seed.color.copy(alpha = 0.15f * flicker),
                        Color.Transparent,
                    ),
                    center = pos,
                    radius = rPx * 4.5f,
                ),
                radius = rPx * 4.5f,
                center = pos,
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.85f * flicker),
                radius = rPx * 0.7f,
                center = pos,
            )
        }
    }
}

@Composable
private fun NeonConnectButton(
    isRunning: Boolean,
    isOptimizing: Boolean,
    isConnecting: Boolean,
    isPersian: Boolean,
    scanLocked: Boolean = false,
    scanPercent: Int = 100,
    connectStage: HotaruSmartEngine.ConnectStage = HotaruSmartEngine.ConnectStage.IDLE,
    orbSize: Dp = 212.dp,
    onClick: () -> Unit,
) {
    val orbScale = (orbSize / 212.dp).coerceIn(0.68f, 1f)
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    // Keep orb labels readable while guaranteeing they never overflow the circular ring at small orbSize or large system fontScale.
    val orbLabelFontSize = ((15.5f * orbScale) / fontScale.coerceAtMost(1.45f)).coerceIn(9.5f, 16f).sp
    val orbStepFontSize = ((10f * orbScale) / fontScale.coerceAtMost(1.45f)).coerceIn(7.5f, 10f).sp
    val clampedScanPct = scanPercent.coerceIn(0, 100)
    val ringColor by animateColorAsState(
        targetValue = when {
            isRunning -> HotaruMint
            isConnecting -> NeonCyan
            scanLocked -> NeonCyan.copy(alpha = 0.85f)
            else -> CyberMagenta
        },
        animationSpec = tween(500),
        label = "ringColor",
    )
    val secondaryGlow by animateColorAsState(
        targetValue = when {
            isRunning -> NeonCyan
            isConnecting -> HotaruMint
            scanLocked -> HotaruMint.copy(alpha = 0.72f)
            else -> Color(0xFF7B2CBF)
        },
        animationSpec = tween(500),
        label = "secondaryGlow",
    )
    val glowIntensity by animateFloatAsState(
        targetValue = if (isRunning || isConnecting) 1f else 0.6f,
        animationSpec = tween(700),
        label = "glowIntensity",
    )

    val infiniteTransition = rememberInfiniteTransition(label = "ringSpin")
    val spinAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isConnecting) 1050 else 5000,
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinAngle",
    )
    val sparkleOrbit by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sparkleOrbit",
    )

    val actionLabel = when {
        isRunning -> tr("CONNECTED", "قطع اتصال", "ОТКЛЮЧИТЬ", "断开连接")
        scanLocked -> {
            if (isPersian) {
                "در حال اسکن ${toPersianDigits(clampedScanPct.toString())}٪"
            } else {
                "SCANNING $clampedScanPct%"
            }
        }
        isConnecting -> {
            val stepNum = connectStage.stepIndex.coerceIn(1, 4)
            when (LocalHotaruLang.current) {
                "fa" -> "مرحله ${toPersianDigits(stepNum.toString())}/۴ • ${connectStage.badgeTag}"
                "ru" -> "ШАГ $stepNum/4 • ${connectStage.badgeTag}"
                "zh" -> "步骤 $stepNum/4 • ${connectStage.badgeTag}"
                else -> "STEP $stepNum/4 • ${connectStage.badgeTag}"
            }
        }
        else -> tr("CONNECT", "اتصال", "ПОДКЛЮЧИТЬ", "连接")
    }

    Box(
        modifier = Modifier
            .size(orbSize)
            .clip(CircleShape)
            .semantics { contentDescription = actionLabel }
            .clickable(enabled = !scanLocked, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            val innerRingRadius = radius * 0.76f
            val outerArcRadius = radius * 0.88f

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        ringColor.copy(alpha = 0.34f * glowIntensity),
                        secondaryGlow.copy(alpha = 0.12f * glowIntensity),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = radius,
                ),
                radius = radius,
            )

            drawCircle(
                brush = Brush.radialGradient(
                    colors = if (isConnecting) {
                        listOf(
                            Color(0xFF4B286E),
                            Color(0xFF28204E),
                            Color(0xFF141830),
                        )
                    } else {
                        listOf(
                            Color(0xFF1A1E33),
                            VoidGalaxyBg,
                        )
                    },
                    center = center,
                    radius = innerRingRadius,
                ),
                radius = innerRingRadius,
            )

            if (scanLocked) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.12f),
                    radius = outerArcRadius,
                    style = Stroke(width = 4.dp.toPx()),
                )
                drawArc(
                    brush = Brush.sweepGradient(listOf(NeonCyan, HotaruMint, NeonCyan)),
                    startAngle = -90f,
                    sweepAngle = (360f * (clampedScanPct / 100f)).coerceIn(8f, 360f),
                    useCenter = false,
                    topLeft = Offset(center.x - outerArcRadius, center.y - outerArcRadius),
                    size = Size(outerArcRadius * 2f, outerArcRadius * 2f),
                    style = Stroke(width = 4.5.dp.toPx(), cap = StrokeCap.Round),
                )
            } else if (isRunning || isConnecting) {
                drawArc(
                    brush = Brush.sweepGradient(
                        listOf(
                            Color.Transparent,
                            secondaryGlow.copy(alpha = 0.92f),
                            ringColor,
                            Color.Transparent,
                        )
                    ),
                    startAngle = spinAngle,
                    sweepAngle = 210f,
                    useCenter = false,
                    topLeft = Offset(center.x - outerArcRadius, center.y - outerArcRadius),
                    size = Size(outerArcRadius * 2f, outerArcRadius * 2f),
                    style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round),
                )
            } else {
                drawCircle(
                    color = ringColor.copy(alpha = 0.25f),
                    radius = outerArcRadius,
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }

            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(ringColor, secondaryGlow)
                ),
                radius = innerRingRadius,
                style = Stroke(width = 7.dp.toPx()),
            )

            if (isConnecting || scanLocked) {
                if (isConnecting) {
                    val orbitColors = listOf(SakuraPink, NeonCyan, HotaruMint, WarmAmber)
                    val orbitRadius = innerRingRadius * 0.84f
                    orbitColors.forEachIndexed { idx, sparkColor ->
                        val rad = Math.toRadians((sparkleOrbit + idx * 90f).toDouble())
                        val sx = center.x + (orbitRadius * cos(rad)).toFloat()
                        val sy = center.y + (orbitRadius * sin(rad)).toFloat()
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(sparkColor.copy(alpha = 0.95f), Color.Transparent),
                                center = Offset(sx, sy),
                                radius = 10.dp.toPx(),
                            ),
                            radius = 10.dp.toPx(),
                            center = Offset(sx, sy),
                        )
                        drawCircle(
                            color = Color.White,
                            radius = 2.6.dp.toPx(),
                            center = Offset(sx, sy),
                        )
                    }
                }
            } else {
                val glyphCenter = Offset(center.x, center.y - (20.dp * orbScale).toPx())
                val glyphRadius = (18.dp * orbScale).toPx()
                drawArc(
                    color = ringColor,
                    startAngle = -52f,
                    sweepAngle = 284f,
                    useCenter = false,
                    topLeft = Offset(glyphCenter.x - glyphRadius, glyphCenter.y - glyphRadius),
                    size = Size(glyphRadius * 2f, glyphRadius * 2f),
                    style = Stroke(width = (3.2.dp * orbScale).toPx(), cap = StrokeCap.Round),
                )
                drawLine(
                    color = ringColor,
                    start = Offset(glyphCenter.x, glyphCenter.y - glyphRadius - (3.dp * orbScale).toPx()),
                    end = Offset(glyphCenter.x, glyphCenter.y - (2.dp * orbScale).toPx()),
                    strokeWidth = (3.2.dp * orbScale).toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }

        if (scanLocked) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (isPersian) "${toPersianDigits(clampedScanPct.toString())}٪" else "$clampedScanPct%",
                    style = MaterialTheme.typography.headlineLarge.copy(
                        fontWeight = FontWeight.Black,
                        color = HotaruMint,
                    ),
                )
                Text(
                    text = if (isPersian) "قفل تا ۱۰۰٪" else "LOCKED",
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = NeonCyan.copy(alpha = 0.92f),
                        fontWeight = FontWeight.Bold,
                        letterSpacing = if (isPersian) 0.sp else 1.2.sp,
                    ),
                )
            }
        } else if (isConnecting) {
            Box(
                modifier = Modifier
                    .size(164.dp * orbScale)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                HotaruDancingMascot(
                    contentDescription = actionLabel,
                    connectStage = connectStage,
                    modifier = Modifier
                        .padding(bottom = 16.dp * orbScale)
                        .size(148.dp * orbScale),
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0xFF0E1326).copy(alpha = 0.90f),
                    border = BorderStroke(1.dp, secondaryGlow.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 6.dp * orbScale),
                ) {
                    val shortStepLabel = if (isPersian) {
                        "مرحله ${toPersianDigits(connectStage.stepIndex.coerceIn(1, 4).toString())}/۴"
                    } else {
                        "STEP ${connectStage.stepIndex.coerceIn(1, 4)}/4"
                    }
                    Text(
                        text = shortStepLabel,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp * orbScale, vertical = 3.dp * orbScale),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = orbStepFontSize,
                            letterSpacing = if (isPersian) 0.sp else (0.8f * orbScale).sp,
                        ),
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .widthIn(max = orbSize * 0.68f)
                    .padding(top = 52.dp * orbScale),
            ) {
                Text(
                    text = actionLabel,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = orbLabelFontSize,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = if (isPersian) 0.sp else (1.4f * orbScale).sp,
                        color = Color.White,
                    )
                )
            }
        }
    }
}

@Composable
private fun HotaruConnectingStageCard(
    stage: HotaruSmartEngine.ConnectStage,
    isPersian: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeStep = stage.stepIndex.coerceIn(1, 4)
    val subtitleEn = when (stage) {
        HotaruSmartEngine.ConnectStage.UPDATING_NODES -> "Hotaru is syncing the freshest cloud servers ✨"
        HotaruSmartEngine.ConnectStage.TCP_SWEEP -> "Finding the cleanest ports on your ISP ⚡"
        HotaruSmartEngine.ConnectStage.GAMING_SHORTLIST -> "Shortlisting configs with the lowest latency ⚡"
        HotaruSmartEngine.ConnectStage.GAMING_STABILITY_1,
        HotaruSmartEngine.ConnectStage.GAMING_STABILITY_2,
        HotaruSmartEngine.ConnectStage.GAMING_STABILITY_3 -> "10s continuous ping check for lowest jitter & stability 🎯"
        HotaruSmartEngine.ConnectStage.SPEED_TEST_WAVE_1,
        HotaruSmartEngine.ConnectStage.SPEED_TEST_WAVE_2,
        HotaruSmartEngine.ConnectStage.SPEED_TEST_WAVE_3 -> "Measuring real download speed on top nodes 🚀"
        HotaruSmartEngine.ConnectStage.CLOUD_RECOVERY -> "Trying smart cloud anti-censorship routes 🛡️"
        HotaruSmartEngine.ConnectStage.LOCKING_TUNNEL,
        HotaruSmartEngine.ConnectStage.IDLE -> "Ready to fly! Opening secure tunnel 🦋"
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = DeepCyberSurface.copy(alpha = 0.88f),
        border = BorderStroke(
            1.dp,
            Brush.horizontalGradient(
                listOf(ConnectingViolet.copy(alpha = 0.55f), NeonCyan.copy(alpha = 0.55f))
            ),
        ),
        shadowElevation = 8.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (step in 1..4) {
                    val lit = step <= activeStep
                    val barColor by animateColorAsState(
                        targetValue = when {
                            step < activeStep -> HotaruMint
                            step == activeStep -> NeonCyan
                            else -> MutedText.copy(alpha = 0.25f)
                        },
                        animationSpec = tween(350),
                        label = "stageBar$step",
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(barColor.copy(alpha = if (lit) 0.95f else 0.35f))
                    )
                }
            }

            AnimatedContent(
                targetState = stage,
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds(),
                transitionSpec = {
                    (fadeIn(animationSpec = tween(220, delayMillis = 60)) +
                        scaleIn(initialScale = 0.96f, animationSpec = tween(220)))
                        .togetherWith(
                            fadeOut(animationSpec = tween(140))
                        )
                },
                contentAlignment = Alignment.Center,
                label = "connectStageText",
            ) { current ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val stageHeadline = if (current.badgeTag.isNotBlank()) {
                        "${if (isPersian) current.titleFa else current.titleEn} • ${current.badgeTag}"
                    } else {
                        if (isPersian) current.titleFa else current.titleEn
                    }
                    val stageSubtitle = if (isPersian) current.subtitleFa else subtitleEn
                    Text(
                        text = stageHeadline,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Text(
                        text = stageSubtitle,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = NeonCyan.copy(alpha = 0.90f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun FireflyCommunityBadge(
    isPersian: Boolean,
    isRunning: Boolean,
    connectedUsersCount: Long,
    countUpdatedAtMs: Long,
    modifier: Modifier = Modifier,
) {
    var clockNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            clockNowMs = System.currentTimeMillis()
            delay(10_000L)
        }
    }
    val countIsFresh = countUpdatedAtMs > 0L &&
        clockNowMs >= countUpdatedAtMs &&
        clockNowMs - countUpdatedAtMs <= HotaruCommunityCounter.COUNT_FRESH_WINDOW_MS
    val formattedCount = remember(connectedUsersCount, isPersian) {
        val raw = "%,d".format(Locale.US, connectedUsersCount)
        if (isPersian) {
            raw.map { c ->
                when (c) {
                    '0' -> '۰'
                    '1' -> '۱'
                    '2' -> '۲'
                    '3' -> '۳'
                    '4' -> '۴'
                    '5' -> '۵'
                    '6' -> '۶'
                    '7' -> '۷'
                    '8' -> '۸'
                    '9' -> '۹'
                    ',' -> '،'
                    else -> c
                }
            }.joinToString("")
        } else raw
    }

    val infiniteTransition = rememberInfiniteTransition(label = "fireflyGlow")
    val fireflyPulse by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseAlpha",
    )

    val badgeText = when {
        isRunning -> when (LocalHotaruLang.current) {
            "fa" -> when {
                !countIsFresh -> "شما هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید"
                connectedUsersCount <= 1L -> "۱ نفر (شما) هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید"
                else -> {
                    val others = "%,d".format(Locale.US, connectedUsersCount - 1L).map { c ->
                        when (c) {
                            '0' -> '۰'; '1' -> '۱'; '2' -> '۲'; '3' -> '۳'; '4' -> '۴'
                            '5' -> '۵'; '6' -> '۶'; '7' -> '۷'; '8' -> '۸'; '9' -> '۹'
                            ',' -> '،'; else -> c
                        }
                    }.joinToString("")
                    "شما و $others نفر دیگر هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنید"
                }
            }
            "ru" -> when {
                !countIsFresh -> "Вы сейчас смотрите на светлячков"
                connectedUsersCount <= 1L -> "1 человек (вы) сейчас в сети"
                else -> "Вы и ещё ${connectedUsersCount - 1L} чел. сейчас в сети"
            }
            "zh" -> when {
                !countIsFresh -> "您正在仰望今晚的萤火虫"
                connectedUsersCount <= 1L -> "1 人（您）正在线"
                else -> "您和其他 ${connectedUsersCount - 1L} 人正在线"
            }
            else -> when {
                !countIsFresh -> "You are watching the fireflies tonight"
                connectedUsersCount <= 1L -> "1 soul (You) watching the fireflies tonight"
                else -> "You and ${connectedUsersCount - 1L} others watching the fireflies tonight"
            }
        }
        else -> when (LocalHotaruLang.current) {
            "fa" -> when {
                connectedUsersCount <= 0L -> "کرم‌های شب‌تاب در انتظار شما هستند"
                countIsFresh -> "$formattedCount نفر هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنند"
                else -> "آخرین آمار: $formattedCount نفر در حال تماشای کرم‌های شب‌تاب"
            }
            "ru" -> when {
                connectedUsersCount <= 0L -> "Светлячки ждут вашего подключения"
                countIsFresh -> "$formattedCount чел. сейчас в сети"
                else -> "Недавно в сети: $formattedCount чел."
            }
            "zh" -> when {
                connectedUsersCount <= 0L -> "萤火虫正在等您连接"
                countIsFresh -> "当前 $formattedCount 人在线"
                else -> "最近在线：$formattedCount 人"
            }
            else -> when {
                connectedUsersCount <= 0L -> "The fireflies are waiting for you"
                countIsFresh -> "$formattedCount people watching the fireflies tonight"
                else -> "Last known: $formattedCount people watching the fireflies"
            }
        }
    }

    val indicatorColor = if (isRunning) HotaruMint else WarmAmber

    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xFF0F1528).copy(alpha = 0.78f),
        border = BorderStroke(
            1.dp,
            Brush.horizontalGradient(
                listOf(
                    NeonCyan.copy(alpha = 0.30f * fireflyPulse),
                    indicatorColor.copy(alpha = 0.60f * fireflyPulse),
                    NeonCyan.copy(alpha = 0.30f * fireflyPulse),
                )
            )
        ),
        shadowElevation = 6.dp,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(indicatorColor.copy(alpha = 0.30f * fireflyPulse))
                )
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(indicatorColor.copy(alpha = fireflyPulse))
                )
            }

            Text(
                text = "✨ $badgeText",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = Color.White.copy(alpha = 0.92f),
                    fontWeight = FontWeight.Medium,
                    letterSpacing = if (isPersian) 0.sp else 0.4.sp,
                ),
            )
        }
    }
}

@Composable
private fun HotaruSmartStatusCard(
    isRunning: Boolean,
    isOptimizing: Boolean,
    isPersian: Boolean,
    networkSummary: String,
    activeMethodLabel: String = "",
    activeServersCount: Int = 0,
    livePing: Int,
    sessionDownBytes: Long = 0L,
    sessionUpBytes: Long = 0L,
) {
    val accentColor = when {
        isRunning -> HotaruMint
        isOptimizing -> ConnectingViolet
        else -> NeonCyan
    }
    val headlineText = when {
        isRunning -> tr(
            "Optimal Secure Route Active",
            "مسیر هوشمند و ایمن فعال است",
            "Быстрый защищённый маршрут активен",
            "最佳安全高速线路已激活",
        )
        isOptimizing -> tr(
            "Scanning Fastest Server & Settings...",
            "انتخاب بهترین سرور و تنظیمات...",
            "Поиск лучшего сервера и настроек...",
            "正在优选最快服务器与参数...",
        )
        else -> tr(
            "Zero-Config Adaptive Tunnel",
            "انتخاب تمام‌خودکار سرور بر اساس شبکه شما",
            "Адаптивный туннель без настроек",
            "零配置自适应加密隧道",
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = DeepCyberSurface.copy(alpha = 0.90f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.36f)),
        shadowElevation = 10.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (isRunning) HotaruMint else if (isOptimizing) WarmAmber else NeonCyan)
                    )
                    Text(
                        text = tr("AUTO-PILOT", "هوش مصنوعی مسیر", "АВТОПИЛОТ", "自动优选"),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = accentColor,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = if (isPersian) 0.sp else 1.2.sp,
                        )
                    )
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = HotaruMint.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.32f)),
                ) {
                    Text(
                        text = tr("5-RULE SHIELD", "شیلد ۵گانه فعال", "5-СЛОЙНЫЙ ЩИТ", "五重防护"),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = HotaruMint,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.sp,
                        )
                    )
                }
            }

            if (isRunning) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "↓",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = HotaruMint,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                            )
                            Text(
                                text = formatTraffic(sessionDownBytes),
                                maxLines = 1,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(MutedText.copy(alpha = 0.65f))
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "↑",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = CyberMagenta,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                            )
                            Text(
                                text = formatTraffic(sessionUpBytes),
                                maxLines = 1,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = headlineText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                )
            }

            val compactSummary = networkSummary.replace("Gaming Low-Jitter", "Gaming")
            val detailLine = if (activeServersCount > 0) {
                val formattedServers = if (isPersian) {
                    activeServersCount.toString().map { c ->
                        when (c) {
                            '0' -> '۰'; '1' -> '۱'; '2' -> '۲'; '3' -> '۳'; '4' -> '۴'
                            '5' -> '۵'; '6' -> '۶'; '7' -> '۷'; '8' -> '۸'; '9' -> '۹'
                            else -> c
                        }
                    }.joinToString("")
                } else activeServersCount.toString()
                when (LocalHotaruLang.current) {
                    "fa" -> "$compactSummary (شامل $formattedServers گره فعال)"
                    "ru" -> "$compactSummary • $formattedServers узлов"
                    "zh" -> "$compactSummary • $formattedServers 个节点"
                    else -> "$compactSummary • $formattedServers nodes"
                }
            } else {
                compactSummary
            }

            Text(
                text = detailLine,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium.copy(
                    color = MutedText,
                )
            )
        }
    }
}

private fun toPersianDigits(input: String): String = input.map { c ->
    when (c) {
        '0' -> '۰'
        '1' -> '۱'
        '2' -> '۲'
        '3' -> '۳'
        '4' -> '۴'
        '5' -> '۵'
        '6' -> '۶'
        '7' -> '۷'
        '8' -> '۸'
        '9' -> '۹'
        ',' -> '،'
        else -> c
    }
}.joinToString("")

private fun formatDuration(seconds: Long): String {
    val hours = TimeUnit.SECONDS.toHours(seconds)
    val minutes = TimeUnit.SECONDS.toMinutes(seconds) % 60
    val secs = seconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, secs)
}

private fun formatTraffic(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}

@Composable
private fun FirstRunLanguageDialog(
    onConfirmLanguage: (String) -> Unit,
) {
    var selectedLanguage by remember { mutableStateOf("en") }

    Dialog(
        onDismissRequest = {
            onConfirmLanguage("en")
        },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        )
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(NeonCyan, ConnectingViolet))),
            shadowElevation = 16.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(VoidGalaxyBg)
                        .border(1.5.dp, NeonCyan, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "🌐",
                        style = MaterialTheme.typography.titleLarge,
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "CHOOSE LANGUAGE",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.5.sp,
                            color = NeonCyan,
                        )
                    )
                    Text(
                        text = "انتخاب زبان • Язык • 选择语言",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = 0.85f),
                        )
                    )
                }

                Text(
                    text = "English • فارسی • Русский • 中文",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = MutedText,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                )

                // Option 1: English (Default)
                val isEnSelected = selectedLanguage == "en"
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isEnSelected) NeonCyan.copy(alpha = 0.12f) else VoidGalaxyBg,
                    border = BorderStroke(
                        width = if (isEnSelected) 1.5.dp else 1.dp,
                        color = if (isEnSelected) NeonCyan else Color.White.copy(alpha = 0.12f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedLanguage = "en" },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = "🇬🇧", style = MaterialTheme.typography.titleMedium)
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "English",
                                        style = MaterialTheme.typography.bodyLarge.copy(
                                            fontWeight = FontWeight.Bold,
                                            color = if (isEnSelected) Color.White else Color.White.copy(alpha = 0.8f),
                                        )
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = HotaruMint.copy(alpha = 0.2f),
                                        border = BorderStroke(0.8.dp, HotaruMint.copy(alpha = 0.6f)),
                                    ) {
                                        Text(
                                            text = "Default",
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = HotaruMint,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        )
                                    }
                                }
                                Text(
                                    text = "Standard international interface",
                                    style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (isEnSelected) NeonCyan else MutedText.copy(alpha = 0.4f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isEnSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(NeonCyan)
                                )
                            }
                        }
                    }
                }

                // Option 2: Persian
                val isFaSelected = selectedLanguage == "fa"
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isFaSelected) ConnectingViolet.copy(alpha = 0.15f) else VoidGalaxyBg,
                    border = BorderStroke(
                        width = if (isFaSelected) 1.5.dp else 1.dp,
                        color = if (isFaSelected) ConnectingViolet else Color.White.copy(alpha = 0.12f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedLanguage = "fa" },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = "🇮🇷", style = MaterialTheme.typography.titleMedium)
                            Column {
                                Text(
                                    text = "فارسی (Persian)",
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = if (isFaSelected) Color.White else Color.White.copy(alpha = 0.8f),
                                    )
                                )
                                Text(
                                    text = "رابط کاربری کاملاً فارسی",
                                    style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (isFaSelected) ConnectingViolet else MutedText.copy(alpha = 0.4f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isFaSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(ConnectingViolet)
                                )
                            }
                        }
                    }
                }

                // Option 3: Russian
                val isRuSelected = selectedLanguage == Language.RUSSIAN.code
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isRuSelected) HotaruMint.copy(alpha = 0.14f) else VoidGalaxyBg,
                    border = BorderStroke(
                        width = if (isRuSelected) 1.5.dp else 1.dp,
                        color = if (isRuSelected) HotaruMint else Color.White.copy(alpha = 0.12f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedLanguage = Language.RUSSIAN.code },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = "🇷🇺", style = MaterialTheme.typography.titleMedium)
                            Column {
                                Text(
                                    text = "Русский (Russian)",
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = if (isRuSelected) Color.White else Color.White.copy(alpha = 0.8f),
                                    )
                                )
                                Text(
                                    text = "Полностью русский интерфейс",
                                    style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (isRuSelected) HotaruMint else MutedText.copy(alpha = 0.4f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isRuSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(HotaruMint)
                                )
                            }
                        }
                    }
                }

                // Option 4: Simplified Chinese
                val isZhSelected = selectedLanguage == Language.CHINA.code
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isZhSelected) WarmAmber.copy(alpha = 0.14f) else VoidGalaxyBg,
                    border = BorderStroke(
                        width = if (isZhSelected) 1.5.dp else 1.dp,
                        color = if (isZhSelected) WarmAmber else Color.White.copy(alpha = 0.12f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedLanguage = Language.CHINA.code },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = "🇨🇳", style = MaterialTheme.typography.titleMedium)
                            Column {
                                Text(
                                    text = "简体中文 (Chinese)",
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = if (isZhSelected) Color.White else Color.White.copy(alpha = 0.8f),
                                    )
                                )
                                Text(
                                    text = "完整简体中文界面",
                                    style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (isZhSelected) WarmAmber else MutedText.copy(alpha = 0.4f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isZhSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(WarmAmber)
                                )
                            }
                        }
                    }
                }

                // Confirm Button
                Button(
                    onClick = { onConfirmLanguage(selectedLanguage) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCyan,
                        contentColor = Color(0xFF07080C),
                    ),
                ) {
                    Text(
                        text = when (selectedLanguage) {
                            "fa" -> "ادامه"
                            Language.RUSSIAN.code -> "ПРОДОЛЖИТЬ"
                            Language.CHINA.code -> "继续"
                            else -> "CONTINUE"
                        },
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.sp,
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun HotaruFooterActionsBar(
    isPersian: Boolean,
    onOpenAbout: () -> Unit,
    onOpenCreatorBot: () -> Unit,
    onOpenGitHub: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = DeepCyberSurface.copy(alpha = 0.88f),
            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.34f)),
            modifier = Modifier
                .weight(0.9f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenAbout),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_about_24dp),
                    contentDescription = if (isPersian) "درباره ما" else "About Us",
                    tint = NeonCyan,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = tr("About", "درباره ما", "О программе", "关于"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = Color.White.copy(alpha = 0.94f),
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = SakuraPink.copy(alpha = 0.14f),
            border = BorderStroke(
                1.dp,
                Brush.horizontalGradient(listOf(SakuraPink.copy(alpha = 0.72f), HotaruMint.copy(alpha = 0.72f))),
            ),
            modifier = Modifier
                .weight(1.22f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenCreatorBot),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_telegram_24dp),
                    contentDescription = if (isPersian) "ارتباط با سازنده" else "Contact Creator",
                    tint = HotaruMint,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = tr("Contact Creator", "ارتباط با سازنده", "Автор", "联系作者"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = WarmAmber.copy(alpha = 0.12f),
            border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.42f)),
            modifier = Modifier
                .weight(0.88f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenGitHub),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_github_24dp),
                    contentDescription = "GitHub Star",
                    tint = WarmAmber,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = tr("GitHub ⭐", "گیت‌هاب ⭐", "GitHub ⭐", "点星 ⭐"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = WarmAmber,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
    }
}

@Composable
private fun DialogLanguagePill(
    isPersian: Boolean,
    onToggleLanguage: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = VoidGalaxyBg,
        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onToggleLanguage),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = hotaruLangBadge(LocalHotaruLang.current),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.Bold,
                    color = NeonCyan,
                ),
            )
        }
    }
}

@Composable
private fun HotaruUpdateDialog(
    isPersian: Boolean,
    currentVersion: String,
    latestVersion: String,
    releaseNotes: String,
    directApkUrl: String?,
    expectedSha256: String? = null,
    isVpnRunning: Boolean,
    onToggleLanguage: () -> Unit,
    onOpenBrowserClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val hasDirectApk = remember(directApkUrl) {
        !directApkUrl.isNullOrBlank() &&
            directApkUrl.lowercase().contains(".apk") &&
            HotaruApkUpdater.isPermittedDownloadUrl(directApkUrl)
    }
    var isDownloading by remember { mutableStateOf(false) }
    var downloadPercent by remember { mutableStateOf(0) }
    var downloadedBytes by remember { mutableLongStateOf(0L) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var downloadedFile by remember { mutableStateOf<File?>(null) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    Dialog(onDismissRequest = { if (!isDownloading) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(HotaruMint, NeonCyan))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = HotaruMint.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.5f)),
                    ) {
                        Text(
                            text = tr("🚀 NEW RELEASE", "🚀 نسخه جدید", "🚀 НОВАЯ ВЕРСИЯ", "🚀 新版本发布"),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = HotaruMint,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                    DialogLanguagePill(isPersian = isPersian, onToggleLanguage = onToggleLanguage)
                }

                Text(
                    text = tr(
                        "A New Version of HotaruNet Is Available!",
                        "آپدیت جدید HotaruNet منتشر شد!",
                        "Доступна новая версия HotaruNet!",
                        "发现 HotaruNet 新版本！",
                    ),
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                    ),
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = VoidGalaxyBg,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "v$currentVersion",
                                style = MaterialTheme.typography.labelLarge.copy(color = MutedText),
                            )
                            Text(
                                text = "➔",
                                style = MaterialTheme.typography.labelLarge.copy(color = NeonCyan),
                            )
                            Text(
                                text = "v$latestVersion",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = HotaruMint,
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                        }
                    }
                }

                val summaryText = remember(releaseNotes, isPersian) {
                    val cleaned = releaseNotes
                        .replace("**", "")
                        .replace(Regex("""\[([^\]]+)\]\([^)]+\)"""), "$1")
                        .replace(Regex("""(?m)^-\s+"""), "• ")
                        .trim()
                    cleaned.ifEmpty {
                        if (isPersian) {
                            "بهبود سرعت انتخاب خودکار، پایداری بیشتر اتصال و ارتقای امنیت هسته در نسخه جدید آماده دانلود است."
                        } else {
                            "Improved auto-pilot speed, connection stability, and core updates are ready to install."
                        }
                    }
                }

                Text(
                    text = summaryText,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(86.dp)
                        .verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White.copy(alpha = 0.85f),
                        lineHeight = 19.sp,
                    ),
                )

                if (isDownloading) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (totalBytes > 0L) {
                            LinearProgressIndicator(
                                progress = { (downloadPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50)),
                                color = HotaruMint,
                                trackColor = VoidGalaxyBg,
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50)),
                                color = HotaruMint,
                                trackColor = VoidGalaxyBg,
                            )
                        }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            val progressLabel = if (totalBytes > 0L) {
                                "${formatTraffic(downloadedBytes)} / ${formatTraffic(totalBytes)} ($downloadPercent%)"
                            } else {
                                formatTraffic(downloadedBytes)
                            }
                            Text(
                                text = progressLabel,
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                                style = MaterialTheme.typography.labelSmall.copy(color = NeonCyan),
                            )
                        }
                    }
                }

                if (!downloadError.isNullOrBlank()) {
                    Text(
                        text = downloadError!!,
                        style = MaterialTheme.typography.labelSmall.copy(color = CyberMagenta),
                    )
                }

                if (hasDirectApk) {
                    Button(
                        enabled = !isDownloading,
                        onClick = {
                            val readyApk = downloadedFile
                            if (readyApk != null && readyApk.exists()) {
                                if (HotaruApkUpdater.launchApkInstaller(context, readyApk)) {
                                    onDismiss()
                                }
                                return@Button
                            }
                            isDownloading = true
                            downloadError = null
                            scope.launch {
                                val res = HotaruApkUpdater.downloadUpdateApk(
                                    context = context,
                                    downloadUrl = directApkUrl!!,
                                    isVpnRunning = isVpnRunning,
                                    expectedSha256 = expectedSha256,
                                    onProgress = { pct, dl, tot ->
                                        downloadPercent = pct
                                        downloadedBytes = dl
                                        totalBytes = tot
                                    },
                                )
                                isDownloading = false
                                res.onSuccess { file ->
                                    downloadedFile = file
                                    if (HotaruApkUpdater.launchApkInstaller(context, file)) {
                                        onDismiss()
                                    }
                                }.onFailure { err ->
                                    downloadError = if (isPersian) {
                                        "دانلود مستقیم ناموفق بود (${err.message}). می‌توانید از صفحه گیت‌هاب دانلود کنید."
                                    } else {
                                        "Direct download failed (${err.message}). You can use GitHub Releases below."
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 46.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HotaruMint,
                            contentColor = Color(0xFF07080C),
                        ),
                    ) {
                        val btnLabel = when {
                            isDownloading -> tr("⏳ Downloading Update...", "⏳ در حال دانلود نسخه جدید...", "⏳ Загрузка обновления...", "⏳ 正在下载更新...")
                            downloadedFile != null -> tr("📦 Install Downloaded APK", "📦 نصب نسخه دانلودشده", "📦 Установить APK", "📦 安装已下载的 APK")
                            else -> tr("⬇️ Download & Install Update", "⬇️ دانلود و نصب مستقیم", "⬇️ Скачать и установить", "⬇️ 下载并直接安装")
                        }
                        Text(
                            text = btnLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                        )
                    }

                    OutlinedButton(
                        enabled = !isDownloading,
                        onClick = onOpenBrowserClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 42.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = NeonCyan),
                    ) {
                        Text(
                            text = tr("🌐 Open GitHub Releases", "🌐 باز کردن صفحه گیت‌هاب", "🌐 Открыть GitHub Releases", "🌐 打开 GitHub Releases"),
                            maxLines = 1,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        )
                    }
                } else {
                    Button(
                        onClick = onOpenBrowserClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 46.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HotaruMint,
                            contentColor = Color(0xFF07080C),
                        ),
                    ) {
                        Text(
                            text = tr("⬇️ Open Download Page", "⬇️ رفتن به صفحه دانلود", "⬇️ Страница загрузки", "⬇️ 打开下载页面"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                        )
                    }
                }

                TextButton(
                    enabled = !isDownloading,
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text(
                        text = tr("Later", "بعداً یادآوری کن", "Позже", "稍后提醒"),
                        style = MaterialTheme.typography.labelMedium.copy(color = MutedText),
                    )
                }
            }
        }
    }
}

@Composable
private fun HotaruAboutDialog(
    isPersian: Boolean,
    appVersion: String,
    onToggleLanguage: () -> Unit,
    onOpenGitHub: () -> Unit,
    onOpenTelegram: () -> Unit,
    onOpenCreatorBot: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(NeonCyan, CyberMagenta))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = tr("About HotaruNet", "درباره HotaruNet", "О HotaruNet", "关于 HotaruNet"),
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                            ),
                        )
                        Text(
                            text = "v$appVersion • OneForAllHub",
                            style = MaterialTheme.typography.labelSmall.copy(color = NeonCyan),
                        )
                    }
                    DialogLanguagePill(isPersian = isPersian, onToggleLanguage = onToggleLanguage)
                }

                Text(
                    text = tr(
                        "HotaruNet is a free, open-source autonomous anti-censorship client. Its Smart Auto-Pilot probes multi-protocol nodes (WARP/MASQUE, VLESS REALITY, XHTTP, WS+TLS, Trojan, Hysteria, TUIC, AnyTLS, ShadowTLS) for your network and seamlessly fails over if a node degrades.",
                        "HotaruNet یک پروژهٔ رایگان و هوشمند برای دسترسی آزاد به اینترنت است. موتور خودکار برنامه متناسب با اپراتور شما، سریع‌ترین مسیر بین پروتکل‌های ضد‌فیلتر (WARP/MASQUE، VLESS REALITY، XHTTP، Trojan، Hysteria، TUIC و ...) را انتخاب می‌کند و هنگام افت سرعت یا قطعی به‌صورت خودکار جابه‌جا می‌شود.",
                        "HotaruNet — бесплатный open-source клиент обхода блокировок. Автопилот проверяет современные протоколы (WARP/MASQUE, VLESS REALITY, XHTTP, WS+TLS, Trojan, Hysteria, TUIC, AnyTLS, ShadowTLS) и автоматически переключает маршрут при падении скорости.",
                        "HotaruNet 是一款免费开源的智能抗审查客户端。自动优选当前网络最快的协议（WARP/MASQUE、VLESS REALITY、XHTTP、WS+TLS、Trojan、Hysteria、TUIC、AnyTLS、ShadowTLS），并在降速时自动无感切换。",
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White.copy(alpha = 0.88f),
                        lineHeight = 20.sp,
                    ),
                )

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarmAmber.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.38f)),
                ) {
                    Text(
                        text = tr(
                            "⭐ Your support keeps this project alive! Please give HotaruNet a Star on GitHub and join our Telegram channel for updates, news, and community support.",
                            "⭐ حمایت شما باعث ادامهٔ پروژه می‌شود! برای تداوم و رایگان ماندن HotaruNet، لطفاً در صفحهٔ گیت‌هاب پروژه به ما ستاره (Star) بدهید و برای دریافت نسخه‌های جدید در کانال تلگرام ما عضو شوید.",
                            "⭐ Ваша поддержка помогает проекту жить! Поставьте звезду HotaruNet на GitHub и подпишитесь на наш Telegram-канал для получения обновлений.",
                            "⭐ 您的支持让项目持续免费运行！欢迎在 GitHub 为 HotaruNet 点亮 Star，并加入 Telegram 频道获取更新。",
                        ),
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = WarmAmber.copy(alpha = 0.96f),
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }

                Button(
                    onClick = onOpenGitHub,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 44.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarmAmber,
                        contentColor = Color(0xFF07080C),
                    ),
                ) {
                    Text(
                        text = tr(
                            "⭐ Give a Star on GitHub",
                            "⭐ حمایت و ستاره در گیت‌هاب",
                            "⭐ Поставить звезду на GitHub",
                            "⭐ 在 GitHub 点亮 Star",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                    )
                }

                OutlinedButton(
                    onClick = onOpenCreatorBot,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 50.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.72f)),
                ) {
                    Text(
                        text = tr(
                            "💬 Contact Creator\n@OneForAllHubBot",
                            "💬 ارتباط با سازنده\n@OneForAllHubBot",
                            "💬 Связь с автором\n@OneForAllHubBot",
                            "💬 联系作者\n@OneForAllHubBot",
                        ),
                        maxLines = 2,
                        textAlign = TextAlign.Center,
                        lineHeight = 16.sp,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = HotaruMint,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }

                OutlinedButton(
                    onClick = onOpenTelegram,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, TelegramBlue.copy(alpha = 0.65f)),
                ) {
                    Text(
                        text = tr(
                            "📢 Telegram @OneForAllHub",
                            "📢 کانال تلگرام @OneForAllHub",
                            "📢 Telegram @OneForAllHub",
                            "📢 Telegram @OneForAllHub",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = TelegramBlue,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }

                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .defaultMinSize(minHeight = 40.dp),
                ) {
                    Text(
                        text = tr("Close", "بستن", "Закрыть", "关闭"),
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = Color.White.copy(alpha = 0.80f),
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun HotaruFirstConnectDialog(
    isPersian: Boolean,
    onToggleLanguage: () -> Unit,
    onOpenGitHub: () -> Unit,
    onOpenTelegram: () -> Unit,
    onOpenCreatorBot: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(HotaruMint, ConnectingViolet))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = WarmAmber.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = tr(
                                "💛 FREE WAY TO SUPPORT US",
                                "💛 حمایت رایگان از پروژه",
                                "💛 БЕСПЛАТНАЯ ПОДДЕРЖКА",
                                "💛 免费支持本项目",
                            ),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = WarmAmber,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                    DialogLanguagePill(isPersian = isPersian, onToggleLanguage = onToggleLanguage)
                }

                Text(
                    text = tr(
                        "Glad HotaruNet is working for you!",
                        "خوشحالیم که HotaruNet همراه شماست!",
                        "Рады, что HotaruNet вам помогает!",
                        "很高兴 HotaruNet 为您带来顺畅体验！",
                    ),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                    ),
                )

                Text(
                    text = tr(
                        "HotaruNet is 100% free, open-source, and ad-free — built with care so you can enjoy fast, effortless, unrestricted internet.\n\nYou never need to pay a cent to support this project. Giving us a ⭐ Star on GitHub is completely free and means the world to the creator — it keeps updates and fast servers alive 💛",
                        "HotaruNet کاملاً رایگان، متن‌باز و بدون تبلیغات است و فقط با هدف راحتی شما و دسترسی آزاد و بی‌دردسر به اینترنت ساخته شده.\n\nبرای حمایت از سازنده و ادامهٔ آپدیت‌ها و سرورهای پرسرعت، اصلاً نیازی به پرداخت هیچ هزینه‌ای نیست — تنها یک ستاره (⭐ Star) در گیت‌هاب بزرگ‌ترین انرژی و دلگرمی برای ادامهٔ این مسیر است 💛",
                        "HotaruNet на 100% бесплатен, открыт и без рекламы — создан с заботой для вашего удобного и свободного доступа в интернет.\n\nВам не нужно ничего платить, чтобы поддержать проект. Просто поставьте ⭐ Star на GitHub — это бесплатно и даёт автору огромную мотивацию поддерживать обновления и быстрые серверы 💛",
                        "HotaruNet 完全免费、开源且无广告，只为让您轻松享受高速、自由、无阻的网络体验。\n\n支持本项目无需花一分钱——在 GitHub 上点一颗 ⭐ Star 完全免费，却是对作者持续维护更新和高速节点的最大鼓励 💛",
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White.copy(alpha = 0.90f),
                        lineHeight = 18.sp,
                    ),
                )

                // Built-in Visual GitHub Star Mini-Tutorial Card
                val starPulse by rememberInfiniteTransition(label = "ghStarPulse").animateFloat(
                    initialValue = 0.45f,
                    targetValue = 1.0f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "ghStarGlow",
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFF0D1117),
                    border = BorderStroke(1.dp, Color(0xFF30363D)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Text(
                            text = tr(
                                "📌 How to Star on GitHub (10 seconds)",
                                "📌 آموزش تصویری ستاره دادن در گیت‌هاب (۱۰ ثانیه)",
                                "📌 Как поставить звезду на GitHub (10 сек)",
                                "📌 GitHub 点亮 Star 图文指南（10 秒）",
                            ),
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = WarmAmber,
                                fontWeight = FontWeight.Bold,
                            ),
                        )

                        // Visual Mockup of GitHub Repo Header (always LTR like real GitHub UI)
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = Color(0xFF161B22),
                                border = BorderStroke(1.dp, Color(0xFF30363D)),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    // Mini browser URL bar
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFFFF5F56)),
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFFFFBD2E)),
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFF27C93F)),
                                        )
                                        Surface(
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(6.dp),
                                            color = Color(0xFF0D1117),
                                        ) {
                                            Text(
                                                text = "github.com/OneForAllHub/HotaruNet",
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = Color(0xFF8B949E),
                                                    fontSize = 10.sp,
                                                ),
                                            )
                                        }
                                    }

                                    // Repo title + glowing highlighted Star button
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "OneForAllHub / HotaruNet",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                color = Color(0xFF58A6FF),
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.sp,
                                            ),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = WarmAmber.copy(alpha = 0.16f + 0.14f * starPulse),
                                            border = BorderStroke(
                                                width = 1.5.dp,
                                                color = WarmAmber.copy(alpha = 0.6f + 0.4f * starPulse),
                                            ),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = "⭐ Star",
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        color = WarmAmber,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        fontSize = 11.sp,
                                                    ),
                                                )
                                                Text(
                                                    text = "👆",
                                                    fontSize = 11.sp,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 3 numbered visual steps
                        val steps = when (LocalHotaruLang.current) {
                            "fa" -> listOf(
                                "۱" to "دکمه طلایی پایین را بزنید تا صفحه گیت‌هاب باز شود.",
                                "۲" to "وارد حساب گیت‌هاب شوید (یا در ۳۰ ثانیه رایگان بسازید).",
                                "۳" to "در بالای صفحه روی دکمه ⭐ Star کلیک کنید تا طلایی شود!",
                            )
                            "ru" -> listOf(
                                "1" to "Нажмите золотую кнопку ниже, чтобы открыть GitHub.",
                                "2" to "Войдите в GitHub (или создайте бесплатный аккаунт за 30 сек).",
                                "3" to "Нажмите ⭐ Star вверху справа, чтобы кнопка стала золотой!",
                            )
                            "zh" -> listOf(
                                "1" to "点击下方金色按钮打开我们的 GitHub 项目主页。",
                                "2" to "登录 GitHub（或 30 秒免费注册账号）。",
                                "3" to "点击页面右上角的 ⭐ Star 按钮点亮变金即可！",
                            )
                            else -> listOf(
                                "1" to "Tap the gold button below to open our GitHub page.",
                                "2" to "Sign in to GitHub (or create a free account in 30s).",
                                "3" to "Tap the ⭐ Star button at the top-right until it turns gold!",
                            )
                        }
                        steps.forEach { (num, desc) ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = WarmAmber.copy(alpha = 0.22f),
                                    border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.55f)),
                                    modifier = Modifier.size(20.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = num,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = WarmAmber,
                                                fontWeight = FontWeight.ExtraBold,
                                                fontSize = 10.sp,
                                            ),
                                        )
                                    }
                                }
                                Text(
                                    text = desc,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        color = Color.White.copy(alpha = 0.86f),
                                        fontSize = 11.5.sp,
                                        lineHeight = 15.5.sp,
                                    ),
                                )
                            }
                        }
                    }
                }

                Button(
                    onClick = onOpenGitHub,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 44.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarmAmber,
                        contentColor = Color(0xFF07080C),
                    ),
                ) {
                    Text(
                        text = tr(
                            "⭐ Open GitHub & Give a Star",
                            "⭐ رفتن به گیت‌هاب و دادن ستاره",
                            "⭐ Открыть GitHub и поставить звезду",
                            "⭐ 前往 GitHub 点亮 Star",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onOpenTelegram,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 42.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TelegramBlue.copy(alpha = 0.65f)),
                    ) {
                        Text(
                            text = tr("📢 Telegram", "📢 کانال تلگرام", "📢 Telegram", "📢 Telegram"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = TelegramBlue,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenCreatorBot,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 42.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.72f)),
                    ) {
                        Text(
                            text = tr("💬 Creator", "💬 ارتباط با سازنده", "💬 Автор", "💬 联系作者"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = HotaruMint,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                }

                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = tr(
                            "Maybe later, thanks 💛",
                            "شاید بعداً، ممنون 💛",
                            "Позже, спасибо 💛",
                            "稍后再说，谢谢 💛",
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = Color.White.copy(alpha = 0.72f),
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun HotaruQuickControlsRow(
    isPersian: Boolean,
    gamingModeEnabled: Boolean,
    bypassedAppsCount: Int,
    onToggleGamingMode: () -> Unit,
    onOpenPerAppBypass: () -> Unit,
) {
    val appsActive = bypassedAppsCount > 0
    val countTxt = if (appsActive) {
        val raw = bypassedAppsCount.toString()
        " (${if (isPersian) toPersianDigits(raw) else raw})"
    } else ""

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = if (gamingModeEnabled) WarmAmber.copy(alpha = 0.18f) else DeepCyberSurface.copy(alpha = 0.88f),
            border = BorderStroke(
                1.dp,
                if (gamingModeEnabled) WarmAmber.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.14f),
            ),
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 44.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onToggleGamingMode),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(text = "🎮", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = tr("Gaming Mode", "حالت گیمینگ", "Игровой режим", "游戏模式"),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = if (gamingModeEnabled) WarmAmber else Color.White.copy(alpha = 0.92f),
                        fontWeight = FontWeight.Bold,
                    ),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = WarmAmber.copy(alpha = if (gamingModeEnabled) 0.30f else 0.16f),
                    border = BorderStroke(0.8.dp, WarmAmber.copy(alpha = 0.65f)),
                ) {
                    Text(
                        text = tr("BETA", "بتا", "БЕТА", "测试"),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = WarmAmber,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 8.sp,
                        ),
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = if (appsActive) ConnectingViolet.copy(alpha = 0.16f) else DeepCyberSurface.copy(alpha = 0.88f),
            border = BorderStroke(
                1.dp,
                if (appsActive) ConnectingViolet.copy(alpha = 0.58f) else Color.White.copy(alpha = 0.14f),
            ),
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 44.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenPerAppBypass),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(text = "🔀", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = tr("Split Tunnel", "تونل انتخابی", "Раздельн. VPN", "分应用代理") + countTxt,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = if (appsActive) Color.White else Color.White.copy(alpha = 0.92f),
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
    }
}

@Composable
private fun HotaruGamingBetaDialog(
    isPersian: Boolean,
    isVpnRunning: Boolean,
    onConfirmEnable: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(WarmAmber, NeonCyan))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr("🎮 Gaming Mode", "🎮 حالت گیمینگ", "🎮 Игровой режим", "🎮 游戏模式"),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = WarmAmber.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.65f)),
                    ) {
                        Text(
                            text = tr("🧪 BETA", "🧪 بتا", "🧪 БЕТА", "🧪 测试版"),
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = WarmAmber,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 9.5.sp,
                            ),
                        )
                    }
                }

                Text(
                    text = tr(
                        "Hotaru first shortlists configs with the lowest latency on your network, then pings each candidate continuously for 10 seconds to connect to the server with the highest stability and lowest jitter.",
                        "در این حالت، هوتارو ابتدا کانفیگ‌هایی که کمترین پینگ (Latency) را روی اینترنت شما دارند لیست می‌کند و سپس با هرکدام به مدت ۱۰ ثانیه پینگ مستمر می‌گیرد تا پایدارترین سرور (کمترین نوسان و بدون پکت‌لاس) را انتخاب کند.",
                        "Hotaru сначала отбирает серверы с минимальной задержкой в вашей сети, а затем пингует каждый 10 секунд для выбора маршрута с минимальным джиттером и без потерь пакетов.",
                        "Hotaru 会先筛选当前网络延迟最低的节点，再对每个候选节点连续 10 秒测速，选出抖动最小、零丢包的最稳游戏线路。",
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White.copy(alpha = 0.90f),
                        lineHeight = 19.sp,
                    ),
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WarmAmber.copy(alpha = 0.11f),
                    border = BorderStroke(1.dp, WarmAmber.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = tr(
                            "⏱ Heads up: Because each low-latency candidate is tested for 10 seconds to ensure peak stability, connecting may take longer (~30–40 seconds). This feature is currently in Beta.",
                            "⏱ توجه: به دلیل تست پایداری ۱۰ ثانیه‌ای روی هر سرور و انتخاب بهترین پینگ و استیبلی، زمان اتصال بیشتر از حالت عادی طول می‌کشد (حدود ۳۰ تا ۴۰ ثانیه). همچنین این قابلیت فعلاً در نسخه بتا (آزمایشی) قرار دارد.",
                            "⏱ Внимание: из-за 10-секундной проверки каждого кандидата подключение занимает больше времени (~30–40 сек). Функция в стадии Бета.",
                            "⏱ 提示：由于需对多个低延迟节点进行 10 秒稳定性测试，连接耗时较长（约 30–40 秒）。当前为 Beta 测试版。",
                        ),
                        modifier = Modifier.padding(11.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = WarmAmber,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Button(
                        onClick = { onConfirmEnable(false) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 44.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WarmAmber,
                            contentColor = VoidGalaxyBg,
                        ),
                    ) {
                        Text(
                            text = if (isVpnRunning) {
                                tr("Enable (Next Connect)", "فعال‌سازی (اعمال در اتصال بعدی)", "Включить (след. подкл.)", "开启（下次连接生效）")
                            } else {
                                tr("Enable Gaming Mode", "فعال‌سازی حالت گیمینگ", "Включить игровой режим", "开启游戏模式")
                            },
                            maxLines = 1,
                            softWrap = false,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Black,
                                fontSize = 12.sp,
                            ),
                        )
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                    ) {
                        Text(
                            text = tr("Cancel", "انصراف", "Отмена", "取消"),
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = Color.White.copy(alpha = 0.80f),
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private enum class SplitTunnelUiMode {
    Off,
    OnlySelected,
    AllExceptSelected,
}

private data class SimpleBypassAppItem(
    val appName: String,
    val packageName: String,
)

@Composable
private fun HotaruPerAppBypassDialog(
    isPersian: Boolean,
    isVpnRunning: Boolean,
    onSaved: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    var splitMode by remember {
        val enabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY, false)
        val bypass = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS, true)
        mutableStateOf(
            when {
                !enabled -> SplitTunnelUiMode.Off
                bypass -> SplitTunnelUiMode.AllExceptSelected
                else -> SplitTunnelUiMode.OnlySelected
            }
        )
    }
    var selectedPkgs by remember {
        mutableStateOf(
            MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)?.toSet().orEmpty()
        )
    }
    var searchQuery by remember { mutableStateOf("") }
    var allApps by remember { mutableStateOf<List<SimpleBypassAppItem>>(emptyList()) }
    var isLoadingApps by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        allApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val selfPkg = context.packageName
            @Suppress("DEPRECATION")
            val installed = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }
                .getOrDefault(emptyList())
            installed
                .asSequence()
                .filter { info ->
                    info.packageName != selfPkg &&
                        ((info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                            pm.getLaunchIntentForPackage(info.packageName) != null)
                }
                .map { info ->
                    val label = runCatching { pm.getApplicationLabel(info).toString().trim() }
                        .getOrDefault(info.packageName)
                        .ifEmpty { info.packageName }
                    SimpleBypassAppItem(
                        appName = label,
                        packageName = info.packageName,
                    )
                }
                .sortedWith(
                    compareByDescending<SimpleBypassAppItem> { it.packageName in selectedPkgs }
                        .thenBy { it.appName.lowercase() }
                )
                .toList()
        }
        isLoadingApps = false
    }

    val filteredApps = remember(allApps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) allApps
        else allApps.filter {
            it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    val isListEnabled = splitMode != SplitTunnelUiMode.Off
    val canSave = splitMode == SplitTunnelUiMode.Off || selectedPkgs.isNotEmpty()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            decorFitsSystemWindows = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(ConnectingViolet, NeonCyan))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .imePadding()
                .navigationBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = tr(
                            "Split tunneling",
                            "تونل‌سازی انتخابی (Split Tunneling)",
                            "Раздельное туннелирование",
                            "分应用代理 (Split Tunneling)",
                        ),
                        style = MaterialTheme.typography.titleSmall.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = tr(
                            "Rules for specific apps. An app's route and DNS queries always take the same path, so the address never leaks outside the tunnel.",
                            "قوانین برای برنامه‌های مشخص. مسیر و DNS هر برنامه همیشه از یک مسیر می‌روند تا آدرس لو نرود.",
                            "Правила для отдельных приложений. Трафик и DNS всегда идут по одному пути без утечек.",
                            "为指定应用设置规则。每个应用的流量与 DNS 查询始终走同一路径，防止泄露。",
                        ),
                        style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                    )
                }

                // 3-Way Segmented Mode Selector: Off | Only selected | All except selected
                Surface(
                    shape = RoundedCornerShape(13.dp),
                    color = VoidGalaxyBg,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val modes = listOf(
                            Triple(SplitTunnelUiMode.Off, tr("Off", "خاموش", "Выкл", "关闭"), 0.72f),
                            Triple(SplitTunnelUiMode.OnlySelected, tr("Only selected", "فقط انتخابی‌ها", "Только выбр.", "仅所选"), 1.0f),
                            Triple(SplitTunnelUiMode.AllExceptSelected, tr("All except selected", "همه به‌جز انتخابی‌ها", "Кроме выбр.", "除所选外"), 1.28f),
                        )
                        modes.forEach { (mode, label, weightVal) ->
                            val selected = splitMode == mode
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) Color(0xFF5B6CF9) else Color.Transparent,
                                modifier = Modifier
                                    .weight(weightVal)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { splitMode = mode },
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            color = if (selected) Color.White else MutedText,
                                            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                                            fontSize = 10.sp,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = when (splitMode) {
                        SplitTunnelUiMode.Off -> tr(
                            "Split tunneling is off. All apps go through the VPN tunnel.",
                            "تونل‌سازی انتخابی خاموش است. همه برنامه‌ها از تونل VPN عبور می‌کنند.",
                            "Раздельное туннелирование выключено. Весь трафик идёт через VPN.",
                            "分应用代理已关闭，所有应用均通过 VPN 隧道。",
                        )
                        SplitTunnelUiMode.OnlySelected -> tr(
                            "Only selected apps go through the VPN tunnel. All other traffic goes directly.",
                            "فقط برنامه‌های انتخاب‌شده از VPN عبور می‌کنند و بقیه مستقیم وصل می‌شوند.",
                            "Через VPN идут только выбранные приложения. Остальные — напрямую.",
                            "仅所选应用走 VPN 隧道，其余应用直连。",
                        )
                        SplitTunnelUiMode.AllExceptSelected -> tr(
                            "Selected apps bypass VPN and go directly. All other traffic goes through the tunnel.",
                            "برنامه‌های انتخاب‌شده مستقیم و بدون VPN وصل می‌شوند و بقیه از تانل عبور می‌کنند.",
                            "Выбранные приложения идут напрямую без VPN. Остальные — через туннель.",
                            "所选应用直连不走 VPN，其余所有流量走隧道。",
                        )
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = NeonCyan.copy(alpha = 0.85f),
                        fontSize = 10.5.sp,
                    ),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val countStr = if (isPersian) toPersianDigits(selectedPkgs.size.toString()) else selectedPkgs.size.toString()
                    Text(
                        text = tr("APPS ($countStr)", "برنامه‌ها ($countStr)", "ПРИЛОЖ. ($countStr)", "应用 ($countStr)"),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = MutedText,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    if (selectedPkgs.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { selectedPkgs = emptySet() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MutedText.copy(alpha = 0.4f)),
                        ) {
                            Text(
                                text = tr("Clear", "پاکسازی", "Очистить", "清空"),
                                style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = tr("Search apps...", "جستجوی نام برنامه...", "Поиск приложений...", "搜索应用..."),
                            style = MaterialTheme.typography.bodySmall.copy(color = MutedText),
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.16f),
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (isLoadingApps) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(216.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tr("Loading installed apps...", "در حال بارگذاری برنامه‌ها...", "Загрузка приложений...", "正在加载已安装应用..."),
                            style = MaterialTheme.typography.bodySmall.copy(color = MutedText),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 216.dp),
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            items(filteredApps, key = { it.packageName }) { item ->
                                val checked = item.packageName in selectedPkgs
                                val rowAlpha = if (isListEnabled) 1f else 0.45f
                                val rowBg = when {
                                    !isListEnabled -> VoidGalaxyBg.copy(alpha = 0.45f)
                                    checked -> ConnectingViolet.copy(alpha = 0.15f)
                                    else -> VoidGalaxyBg
                                }
                                val packageColor = when {
                                    !isListEnabled -> MutedText.copy(alpha = 0.45f)
                                    checked -> Color.White.copy(alpha = 0.72f)
                                    else -> MutedText
                                }
                                Surface(
                                    shape = RoundedCornerShape(11.dp),
                                    color = rowBg,
                                    border = BorderStroke(
                                        1.dp,
                                        if (checked && isListEnabled) ConnectingViolet.copy(alpha = 0.55f) else Color.White.copy(alpha = if (isListEnabled) 0.08f else 0.04f),
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(11.dp))
                                        .clickable(enabled = isListEnabled) {
                                            selectedPkgs = if (checked) {
                                                selectedPkgs - item.packageName
                                            } else {
                                                selectedPkgs + item.packageName
                                            }
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.appName,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    color = Color.White.copy(alpha = rowAlpha),
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            )
                                            Text(
                                                text = item.packageName,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = packageColor,
                                                    fontSize = 10.sp,
                                                ),
                                            )
                                        }
                                        Checkbox(
                                            checked = checked,
                                            enabled = isListEnabled,
                                            onCheckedChange = null,
                                            colors = CheckboxDefaults.colors(
                                                checkedColor = HotaruMint,
                                                checkmarkColor = VoidGalaxyBg,
                                                disabledCheckedColor = HotaruMint.copy(alpha = 0.35f),
                                                disabledUncheckedColor = MutedText.copy(alpha = 0.35f),
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(16.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, DeepCyberSurface)
                                    )
                                )
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.42f),
                    ) {
                        Text(
                            text = tr("Cancel", "انصراف", "Отмена", "取消"),
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = Color.White.copy(alpha = 0.80f),
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                    Button(
                        onClick = {
                            val active = splitMode != SplitTunnelUiMode.Off && selectedPkgs.isNotEmpty()
                            val bypass = splitMode != SplitTunnelUiMode.OnlySelected
                            MmkvManager.encodeSettings(AppConfig.PREF_BYPASS_APPS, bypass)
                            MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY, active)
                            MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY_SET, selectedPkgs.toMutableSet())
                            if (isVpnRunning) {
                                MessageHelper.sendMsg2Service(context, AppConfig.MSG_STATE_SOFT_APPLY_PER_APP, "")
                            }
                            onSaved(if (active) selectedPkgs.size else 0)
                        },
                        enabled = canSave,
                        modifier = Modifier.weight(0.58f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HotaruMint,
                            contentColor = VoidGalaxyBg,
                            disabledContainerColor = HotaruMint.copy(alpha = 0.25f),
                            disabledContentColor = VoidGalaxyBg.copy(alpha = 0.55f),
                        ),
                    ) {
                        Text(
                            text = tr("Save Rules", "ذخیره قوانین", "Сохранить", "保存规则"),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HotaruServerPickerButton(
    isPersian: Boolean,
    scanPercent: Int,
    isScanning: Boolean,
    isDone: Boolean,
    healthyCount: Int,
    activeLabel: String,
    onClick: () -> Unit,
) {
    val pct = scanPercent.coerceIn(0, 100)
    val pctTxt = if (isPersian) "${toPersianDigits(pct.toString())}٪" else "$pct%"
    val countTxt = if (isPersian) toPersianDigits(healthyCount.toString()) else healthyCount.toString()
    val accentColor = when {
        isDone && healthyCount > 0 -> HotaruMint
        isScanning -> NeonCyan
        else -> NeonCyan.copy(alpha = 0.8f)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = DeepCyberSurface.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = if (isScanning) "⚡" else "🌍",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                isScanning -> if (isPersian) "در حال اسکن سرورها روی نت شما..." else "Scanning servers on your network..."
                                isDone && healthyCount > 0 -> if (isPersian) "انتخاب سرور ($countTxt سرور سالم)" else "Choose Server ($countTxt working)"
                                isDone -> if (isPersian) "اسکن کامل شد • انتخاب / اسکن مجدد" else "Scan complete • View / Rescan"
                                else -> if (isPersian) "انتخاب دستی سرور" else "Choose Server"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                        if (activeLabel.isNotBlank() && !isScanning) {
                            Text(
                                text = activeLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = MutedText.copy(alpha = 0.9f),
                                    fontSize = 10.sp,
                                ),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accentColor.copy(alpha = 0.16f),
                    border = BorderStroke(0.9.dp, accentColor.copy(alpha = 0.58f)),
                ) {
                    Text(
                        text = if (isDone) "$pctTxt ▾" else pctTxt,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = accentColor,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                }
            }
            if (isScanning || (pct in 1..99)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.10f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction = (pct / 100f).coerceIn(0.03f, 1f))
                            .height(4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Brush.horizontalGradient(listOf(NeonCyan, HotaruMint))),
                    )
                }
            }
        }
    }
}

@Composable
private fun HotaruServerPickerDialog(
    isPersian: Boolean,
    networkSummary: String,
    scanPercent: Int,
    isScanning: Boolean,
    selectedGuid: String,
    healthyServers: List<HotaruSmartEngine.HealthyServerInfo>,
    onSelectServer: (String) -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit,
) {
    val activePct = scanPercent.coerceIn(0, 100)
    val pctTxt = if (isPersian) "${toPersianDigits(activePct.toString())}٪" else "$activePct%"
    val selectionLocked = false

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(NeonCyan, HotaruMint))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 560.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = tr("Working Servers on Your Network", "سرورهای سالم روی نت شما", "Рабочие серверы в вашей сети", "当前网络可用服务器"),
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = Color.White,
                                fontWeight = FontWeight.Black,
                            ),
                        )
                        Text(
                            text = networkSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall.copy(color = MutedText),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = NeonCyan.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.6f)),
                    ) {
                        Text(
                            text = pctTxt,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = if (!selectionLocked) HotaruMint else NeonCyan,
                                fontWeight = FontWeight.ExtraBold,
                            ),
                        )
                    }
                }

                if (selectionLocked) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.White.copy(alpha = 0.10f)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction = (activePct / 100f).coerceIn(0.04f, 1f))
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(Brush.horizontalGradient(listOf(NeonCyan, HotaruMint))),
                            )
                        }
                        Text(
                            text = if (isPersian) {
                                "در حال تست پایداری و تمام حالت‌ها ($pctTxt) • انتخاب پس از ۱۰۰٪ باز می‌شود"
                            } else {
                                "Testing stability & all modes ($pctTxt) • selection unlocks at 100%"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = WarmAmber.copy(alpha = 0.95f),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                if (healthyServers.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (selectionLocked) {
                                if (isPersian) "در حال تست واقعی سرورها روی اینترنت شما ($pctTxt)..." else "Testing servers on your live network ($pctTxt)..."
                            } else {
                                if (isPersian) "سرور سالمی روی این نت پیدا نشد. دوباره اسکن کنید." else "No responsive servers found on this network. Tap Rescan."
                            },
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium.copy(color = MutedText),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(healthyServers, key = { it.guid }) { server ->
                            val isSelected = server.guid == selectedGuid
                            val pingColor = when {
                                server.rttMs < 250L -> HotaruMint
                                server.rttMs < 500L -> WarmAmber
                                else -> Color(0xFFFF7A7A)
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) HotaruMint.copy(alpha = 0.16f) else Color.White.copy(alpha = if (selectionLocked) 0.03f else 0.05f),
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) HotaruMint.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.12f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(enabled = !selectionLocked) { onSelectServer(server.guid) },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = (if (isSelected) "✓ " else "") + server.countryLabel,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                color = (if (isSelected) HotaruMint else Color.White).copy(alpha = if (selectionLocked) 0.65f else 1f),
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        )
                                        Text(
                                            text = server.protocolLabel,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = MutedText.copy(alpha = 0.92f),
                                                fontSize = 10.sp,
                                            ),
                                        )
                                        if (server.stableTested) {
                                            val stColor = if (server.stableOk) HotaruMint else WarmAmber
                                            val kb = server.stableBytes / 1024
                                            val modeSuffix = if (server.bestVariant.isNotBlank()) " • ${server.bestVariant}" else ""
                                            val stLabel = if (server.stableOk) {
                                                if (isPersian) "✓ پایدار • ${kb}KB (${server.stableKbps}KB/s)$modeSuffix" else "✓ Stable • ${kb}KB (${server.stableKbps}KB/s)$modeSuffix"
                                            } else {
                                                if (isPersian) "⚠ ${server.stagesPassed}/3 • ${kb}KB (${server.stableKbps}KB/s)$modeSuffix" else "⚠ ${server.stagesPassed}/3 • ${kb}KB (${server.stableKbps}KB/s)$modeSuffix"
                                            }
                                            Text(
                                                text = stLabel,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    color = stColor,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 10.sp,
                                                ),
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = pingColor.copy(alpha = 0.15f),
                                        border = BorderStroke(0.8.dp, pingColor.copy(alpha = 0.55f)),
                                    ) {
                                        Text(
                                            text = "${server.rttMs}ms",
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = pingColor,
                                                fontWeight = FontWeight.ExtraBold,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.45f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = tr("Close", "بستن", "Закрыть", "关闭"),
                            maxLines = 1,
                            style = MaterialTheme.typography.labelMedium.copy(color = Color.White),
                        )
                    }
                    Button(
                        onClick = onRescan,
                        enabled = !selectionLocked,
                        modifier = Modifier.weight(0.55f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NeonCyan,
                            contentColor = VoidGalaxyBg,
                            disabledContainerColor = NeonCyan.copy(alpha = 0.30f),
                        ),
                    ) {
                        Text(
                            text = if (selectionLocked) {
                                if (isPersian) "در حال اسکن... $pctTxt" else "Scanning... $pctTxt"
                            } else {
                                if (isPersian) "اسکن مجدد" else "Rescan"
                            },
                            maxLines = 1,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Black),
                        )
                    }
                }
            }
        }
    }
}
