package com.v2ray.ang.handler

import android.content.Context
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Built-in Serverless Cloudflare Aether (`libaether.so` v2.5.0) MASQUE H3 + GFW Opener supervisor.
 * Runs in userspace on loopback (`127.0.0.1:<port>`) with zero root permissions, persists its
 * MASQUE identity and fastest gateway inside `filesDir/hotaru_aether`, and uses STUN/QUIC-v2
 * openers + GFW obfuscation to bypass strict Iranian ISP 64 KB TCP DPI cuts.
 */
object HotaruAetherManager {
    private const val TAG = "HotaruAether"
    const val MMKV_AETHER_GUID = "hotaru_aether_masque_profile_guid"
    const val DEFAULT_AETHER_PORT = 10891
    const val AETHER_REMARKS = "HotaruNet #000 | ☁️ Aether MASQUE | GFW Opener"

    private val lock = Any()
    @Volatile
    private var process: Process? = null
    @Volatile
    private var activePort: Int = DEFAULT_AETHER_PORT
    @Volatile
    private var tunnelReady: Boolean = false
    @Volatile
    private var startedNetworkKey: String = ""
    @Volatile
    private var activeHttp2: Boolean = false
    private const val MMKV_AETHER_H2_PREFIX = "hotaru_aether_h2_net_"

    // Cloudflare WARP API anycast pool; probed dynamically so brand-new phones bypass
    // DNS poisoning of api.devices.cloudflare.com without relying on a single hardcoded IP.
    private val WARP_API_CANDIDATE_IPS = listOf(
        "162.159.135.42",
        "162.159.136.42",
        "162.159.137.42",
        "162.159.138.42",
        "188.114.97.3",
        "188.114.98.3",
    )

