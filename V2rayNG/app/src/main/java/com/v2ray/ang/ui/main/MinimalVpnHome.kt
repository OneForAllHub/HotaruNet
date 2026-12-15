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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    val activeServersCount = remember(hotaruServers, uiState.selectedGuid) {
        val mmkvCount = MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).size
        if (mmkvCount > 0) mmkvCount else if (hotaruServers.isNotEmpty()) hotaruServers.size else MmkvManager.decodeAllServerList().size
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
                }
            }
        }
        feedLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { feedLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var isConnectingPending by remember { mutableStateOf(false) }
    val connectStage by HotaruSmartEngine.connectStageFlow.collectAsStateWithLifecycle()
    LaunchedEffect(isRunning) {
        if (isRunning) {
            isConnectingPending = false
        }
    }
    LaunchedEffect(isOptimizing, connectStage, isConnectingPending) {
        if (isOptimizing) {
            isConnectingPending = true
        } else if (isConnectingPending) {
            if (connectStage == HotaruSmartEngine.ConnectStage.IDLE) {
                isConnectingPending = false
            } else {
                delay(1800L)
                isConnectingPending = false
            }
        }
    }

    val isBusy = !isRunning && (isOptimizing || isConnectingPending)
    LaunchedEffect(isBusy, isRunning) {
        if (!isBusy && !isRunning) {
            HotaruSmartEngine.resetConnectStage()
        }
    }
    val effectiveConnectStage = if (connectStage != HotaruSmartEngine.ConnectStage.IDLE) {
        connectStage
    } else if (isOptimizing) {
        HotaruSmartEngine.ConnectStage.UPDATING_NODES
    } else {
        HotaruSmartEngine.ConnectStage.LOCKING_TUNNEL
    }

    var connectionDurationSeconds by remember { mutableLongStateOf(0L) }
    var sessionDownBytes by remember { mutableLongStateOf(0L) }
    var sessionUpBytes by remember { mutableLongStateOf(0L) }
    var isSwitchingRoute by remember { mutableStateOf(false) }
    var switchBaselineGuid by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(uiState.selectedGuid) {
        if (isSwitchingRoute && uiState.selectedGuid != switchBaselineGuid) {
            isSwitchingRoute = false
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
            isSwitchingRoute = false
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
            appLocale == "en" -> "en"
            mmkvLang == Language.PERSIAN.code -> "fa"
            mmkvLang == Language.ENGLISH.code -> "en"
            sysLang == "fa" -> "fa"
            else -> "en"
        }
    }
    val isPersian = resolvedLang == "fa"

    val networkSummary = remember(isRunning, isOptimizing, isPersian, uiState.selectedGuid) {
        HotaruSmartEngine.getLastNetworkProfileSummary(isPersian)
    }

    val activeMethodLabel = remember(isRunning, uiState.selectedGuid) {
        if (isRunning) HotaruSmartEngine.describeActiveMethod(uiState.selectedGuid) else ""
    }

    val onToggleConnection = remember {
        { onAction(MainAction.ToggleService) }
    }
    val onToggleLanguage = remember(isPersian) {
        {
            val targetCode = if (isPersian) Language.ENGLISH.code else Language.PERSIAN.code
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
    var showSpeedtestDialog by rememberSaveable { mutableStateOf(false) }
    var showSpeedtestDisconnectedPrompt by rememberSaveable { mutableStateOf(false) }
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

    // One-time post-first-connect welcome & support dialog (persists shown flag only once actually displayed).
    LaunchedEffect(isRunning, showLanguagePrompt, savedUpdateVersion) {
        if (isRunning &&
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

    if (showSpeedtestDialog) {
        LaunchedEffect(isRunning) {
            if (!isRunning) {
                // Cancel active speedtest if VPN disconnects mid-test
                showSpeedtestDialog = false
            }
        }
        HotaruSpeedtestDialog(
            isPersian = isPersian,
            activeMethodLabel = activeMethodLabel,
            onDismiss = { showSpeedtestDialog = false },
        )
    }

    if (showSpeedtestDisconnectedPrompt) {
        HotaruSpeedtestDisconnectedDialog(
            isPersian = isPersian,
            onConnectNow = onToggleConnection,
            onDismiss = { showSpeedtestDisconnectedPrompt = false },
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

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HotaruTopBar(
                isPersian = isPersian,
                onToggleLanguage = onToggleLanguage,
                onOpenTelegram = onOpenTelegram,
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
            ) {
                val statusLabel = when {
                    isRunning -> {
                        val pingPart = if (livePing > 0) {
                            val num = if (isPersian) toPersianDigits(livePing.toString()) else livePing.toString()
                            " • ${num}ms"
                        } else ""
                        (if (isPersian) "متصل" else "CONNECTED") + pingPart
                    }
                    isOptimizing -> if (isPersian) "در حال انتخاب خودکار مسیر..." else "OPTIMIZING ROUTE..."
                    isBusy -> if (isPersian) "در حال اتصال..." else "CONNECTING..."
                    else -> if (isPersian) "آماده اتصال هوشمند" else "SMART AUTO-PILOT READY"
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
                    connectStage = effectiveConnectStage,
                    onClick = onToggleConnection,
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

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Real-time Session Traffic Counter (keep LTR so unit "KB"/"MB" never reverses in Persian RTL)
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = DeepCyberSurface.copy(alpha = 0.85f),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                            ) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = "↓",
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    color = HotaruMint,
                                                    fontWeight = FontWeight.ExtraBold,
                                                )
                                            )
                                            Text(
                                                text = formatTraffic(sessionDownBytes),
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    color = Color.White.copy(alpha = 0.92f),
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(3.dp)
                                                .clip(CircleShape)
                                                .background(MutedText.copy(alpha = 0.6f))
                                        )
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = "↑",
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    color = CyberMagenta,
                                                    fontWeight = FontWeight.ExtraBold,
                                                )
                                            )
                                            Text(
                                                text = formatTraffic(sessionUpBytes),
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    color = Color.White.copy(alpha = 0.92f),
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                            )
                                        }
                                    }
                                }
                            }

                            // 1-Tap Live Route Switcher
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = NeonCyan.copy(alpha = if (isSwitchingRoute) 0.24f else 0.14f),
                                border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.50f)),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .clickable(enabled = !isSwitchingRoute) {
                                        switchBaselineGuid = uiState.selectedGuid
                                        isSwitchingRoute = true
                                        MessageHelper.sendMsg2Service(context, AppConfig.MSG_STATE_SWITCH_ROUTE, "")
                                        uiCoroutineScope.launch {
                                            delay(15_000L)
                                            isSwitchingRoute = false
                                        }
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "🔄",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                    Text(
                                        text = if (isSwitchingRoute) {
                                            if (isPersian) "تعویض..." else "Switching..."
                                        } else {
                                            if (isPersian) "تعویض مسیر" else "Switch Route"
                                        },
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            color = NeonCyan,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                    )
                                }
                            }
                        }

                        // In-App Tunnel Speedtest Trigger
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = HotaruMint.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.52f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable { showSpeedtestDialog = true },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = "⚡",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Text(
                                    text = if (isPersian) "تست سرعت" else "Speedtest",
                                    maxLines = 1,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        color = HotaruMint,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                    }
                } else if (isBusy) {
                    HotaruConnectingStageCard(
                        stage = effectiveConnectStage,
                        isPersian = isPersian,
                    )
                } else if (gamingModeEnabled) {
                    Text(
                        text = if (isPersian) {
                            "🎮 حالت گیمینگ (بتا) فعال • تست پینگ ۱۰ ثانیه‌ای هر سرور (اتصال کمی طول می‌کشد)"
                        } else {
                            "🎮 Gaming Mode (Beta) ON • 10s ping stability check per node (takes longer)"
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = WarmAmber.copy(alpha = 0.95f),
                            fontWeight = FontWeight.SemiBold,
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                } else {
                    Text(
                        text = if (isPersian) {
                            "برای انتخاب خودکار سریع‌ترین سرور لمس کنید"
                        } else {
                            "Tap once for autonomous fastest connection"
                        },
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = MutedText.copy(alpha = 0.9f),
                        )
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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

                HotaruSmartStatusCard(
                    isRunning = isRunning,
                    isOptimizing = isOptimizing,
                    isPersian = isPersian,
                    networkSummary = networkSummary,
                    activeMethodLabel = activeMethodLabel,
                    activeServersCount = activeServersCount,
                    livePing = livePing,
                )

                HotaruFooterActionsBar(
                    isPersian = isPersian,
                    onOpenAbout = { showAboutDialog = true },
                    onOpenCreatorBot = onOpenCreatorBot,
                    onOpenGitHub = { onOpenUrl(repoUrl) },
                )
            }
        }
    }
}

