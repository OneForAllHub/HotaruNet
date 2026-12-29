package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Bounded HTTPS checks through the running core SOCKS5 inbound.
 *
 * Uses raw SOCKS5 with ATYP=0x03 (DOMAINNAME) to force remote proxy DNS resolution,
 * and measures contiguous single-stream 64 KiB downloads (above the 30-50 KiB Iranian DPI
 * mid-stream cut) plus real YouTube CDN reachability so throttled or half-loading nodes
 * are detected and rotated out automatically.
 */
internal object HotaruTunnelProbe {
    const val WATCHDOG_THROUGHPUT_BYTES = HotaruHealthPolicy.SUSTAINED_PAYLOAD_BYTES
    const val WATCHDOG_ANTI_DPI_BYTES = 131_072
    const val FINALIST_ANTI_DPI_BYTES = 196_608
    private val connectivityCursor = AtomicInteger(0)

    data class SocksAuth(val username: String, val password: String)

    data class Response(
        val code: Int = -1,
        val bytes: Int = 0,
        val elapsedMs: Long = 0L,
        val validPayload: Boolean = false,
        val restricted: Boolean = false,
    )

    /**
     * Single-request 0-byte HTTP 204 probe for Stage 1 Discovery Sweep.
     * Fails fast in [timeoutMs] on dead/DPI-blocked nodes without wasting 2-3 sequential timeouts.
     */
    suspend fun fastPing204(
        port: Int,
        auth: SocksAuth? = null,
        timeoutMs: Long = 4_200L,
    ): Response = request(
        port = port,
        urlString = "https://www.gstatic.com/generate_204",
        maxBytes = 0,
        payload = false,
        timeoutMs = timeoutMs,
        auth = auth,
    )

