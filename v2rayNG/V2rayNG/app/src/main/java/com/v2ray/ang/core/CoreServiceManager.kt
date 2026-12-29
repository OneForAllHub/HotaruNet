package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.HotaruAetherManager
import com.v2ray.ang.handler.HotaruByeDpiManager
import com.v2ray.ang.handler.HotaruCommunityCounter
import com.v2ray.ang.handler.HotaruCoreAutoUpdater
import com.v2ray.ang.handler.HotaruSmartEngine
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object CoreServiceManager {

    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchdogWakeupSignal = Channel<Unit>(Channel.CONFLATED)
    private var smartWatchdogJob: Job? = null

    @Volatile
    private var suppressStopUiBroadcast = false
    private val softApplyStopEpoch = AtomicLong(0L)
    private val softApplyInFlightCount = AtomicInteger(0)
    @Volatile
    private var registeredMsgReceiverContext: Context? = null

    @Volatile
    private var isReloading = false
    @Volatile
    private var isUpstreamLost = false
    @Volatile
    private var forceImmediateHealthCheck = false
    @Volatile
    private var lastHealthyProbeElapsedMs = 0L

    private val connectionGeneration = AtomicLong()
    private val lifecycleLock = Any()
    private val failoverMutex = Mutex()
    @Volatile private var runningGuid: String? = null
    @Volatile private var isStopping = false
    @Volatile var currentLivePingMs: Long = 0L

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    private fun activeProbeAuth(): HotaruTunnelProbe.SocksAuth? {
        val username = SettingsManager.getSocksUsername() ?: return null
        val password = SettingsManager.getSocksPassword() ?: return null
        return HotaruTunnelProbe.SocksAuth(username, password)
    }

    private fun wakeWatchdogNow(triggerImmediateCheck: Boolean = false) {
        if (triggerImmediateCheck) {
            forceImmediateHealthCheck = true
        }
        watchdogWakeupSignal.trySend(Unit)
    }

    private suspend fun waitForWatchdogStep(delayMs: Long) {
        withTimeoutOrNull(delayMs) {
            watchdogWakeupSignal.receive()
        }
    }

    fun isRunning() = coreController.isRunning || HotaruSingboxManager.isRunning()

    fun updateVpnInterface(vpnInterface: ParcelFileDescriptor?) {
        currentVpnInterface = vpnInterface
    }

    fun getRunningGuid(): String? = runningGuid

    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        return try {
            doStartCoreLoop(service, vpnInterface)
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        val appContext = service.applicationContext
        if (registeredMsgReceiverContext == null) {
            ContextCompat.registerReceiver(appContext, mMsgReceive, mFilter, Utils.receiverFlags())
            registeredMsgReceiverContext = appContext
        }

        isStopping = false
        isUpstreamLost = false
        forceImmediateHealthCheck = false
        lastHealthyProbeElapsedMs = android.os.SystemClock.elapsedRealtime()
        connectionGeneration.incrementAndGet()
        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        NotificationManager.startSpeedNotification()
        HotaruCommunityCounter.onDaemonVpnConnected { SettingsManager.getSocksPort() }
        startNetworkMonitor(service)
        startSmartWatchdog(service)
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop guid=$guid type=${config.configType}")

        // Single-active-core-at-a-time: route TUIC/AnyTLS/ShadowTLS/Hysteria1 through sing-box.
        if (EConfigType.usesSingbox(config.configType)) {
            if (coreController.isRunning) {
                runCatching { coreController.stopLoop() }
            }
            if (!HotaruSingboxManager.isAvailable(service)) {
                error("sing-box binary not bundled for ${config.configType}")
            }
            currentConfig = config
            NotificationManager.showNotification(currentConfig, preserveSession = isReload)
            val socksPort = SettingsManager.getSocksPort()
            val httpPort = SettingsManager.getHttpPort()
            val started = HotaruSingboxManager.start(service, config, socksPort, httpPort)
            if (!started || !HotaruSingboxManager.isRunning()) {
                error("sing-box core failed to start for ${config.configType}")
            }
            runningGuid = guid
            HotaruSmartEngine.markProtocolActiveConnecting(config)
            if (isReload) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, "")
                NotificationManager.startSpeedNotification()
            }
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: sing-box started successfully on socks=$socksPort")
            return
        }

        HotaruSingboxManager.stop()
        if (HotaruSmartEngine.isAetherMasqueProfile(config)) {
            val activeNetKey = HotaruSmartEngine.currentPhysicalNetworkKey(service)
            val activePort = HotaruAetherManager.startIfAvailable(service, networkKey = activeNetKey)
                ?: error("Aether MASQUE binary (libaether.so) is unavailable or failed to start")
            if (config.serverPort?.toIntOrNull() != activePort) {
                HotaruAetherManager.ensureAetherProfile(
                    port = activePort,
                    subId = config.subscriptionId.ifBlank { AppConfig.HOTARU_SUB_ID },
                )
            }
        }
        if (HotaruSmartEngine.isByeDpiSosProfile(config)) {
            val activePort = HotaruByeDpiManager.startIfAvailable(service)
                ?: error("SOS ByeDPI binary (libciadpi.so) is unavailable or failed to start")
            if (config.serverPort?.toIntOrNull() != activePort) {
                HotaruByeDpiManager.ensureByeDpiSosProfile(
                    port = activePort,
                    subId = config.subscriptionId.ifBlank { AppConfig.HOTARU_SUB_ID },
                )
            }
        }
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        val tunFd = if (SettingsManager.isUsingHevTun()) {
            0
        } else {
            vpnInterface?.fd ?: 0
        }
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }

        NotificationManager.showNotification(currentConfig, preserveSession = isReload)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        coreController.startLoop(result.content, tunFd)

        if (!isRunning()) {
            error("Core failed to start")
        }
        runningGuid = guid
        HotaruSmartEngine.markProtocolActiveConnecting(config)

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }
            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }
            else -> {}
        }

        if (isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, "")
            NotificationManager.startSpeedNotification()
        }
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    fun stopCoreLoop(): Boolean {
        isStopping = true
        connectionGeneration.incrementAndGet()
        runningGuid = null
        HotaruSmartEngine.clearActiveConnectedProtocol()
        HotaruSingboxManager.stop()
        HotaruAetherManager.stop()
        HotaruByeDpiManager.stop()
        smartWatchdogJob?.cancel()
        smartWatchdogJob = null
        connectionTestScope.coroutineContext.cancelChildren()
        val service = getService() ?: return false

        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null

        val finalSessionBytes = runCatching { NotificationManager.currentSessionTrafficBytes() }.getOrDefault(0L)
        if (isRunning()) {
            synchronized(lifecycleLock) {
                try {
                    coreController.stopLoop()
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: mode=shared phase=stop operation=stopLoop", e)
                }
            }
        }
        watchdogScope.launch {
            runCatching { HotaruCommunityCounter.onDaemonVpnStopping(finalSessionBytes, 0) }
        }

        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        if (!suppressStopUiBroadcast) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        }
        NotificationManager.cancelNotification()

        if (!suppressStopUiBroadcast) {
            try {
                registeredMsgReceiverContext?.unregisterReceiver(mMsgReceive)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
            } finally {
                registeredMsgReceiverContext = null
            }
        }

        return true
    }

    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        lateinit var monitor: NetworkMonitor
        monitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks ->
                if (networkMonitor === monitor && !isStopping) {
                    HotaruSmartEngine.noteUnderlyingNetwork(networks?.joinToString(",").orEmpty())
                    serviceControl?.get()?.setUnderlyingNetworks(networks)
                }
            },
            onHandover = {
                isUpstreamLost = false
                HotaruSmartEngine.clearTransientSessionBlocks()
                val reloaded = synchronized(lifecycleLock) {
                    if (networkMonitor === monitor && isRunning() && !isStopping) {
                        HotaruSmartEngine.optimizeForClientNetwork(service)
                        serviceControl?.get()?.reconfigureVpnIfNeeded()
                        reloadCore()
                    } else {
                        false
                    }
                }
                if (reloaded) {
                    HotaruCommunityCounter.onDaemonNetworkOrWakeRecovery(
                        socksPortProvider = { SettingsManager.getSocksPort() },
                        minGapMs = 5_000L,
                    )
                    wakeWatchdogNow(triggerImmediateCheck = true)
                }
            },
            onNetworkLost = {
                isUpstreamLost = true
            },
        )
        networkMonitor = monitor
        monitor.register()
    }

    private fun startSmartWatchdog(service: Service) {
        smartWatchdogJob?.cancel()
        smartWatchdogJob = watchdogScope.launch {
            var observedGeneration = -1L
            var lastThroughputMs = 0L
            var lastObservedSessionBytes = 0L
            var youtubeVerifiedForGen = false
            var geoSyncCheckedForSession = false
            var failures = 0
            var slowSamples = 0
            var lastSwitchMs = 0L
            var slowRouteSwitches = 0
            var consecutiveNullSwitches = 0
            delay(1_200L)
            while (!isStopping) {
                if (isReloading) {
                    waitForWatchdogStep(1_000L)
                    continue
                }
                if (!isRunning()) break
                val guid = runningGuid
                if (guid == null) {
                    waitForWatchdogStep(1_000L)
                    continue
                }
                if (isUpstreamLost || !HotaruSmartEngine.hasPhysicalInternet(service)) {
                    failures = 0
                    slowSamples = 0
                    forceImmediateHealthCheck = false
                    waitForWatchdogStep(2_000L)
                    continue
                }

                val generation = connectionGeneration.get()
                val isFreshGen = observedGeneration != generation
                if (isFreshGen) {
                    observedGeneration = generation
                    lastThroughputMs = 0L
                    lastObservedSessionBytes = runCatching { NotificationManager.currentSessionTrafficBytes() }.getOrDefault(0L)
                    youtubeVerifiedForGen = false
                    failures = 0
                    slowSamples = 0
                    consecutiveNullSwitches = 0
                }
                val isWakeOrRestoreCheck = forceImmediateHealthCheck
                forceImmediateHealthCheck = false

                val port = SettingsManager.getSocksPort()
                val auth = activeProbeAuth()
                var connectivity = HotaruTunnelProbe.connectivity(port, auth)

                if (connectivity.code != 204 && isWakeOrRestoreCheck && HotaruSmartEngine.hasPhysicalInternet(service)) {
                    val reloadedForWake = synchronized(lifecycleLock) {
                        if (HotaruHealthPolicy.isCurrent(guid, generation, runningGuid, connectionGeneration.get()) &&
                            !isReloading && !isStopping && isRunning()
                        ) {
                            HotaruSmartEngine.optimizeForClientNetwork(service)
                            reloadCore()
                        } else {
                            false
                        }
                    }
                    if (reloadedForWake) {
                        delay(500L)
                        connectivity = HotaruTunnelProbe.connectivity(port, auth)
                        if (connectivity.code != 204 && HotaruSmartEngine.hasPhysicalInternet(service)) {
                            failures = HotaruHealthPolicy.FAILURES_TO_SWITCH
                        }
                    }
                }

                val now = android.os.SystemClock.elapsedRealtime()
                val activeGuid = runningGuid ?: guid
                val activeGen = connectionGeneration.get()
                val throughputDue = (lastThroughputMs == 0L ||
                    now - lastThroughputMs >= HotaruHealthPolicy.THROUGHPUT_INTERVAL_MS ||
                    (isWakeOrRestoreCheck && now - lastThroughputMs >= 15_000L)) &&
                    (connectivity.code == 204)

                // Traffic-Aware Zero-Waste Watchdog: if the active tunnel is already verified and
                // real user traffic flowed >= 64 KiB since the last 30s tick while HTTP 204 is healthy,
                // skip synthetic download probes completely (0 extra bytes consumed).
                val currentSessionBytes = runCatching { NotificationManager.currentSessionTrafficBytes() }.getOrDefault(0L)
                val deltaSessionBytes = (currentSessionBytes - lastObservedSessionBytes).coerceAtLeast(0L)
                val skipSyntheticByLiveTraffic = throughputDue &&
                    lastThroughputMs > 0L &&
                    youtubeVerifiedForGen &&
                    !isWakeOrRestoreCheck &&
                    deltaSessionBytes >= HotaruHealthPolicy.SUSTAINED_PAYLOAD_BYTES

                val payload = when {
                    !throughputDue -> null
                    skipSyntheticByLiveTraffic -> {
                        lastObservedSessionBytes = currentSessionBytes
                        lastThroughputMs = now
                        slowSamples = 0
                        if (now - lastSwitchMs > 180_000L) slowRouteSwitches = 0
                        null
                    }
                    lastThroughputMs == 0L -> {
                        lastObservedSessionBytes = currentSessionBytes
                        HotaruTunnelProbe.throughput(
                            port = port,
                            auth = auth,
                            targetBytes = HotaruTunnelProbe.WATCHDOG_ANTI_DPI_BYTES,
                            attemptTimeoutMs = 6_500L,
                            maxAttempts = 2,
                        )
                    }
                    else -> {
                        lastObservedSessionBytes = currentSessionBytes
                        // Lightweight 32 KiB single-CDN check when idle to conserve mobile data
                        HotaruTunnelProbe.throughput(
                            port = port,
                            auth = auth,
                            targetBytes = 32_768,
                            attemptTimeoutMs = 4_500L,
                            maxAttempts = 1,
                        )
                    }
                }
                ensureActive()
                if (!HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) ||
                    isReloading || isStopping || !isRunning()
                ) continue

                var youtubeFailedOnInitial = false
                if (connectivity.code == 204 && payload?.validPayload == true && !youtubeVerifiedForGen) {
                    val ytOk = HotaruTunnelProbe.youtubeReachable(port, auth)
                    ensureActive()
                    if (!HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) ||
                        isReloading || isStopping || !isRunning()
                    ) continue
                    if (ytOk) {
                        youtubeVerifiedForGen = true
                    } else {
                        youtubeFailedOnInitial = true
                        LogUtil.w("HotaruSmartWatchdog", "mode=shared guid=$activeGuid youtubeReachable=false; rotating to YouTube-capable node")
                    }
                }

                if (isUpstreamLost || !HotaruSmartEngine.hasPhysicalInternet(service)) {
                    failures = 0
                    slowSamples = 0
                    waitForWatchdogStep(2_000L)
                    continue
                }

                // A throughput probe that ran on a 204-alive tunnel but could not complete the contiguous
                // 64 KiB single-stream transfer indicates an ISP mid-stream DPI cut (30-45 KiB freeze).
                val midStreamCut = payload != null && !payload.validPayload
                val healthyNow = connectivity.code == 204 && !midStreamCut && !youtubeFailedOnInitial

                if (healthyNow) {
                    failures = 0
                    consecutiveNullSwitches = 0
                    lastHealthyProbeElapsedMs = now
                    if (isWakeOrRestoreCheck) {
                        HotaruCommunityCounter.onDaemonNetworkOrWakeRecovery(
                            socksPortProvider = { SettingsManager.getSocksPort() },
                            minGapMs = 10_000L,
                        )
                    }
                    val delayMs = connectivity.elapsedMs.takeIf { connectivity.code == 204 } ?: payload?.elapsedMs ?: 0L
                    var measuredSpeedBps = 0L
                    if (payload != null) {
                        lastThroughputMs = now
                        HotaruSmartEngine.recordThroughput(service, activeGuid, payload.bytes, payload.elapsedMs)
                        val fast = HotaruHealthPolicy.isFast(payload.bytes, payload.elapsedMs)
                        slowSamples = if (fast) 0 else slowSamples + 1
                        if (fast) slowRouteSwitches = 0
                        measuredSpeedBps = HotaruHealthPolicy.bytesPerSecond(payload.bytes, payload.elapsedMs)
                        runCatching { MmkvManager.decodeServerConfig(activeGuid) }.getOrNull()?.let { cfg ->
                            HotaruSmartEngine.recordProtocolProbe(
                                config = cfg,
                                ok = payload.validPayload,
                                speedBps = measuredSpeedBps,
                                delayMs = delayMs,
                                youtubeOk = youtubeVerifiedForGen,
                            )
                        }
                        android.util.Log.i(
                            "HotaruSmartWatchdog",
                            "mode=shared guid=$activeGuid bytes=${payload.bytes} elapsedMs=${payload.elapsedMs} " +
                                "bytesPerSecond=$measuredSpeedBps " +
                                "valid=${payload.validPayload} fast=$fast yt=$youtubeVerifiedForGen slowSamples=$slowSamples",
                        )
                    }
                    if (delayMs > 0L || payload?.validPayload == true) {
                        val effectiveDelayMs = delayMs.coerceAtLeast(1L)
                        if (delayMs > 0L) {
                            currentLivePingMs = delayMs
                            MmkvManager.encodeServerTestDelayMillis(activeGuid, delayMs)
                        }
                        MessageHelper.sendMsg2UI(
                            service,
                            AppConfig.MSG_MEASURE_DELAY_RESULT,
                            ConnectionTestResult(
                                delayMillis = effectiveDelayMs,
                                speedBps = if (payload?.validPayload == true) measuredSpeedBps else 0L,
                                youtubeOk = youtubeVerifiedForGen,
                            ),
                        )
                    }
                    if (payload?.validPayload == true && !geoSyncCheckedForSession) {
                        geoSyncCheckedForSession = true
                        watchdogScope.launch(Dispatchers.IO) {
                            runCatching { HotaruCoreAutoUpdater.syncGeoAssetsIfDue(service, port) }
                        }
                    }
                    if (payload?.validPayload == true && HotaruSmartEngine.shouldCheckSearch()) {
                        HotaruSmartEngine.reserveSearchCheck()
                        val search = HotaruTunnelProbe.search(port, auth)
                        ensureActive()
                        if (HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                            !isStopping && !isReloading
                        ) {
                            if (search.code > 0) HotaruSmartEngine.recordSearchRestriction(service, activeGuid, search.restricted)
                            LogUtil.i(
                                "HotaruSmartWatchdog",
                                "mode=shared guid=$activeGuid searchStatus=${search.code} restricted=${search.restricted}; destination restriction alone never triggers failover",
                            )
                        }
                    }
                } else {
                    if (youtubeFailedOnInitial || (lastThroughputMs == 0L && midStreamCut)) {
                        // Immediate switch on initial post-connect YouTube block or 30-50 KiB DPI cut
                        HotaruSmartEngine.recordThroughput(service, activeGuid, 0, payload?.elapsedMs ?: 1_000L)
                        failures = HotaruHealthPolicy.FAILURES_TO_SWITCH
                    } else {
                        failures++
                    }
                    LogUtil.w(
                        "HotaruSmartWatchdog",
                        "mode=shared guid=$activeGuid phase=probe independent failures=$failures midStreamCut=$midStreamCut ytFail=$youtubeFailedOnInitial",
                    )
                }

                ensureActive()
                if (now - lastSwitchMs > 180_000L && slowSamples == 0 && failures == 0) {
                    slowRouteSwitches = 0
                }
                val actionableSlowSamples = if (HotaruHealthPolicy.mayExploreSlowAlternative(slowRouteSwitches)) slowSamples else 0
                val cooldown = when {
                    (youtubeFailedOnInitial || lastThroughputMs == 0L) && failures >= HotaruHealthPolicy.FAILURES_TO_SWITCH -> 0L
                    failures >= HotaruHealthPolicy.FAILURES_TO_SWITCH -> HotaruHealthPolicy.DEAD_COOLDOWN_MS
                    else -> HotaruHealthPolicy.SWITCH_COOLDOWN_MS
                }
                var switchedSucceeded = false
                if (HotaruHealthPolicy.shouldSwitch(failures, actionableSlowSamples, now, lastSwitchMs, cooldown) &&
                    HotaruSmartEngine.hasPhysicalInternet(service)
                ) {
                    var coreLeftDead = false
                    if (failoverMutex.tryLock()) {
                        try {
                            val canProceed = synchronized(lifecycleLock) {
                                HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                                    !isReloading && !isStopping && isRunning() && HotaruSmartEngine.hasPhysicalInternet(service)
                            }
                            if (canProceed) {
                                val switched = HotaruSmartEngine.switchToNextVerifiedServer(service, activeGuid)
                                if (switched != null) {
                                    consecutiveNullSwitches = 0
                                    if (failures < HotaruHealthPolicy.FAILURES_TO_SWITCH) slowRouteSwitches++ else slowRouteSwitches = 0
                                    lastSwitchMs = android.os.SystemClock.elapsedRealtime()
                                    slowSamples = 0
                                    failures = 0
                                    val reloaded = synchronized(lifecycleLock) {
                                        if (HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                                            !isReloading && !isStopping && isRunning()
                                        ) {
                                            MmkvManager.setSelectServer(switched.guid)
                                            reloadCore(suppressFailureBroadcast = true)
                                        } else false
                                    }
                                    switchedSucceeded = reloaded
                                    android.util.Log.w(
                                        "HotaruSmartWatchdog",
                                        "mode=shared phase=failover guid=${switched.guid} reloaded=$reloaded slowSwitches=$slowRouteSwitches",
                                    )
                                    if (!reloaded && !isStopping && !isRunning()) {
                                        HotaruSmartEngine.blacklistServer(switched.guid)
                                        val backup = HotaruSmartEngine.switchToNextVerifiedServer(service, switched.guid)
                                        val backupReloaded = if (backup != null && !isStopping) {
                                            synchronized(lifecycleLock) {
                                                if (!isStopping) {
                                                    MmkvManager.setSelectServer(backup.guid)
                                                    tryForceLaunchReload(service)
                                                } else false
                                            }
                                        } else false
                                        switchedSucceeded = backupReloaded
                                        android.util.Log.w(
                                            "HotaruSmartWatchdog",
                                            "mode=shared phase=failover-recovery backup=${backup?.guid} reloaded=$backupReloaded",
                                        )
                                        coreLeftDead = !backupReloaded && !isStopping && !isRunning()
                                    }
                                } else {
                                    consecutiveNullSwitches++
                                    lastSwitchMs = android.os.SystemClock.elapsedRealtime()
                                    if (failures >= HotaruHealthPolicy.FAILURES_TO_SWITCH && consecutiveNullSwitches >= 2) {
                                        coreLeftDead = true
                                        android.util.Log.w(
                                            "HotaruSmartWatchdog",
                                            "mode=shared phase=dead-tunnel-stop guid=$activeGuid failures=$failures consecutiveNullSwitches=$consecutiveNullSwitches",
                                        )
                                    }
                                }
                            }
                        } finally {
                            failoverMutex.unlock()
                        }
                    }
                    if (switchedSucceeded) {
                        HotaruCommunityCounter.onDaemonNetworkOrWakeRecovery(
                            socksPortProvider = { SettingsManager.getSocksPort() },
                            minGapMs = 5_000L,
                        )
                    }
                    if (coreLeftDead) {
                        val stillCurrent = synchronized(lifecycleLock) {
                            HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                                !isStopping
                        }
                        if (stillCurrent) {
                            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failover recovery failed to restart core; stopping VPN cleanly to avoid dead tunnel")
                            serviceControl?.get()?.stopService() ?: stopCoreLoop()
                        } else {
                            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Ignoring stale failover stop for superseded session gen=$activeGen")
                        }
                        break
                    }
                }
                if (switchedSucceeded) {
                    waitForWatchdogStep(600L)
                } else {
                    waitForWatchdogStep(HotaruHealthPolicy.watchdogPollDelayMs(failures, consecutiveNullSwitches))
                }
            }
        }
    }

    private fun tryForceLaunchReload(service: Service): Boolean = synchronized(lifecycleLock) {
        if (isStopping) return false
        return try {
            isReloading = true
            connectionGeneration.incrementAndGet()
            runningGuid = null
            launchCore(service, currentVpnInterface, isReload = true)
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Emergency backup launch failed: ${e.message}", e)
            false
        } finally {
            isReloading = false
        }
    }

    private fun reloadCore(suppressFailureBroadcast: Boolean = false): Boolean = synchronized(lifecycleLock) {
        if (isReloading || isStopping) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        return try {
            val tunFd = currentVpnInterface
            isReloading = true
            connectionGeneration.incrementAndGet()
            runningGuid = null
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            coreController.stopLoop()
            if (isStopping) return false
            launchCore(service, tunFd, isReload = true)

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            if (!suppressFailureBroadcast) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            }
            false
        } finally {
            isReloading = false
        }
    }

    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        if (!isRunning()) return emptyList()
        val payload = coreController.queryAllOutboundTrafficStats()
        val result = ArrayList<OutboundTrafficStat>()
        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach
            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach
            val value = parts[2].toLongOrNull() ?: return@forEach
            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
        return result
    }

    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                ensureActive()
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            ensureActive()
            val initialResult = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = null,
                ipAddress = null,
            )
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, initialResult, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@withContext
                }
            }

            if (time >= 0) {
                val endpoint = SpeedtestManager.getRemoteIPInfo()
                if (endpoint != null && (endpoint.country != null || endpoint.ipAddress != null)) {
                    ensureActive()
                    val fullResult = ConnectionTestResult(
                        delayMillis = time,
                        errorMessage = errorStr,
                        country = endpoint.country,
                        ipAddress = endpoint.ipAddress,
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (isRunning()) {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, fullResult, requestId)
                        }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    private fun getService(): Service? = serviceControl?.get()?.getService()

    private class CoreCallback : CoreCallbackHandler {
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }
            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }
            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt()),
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    private class ReceiveMessageHandler : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    val svc = serviceControl.getService()
                    if (suppressStopUiBroadcast || isRunning()) {
                        MessageHelper.sendMsg2UI(svc, AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(svc, AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {}

                AppConfig.MSG_STATE_START -> {}

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    softApplyStopEpoch.incrementAndGet()
                    val wasSuppressed = suppressStopUiBroadcast
                    suppressStopUiBroadcast = false
                    serviceControl.stopService()
                    if (wasSuppressed) {
                        val svc = serviceControl.getService()
                        MessageHelper.sendMsg2UI(svc, AppConfig.MSG_STATE_STOP_SUCCESS, "")
                        try {
                            registeredMsgReceiverContext?.unregisterReceiver(mMsgReceive)
                        } catch (_: Exception) {
                        } finally {
                            registeredMsgReceiverContext = null
                        }
                    }
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_STATE_SOFT_APPLY_PER_APP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Soft-apply Split Tunneling rules")
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    val epoch = softApplyStopEpoch.get()
                    softApplyInFlightCount.incrementAndGet()
                    suppressStopUiBroadcast = true
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            if (softApplyStopEpoch.get() == epoch) {
                                serviceControl.stopService()
                                delay(500L)
                            }
                            if (softApplyStopEpoch.get() == epoch) {
                                LauncherManager.startService(serviceControl.getService())
                            } else {
                                LogUtil.i(AppConfig.TAG, "StartCore-Manager: Soft-apply restart cancelled by user stop")
                            }
                        } finally {
                            if (softApplyInFlightCount.decrementAndGet() <= 0) {
                                softApplyInFlightCount.set(0)
                                suppressStopUiBroadcast = false
                            }
                            if (softApplyStopEpoch.get() != epoch && registeredMsgReceiverContext != null) {
                                try {
                                    registeredMsgReceiverContext?.unregisterReceiver(mMsgReceive)
                                } catch (_: Exception) {
                                } finally {
                                    registeredMsgReceiverContext = null
                                }
                            }
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }

                AppConfig.MSG_STATE_RELOAD_CONFIG -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    val svc = serviceControl.getService()
                    watchdogScope.launch {
                        SettingsManager.initApp(svc)
                        synchronized(lifecycleLock) {
                            if (!isReloading && !isStopping && isRunning()) {
                                reloadCore()
                            }
                        }
                    }
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen awake (${intent.action})")
                    NotificationManager.startSpeedNotification()
                    if (isRunning() && !isStopping && !isUpstreamLost) {
                        val elapsedSinceHealthy = android.os.SystemClock.elapsedRealtime() - lastHealthyProbeElapsedMs
                        if (elapsedSinceHealthy >= 45_000L) {
                            wakeWatchdogNow(triggerImmediateCheck = true)
                        }
                    }
                }
            }
        }
    }
}
