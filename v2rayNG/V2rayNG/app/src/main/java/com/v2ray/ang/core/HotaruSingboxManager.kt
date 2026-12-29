package com.v2ray.ang.core

import android.content.Context
import android.os.Build
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Safe single-active-core-at-a-time supervisor for sing-box-backed protocols on Android
 * (TUIC v5, AnyTLS, ShadowTLS v3, Hysteria v1).
 *
 * Uses Android's W^X-compliant nativeLibraryDir (`libsingbox.so`) with bounded Go memory
 * (`GOGC=30`, `GOMEMLIMIT=48MiB`) to prevent OOM/JNI conflicts alongside Xray-core.
 * When `libsingbox.so` is not bundled in an APK variant, all probes fail gracefully without crashing.
 */
object HotaruSingboxManager {
    private const val LIB_NAME = "libsingbox.so"
    private const val MIN_PROBE_TIMEOUT_MS = 4_000L
    private val lock = Any()
    @Volatile
    private var activeProcess: Process? = null
    @Volatile
    private var activeConfigFile: File? = null

    /**
     * Test seam allowing JVM unit tests to simulate ephemeral sing-box SOCKS5 endpoints
     * without requiring an Android `libsingbox.so` native binary.
     */
    @Volatile
    internal var ephemeralProbeRunnerForTest: (suspend (ProfileItem, suspend (Int) -> Any?) -> Any?)? = null

    data class SingboxSustainedProbeResult(
        val ok: Boolean,
        val bytes: Int,
        val elapsedMs: Long,
        val speedBps: Long,
        val youtubeOk: Boolean,
        val fakeDetected: Boolean = false,
    )

    fun findBinary(context: Context): File? {
        val nativeDir = context.applicationInfo?.nativeLibraryDir ?: return null
        val candidate = File(nativeDir, LIB_NAME)
        return candidate.takeIf { it.isFile && it.canExecute() }
    }

    fun isAvailable(context: Context): Boolean = findBinary(context) != null

    fun isRunning(): Boolean = synchronized(lock) {
        val p = activeProcess ?: return@synchronized false
        try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun stop() {
        synchronized(lock) {
            terminateProcessSafely(activeProcess)
            activeProcess = null
            runCatching { activeConfigFile?.delete() }
            activeConfigFile = null
        }
    }

    private fun terminateProcessSafely(proc: Process?) {
        if (proc == null) return
        runCatching { proc.destroy() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.waitFor(300L, TimeUnit.MILLISECONDS) }
        } else {
            runCatching { proc.exitValue() }
        }
    }