    suspend fun connectivity(
        port: Int,
        auth: SocksAuth? = null,
        timeoutMs: Long = 5_000L,
    ): Response {
        val urls = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204",
        )
        val firstIdx = connectivityCursor.getAndIncrement() and 1
        val first = request(port, urls[firstIdx], 0, payload = false, timeoutMs = timeoutMs, auth = auth)
        if (first.code == 204) return first
        val second = request(port, urls[1 - firstIdx], 0, payload = false, timeoutMs = timeoutMs, auth = auth)
        if (second.code == 204) return second
        if (first.code > 0 || second.code > 0) {
            val yt = request(port, "https://www.youtube.com/generate_204", 0, payload = false, timeoutMs = timeoutMs, auth = auth)
            if (yt.code == 204) return yt
        }
        return Response()
    }

    /**
     * Single-stream contiguous 64 KiB download probe.
     *
     * Unlike micro-chunk range probes that hide ISP flow cuts, this requires one single TCP/TLS
     * stream to deliver a contiguous 64 KiB payload (exceeding the ~30-50 KiB DPI cut threshold)
     * at >= 64 KB/s, trying three independent global CDNs so a single blocked CDN never causes a
     * false negative.
     */
    suspend fun throughput(
        port: Int,
        auth: SocksAuth? = null,
        targetBytes: Int = WATCHDOG_THROUGHPUT_BYTES,
        attemptTimeoutMs: Long = 5_000L,
        maxAttempts: Int = 3,
    ): Response {
        var best = Response()
        val urls = if (targetBytes > 80_000) {
            listOf(
                "https://ajax.googleapis.com/ajax/libs/threejs/r84/three.min.js",
                "https://speed.cloudflare.com/__down?bytes=$targetBytes",
                "https://cdn.jsdelivr.net/npm/typescript@5.7.3/lib/typescript.js",
            )
        } else {
            listOf(
                "https://speed.cloudflare.com/__down?bytes=$targetBytes",
                "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js",
                "https://cdn.jsdelivr.net/npm/jquery@3.7.1/dist/jquery.min.js",
            )
        }.take(maxAttempts.coerceIn(1, 3))
        for (url in urls) {
            val res = request(
                port = port,
                urlString = url,
                maxBytes = targetBytes,
                payload = true,
                timeoutMs = attemptTimeoutMs,
                auth = auth,
            )
            if (res.validPayload && res.bytes >= targetBytes) {
                return res
            }
            if (res.bytes > best.bytes || (res.validPayload && !best.validPayload)) {
                best = res
            }
            // If the node already hit a mid-stream DPI freeze (>16 KiB received then stalled),
            // trying another CDN wastes user bandwidth on a throttled/cut route.
            if (res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !res.validPayload) {
                break
            }
        }
        return best
    }

    /**
     * Verifies both Telegram API (domain) and direct Telegram DC2 IPv4 (`149.154.167.51:443`)
     * over SOCKS5 so Cloudflare Workers / proxies that block raw IP MTProto connections (leaving
     * Telegram stuck on "Updating...") are rejected during finalist selection.
     */
    suspend fun telegramReachable(
        port: Int,
        auth: SocksAuth? = null,
        timeoutMs: Long = 4_000L,
    ): Boolean {
        val dcIpOk = withContext(Dispatchers.IO) {
            runCatching {
                val sock = Socket()
                try {
                    val ms = timeoutMs.coerceIn(1_500L, 6_000L).toInt()
                    sock.connect(InetSocketAddress("127.0.0.1", port), ms)
                    sock.soTimeout = ms
                    val out = sock.getOutputStream()
                    val inp = sock.getInputStream()
                    // SOCKS5 greeting (no-auth or username/password)
                    if (auth != null && auth.username.isNotEmpty()) {
                        out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
                    } else {
                        out.write(byteArrayOf(0x05, 0x01, 0x00))
                    }
                    out.flush()
                    val greet = ByteArray(2)
                    if (inp.read(greet) != 2 || greet[0].toInt() != 0x05) return@runCatching false
                    if (greet[1].toInt() == 0x02 && auth != null) {
                        val u = auth.username.toByteArray()
                        val p = auth.password.toByteArray()
                        val buf = ByteArray(3 + u.size + p.size)
                        buf[0] = 0x01; buf[1] = u.size.toByte()
                        System.arraycopy(u, 0, buf, 2, u.size)
                        buf[2 + u.size] = p.size.toByte()
                        System.arraycopy(p, 0, buf, 3 + u.size, p.size)
                        out.write(buf); out.flush()
                        val authResp = ByteArray(2)
                        if (inp.read(authResp) != 2 || authResp[1].toInt() != 0x00) return@runCatching false
                    } else if (greet[1].toInt() != 0x00) {
                        return@runCatching false
                    }
                    // SOCKS5 CONNECT ATYP=0x01 (IPv4) to Telegram DC2 149.154.167.51:443
                    out.write(
                        byteArrayOf(
                            0x05, 0x01, 0x00, 0x01,
                            149.toByte(), 154.toByte(), 167.toByte(), 51.toByte(),
                            0x01, 0xBB.toByte(),
                        )
                    )
                    out.flush()
                    val rep = ByteArray(4)
                    if (inp.read(rep) != 4) return@runCatching false
                    rep[0].toInt() == 0x05 && rep[1].toInt() == 0x00
                } finally {
                    runCatching { sock.close() }
                }
            }.getOrDefault(false)
        }
        if (!dcIpOk) return false
        val api = request(
            port = port,
            urlString = "https://api.telegram.org/",
            maxBytes = 0,
            payload = false,
            timeoutMs = timeoutMs,
            auth = auth,
        )
        return api.code in 200..404
    }

    /**
     * Verifies that both YouTube web and YouTube media/thumbnail CDNs respond cleanly through the
     * active tunnel without CAPTCHA/403 blocks.
     */
    suspend fun youtubeReachable(
        port: Int,
        auth: SocksAuth? = null,
        timeoutMs: Long = 4_500L,
    ): Boolean = coroutineScope {
        val webDeferred = async {
            val r = request(port, "https://www.youtube.com/generate_204", 0, payload = false, timeoutMs = timeoutMs, auth = auth)
            r.code == 204 || (r.code in 200..399 && !r.restricted)
        }
        val mediaDeferred = async {
            val r = request(port, "https://i.ytimg.com/generate_204", 0, payload = false, timeoutMs = timeoutMs, auth = auth)
            if (r.code == 204 || (r.code in 200..399 && !r.restricted)) {
                true
            } else {
                val alt = request(
                    port,
                    "https://redirector.googlevideo.com/report_mapping",
                    1024,
                    payload = false,
                    timeoutMs = timeoutMs,
                    auth = auth,
                )
                alt.code in 200..399 && !alt.restricted
            }
        }
        webDeferred.await() && mediaDeferred.await()
    }

    suspend fun search(port: Int, auth: SocksAuth? = null): Response = request(
        port = port,
        urlString = "https://www.google.com/search?q=weather",
        maxBytes = 16_384,
        payload = false,
        timeoutMs = 6_000L,
        auth = auth,
    )

    internal suspend fun request(
        port: Int,
        urlString: String,
        maxBytes: Int,
        payload: Boolean,
        timeoutMs: Long = 8_000L,
        auth: SocksAuth? = null,
    ): Response {
        val rawSocketRef = AtomicReference<Socket?>(null)
        val sslSocketRef = AtomicReference<SSLSocket?>(null)
        // Give the coroutine timeout headroom above socket soTimeout so mid-body socket timeouts
        // return the real partial Response(bytes=...) instead of collapsing to Response(bytes=0).
        return withTimeoutOrNull(timeoutMs + 2_500L) {
            val cancelWatcher = launch(Dispatchers.Default) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { sslSocketRef.get()?.close() }
                    runCatching { rawSocketRef.get()?.close() }
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    val parsedUrl = runCatching { URL(urlString) }.getOrNull() ?: return@withContext Response()
                    val host = parsedUrl.host
                    val isHttps = parsedUrl.protocol.equals("https", ignoreCase = true)
                    val targetPort = if (parsedUrl.port > 0) parsedUrl.port else if (isHttps) 443 else 80
                    val path = if (parsedUrl.path.isNullOrEmpty()) "/" else parsedUrl.file

                    var probeStage = "connect"
                    try {
                        val rawSocket = Socket()
                        rawSocketRef.set(rawSocket)
                        val sockTimeout = timeoutMs.toInt().coerceIn(1_500, 10_000)
                        rawSocket.soTimeout = sockTimeout
                        rawSocket.tcpNoDelay = true
                        rawSocket.connect(InetSocketAddress("127.0.0.1", port), minOf(sockTimeout, 4_500))

                        val inStream: InputStream = rawSocket.getInputStream()
                        val outStream: OutputStream = rawSocket.getOutputStream()

                        // 1. SOCKS5 Greeting
                        probeStage = "socks5_hello"
                        val greeting = if (auth != null) byteArrayOf(0x05, 0x02, 0x00, 0x02) else byteArrayOf(0x05, 0x01, 0x00)
                        outStream.write(greeting)
                        outStream.flush()
                        val ver = inStream.read()
                        val meth = inStream.read()
                        if (ver != 0x05) return@withContext Response()
                        if (meth == 0x02) {
                            val creds = auth ?: return@withContext Response()
                            val u = creds.username.toByteArray(Charsets.UTF_8)
                            val p = creds.password.toByteArray(Charsets.UTF_8)
                            if (u.isEmpty() || u.size > 255 || p.size > 255) return@withContext Response()
                            val authReq = ByteArray(3 + u.size + p.size)
                            authReq[0] = 0x01
                            authReq[1] = u.size.toByte()
                            System.arraycopy(u, 0, authReq, 2, u.size)
                            authReq[2 + u.size] = p.size.toByte()
                            System.arraycopy(p, 0, authReq, 3 + u.size, p.size)
                            outStream.write(authReq)
                            outStream.flush()
                            val aVer = inStream.read()
                            val aStat = inStream.read()
                            if (aVer != 0x01 || aStat != 0x00) return@withContext Response()
                        } else if (meth != 0x00) {
                            return@withContext Response()
                        }

                        // 2. SOCKS5 CONNECT with ATYP=0x03 (DOMAINNAME) -> remote proxy resolves DNS
                        probeStage = "socks5_connect"
                        val hostBytes = host.toByteArray(Charsets.UTF_8)
                        if (hostBytes.isEmpty() || hostBytes.size > 255) return@withContext Response()
                        val req = ByteArray(7 + hostBytes.size)
                        req[0] = 0x05
                        req[1] = 0x01
                        req[2] = 0x00
                        req[3] = 0x03
                        req[4] = hostBytes.size.toByte()
                        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
                        req[req.size - 2] = (targetPort shr 8).toByte()
                        req[req.size - 1] = (targetPort and 0xFF).toByte()
                        outStream.write(req)
                        outStream.flush()

                        val repVer = inStream.read()
                        val repCode = inStream.read()
                        if (repVer != 0x05 || repCode != 0x00) return@withContext Response()
                        inStream.read() // RSV
                        val atyp = inStream.read()
                        val skipCount = when (atyp) {
                            0x01 -> 6
                            0x03 -> {
                                val domainLen = inStream.read()
                                if (domainLen < 0) return@withContext Response()
                                domainLen + 2
                            }
                            0x04 -> 18
                            else -> return@withContext Response()
                        }
                        repeat(skipCount) {
                            if (inStream.read() < 0) return@withContext Response()
                        }

                        // 3. TLS wrap with remote SNI verification
                        probeStage = "tls_handshake"
                        var statusCode = -1
                        var bytes = 0
                        var contentType = ""
                        var location: String? = null
                        val prefix = StringBuilder()
                        var httpStartNs = System.nanoTime()
                        val (finalIn, finalOut) = if (isHttps) {
                            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                                .createSocket(rawSocket, host, targetPort, true) as SSLSocket
                            sslSocketRef.set(ssl)
                            ssl.soTimeout = sockTimeout
                            runCatching {
                                val params = ssl.sslParameters
                                params.serverNames = listOf(SNIHostName(host))
                                params.endpointIdentificationAlgorithm = "HTTPS"
                                ssl.sslParameters = params
                            }.onFailure {
                                LogUtil.w(AppConfig.TAG, "Failed to set SNI for $host: ${it.message}")
                            }
                            runCatching {
                                val supported = ssl.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                                if (supported.isNotEmpty()) ssl.enabledProtocols = supported.toTypedArray()
                            }
                            ssl.startHandshake()
                            ssl.inputStream to ssl.outputStream
                        } else {
                            inStream to outStream
                        }

                        // 4. Measure elapsed transfer time starting from HTTP GET write (excluding cold TCP+TLS handshake)
                        probeStage = "http_headers"
                        httpStartNs = System.nanoTime()
                        val rangeHeader = if (payload && maxBytes > 0 && !urlString.contains("__down?bytes=")) {
                            "Range: bytes=0-${maxBytes - 1}\r\n"
                        } else {
                            ""
                        }
                        val httpReq = "GET $path HTTP/1.1\r\n" +
                            "Host: $host\r\n" +
                            "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64)\r\n" +
                            rangeHeader +
                            "Accept: */*\r\n" +
                            "Accept-Encoding: identity\r\n" +
                            "Connection: close\r\n\r\n"
                        finalOut.write(httpReq.toByteArray(Charsets.UTF_8))
                        finalOut.flush()

                        val headerBuf = ByteArray(8192)
                        var headerLen = 0
                        var headerComplete = false
                        while (headerLen < headerBuf.size) {
                            val b = finalIn.read()
                            if (b < 0) break
                            headerBuf[headerLen++] = b.toByte()
                            if (headerLen >= 4 &&
                                headerBuf[headerLen - 4] == '\r'.code.toByte() &&
                                headerBuf[headerLen - 3] == '\n'.code.toByte() &&
                                headerBuf[headerLen - 2] == '\r'.code.toByte() &&
                                headerBuf[headerLen - 1] == '\n'.code.toByte()
                            ) {
                                headerComplete = true
                                break
                            }
                        }
                        if (!headerComplete) return@withContext Response()

                        val headers = String(headerBuf, 0, headerLen, Charsets.UTF_8)
                        val statusParts = headers.lineSequence().firstOrNull().orEmpty().split(" ")
                        statusCode = if (statusParts.size >= 2) statusParts[1].toIntOrNull() ?: -1 else -1
                        for (line in headers.lines()) {
                            val lower = line.lowercase()
                            when {
                                lower.startsWith("content-type:") -> contentType = line.substringAfter(":").trim()
                                lower.startsWith("location:") -> location = line.substringAfter(":").trim()
                            }
                        }

                        if (maxBytes > 0 && statusCode != 204) {
                            probeStage = "http_body"
                            // Enforce a 5.0s mid-body stall timeout (never below 4000ms) while preserving partial reads
                            val bodyTimeout = minOf(sockTimeout, 5_000)
                            runCatching { rawSocket.soTimeout = bodyTimeout }
                            runCatching { sslSocketRef.get()?.soTimeout = bodyTimeout }
                            val buf = ByteArray(16_384)
                            try {
                                while (bytes < maxBytes) {
                                    val n = finalIn.read(buf, 0, minOf(buf.size, maxBytes - bytes))
                                    if (n < 0) break
                                    if (bytes < 4096) {
                                        prefix.append(String(buf, 0, minOf(n, 4096 - bytes), Charsets.UTF_8))
                                    }
                                    bytes += n
                                }
                            } catch (bodyErr: Exception) {
                                if (bodyErr is CancellationException) throw bodyErr
                                LogUtil.w(AppConfig.TAG, "Hotaru probe partial body stage=http_body bytes=$bytes operation=$urlString: ${bodyErr.message}")
                            }
                        }
                        val elapsedMs = ((System.nanoTime() - httpStartNs) / 1_000_000L).coerceAtLeast(1L)
                        val prefixStr = prefix.toString()
                        val restricted = HotaruHealthPolicy.isRestricted(statusCode, location, prefixStr)
                        val minRequired = if (payload && maxBytes > 0) maxBytes else HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                        val valid = payload && !restricted &&
                            HotaruHealthPolicy.isValidPayload(statusCode, bytes, contentType, prefixStr, minBytes = minRequired)
                        Response(
                            code = statusCode,
                            bytes = bytes,
                            elapsedMs = elapsedMs,
                            validPayload = valid,
                            restricted = restricted,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        LogUtil.w(AppConfig.TAG, "Hotaru probe failed stage=$probeStage component=SOCKS operation=$urlString: ${e.message}")
                        Response()
                    } finally {
                        runCatching { sslSocketRef.get()?.close() }
                        runCatching { rawSocketRef.get()?.close() }
                    }
                }
            } finally {
                cancelWatcher.cancel()
            }
        } ?: Response()
    }
}