@Composable
private fun HotaruTopBar(
    isPersian: Boolean,
    onToggleLanguage: () -> Unit,
    onOpenTelegram: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "HotaruNet",
                maxLines = 1,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    color = Color.White,
                )
            )
            Text(
                text = if (isPersian) "اتصال هوشمند خودکار" else "SMART AUTO-PILOT",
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
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "FA",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (isPersian) FontWeight.Bold else FontWeight.Normal,
                            color = if (isPersian) NeonCyan else MutedText,
                        )
                    )
                    Text(
                        text = "/",
                        style = MaterialTheme.typography.labelSmall.copy(color = MutedText.copy(alpha = 0.5f))
                    )
                    Text(
                        text = "EN",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (!isPersian) FontWeight.Bold else FontWeight.Normal,
                            color = if (!isPersian) NeonCyan else MutedText,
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
    connectStage: HotaruSmartEngine.ConnectStage = HotaruSmartEngine.ConnectStage.IDLE,
    onClick: () -> Unit,
) {
    val ringColor by animateColorAsState(
        targetValue = when {
            isRunning -> HotaruMint
            isConnecting -> NeonCyan
            else -> CyberMagenta
        },
        animationSpec = tween(500),
        label = "ringColor",
    )
    val secondaryGlow by animateColorAsState(
        targetValue = when {
            isRunning -> NeonCyan
            isConnecting -> HotaruMint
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
        isRunning -> if (isPersian) "قطع اتصال" else "CONNECTED"
        isConnecting -> {
            val stepNum = connectStage.stepIndex.coerceIn(1, 4)
            if (isPersian) {
                "مرحله ${toPersianDigits(stepNum.toString())}/۴ • ${connectStage.badgeTag}"
            } else {
                "STEP $stepNum/4 • ${connectStage.badgeTag}"
            }
        }
        else -> if (isPersian) "اتصال" else "CONNECT"
    }

    Box(
        modifier = Modifier
            .size(212.dp)
            .clip(CircleShape)
            .semantics { contentDescription = actionLabel }
            .clickable(role = Role.Button, onClick = onClick),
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

            if (isRunning || isConnecting) {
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
            } else {
                val glyphCenter = Offset(center.x, center.y - 20.dp.toPx())
                val glyphRadius = 18.dp.toPx()
                drawArc(
                    color = ringColor,
                    startAngle = -52f,
                    sweepAngle = 284f,
                    useCenter = false,
                    topLeft = Offset(glyphCenter.x - glyphRadius, glyphCenter.y - glyphRadius),
                    size = Size(glyphRadius * 2f, glyphRadius * 2f),
                    style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                )
                drawLine(
                    color = ringColor,
                    start = Offset(glyphCenter.x, glyphCenter.y - glyphRadius - 3.dp.toPx()),
                    end = Offset(glyphCenter.x, glyphCenter.y - 2.dp.toPx()),
                    strokeWidth = 3.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }

        if (isConnecting) {
            Box(
                modifier = Modifier
                    .size(164.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                HotaruDancingMascot(
                    contentDescription = actionLabel,
                    connectStage = connectStage,
                    modifier = Modifier
                        .padding(bottom = 16.dp)
                        .size(148.dp),
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0xFF0E1326).copy(alpha = 0.90f),
                    border = BorderStroke(1.dp, secondaryGlow.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 6.dp),
                ) {
                    Text(
                        text = actionLabel,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 10.sp,
                            letterSpacing = if (isPersian) 0.sp else 0.8.sp,
                        ),
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = 54.dp),
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = if (isPersian) 0.sp else 1.8.sp,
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
                    Text(
                        text = if (isPersian) current.titleFa else current.titleEn,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Text(
                        text = if (isPersian) current.subtitleFa else subtitleEn,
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
        isRunning -> {
            if (isPersian) {
                when {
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
            } else {
                when {
                    !countIsFresh -> "You are watching the fireflies tonight"
                    connectedUsersCount <= 1L -> "1 soul (You) watching the fireflies tonight"
                    else -> "You and ${connectedUsersCount - 1L} others watching the fireflies tonight"
                }
            }
        }
        else -> {
            // Disconnected. Only a recent observation is described as live; an old
            // cached figure is shown honestly as last known.
            if (isPersian) {
                when {
                    connectedUsersCount <= 0L -> "کرم‌های شب‌تاب در انتظار شما هستند"
                    countIsFresh -> "$formattedCount نفر هم‌اکنون به کرم‌های شب‌تاب نگاه می‌کنند"
                    else -> "آخرین آمار: $formattedCount نفر در حال تماشای کرم‌های شب‌تاب"
                }
            } else {
                when {
                    connectedUsersCount <= 0L -> "The fireflies are waiting for you"
                    countIsFresh -> "$formattedCount people watching the fireflies tonight"
                    else -> "Last known: $formattedCount people watching the fireflies"
                }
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
) {
    val accentColor = when {
        isRunning -> HotaruMint
        isOptimizing -> ConnectingViolet
        else -> NeonCyan
    }
    val headlineText = when {
        isRunning && activeMethodLabel.isNotBlank() ->
            if (isPersian) "متود متصل: \u2066$activeMethodLabel\u2069" else "Method: $activeMethodLabel"
        isRunning ->
            if (isPersian) "مسیر هوشمند و ایمن فعال است" else "Optimal Secure Route Active"
        isOptimizing ->
            if (isPersian) "انتخاب بهترین سرور و تنظیمات..." else "Scanning Fastest Server & Settings..."
        else ->
            if (isPersian) "انتخاب تمام‌خودکار سرور بر اساس شبکه شما" else "Zero-Config Adaptive Tunnel"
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
                        text = if (isPersian) "هوش مصنوعی مسیر" else "AUTO-PILOT",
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
                        text = if (isPersian) "شیلد ۵گانه فعال" else "5-RULE SHIELD",
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = HotaruMint,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.sp,
                        )
                    )
                }
            }

            Text(
                text = headlineText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            )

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
                if (isPersian) {
                    "$networkSummary (شامل $formattedServers گره فعال)"
                } else {
                    "$networkSummary • $formattedServers nodes"
                }
            } else {
                networkSummary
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
                        text = "انتخاب زبان برنامه",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = 0.85f),
                        )
                    )
                }

                Text(
                    text = "Please choose your preferred language\nلطفاً زبان مورد نظر خود را مشخص کنید",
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
                        text = if (selectedLanguage == "fa") "ادامه / CONTINUE" else "CONTINUE / ادامه",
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
                    text = if (isPersian) "درباره ما" else "About",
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
                    text = if (isPersian) "ارتباط با سازنده" else "Contact Creator",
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
                    text = if (isPersian) "گیت‌هاب ⭐" else "GitHub ⭐",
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
                text = "FA",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (isPersian) FontWeight.Bold else FontWeight.Normal,
                    color = if (isPersian) NeonCyan else MutedText,
                ),
            )
            Text(
                text = "/",
                style = MaterialTheme.typography.labelSmall.copy(color = MutedText.copy(alpha = 0.5f)),
            )
            Text(
                text = "EN",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (!isPersian) FontWeight.Bold else FontWeight.Normal,
                    color = if (!isPersian) NeonCyan else MutedText,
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
                            text = if (isPersian) "🚀 نسخه جدید" else "🚀 NEW RELEASE",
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
                    text = if (isPersian) "آپدیت جدید HotaruNet منتشر شد!" else "A New Version of HotaruNet Is Available!",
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
                            isDownloading -> if (isPersian) "⏳ در حال دانلود نسخه جدید..." else "⏳ Downloading Update..."
                            downloadedFile != null -> if (isPersian) "📦 نصب نسخه دانلودشده" else "📦 Install Downloaded APK"
                            else -> if (isPersian) "⬇️ دانلود و نصب مستقیم" else "⬇️ Download & Install Update"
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
                            text = if (isPersian) "🌐 باز کردن صفحه گیت‌هاب" else "🌐 Open GitHub Releases",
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
                            text = if (isPersian) "⬇️ رفتن به صفحه دانلود" else "⬇️ Open Download Page",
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
                        text = if (isPersian) "بعداً یادآوری کن" else "Later",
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
                            text = if (isPersian) "درباره HotaruNet" else "About HotaruNet",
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
                    text = if (isPersian) {
                        "HotaruNet یک پروژهٔ رایگان و هوشمند برای دسترسی آزاد به اینترنت است. موتور خودکار برنامه متناسب با اپراتور شما، سریع‌ترین مسیر بین پروتکل‌های ضد‌فیلتر (VLESS REALITY، VMess، Trojan و Shadowsocks روی TCP/WS/XHTTP) را انتخاب می‌کند و هنگام افت سرعت یا قطعی به‌صورت خودکار جابه‌جا می‌شود."
                    } else {
                        "HotaruNet is a free, open-source autonomous anti-censorship client. Its Smart Auto-Pilot probes V2Ray-family nodes (VLESS REALITY, VMess, Trojan and Shadowsocks over TCP/XHTTP/WS/TLS) for your network and seamlessly fails over if a node degrades."
                    },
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
                        text = if (isPersian) {
                            "⭐ حمایت شما باعث ادامهٔ پروژه می‌شود! برای تداوم و رایگان ماندن HotaruNet، لطفاً در صفحهٔ گیت‌هاب پروژه به ما ستاره (Star) بدهید و برای دریافت نسخه‌های جدید در کانال تلگرام ما عضو شوید."
                        } else {
                            "⭐ Your support keeps this project alive! Please give HotaruNet a Star on GitHub and join our Telegram channel for updates, news, and community support."
                        },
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
                        .defaultMinSize(minHeight = 46.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarmAmber,
                        contentColor = Color(0xFF07080C),
                    ),
                ) {
                    Text(
                        text = if (isPersian) "⭐ حمایت و ستاره در گیت‌هاب" else "⭐ Give a Star on GitHub",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                    )
                }

                OutlinedButton(
                    onClick = onOpenCreatorBot,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.72f)),
                ) {
                    Text(
                        text = if (isPersian) "💬 ارتباط با سازنده (@OneForAllHubBot)" else "💬 Contact Creator (@OneForAllHubBot)",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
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
                        text = if (isPersian) "📢 کانال تلگرام @OneForAllHub" else "📢 Telegram @OneForAllHub",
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
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text(
                        text = if (isPersian) "بستن" else "Close",
                        style = MaterialTheme.typography.labelMedium.copy(color = MutedText),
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
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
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
                        border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = if (isPersian) "✨ اولین اتصال موفق" else "✨ FIRST CONNECTION",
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
                    text = if (isPersian) "به HotaruNet خوش آمدید!" else "Welcome to HotaruNet!",
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                    ),
                )

                Text(
                    text = if (isPersian) {
                        "اتصال شما با موفقیت برقرار شد. برنامه همیشه سرعت و پایداری مسیر را زیر نظر دارد و در صورت قطعی یا افت سرعت، خودکار شما را به سرور پرسرعت بعدی منتقل می‌کند.\n\n⭐ برای حمایت و ادامهٔ رایگان این پروژه، لطفاً در GitHub به ما ستاره (Star) بدهید و برای دریافت آخرین نسخه‌ها و اطلاعیه‌ها عضو کانال تلگرام ما شوید:"
                    } else {
                        "You're securely connected! HotaruNet continuously monitors route throughput and automatically switches to the next fastest verified node if your connection slows down or drops.\n\n⭐ To support keeping this project alive and free, please star our GitHub repository and join our Telegram channel for updates & releases:"
                    },
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White.copy(alpha = 0.88f),
                        lineHeight = 20.sp,
                    ),
                )

                Button(
                    onClick = onOpenGitHub,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarmAmber,
                        contentColor = Color(0xFF07080C),
                    ),
                ) {
                    Text(
                        text = if (isPersian) "⭐ حمایت با ستاره در گیت‌هاب" else "⭐ Star Project on GitHub",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                    )
                }

                OutlinedButton(
                    onClick = onOpenCreatorBot,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HotaruMint.copy(alpha = 0.72f)),
                ) {
                    Text(
                        text = if (isPersian) "💬 ارتباط با سازنده (@OneForAllHubBot)" else "💬 Contact Creator (@OneForAllHubBot)",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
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
                        text = if (isPersian) "📢 کانال تلگرام @OneForAllHub" else "📢 Telegram @OneForAllHub",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = TelegramBlue,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }

                TextButton(onClick = onDismiss) {
                    Text(
                        text = if (isPersian) "عالیه، متوجه شدم" else "Got It",
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = HotaruMint,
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
                    text = if (isPersian) "حالت گیمینگ" else "Gaming Mode",
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = if (gamingModeEnabled) WarmAmber else Color.White.copy(alpha = 0.92f),
                        fontWeight = FontWeight.Bold,
                    ),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = WarmAmber.copy(alpha = if (gamingModeEnabled) 0.30f else 0.16f),
                    border = BorderStroke(0.8.dp, WarmAmber.copy(alpha = 0.65f)),
                ) {
                    Text(
                        text = if (isPersian) "بتا" else "BETA",
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = WarmAmber,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 9.sp,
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
                    text = (if (isPersian) "تونل انتخابی" else "Split Tunnel") + countTxt,
                    maxLines = 1,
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
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isPersian) "🎮 حالت گیمینگ" else "🎮 Gaming Mode",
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
                            text = if (isPersian) "🧪 آزمایشی (بتا)" else "🧪 EXPERIMENTAL BETA",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = WarmAmber,
                                fontWeight = FontWeight.ExtraBold,
                            ),
                        )
                    }
                }

                Text(
                    text = if (isPersian) {
                        "در این حالت، هوتارو ابتدا کانفیگ‌هایی که کمترین پینگ (Latency) را روی اینترنت شما دارند لیست می‌کند و سپس با هرکدام به مدت ۱۰ ثانیه پینگ مستمر می‌گیرد تا پایدارترین سرور (کمترین نوسان و بدون پکت‌لاس) را انتخاب کند."
                    } else {
                        "Hotaru first shortlists configs with the lowest latency on your network, then pings each candidate continuously for 10 seconds to connect to the server with the highest stability and lowest jitter."
                    },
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
                        text = if (isPersian) {
                            "⏱ توجه: به دلیل تست پایداری ۱۰ ثانیه‌ای روی هر سرور و انتخاب بهترین پینگ و استیبلی، زمان اتصال بیشتر از حالت عادی طول می‌کشد (حدود ۳۰ تا ۴۰ ثانیه). همچنین این قابلیت فعلاً در نسخه بتا (آزمایشی) قرار دارد."
                        } else {
                            "⏱ Heads up: Because each low-latency candidate is tested for 10 seconds to ensure peak stability, connecting may take longer (~30–40 seconds). This feature is currently in Beta."
                        },
                        modifier = Modifier.padding(11.dp),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = WarmAmber,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.38f),
                    ) {
                        Text(
                            text = if (isPersian) "انصراف" else "Cancel",
                            style = MaterialTheme.typography.labelLarge.copy(color = MutedText),
                        )
                    }
                    Button(
                        onClick = { onConfirmEnable(false) },
                        modifier = Modifier.weight(0.62f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WarmAmber,
                            contentColor = VoidGalaxyBg,
                        ),
                    ) {
                        Text(
                            text = if (isPersian) {
                                if (isVpnRunning) "فعال‌سازی (اعمال در اتصال بعدی)" else "فعال‌سازی حالت گیمینگ"
                            } else {
                                if (isVpnRunning) "Enable (Next Connect)" else "Enable Gaming Mode"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Black),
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

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = DeepCyberSurface,
            border = BorderStroke(1.5.dp, Brush.linearGradient(listOf(ConnectingViolet, NeonCyan))),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = if (isPersian) "تونل‌سازی انتخابی (Split Tunneling)" else "Split tunneling",
                        style = MaterialTheme.typography.titleSmall.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = if (isPersian) {
                            "قوانین برای برنامه‌های مشخص. مسیر و DNS هر برنامه همیشه از یک مسیر می‌روند تا آدرس لو نرود."
                        } else {
                            "Rules for specific apps. An app's route and DNS queries always take the same path, so the address never leaks outside the tunnel."
                        },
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
                            Triple(SplitTunnelUiMode.Off, if (isPersian) "خاموش" else "Off", 0.72f),
                            Triple(SplitTunnelUiMode.OnlySelected, if (isPersian) "فقط انتخابی‌ها" else "Only selected", 1.0f),
                            Triple(SplitTunnelUiMode.AllExceptSelected, if (isPersian) "همه به‌جز انتخابی‌ها" else "All except selected", 1.28f),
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
                        SplitTunnelUiMode.Off -> if (isPersian) {
                            "تونل‌سازی انتخابی خاموش است. همه برنامه‌ها از تونل VPN عبور می‌کنند."
                        } else {
                            "Split tunneling is off. All apps go through the VPN tunnel."
                        }
                        SplitTunnelUiMode.OnlySelected -> if (isPersian) {
                            "فقط برنامه‌های انتخاب‌شده از VPN عبور می‌کنند و بقیه مستقیم وصل می‌شوند."
                        } else {
                            "Only selected apps go through the VPN tunnel. All other traffic goes directly."
                        }
                        SplitTunnelUiMode.AllExceptSelected -> if (isPersian) {
                            "برنامه‌های انتخاب‌شده مستقیم و بدون VPN وصل می‌شوند و بقیه از تانل عبور می‌کنند."
                        } else {
                            "Selected apps bypass VPN and go directly. All other traffic goes through the tunnel."
                        }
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
                        text = if (isPersian) "برنامه‌ها ($countStr)" else "APPS ($countStr)",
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
                                text = if (isPersian) "پاکسازی" else "Clear",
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
                            text = if (isPersian) "جستجوی نام برنامه..." else "Search apps...",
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
                            .height(210.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isPersian) "در حال بارگذاری برنامه‌ها..." else "Loading installed apps...",
                            style = MaterialTheme.typography.bodySmall.copy(color = MutedText),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(210.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        items(filteredApps, key = { it.packageName }) { item ->
                            val checked = item.packageName in selectedPkgs
                            Surface(
                                shape = RoundedCornerShape(11.dp),
                                color = if (checked) ConnectingViolet.copy(alpha = 0.15f) else VoidGalaxyBg,
                                border = BorderStroke(
                                    1.dp,
                                    if (checked) ConnectingViolet.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.08f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(11.dp))
                                    .clickable {
                                        selectedPkgs = if (checked) {
                                            selectedPkgs - item.packageName
                                        } else {
                                            if (splitMode == SplitTunnelUiMode.Off) {
                                                splitMode = SplitTunnelUiMode.AllExceptSelected
                                            }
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
                                                color = Color.White,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        )
                                        Text(
                                            text = item.packageName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = MutedText,
                                                fontSize = 10.sp,
                                            ),
                                        )
                                    }
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = null,
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = HotaruMint,
                                            checkmarkColor = VoidGalaxyBg,
                                        ),
                                    )
                                }
                            }
                        }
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
                            text = if (isPersian) "انصراف" else "Cancel",
                            style = MaterialTheme.typography.labelLarge.copy(color = MutedText),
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
                                LauncherManager.restartService(context)
                            }
                            onSaved(if (active) selectedPkgs.size else 0)
                        },
                        modifier = Modifier.weight(0.58f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HotaruMint,
                            contentColor = VoidGalaxyBg,
                        ),
                    ) {
                        Text(
                            text = if (isPersian) "ذخیره قوانین" else "Save Rules",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Black),
                        )
                    }
                }
            }
        }
    }
}