    /**
     * Starts an ephemeral single-profile `sing-box` instance on a free loopback SOCKS5 port,
     * invokes [block] with that port, and strictly tears down the child process and temp config
     * in `finally` (including on coroutine cancellation) so zero zombie processes or port leaks occur.
     */
    @Suppress("UNCHECKED_CAST")
    internal suspend fun <T> withEphemeralProbe(
        context: Context,
        profile: ProfileItem,
        block: suspend (socksPort: Int) -> T,
    ): T? {
        if (!EConfigType.usesSingbox(profile.configType)) return null
        val testRunner = ephemeralProbeRunnerForTest
        if (testRunner != null) {
            return testRunner(profile) { port -> block(port) } as? T
        }
        val bin = findBinary(context) ?: return null
        val port = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(0)
        if (port <= 0) return null
        val cfgJson = buildSingboxRuntimeConfigJson(profile, socksPort = port, httpPort = 0) ?: return null

        var proc: Process? = null
        var cfgFile: File? = null
        return try {
            val ready = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("hotaru_sb_probe_", ".json", context.cacheDir)
                cfgFile = tmp
                tmp.writeText(cfgJson)
                val pb = ProcessBuilder(bin.absolutePath, "run", "-c", tmp.absolutePath)
                pb.environment()["GOGC"] = "30"
                pb.environment()["GOMEMLIMIT"] = "32MiB"
                pb.redirectErrorStream(true)
                val startedProc = pb.start()
                proc = startedProc
                Thread({
                    runCatching {
                        startedProc.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { _ -> }
                        }
                    }
                }, "hotaru-sb-probe-drain").apply {
                    isDaemon = true
                    start()
                }
                waitLoopbackPortReady(startedProc, port, timeoutMs = 2_000L)
            }
            currentCoroutineContext().ensureActive()
            if (!ready) {
                LogUtil.w(AppConfig.TAG, "HotaruSingboxManager ephemeral probe failed to bind 127.0.0.1:$port for ${profile.configType}")
                null
            } else {
                block(port)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "HotaruSingboxManager ephemeral probe error for ${profile.configType}: ${e.message}")
            null
        } finally {
            terminateProcessSafely(proc)
            runCatching { cfgFile?.delete() }
        }
    }

    internal suspend fun probePayload(
        context: Context,
        profile: ProfileItem,
        payloadUrl: String,
        maxBytes: Int,
        timeoutMs: Long = 5_000L,
    ): HotaruTunnelProbe.Response? = withEphemeralProbe(context, profile) { port ->
        HotaruTunnelProbe.request(
            port = port,
            urlString = payloadUrl,
            maxBytes = maxBytes,
            payload = true,
            timeoutMs = timeoutMs.coerceAtLeast(MIN_PROBE_TIMEOUT_MS),
        )
    }

    internal suspend fun probeConnectivity(
        context: Context,
        profile: ProfileItem,
        urlString: String = "https://www.gstatic.com/generate_204",
        timeoutMs: Long = 4_500L,
    ): HotaruTunnelProbe.Response? = withEphemeralProbe(context, profile) { port ->
        HotaruTunnelProbe.request(
            port = port,
            urlString = urlString,
            maxBytes = 0,
            payload = false,
            timeoutMs = timeoutMs.coerceAtLeast(MIN_PROBE_TIMEOUT_MS),
        )
    }

    internal suspend fun probeSustainedAndYoutube(
        context: Context,
        profile: ProfileItem,
        minSustainedBps: Long = HotaruHealthPolicy.FAST_BYTES_PER_SECOND,
        attemptTimeoutMs: Long = 5_000L,
        youtubeTimeoutMs: Long = 4_500L,
    ): SingboxSustainedProbeResult {
        val effectiveTpTimeout = attemptTimeoutMs.coerceAtLeast(MIN_PROBE_TIMEOUT_MS)
        val effectiveYtTimeout = youtubeTimeoutMs.coerceAtLeast(MIN_PROBE_TIMEOUT_MS)
        return withEphemeralProbe(context, profile) { port ->
            val (tp, ytOk) = coroutineScope {
                val tpDef = async {
                    HotaruTunnelProbe.throughput(
                        port = port,
                        targetBytes = HotaruHealthPolicy.SUSTAINED_PAYLOAD_BYTES,
                        attemptTimeoutMs = effectiveTpTimeout,
                        maxAttempts = 2,
                    )
                }
                val ytDef = async {
                    HotaruTunnelProbe.youtubeReachable(
                        port = port,
                        timeoutMs = effectiveYtTimeout,
                    )
                }
                tpDef.await() to ytDef.await()
            }
            val healthy = HotaruHealthPolicy.isSustainedStreamHealthy(tp.validPayload, tp.bytes, tp.elapsedMs)
            val webPassed = healthy || tp.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
            val fakeDetected = if (!webPassed) {
                val ping204 = HotaruTunnelProbe.fastPing204(port = port, timeoutMs = 2_800L)
                ping204.code == 204 || tp.bytes > 0 || ytOk
            } else {
                false
            }
            val speedBps = if (tp.bytes > 0 && tp.elapsedMs > 0L) {
                HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs.coerceAtLeast(10L))
            } else {
                0L
            }
            SingboxSustainedProbeResult(
                ok = healthy && speedBps >= minSustainedBps,
                bytes = tp.bytes,
                elapsedMs = tp.elapsedMs,
                speedBps = speedBps,
                youtubeOk = ytOk,
                fakeDetected = fakeDetected,
            )
        } ?: SingboxSustainedProbeResult(
            ok = false,
            bytes = 0,
            elapsedMs = 0L,
            speedBps = 0L,
            youtubeOk = false,
        )
    }

    fun start(context: Context, profile: ProfileItem, socksPort: Int, httpPort: Int): Boolean {
        val bin = findBinary(context) ?: return false
        val cfgJson = buildSingboxRuntimeConfigJson(profile, socksPort, httpPort) ?: return false
        synchronized(lock) {
            stop()
            val cfgFile = File(context.cacheDir, "hotaru_singbox_live.json")
            return try {
                cfgFile.writeText(cfgJson)
                val pb = ProcessBuilder(bin.absolutePath, "run", "-c", cfgFile.absolutePath)
                pb.environment()["GOGC"] = "30"
                pb.environment()["GOMEMLIMIT"] = "48MiB"
                pb.redirectErrorStream(true)
                val proc = pb.start()
                activeProcess = proc
                activeConfigFile = cfgFile
                // Drain merged stdout/stderr on a daemon thread to prevent pipe buffer deadlock.
                Thread({
                    runCatching {
                        proc.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    LogUtil.i(AppConfig.TAG, "sing-box: $line")
                                }
                            }
                        }
                    }
                }, "hotaru-singbox-drain").apply {
                    isDaemon = true
                    start()
                }
                if (!waitLoopbackPortReady(proc, socksPort, timeoutMs = 2000L)) {
                    LogUtil.e(AppConfig.TAG, "HotaruSingboxManager failed to bind 127.0.0.1:$socksPort")
                    stop()
                    return false
                }
                LogUtil.i(AppConfig.TAG, "HotaruSingboxManager started for ${profile.configType}")
                true
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "HotaruSingboxManager start failed", e)
                stop()
                false
            }
        }
    }

    private fun waitLoopbackPortReady(proc: Process, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val exited = try {
                proc.exitValue()
                true
            } catch (_: IllegalThreadStateException) {
                false
            }
            if (exited) return false
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress("127.0.0.1", port), 150)
                    return true
                }
            } catch (_: Exception) {
                try {
                    Thread.sleep(40L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    fun buildSingboxOutboundJson(p: ProfileItem): JsonObject? {
        val host = p.server?.trim().orEmpty()
        val port = p.serverPort?.toIntOrNull() ?: 443
        if (host.isEmpty() || port !in 1..65535) return null
        val sni = p.sni?.trim()?.takeIf { it.isNotEmpty() } ?: host
        val fp = p.fingerPrint?.trim()?.takeIf { it.isNotEmpty() } ?: "chrome"
        val alpnList = p.alpn?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

        return when (p.configType) {
            EConfigType.TUIC -> {
                val rawPwd = p.password.orEmpty()
                val (uid, pwd) = if (rawPwd.contains(":")) {
                    rawPwd.substringBefore(":") to rawPwd.substringAfter(":")
                } else {
                    rawPwd to ""
                }
                if (uid.isBlank()) return null
                JsonObject().apply {
                    addProperty("type", "tuic")
                    addProperty("tag", "proxy")
                    addProperty("server", host)
                    addProperty("server_port", port)
                    addProperty("uuid", uid)
                    if (pwd.isNotEmpty()) addProperty("password", pwd)
                    addProperty("congestion_control", p.mode?.takeIf { it in setOf("cubic", "new_reno", "bbr") } ?: "bbr")
                    addProperty("udp_relay_mode", p.headerType?.takeIf { it in setOf("native", "quic") } ?: "native")
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", sni)
                        add("alpn", JsonArray().apply {
                            (alpnList.ifEmpty { listOf("h3") }).forEach { add(it) }
                        })
                        addProperty("insecure", p.insecure == true)
                    })
                }
            }
            EConfigType.ANYTLS -> {
                val pwd = p.password.orEmpty()
                if (pwd.isBlank()) return null
                JsonObject().apply {
                    addProperty("type", "anytls")
                    addProperty("tag", "proxy")
                    addProperty("server", host)
                    addProperty("server_port", port)
                    addProperty("password", pwd)
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", sni)
                        add("utls", JsonObject().apply {
                            addProperty("enabled", true)
                            addProperty("fingerprint", fp)
                        })
                        if (alpnList.isNotEmpty()) {
                            add("alpn", JsonArray().apply { alpnList.forEach { add(it) } })
                        }
                        addProperty("insecure", p.insecure == true)
                    })
                }
            }
            EConfigType.SHADOWTLS -> {
                val pwd = p.password.orEmpty()
                if (pwd.isBlank()) return null
                val ver = p.mode?.toIntOrNull()?.takeIf { it == 2 || it == 3 } ?: 3
                JsonObject().apply {
                    addProperty("type", "shadowtls")
                    addProperty("tag", "proxy")
                    addProperty("server", host)
                    addProperty("server_port", port)
                    addProperty("version", ver)
                    addProperty("password", pwd)
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", sni)
                        add("utls", JsonObject().apply {
                            addProperty("enabled", true)
                            addProperty("fingerprint", fp)
                        })
                        if (p.insecure == true) {
                            addProperty("insecure", true)
                        }
                    })
                }
            }
            EConfigType.HYSTERIA2 -> {
                val pwd = p.password.orEmpty()
                if (pwd.isBlank()) return null
                JsonObject().apply {
                    addProperty("type", "hysteria2")
                    addProperty("tag", "proxy")
                    addProperty("server", host)
                    addProperty("server_port", port)
                    addProperty("password", pwd)
                    val obfsPwd = p.obfsPassword?.trim().orEmpty()
                    if (obfsPwd.isNotEmpty() && (p.obfs.isNullOrBlank() || p.obfs.equals("salamander", ignoreCase = true))) {
                        add("obfs", JsonObject().apply {
                            addProperty("type", "salamander")
                            addProperty("password", obfsPwd)
                        })
                    }
                    p.bandwidthUp?.toIntOrNull()?.takeIf { it > 0 }?.let { addProperty("up_mbps", it) }
                    p.bandwidthDown?.toIntOrNull()?.takeIf { it > 0 }?.let { addProperty("down_mbps", it) }
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", sni)
                        if (alpnList.isNotEmpty()) {
                            add("alpn", JsonArray().apply { alpnList.forEach { add(it) } })
                        }
                        addProperty("insecure", p.insecure == true)
                    })
                }
            }
            EConfigType.HYSTERIA -> {
                val auth = p.password.orEmpty()
                if (auth.isBlank()) return null
                val up = p.bandwidthUp?.toIntOrNull()?.coerceIn(1, 1000) ?: 20
                val down = p.bandwidthDown?.toIntOrNull()?.coerceIn(1, 1000) ?: 100
                JsonObject().apply {
                    addProperty("type", "hysteria")
                    addProperty("tag", "proxy")
                    addProperty("server", host)
                    addProperty("server_port", port)
                    addProperty("up_mbps", up)
                    addProperty("down_mbps", down)
                    addProperty("auth_str", auth)
                    p.obfs?.takeIf { it.isNotBlank() && !it.equals("none", true) }?.let {
                        addProperty("obfs", it)
                    }
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("server_name", sni)
                        add("alpn", JsonArray().apply {
                            (alpnList.ifEmpty { listOf("h3") }).forEach { add(it) }
                        })
                        addProperty("insecure", p.insecure == true)
                    })
                }
            }
            else -> null
        }
    }

    fun buildSingboxRuntimeConfigJson(p: ProfileItem, socksPort: Int, httpPort: Int): String? {
        val outbound = buildSingboxOutboundJson(p) ?: return null
        val root = JsonObject().apply {
            add("log", JsonObject().apply { addProperty("level", "error") })
            add("dns", JsonObject().apply {
                add("servers", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("tag", "dns-remote")
                        addProperty("type", "https")
                        addProperty("server", "1.1.1.1")
                        addProperty("server_port", 443)
                        addProperty("path", "/dns-query")
                        addProperty("detour", "proxy")
                    })
                    add(JsonObject().apply {
                        addProperty("tag", "dns-local")
                        addProperty("type", "https")
                        addProperty("server", "1.1.1.1")
                        addProperty("server_port", 443)
                        addProperty("path", "/dns-query")
                    })
                })
                addProperty("strategy", "ipv4_only")
                addProperty("final", "dns-remote")
            })
            add("inbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "socks")
                    addProperty("tag", "socks-in")
                    addProperty("listen", "127.0.0.1")
                    addProperty("listen_port", socksPort)
                })
                if (httpPort > 0) {
                    add(JsonObject().apply {
                        addProperty("type", "http")
                        addProperty("tag", "http-in")
                        addProperty("listen", "127.0.0.1")
                        addProperty("listen_port", httpPort)
                    })
                }
            })
            add("outbounds", JsonArray().apply {
                val ssMethod = p.method?.trim().orEmpty()
                if (p.configType == EConfigType.SHADOWTLS && ssMethod.isNotEmpty()) {
                    val ssPassword = p.obfsPassword?.takeIf { it.isNotEmpty() } ?: p.password.orEmpty()
                    outbound.addProperty("tag", "shadowtls-out")
                    add(JsonObject().apply {
                        addProperty("type", "shadowsocks")
                        addProperty("tag", "proxy")
                        addProperty("method", ssMethod)
                        addProperty("password", ssPassword)
                        addProperty("detour", "shadowtls-out")
                    })
                    add(outbound)
                } else {
                    add(outbound)
                }
                add(JsonObject().apply {
                    addProperty("type", "direct")
                    addProperty("tag", "direct")
                })
            })
            add("route", JsonObject().apply {
                add("rules", JsonArray().apply {
                    add(JsonObject().apply { addProperty("action", "sniff") })
                    add(JsonObject().apply {
                        addProperty("protocol", "dns")
                        addProperty("action", "hijack-dns")
                    })
                    add(JsonObject().apply {
                        addProperty("ip_is_private", true)
                        addProperty("outbound", "direct")
                    })
                    add(JsonObject().apply {
                        addProperty("port", 853)
                        addProperty("action", "reject")
                    })
                    add(JsonObject().apply {
                        addProperty("network", "udp")
                        addProperty("port", 443)
                        addProperty("action", "reject")
                    })
                    add(JsonObject().apply {
                        add("ip_cidr", JsonArray().apply { add("2000::/3") })
                        addProperty("action", "reject")
                    })
                })
                addProperty("default_domain_resolver", "dns-local")
                addProperty("final", "proxy")
            })
        }
        return root.toString()
    }
}
