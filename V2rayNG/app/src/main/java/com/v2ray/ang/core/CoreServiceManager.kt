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
import android.util.Log
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.HotaruCommunityCounter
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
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
    private var handoverRecoveryJob: Job? = null
    private var postConnectGateJob: Job? = null

    @Volatile
    private var isHandoverRecovery = false
    @Volatile
    private var isPostConnectVerified = false
    @Volatile
    private var fastFailoverPending = false

    @Volatile
    private var isReloading = false
    @Volatile
    private var isUpstreamLost = false
    @Volatile
    private var forceImmediateHealthCheck = false
    @Volatile
    private var lastHealthyProbeElapsedMs = 0L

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

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    fun getRunningGuid(): String? = runningGuid

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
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

        try {
            doStartCoreLoop(service, vpnInterface)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())

        isStopping = false
        isUpstreamLost = false
        forceImmediateHealthCheck = false
        handoverRecoveryJob?.cancel()
        handoverRecoveryJob = null
        postConnectGateJob?.cancel()
        postConnectGateJob = null
        isHandoverRecovery = false
        isPostConnectVerified = false
        fastFailoverPending = true
        lastHealthyProbeElapsedMs = android.os.SystemClock.elapsedRealtime()
        connectionGeneration.incrementAndGet()
        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)
        startPostConnectVerificationGate(service)
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop guid=$guid")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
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
        fastFailoverPending = true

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

        if (isReload && isPostConnectVerified) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, "")
            NotificationManager.startSpeedNotification()
        }
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started (isReload=$isReload verified=$isPostConnectVerified)")
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        isStopping = true
        val stopGeneration = connectionGeneration.incrementAndGet()
        runningGuid = null
        smartWatchdogJob?.cancel()
        smartWatchdogJob = null
        handoverRecoveryJob?.cancel()
        handoverRecoveryJob = null
        postConnectGateJob?.cancel()
        postConnectGateJob = null
        isHandoverRecovery = false
        isPostConnectVerified = false
        fastFailoverPending = false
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

        // Close existing browser dialer
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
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
                    startHandoverRecovery(service)
                }
            },
            onNetworkLost = {
                isUpstreamLost = true
            },
        )
        networkMonitor = monitor
        monitor.register()
    }

    /**
     * 100% Post-Connect Live Verification Gate:
     * Verifies through the LIVE running tunnel (HTTPS 204 reachability + sustained throughput >= 64 KB/s)
     * BEFORE finalizing and broadcasting MSG_STATE_START_SUCCESS ("Connected").
     * Automatically fails over to the next verified node if the live tunnel fails or is slow.
     */
    private fun startPostConnectVerificationGate(service: Service) {
        postConnectGateJob?.cancel()
        postConnectGateJob = watchdogScope.launch {
            try {
                for (attempt in 1..HotaruHealthPolicy.POST_CONNECT_MAX_ATTEMPTS) {
                    delay(250L)
                    if (isStopping || !isRunning()) return@launch
                    val activeGuid = runningGuid
                    val activeGen = connectionGeneration.get()
                    val port = SettingsManager.getSocksPort()

                    if (!HotaruSmartEngine.hasPhysicalInternet(service)) {
                        LogUtil.w(AppConfig.TAG, "PostConnectGate: no physical internet; aborting connect")
                        break
                    }

                    var conn = HotaruTunnelProbe.connectivity(port)
                    if (conn.code != 204 && !isStopping && isRunning()) {
                        delay(300L)
                        conn = HotaruTunnelProbe.connectivity(port)
                    }
                    ensureActive()
                    if (isStopping || !isRunning()) return@launch
                    if (!HotaruHealthPolicy.isCurrent(activeGuid ?: "", activeGen, runningGuid, connectionGeneration.get())) {
                        continue
                    }

                    var tp = HotaruTunnelProbe.Response()
                    if (conn.code == 204) {
                        val tpStart = android.os.SystemClock.elapsedRealtime()
                        tp = HotaruTunnelProbe.throughput(port)
                        val tpWallMs = android.os.SystemClock.elapsedRealtime() - tpStart
                        if (!HotaruHealthPolicy.isLiveVerificationPassed(conn.code, tp.validPayload, tp.bytes, tp.elapsedMs) &&
                            tpWallMs < 6_000L &&
                            !isStopping && isRunning()
                        ) {
                            delay(300L)
                            tp = HotaruTunnelProbe.throughput(port)
                        }
                    }
                    ensureActive()
                    if (isStopping || !isRunning()) return@launch

                    val passed = HotaruHealthPolicy.isLiveVerificationPassed(
                        connectivityCode = conn.code,
                        validPayload = tp.validPayload,
                        bytes = tp.bytes,
                        elapsedMs = tp.elapsedMs,
                    )
                    val bps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs)
                    val gateMsg =
                        "PostConnectGate attempt=$attempt/${HotaruHealthPolicy.POST_CONNECT_MAX_ATTEMPTS} " +
                            "guid=$activeGuid conn=${conn.code} bytes=${tp.bytes} elapsedMs=${tp.elapsedMs} " +
                            "bps=$bps valid=${tp.validPayload} passed=$passed"
                    android.util.Log.i("HotaruPostConnectGate", gateMsg)
                    LogUtil.i(AppConfig.TAG, gateMsg)

                    if (passed) {
                        isPostConnectVerified = true
                        fastFailoverPending = false
                        lastHealthyProbeElapsedMs = android.os.SystemClock.elapsedRealtime()
                        val delayMs = conn.elapsedMs.takeIf { it > 0L } ?: tp.elapsedMs
                        currentLivePingMs = delayMs
                        if (!activeGuid.isNullOrBlank()) {
                            HotaruSmartEngine.recordThroughput(service, activeGuid, tp.bytes, tp.elapsedMs)
                            MmkvManager.encodeServerTestDelayMillis(activeGuid, delayMs)
                        }
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
                        MessageHelper.sendMsg2UI(
                            service,
                            AppConfig.MSG_MEASURE_DELAY_RESULT,
                            ConnectionTestResult(delayMillis = delayMs),
                        )
                        NotificationManager.startSpeedNotification()
                        HotaruCommunityCounter.onDaemonVpnConnected { SettingsManager.getSocksPort() }
                        startNetworkMonitor(service)
                        startSmartWatchdog(service)
                        return@launch
                    }

                    if (!activeGuid.isNullOrBlank()) {
                        HotaruSmartEngine.recordThroughput(service, activeGuid, 0, tp.elapsedMs)
                        HotaruSmartEngine.blacklistServer(activeGuid)
                    }

                    if (attempt >= HotaruHealthPolicy.POST_CONNECT_MAX_ATTEMPTS) break

                    var switchedOk = false
                    failoverMutex.withLock {
                        if (isStopping || !isRunning()) return@withLock
                        val failed = runningGuid
                        val next = HotaruSmartEngine.popHotBackupForInstantSwitch(service, failed)
                            ?: HotaruSmartEngine.switchToNextVerifiedServer(service, failed)
                            ?: HotaruSmartEngine.selectBestServer(service, forceRescan = false)
                        if (next != null && next.guid != failed) {
                            switchedOk = synchronized(lifecycleLock) {
                                if (!isStopping && isRunning()) {
                                    MmkvManager.setSelectServer(next.guid)
                                    reloadCore(suppressFailureBroadcast = true)
                                } else {
                                    false
                                }
                            }
                            val failoverMsg = "PostConnectGate failover: failed=$failed -> next=${next.guid} reloaded=$switchedOk"
                            android.util.Log.w("HotaruPostConnectGate", failoverMsg)
                            LogUtil.w(AppConfig.TAG, failoverMsg)
                        }
                    }
                    if (!switchedOk) {
                        LogUtil.w(AppConfig.TAG, "PostConnectGate: no alternative verified node available")
                        break
                    }
                }

                if (!isStopping) {
                    LogUtil.e(AppConfig.TAG, "PostConnectGate: live verification failed after all attempts; stopping tunnel")
                    MessageHelper.sendMsg2UI(
                        service,
                        AppConfig.MSG_STATE_START_FAILURE,
                        "Live tunnel verification failed — no fast reachable route"
                    )
                    val ctrl = serviceControl?.get()
                    if (ctrl != null) {
                        ctrl.stopService()
                    } else {
                        stopCoreLoop()
                        service.stopSelf()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "PostConnectGate error: ${e.message}", e)
                if (!isStopping) {
                    MessageHelper.sendMsg2UI(
                        service,
                        AppConfig.MSG_STATE_START_FAILURE,
                        e.message ?: "Live tunnel verification failed"
                    )
                    val ctrl = serviceControl?.get()
                    if (ctrl != null) {
                        ctrl.stopService()
                    } else {
                        stopCoreLoop()
                        service.stopSelf()
                    }
                }
            }
        }
    }

    private suspend fun verifyTunnelHealthAfterSwitch(
        port: Int,
        activeGuid: String?,
        service: Service,
    ): Boolean {
        var probe = HotaruTunnelProbe.connectivity(port)
        if (probe.code != 204) {
            delay(400L)
            probe = HotaruTunnelProbe.connectivity(port)
        }
        if (probe.code != 204) return false

        var tp = HotaruTunnelProbe.throughput(port)
        if (HotaruHealthPolicy.isPostConnectStalled(tp.validPayload, tp.bytes)) {
            delay(350L)
            tp = HotaruTunnelProbe.throughput(port)
        }
        if (HotaruHealthPolicy.isPostConnectStalled(tp.validPayload, tp.bytes)) {
            if (!activeGuid.isNullOrBlank()) {
                HotaruSmartEngine.recordThroughput(service, activeGuid, 0, tp.elapsedMs)
            }
            return false
        }
        if (!activeGuid.isNullOrBlank()) {
            HotaruSmartEngine.recordThroughput(service, activeGuid, tp.bytes, tp.elapsedMs)
        }
        return true
    }

    /**
     * After an upstream handover/restore, verify the live tunnel immediately.
     * If the previous node did not survive the network change, switch to the
     * next verified node on the new network at once; only fall back to a full
     * Smart scan when there is no verified alternative.
     */
    private fun startHandoverRecovery(service: Service) {
        handoverRecoveryJob?.cancel()
        handoverRecoveryJob = watchdogScope.launch {
            isHandoverRecovery = true
            try {
                delay(350L)
                if (isStopping || !isRunning()) return@launch
                val port = SettingsManager.getSocksPort()
                if (verifyTunnelHealthAfterSwitch(port, runningGuid, service)) {
                    LogUtil.i(AppConfig.TAG, "Handover recovery: current tunnel passed 204 + throughput check")
                    return@launch
                }

                LogUtil.w(AppConfig.TAG, "Handover recovery: current tunnel failed probe/throughput; selecting next node")
                failoverMutex.withLock {
                    if (isStopping || !isRunning()) return@withLock
                    val failed = runningGuid
                    val switched = HotaruSmartEngine.switchToNextVerifiedServer(service, failed)
                    if (switched != null) {
                        val reloaded = synchronized(lifecycleLock) {
                            if (!isStopping && isRunning() && runningGuid == failed) {
                                MmkvManager.setSelectServer(switched.guid)
                                reloadCore(suppressFailureBroadcast = true)
                            } else false
                        }
                        if (reloaded) {
                            wakeWatchdogNow(triggerImmediateCheck = false)
                            delay(450L)
                            if (!verifyTunnelHealthAfterSwitch(port, switched.guid, service)) {
                                HotaruSmartEngine.blacklistServer(switched.guid)
                                val next = HotaruSmartEngine.switchToNextVerifiedServer(service, switched.guid)
                                if (next != null) {
                                    synchronized(lifecycleLock) {
                                        if (!isStopping && isRunning()) {
                                            MmkvManager.setSelectServer(next.guid)
                                            reloadCore(suppressFailureBroadcast = true)
                                        } else false
                                    }
                                } else {
                                    val picked = HotaruSmartEngine.selectBestServer(service, forceRescan = true)
                                    if (picked != null) {
                                        synchronized(lifecycleLock) {
                                            if (!isStopping && isRunning()) {
                                                MmkvManager.setSelectServer(picked.guid)
                                                reloadCore(suppressFailureBroadcast = true)
                                            } else false
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val picked = HotaruSmartEngine.selectBestServer(service, forceRescan = true)
                        if (picked != null) {
                            synchronized(lifecycleLock) {
                                if (!isStopping && isRunning()) {
                                    MmkvManager.setSelectServer(picked.guid)
                                    reloadCore(suppressFailureBroadcast = true)
                                } else false
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Handover recovery failed: ${e.message}", e)
            } finally {
                isHandoverRecovery = false
                wakeWatchdogNow(triggerImmediateCheck = true)
            }
        }
    }

    private fun startSmartWatchdog(service: Service) {
        smartWatchdogJob?.cancel()
        smartWatchdogJob = watchdogScope.launch {
            var observedGeneration = -1L
            var lastThroughputMs = 0L
            var lastPrewarmMs = 0L
            var genStartedMs = android.os.SystemClock.elapsedRealtime()
            var failures = 0
            var slowSamples = 0
            var lastSwitchMs = 0L
            var slowRouteSwitches = 0
            var consecutiveNullSwitches = 0
            delay(1000L)
            while (!isStopping) {
                if (isReloading) {
                    waitForWatchdogStep(1000L)
                    continue
                }
                if (isHandoverRecovery) {
                    waitForWatchdogStep(500L)
                    continue
                }
                if (!isRunning()) break
                val guid = runningGuid
                if (guid == null) {
                    waitForWatchdogStep(1000L)
                    continue
                }
                if (isUpstreamLost || !HotaruSmartEngine.hasPhysicalInternet(service)) {
                    // Device has no upstream connection: never penalize servers or churn failover while offline.
                    failures = 0
                    slowSamples = 0
                    forceImmediateHealthCheck = false
                    waitForWatchdogStep(2000L)
                    continue
                }
                val generation = connectionGeneration.get()
                if (observedGeneration != generation) {
                    observedGeneration = generation
                    lastThroughputMs = 0L
                    lastPrewarmMs = 0L
                    genStartedMs = android.os.SystemClock.elapsedRealtime()
                    failures = 0
                    slowSamples = 0
                    consecutiveNullSwitches = 0
                }
                val isWakeOrRestoreCheck = forceImmediateHealthCheck
                forceImmediateHealthCheck = false

                val port = SettingsManager.getSocksPort()
                var connectivity = HotaruTunnelProbe.connectivity(port)
                val fastFailoverAttempt = fastFailoverPending
                val isInitialPostConnectCheck = fastFailoverAttempt
                if (fastFailoverAttempt) {
                    if (connectivity.code == 204) {
                        fastFailoverPending = false
                    } else {
                        // A freshly launched/reloaded core gets one short second chance,
                        // then fails over immediately instead of waiting for 3 slow cycles.
                        delay(350L)
                        connectivity = HotaruTunnelProbe.connectivity(port)
                        if (connectivity.code == 204) {
                            fastFailoverPending = false
                        } else {
                            failures = 3
                            fastFailoverPending = false
                            LogUtil.w(AppConfig.TAG, "StartCore-Manager: fresh tunnel failed 2 probes; forcing immediate failover")
                        }
                    }
                }
                if (connectivity.code != 204 && isWakeOrRestoreCheck && !fastFailoverAttempt && HotaruSmartEngine.hasPhysicalInternet(service)) {
                    // CGNAT or deep Doze often drops long-idle TCP/QUIC sockets silently; flush core once before blaming the node.
                    val reloadedForWake = synchronized(lifecycleLock) {
                        if (HotaruHealthPolicy.isCurrent(guid, generation, runningGuid, connectionGeneration.get()) &&
                            !isReloading && !isStopping && isRunning()) {
                            HotaruSmartEngine.optimizeForClientNetwork(service)
                            reloadCore()
                        } else {
                            false
                        }
                    }
                    if (reloadedForWake) {
                        delay(400L)
                        connectivity = HotaruTunnelProbe.connectivity(port)
                        if (connectivity.code != 204 && HotaruSmartEngine.hasPhysicalInternet(service)) {
                            // Node is genuinely unreachable after fresh socket flush -> fail over immediately instead of waiting 3 slow cycles.
                            failures = 3
                        }
                    }
                }

                val now = android.os.SystemClock.elapsedRealtime()
                val activeGuid = runningGuid ?: guid
                val activeGen = connectionGeneration.get()
                val throughputDue = (lastThroughputMs == 0L || now - lastThroughputMs >= HotaruHealthPolicy.THROUGHPUT_INTERVAL_MS ||
                    (isWakeOrRestoreCheck && now - lastThroughputMs >= 15_000L)) && (connectivity.code == 204)
                var payload = if (throughputDue) HotaruTunnelProbe.throughput(port) else null
                ensureActive()
                if (!HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) ||
                    isReloading || isStopping || !isRunning()) continue

                if (isInitialPostConnectCheck && connectivity.code == 204 && payload != null &&
                    HotaruHealthPolicy.isPostConnectStalled(payload.validPayload, payload.bytes) &&
                    HotaruSmartEngine.hasPhysicalInternet(service)
                ) {
                    delay(350L)
                    payload = HotaruTunnelProbe.throughput(port)
                    ensureActive()
                    if (!HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) ||
                        isReloading || isStopping || !isRunning()) continue
                }

                if (isUpstreamLost || !HotaruSmartEngine.hasPhysicalInternet(service)) {
                    failures = 0
                    slowSamples = 0
                    waitForWatchdogStep(2000L)
                    continue
                }

                val postConnectStalled = isInitialPostConnectCheck && connectivity.code == 204 &&
                    payload != null && HotaruHealthPolicy.isPostConnectStalled(payload.validPayload, payload.bytes)
                val reachable = !postConnectStalled && (connectivity.code == 204 || payload?.validPayload == true)
                if (reachable) {
                    failures = 0
                    consecutiveNullSwitches = 0
                    lastHealthyProbeElapsedMs = now
                    if (isWakeOrRestoreCheck) {
                        HotaruCommunityCounter.onDaemonNetworkOrWakeRecovery(
                            socksPortProvider = { SettingsManager.getSocksPort() },
                            minGapMs = 10_000L,
                        )
                    }
                    val delayMs = connectivity.elapsedMs.takeIf { connectivity.code == 204 } ?: payload!!.elapsedMs
                    currentLivePingMs = delayMs
                    MmkvManager.encodeServerTestDelayMillis(activeGuid, delayMs)
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, ConnectionTestResult(delayMillis = delayMs))
                    if (payload != null) {
                        lastThroughputMs = now
                        HotaruSmartEngine.recordThroughput(
                            service, activeGuid, if (payload.validPayload) payload.bytes else 0, payload.elapsedMs,
                        )
                        val fast = payload.validPayload && HotaruHealthPolicy.isFast(payload.bytes, payload.elapsedMs)
                        slowSamples = if (fast) 0 else slowSamples + 1
                        if (fast) slowRouteSwitches = 0
                        android.util.Log.i("HotaruSmartWatchdog", "mode=shared guid=$activeGuid bytes=${payload.bytes} elapsedMs=${payload.elapsedMs} bytesPerSecond=${HotaruHealthPolicy.bytesPerSecond(payload.bytes, payload.elapsedMs)} valid=${payload.validPayload} fast=$fast slowSamples=$slowSamples")
                    }
                    if (payload?.validPayload == true && HotaruSmartEngine.shouldCheckSearch()) {
                        HotaruSmartEngine.reserveSearchCheck()
                        val search = HotaruTunnelProbe.search(port)
                        ensureActive()
                        if (HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) && !isStopping && !isReloading) {
                            if (search.code > 0) HotaruSmartEngine.recordSearchRestriction(service, activeGuid, search.restricted)
                            LogUtil.i("HotaruSmartWatchdog", "mode=shared guid=$activeGuid searchStatus=${search.code} restricted=${search.restricted}; destination restriction alone never triggers failover")
                        }
                    }
                    val prewarmDelay = if (HotaruSmartEngine.peekHotBackupCount() < 2) 1_500L else 10_000L
                    val prewarmDue = (now - genStartedMs >= prewarmDelay) &&
                        (lastPrewarmMs == 0L || now - lastPrewarmMs >= 75_000L)
                    if (prewarmDue && !isReloading && !isStopping && isRunning() && HotaruSmartEngine.hasPhysicalInternet(service)) {
                        lastPrewarmMs = now
                        watchdogScope.launch(Dispatchers.IO) {
                            runCatching {
                                HotaruSmartEngine.prewarmHotBackupQueue(service, activeGuid)
                            }
                        }
                    }
                } else {
                    val stalledPayload = payload
                    if (postConnectStalled) {
                        lastThroughputMs = now
                        HotaruSmartEngine.recordThroughput(service, activeGuid, 0, stalledPayload.elapsedMs)
                        failures = 3
                        LogUtil.w("HotaruSmartWatchdog", "mode=shared guid=$activeGuid phase=post-connect-throughput bytes=${stalledPayload.bytes} valid=${stalledPayload.validPayload}; forcing immediate failover")
                    } else {
                        failures++
                        LogUtil.w("HotaruSmartWatchdog", "mode=shared guid=$activeGuid phase=probe independent failures=$failures")
                    }
                }
                ensureActive()
                // A healthy route stays connected. Failover when consecutive independent failures occur (failures >= 3)
                // or if live throughput persistently degrades/stalls (slowSamples >= 3).
                if (now - lastSwitchMs > 180_000L && slowSamples == 0 && failures == 0) {
                    slowRouteSwitches = 0
                }
                val actionableSlowSamples = if (HotaruHealthPolicy.mayExploreSlowAlternative(slowRouteSwitches)) slowSamples else 0
                val cooldown = if (failures >= 3) HotaruHealthPolicy.DEAD_COOLDOWN_MS else HotaruHealthPolicy.SWITCH_COOLDOWN_MS
                if (HotaruHealthPolicy.shouldSwitch(failures, actionableSlowSamples, now, lastSwitchMs, cooldown) &&
                    HotaruSmartEngine.hasPhysicalInternet(service)) {
                    var coreLeftDead = false
                    var switchedSucceeded = false
                    var needsFreshRescan = false
                    if (failoverMutex.tryLock()) {
                        try {
                            val canProceed = synchronized(lifecycleLock) {
                                HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                                    !isReloading && !isStopping && isRunning() && HotaruSmartEngine.hasPhysicalInternet(service)
                            }
                            if (canProceed) {
                                // Run candidate probing OUTSIDE lifecycleLock so user Disconnect/Handover never blocks.
                                val switched = HotaruSmartEngine.popHotBackupForInstantSwitch(service, activeGuid)
                                    ?: HotaruSmartEngine.switchToNextVerifiedServer(service, activeGuid)
                                if (switched != null) {
                                    consecutiveNullSwitches = 0
                                    if (failures < 3) slowRouteSwitches++ else slowRouteSwitches = 0
                                    lastSwitchMs = android.os.SystemClock.elapsedRealtime()
                                    slowSamples = 0
                                    failures = 0
                                    val reloaded = synchronized(lifecycleLock) {
                                        if (HotaruHealthPolicy.isCurrent(activeGuid, activeGen, runningGuid, connectionGeneration.get()) &&
                                            !isReloading && !isStopping && isRunning()) {
                                            MmkvManager.setSelectServer(switched.guid)
                                            reloadCore(suppressFailureBroadcast = true)
                                        } else false
                                    }
                                    switchedSucceeded = reloaded
                                    android.util.Log.w("HotaruSmartWatchdog", "mode=shared phase=failover guid=${switched.guid} reloaded=$reloaded slowSwitches=$slowRouteSwitches")
                                    if (reloaded) {
                                        lastPrewarmMs = lastSwitchMs
                                        watchdogScope.launch(Dispatchers.IO) {
                                            runCatching {
                                                HotaruSmartEngine.prewarmHotBackupQueue(service, switched.guid)
                                            }
                                        }
                                    }
                                    if (!reloaded && !isStopping && !isRunning()) {
                                        // Never trap the device behind an open TUN interface with a dead core; try one immediate backup before clean stop.
                                        HotaruSmartEngine.blacklistServer(switched.guid)
                                        val backup = HotaruSmartEngine.switchToNextVerifiedServer(service, switched.guid)
                                        val backupReloaded = if (backup != null && !isStopping) {
                                            synchronized(lifecycleLock) {
                                                if (!isStopping) {
                                                    MmkvManager.setSelectServer(backup.guid)
                                                    tryForceLaunchReload(service)
                                                } else false
                                            }
                                        } else {
                                            false
                                        }
                                        switchedSucceeded = backupReloaded
                                        android.util.Log.w("HotaruSmartWatchdog", "mode=shared phase=failover-recovery backup=${backup?.guid} reloaded=$backupReloaded")
                                        coreLeftDead = !backupReloaded && !isStopping && !isRunning()
                                    }
                                } else {
                                    consecutiveNullSwitches++
                                    if (failures >= 3 && isInitialPostConnectCheck) {
                                        coreLeftDead = true
                                    } else if (failures >= 3 || consecutiveNullSwitches >= 2) {
                                        needsFreshRescan = true
                                    }
                                }
                            }
                            if (needsFreshRescan && !isStopping && isRunning() && HotaruSmartEngine.hasPhysicalInternet(service)) {
                                val freshPick = HotaruSmartEngine.selectBestServer(service, forceRescan = false)
                                val recovered = if (freshPick != null && !isStopping) {
                                    synchronized(lifecycleLock) {
                                        if (!isStopping && isRunning()) {
                                            MmkvManager.setSelectServer(freshPick.guid)
                                            reloadCore(suppressFailureBroadcast = true)
                                        } else false
                                    }
                                } else false
                                if (recovered) {
                                    consecutiveNullSwitches = 0
                                    slowRouteSwitches = 0
                                    lastSwitchMs = android.os.SystemClock.elapsedRealtime()
                                    slowSamples = 0
                                    failures = 0
                                    switchedSucceeded = true
                                } else if (consecutiveNullSwitches >= 2) {
                                    coreLeftDead = true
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
                        LogUtil.e(AppConfig.TAG, "StartCore-Manager: No verified working route remained; stopping VPN cleanly to avoid dead CONNECTED state")
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "No reachable route on this network")
                        serviceControl?.get()?.stopService() ?: stopCoreLoop()
                        break
                    }
                }
                waitForWatchdogStep(HotaruHealthPolicy.watchdogPollDelayMs(failures, consecutiveNullSwitches))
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

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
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

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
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
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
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

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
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
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning() && isPostConnectVerified) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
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

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }

                AppConfig.MSG_STATE_SWITCH_ROUTE -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    val svc = serviceControl.getService()
                    watchdogScope.launch {
                        failoverMutex.withLock {
                            val active = synchronized(lifecycleLock) {
                                if (!isReloading && !isStopping && isRunning()) runningGuid else null
                            } ?: return@withLock
                            val hotSwitched = HotaruSmartEngine.popHotBackupForInstantSwitch(svc, active)
                            var usedHotBackup = hotSwitched != null
                            var switched = hotSwitched ?: HotaruSmartEngine.switchToNextVerifiedServer(svc, active) ?: return@withLock
                            var reloaded = synchronized(lifecycleLock) {
                                if (runningGuid == active && !isReloading && !isStopping && isRunning()) {
                                    MmkvManager.setSelectServer(switched.guid)
                                    reloadCore(suppressFailureBroadcast = true)
                                } else false
                            }
                            if (!reloaded) {
                                HotaruSmartEngine.blacklistServer(switched.guid)
                                val rescue = HotaruSmartEngine.selectBestServer(svc, forceRescan = false) ?: return@withLock
                                switched = rescue
                                usedHotBackup = false
                                reloaded = synchronized(lifecycleLock) {
                                    if (!isReloading && !isStopping) {
                                        MmkvManager.setSelectServer(rescue.guid)
                                        if (isRunning()) reloadCore(suppressFailureBroadcast = true) else tryForceLaunchReload(svc)
                                    } else false
                                }
                                if (!reloaded) return@withLock
                            }

                            delay(if (usedHotBackup) 180L else 450L)
                            val port = SettingsManager.getSocksPort()
                            var healthyAfterSwitch = if (usedHotBackup) {
                                HotaruTunnelProbe.connectivity(port).code == 204
                            } else {
                                verifyTunnelHealthAfterSwitch(port, switched.guid, svc)
                            }
                            if (!isStopping && isRunning() && !healthyAfterSwitch) {
                                HotaruSmartEngine.blacklistServer(switched.guid)
                                val backup = HotaruSmartEngine.popHotBackupForInstantSwitch(svc, switched.guid)
                                    ?: HotaruSmartEngine.switchToNextVerifiedServer(svc, switched.guid)
                                    ?: HotaruSmartEngine.selectBestServer(svc, forceRescan = false)
                                if (backup != null) {
                                    switched = backup
                                    reloaded = synchronized(lifecycleLock) {
                                        if (!isReloading && !isStopping && isRunning()) {
                                            MmkvManager.setSelectServer(backup.guid)
                                            reloadCore(suppressFailureBroadcast = true)
                                        } else false
                                    }
                                    if (reloaded) {
                                        delay(350L)
                                        healthyAfterSwitch = HotaruTunnelProbe.connectivity(port).code == 204
                                    }
                                } else {
                                    reloaded = false
                                }
                            }

                            if (reloaded && healthyAfterSwitch && !isStopping && isRunning()) {
                                val ms = switched.delayMs
                                currentLivePingMs = ms
                                MessageHelper.sendMsg2UI(
                                    svc,
                                    AppConfig.MSG_MEASURE_DELAY_RESULT,
                                    ConnectionTestResult(delayMillis = ms),
                                )
                                wakeWatchdogNow(triggerImmediateCheck = false)
                                watchdogScope.launch(Dispatchers.IO) {
                                    runCatching {
                                        HotaruSmartEngine.prewarmHotBackupQueue(svc, switched.guid)
                                    }
                                }
                            } else if (!reloaded && !isStopping && !isRunning()) {
                                MessageHelper.sendMsg2UI(svc, AppConfig.MSG_STATE_START_FAILURE, "No reachable route available")
                                serviceControl.stopService()
                            }
                        }
                    }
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