    private fun pickReachableWarpApiAddr(): String? {
        for (ip in WARP_API_CANDIDATE_IPS) {
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip, 443), 700)
                }
                true
            }.getOrDefault(false)
            if (ok) return "$ip:443"
        }
        return null
    }

    // Live-verified bootstrap Cloudflare MASQUE (warp_enabled=true) identity used ONLY as a
    // fallback if a brand-new phone on a strictly censored ISP gets SNI-RST (os error 103)
    // trying to reach api.devices.cloudflare.com during first-time registration.
    private val BOOTSTRAP_MASQUE_TOML: String = System.getenv("HOTARU_BOOTSTRAP_MASQUE_TOML").orEmpty()

    @Volatile
    private var registrationFailed: Boolean = false
    @Volatile
    private var noGatewayCount: Int = 0

    private fun buildArgs(wantH2: Boolean, apiAddr: String?): List<String> = buildList {
        add("--masque")
        add(if (wantH2) "--h2" else "--h3")
        add("--fragment")
        if (!apiAddr.isNullOrBlank()) {
            add("--api-address")
            add(apiAddr)
        }
        add("--turbo")
        add("--noize")
        add("gfw")
        add("-4")
        add("--quick-reconnect")
    }

    fun isHttp2Active(): Boolean = activeHttp2

    private fun safeNetBucket(networkKey: String): String {
        val clean = networkKey.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_')
        return when {
            clean.isEmpty() -> "default"
            clean.startsWith("cell") || clean.contains("mobile") -> "cellular_${clean.take(24)}"
            clean.startsWith("wifi") -> "wifi_${clean.take(24)}"
            else -> clean.take(32)
        }
    }

    fun isHttp2PreferredForNetwork(networkKey: String): Boolean {
        if (networkKey.isBlank()) return false
        return runCatching {
            MmkvManager.decodeSettingsBool(MMKV_AETHER_H2_PREFIX + safeNetBucket(networkKey), false)
        }.getOrDefault(false)
    }

    fun markHttp2PreferredForNetwork(networkKey: String, preferH2: Boolean) {
        if (networkKey.isNotBlank()) {
            runCatching {
                MmkvManager.encodeSettings(MMKV_AETHER_H2_PREFIX + safeNetBucket(networkKey), preferH2)
            }
        }
    }

    fun findBinary(context: Context): File? {
        val libDir = context.applicationInfo?.nativeLibraryDir ?: return null
        val candidate = File(libDir, "libaether.so")
        return candidate.takeIf { it.exists() && it.canExecute() }
    }

    fun isAvailable(context: Context): Boolean = findBinary(context) != null

    private fun pickFreePort(preferred: Int): Int {
        return runCatching {
            ServerSocket(preferred).use { preferred }
        }.getOrElse {
            runCatching {
                ServerSocket(0).use { it.localPort }
            }.getOrDefault(preferred)
        }
    }

    private fun isProcessAlive(proc: Process): Boolean {
        return try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun isRunning(): Boolean = synchronized(lock) {
        val cur = process ?: return@synchronized false
        isProcessAlive(cur)
    }

    fun startIfAvailable(
        context: Context,
        preferredPort: Int = DEFAULT_AETHER_PORT,
        readyTimeoutMs: Long = 16_000L,
        networkKey: String = "",
        useHttp2: Boolean? = null,
    ): Int? {
        val bin = findBinary(context) ?: return null
        synchronized(lock) {
            val wantH2 = useHttp2 ?: isHttp2PreferredForNetwork(networkKey)
            val cur = process
            val networkChanged = networkKey.isNotBlank() && startedNetworkKey.isNotBlank() && networkKey != startedNetworkKey
            val transportChanged = cur != null && wantH2 != activeHttp2
            if (cur != null && (!isProcessAlive(cur) || networkChanged || transportChanged)) {
                Log.i(TAG, "Restarting libaether.so (alive=${isProcessAlive(cur)} netChanged=$networkChanged transportChanged=$transportChanged h2=$wantH2 net=$networkKey)")
                stop()
            }
            val liveCur = process
            if (liveCur != null && isProcessAlive(liveCur) && tunnelReady) {
                return activePort
            }
            if (process == null) {
                tunnelReady = false
                val port = pickFreePort(preferredPort)
                // Isolate gateway cache per network bucket (wifi vs cellular) so Wi-Fi's cached
                // gateway never poisons cellular or vice versa.
                val bucket = safeNetBucket(networkKey)
                val baseDir = File(context.filesDir, "hotaru_aether").apply { mkdirs() }
                val workDir = File(baseDir, bucket).apply { mkdirs() }
                // Seed identity from legacy baseDir if this network bucket has no identity yet.
                val legacyIdentity = File(baseDir, "aether-masque.toml")
                val bucketIdentity = File(workDir, "aether-masque.toml")
                if (!bucketIdentity.exists() && legacyIdentity.exists()) {
                    runCatching { legacyIdentity.copyTo(bucketIdentity, overwrite = false) }
                }
                val isFirstRegistration = !bucketIdentity.exists()
                val apiAddr = if (isFirstRegistration) pickReachableWarpApiAddr() else WARP_API_CANDIDATE_IPS.first() + ":443"
                val args = buildArgs(wantH2 = wantH2, apiAddr = apiAddr)
                registrationFailed = false
                noGatewayCount = 0
                val cmd = mutableListOf(
                    bin.absolutePath,
                    "--bind", "127.0.0.1:$port",
                ).apply { addAll(args) }

                try {
                    val pb = ProcessBuilder(cmd)
                        .directory(workDir)
                        .redirectErrorStream(true)
                    pb.environment()["HOME"] = workDir.absolutePath
                    val proc = pb.start()
                    // Drain combined stdout/stderr on a daemon thread and watch for MASQUE tunnel readiness.
                    Thread({
                        runCatching {
                            proc.inputStream.bufferedReader().useLines { lines ->
                                lines.forEach { line ->
                                    val low = line.lowercase()
                                    if (low.contains("error: api: registration")) {
                                        registrationFailed = true
                                    }
                                    if (low.contains("no usable masque gateway found")) {
                                        noGatewayCount++
                                    }
                                    if (low.contains("still works") ||
                                        low.contains("selected masque gateway") ||
                                        low.contains("tunnel established") ||
                                        low.contains("gateway ready")
                                    ) {
                                        noGatewayCount = 0
                                        tunnelReady = true
                                    }
                                    if (line.contains("gateway") || line.contains("ready") || line.contains("Error") || line.contains("still works") || line.contains("SOCKS5") || line.contains("HTTP/2")) {
                                        Log.i(TAG, line.take(200))
                                    }
                                }
                            }
                        }
                    }, "aether-drain").apply { isDaemon = true }.start()
                    process = proc
                    activePort = port
                    activeHttp2 = wantH2
                    if (networkKey.isNotBlank()) startedNetworkKey = networkKey
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start libaether.so: ${e.message}")
                    stop()
                    return null
                }
            }
            val proc = process ?: return null
            val port = activePort
            val bucket = safeNetBucket(networkKey)
            val baseDir = File(context.filesDir, "hotaru_aether")
            val bucketIdentity = File(File(baseDir, bucket), "aether-masque.toml")
            val isFreshIdentity = !bucketIdentity.exists()
            val effectiveTimeoutMs = if (isFreshIdentity) maxOf(readyTimeoutMs, 18_000L) else readyTimeoutMs
            val postBindFallbackMs = if (isFreshIdentity) 7_000L else 10_000L
            return try {
                val deadline = System.currentTimeMillis() + effectiveTimeoutMs.coerceIn(4_000L, 25_000L)
                var portBoundAt = 0L
                while (System.currentTimeMillis() < deadline) {
                    val regTimedOut = isFreshIdentity && !bucketIdentity.exists() &&
                        portBoundAt > 0L && System.currentTimeMillis() - portBoundAt >= 5_500L
                    if (registrationFailed || regTimedOut || (!isProcessAlive(proc) && isFreshIdentity && !bucketIdentity.exists())) {
                        Log.w(TAG, "WARP API registration blocked on this ISP (regFailed=$registrationFailed timeout=$regTimedOut); seeding bootstrap MASQUE identity")
                        stop()
                        runCatching {
                            bucketIdentity.parentFile?.mkdirs()
                            if (BOOTSTRAP_MASQUE_TOML.isNotBlank()) bucketIdentity.writeText(BOOTSTRAP_MASQUE_TOML)
                            val legacyIdentity = File(baseDir, "aether-masque.toml")
                            if (BOOTSTRAP_MASQUE_TOML.isNotBlank() && !legacyIdentity.exists()) legacyIdentity.writeText(BOOTSTRAP_MASQUE_TOML)
                        }
                        return startIfAvailable(
                            context = context,
                            preferredPort = preferredPort,
                            readyTimeoutMs = readyTimeoutMs,
                            networkKey = networkKey,
                            useHttp2 = useHttp2,
                        )
                    }
                    if (!isProcessAlive(proc)) {
                        Log.w(TAG, "libaether.so exited prematurely during startup")
                        process = null
                        tunnelReady = false
                        return null
                    }
                    if (!tunnelReady && noGatewayCount >= 2) {
                        Log.w(TAG, "libaether.so found no usable MASQUE gateway on this network (h2=$activeHttp2); failing fast")
                        stop()
                        return null
                    }
                    if (portBoundAt == 0L) {
                        val bound = runCatching {
                            Socket().use { s ->
                                s.connect(InetSocketAddress("127.0.0.1", port), 120)
                            }
                            true
                        }.getOrDefault(false)
                        if (bound) {
                            portBoundAt = System.currentTimeMillis()
                            Log.i(TAG, "libaether.so SOCKS5 bound on 127.0.0.1:$port (h2=$activeHttp2 fresh=$isFreshIdentity); waiting for MASQUE tunnel...")
                        }
                    }
                    if (portBoundAt > 0L && (tunnelReady || System.currentTimeMillis() - portBoundAt >= postBindFallbackMs)) {
                        if (tunnelReady) {
                            // Allow brief settle window after gateway selection for MASQUE handshake.
                            Thread.sleep(700)
                        }
                        tunnelReady = true
                        if (bucketIdentity.exists()) {
                            val legacyIdentity = File(baseDir, "aether-masque.toml")
                            if (!legacyIdentity.exists()) {
                                runCatching { bucketIdentity.copyTo(legacyIdentity, overwrite = false) }
                            }
                        }
                        Log.i(TAG, "libaether.so MASQUE tunnel ready on 127.0.0.1:$port (h2=$activeHttp2)")
                        return port
                    }
                    Thread.sleep(200)
                }
                Log.w(TAG, "libaether.so did not become ready on 127.0.0.1:$port within ${readyTimeoutMs}ms")
                stop()
                null
            } catch (e: Exception) {
                Log.w(TAG, "Failed waiting for libaether.so: ${e.message}")
                stop()
                null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            val cur = process
            process = null
            tunnelReady = false
            if (cur != null) {
                runCatching { cur.destroy() }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    runCatching { cur.destroyForcibly() }
                }
            }
        }
    }

    fun buildAetherOutboundJson(port: Int): String = """
        {
          "tag": "${AppConfig.TAG_PROXY}",
          "protocol": "socks",
          "settings": {
            "address": "127.0.0.1",
            "port": $port
          }
        }
    """.trimIndent()

    fun ensureAetherProfile(port: Int = activePort, subId: String = AppConfig.HOTARU_SUB_ID): String? {
        return try {
            val outboundJson = buildAetherOutboundJson(port)
            var guid = MmkvManager.decodeSettingsString(MMKV_AETHER_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                existingProfile.server = "127.0.0.1"
                existingProfile.serverPort = port.toString()
                existingProfile.remarks = AETHER_REMARKS
                MmkvManager.encodeServerRaw(guid, outboundJson)
                MmkvManager.encodeServerConfig(guid, existingProfile)
                return guid
            }
            guid = UUID.randomUUID().toString().replace("-", "")
            val profile = ProfileItem.create(EConfigType.CUSTOM_OUTBOUND).apply {
                remarks = AETHER_REMARKS
                server = "127.0.0.1"
                serverPort = port.toString()
                subscriptionId = subId
            }
            MmkvManager.encodeServerRaw(guid, outboundJson)
            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_AETHER_GUID, guid)
            guid
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist Aether MASQUE profile: ${e.message}")
            null
        }
    }
}
