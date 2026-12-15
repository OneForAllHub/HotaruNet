package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocketFactory

/**
 * Bounded HTTPS/HTTP checks through the running core SOCKS5 inbound.
 * Uses raw SOCKS5 with ATYP=0x03 (DOMAINNAME) to force remote proxy DNS resolution,
 * preventing local DNS poisoning from corrupting probe targets or triggering false failover.
 */
internal object HotaruTunnelProbe {
    private const val WATCHDOG_THROUGHPUT_BYTES = 32_768
    internal const val SUSTAINED_THROUGHPUT_BYTES = 131_072
    private val connectivityCursor = AtomicInteger(0)

    data class Response(
        val code: Int = -1,
        val bytes: Int = 0,
        val elapsedMs: Long = 0L,
        val wireElapsedMs: Long = 0L,
        val validPayload: Boolean = false,
        val restricted: Boolean = false,
    )

    internal class KeepAliveSession(
        val port: Int,
        val host: String,
        val targetPort: Int,
        private val rawSocket: Socket,
        private val closeable: java.io.Closeable,
        val inStream: InputStream,
        val outStream: OutputStream,
    ) : java.io.Closeable {
        @Volatile
        var reusable: Boolean = true

        fun getCloseable(): java.io.Closeable = closeable
        fun getRawSocket(): Socket = rawSocket

        override fun close() {
            reusable = false
            try { closeable.close() } catch (_: Exception) {}
            try { rawSocket.close() } catch (_: Exception) {}
        }
    }

    internal data class SessionProbeResult(
        val response: Response,
        val session: KeepAliveSession? = null,
    )

    suspend fun connectivity(port: Int): Response {
        // Alternate single CDN check first so healthy tunnels avoid 2x parallel TLS overhead every 5s;
        // fall back immediately to secondary + YouTube if the primary check fails.
        val urls = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204",
        )
        val firstIdx = (connectivityCursor.getAndIncrement() and 1)
        val first = request(port, urls[firstIdx], 0, payload = false, timeoutMs = 4200L)
        if (first.code == 204) return first
        val second = request(port, urls[1 - firstIdx], 0, payload = false, timeoutMs = 4200L)
        if (second.code == 204) return second
        if (first.code > 0 || second.code > 0) {
            val yt = request(port, "https://www.youtube.com/generate_204", 0, payload = false, timeoutMs = 4200L)
            if (yt.code == 204) return yt
        }
        return Response()
    }

    suspend fun throughput(port: Int): Response = withTimeoutOrNull(15_000L) {
        var last = Response()
        for (url in listOf(
            "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js",
            "https://speed.cloudflare.com/__down?bytes=$WATCHDOG_THROUGHPUT_BYTES",
            "https://cdn.jsdelivr.net/npm/marked@12.0.2/marked.min.js",
        )) {
            last = request(port, url, WATCHDOG_THROUGHPUT_BYTES, payload = true, timeoutMs = 4_500L)
            if (last.validPayload) return@withTimeoutOrNull last
        }
        last
    } ?: Response()

    /**
     * Sustained 128 KiB download benchmark for Finalist speed ranking during Connect.
     * Prioritizes exact-length Cloudflare 128 KiB endpoint before Google CDN & jsDelivr fallbacks
     * (skipping fallback immediately if URL #1 already opened HTTP 200 and stalled mid-transfer).
     */
    suspend fun throughputSustained(port: Int, targetBytes: Int = SUSTAINED_THROUGHPUT_BYTES): Response =
        withTimeoutOrNull(11_000L) {
            val primary = request(
                port,
                "https://speed.cloudflare.com/__down?bytes=$targetBytes",
                targetBytes,
                payload = true,
                timeoutMs = 4_000L,
            )
            if (primary.validPayload) return@withTimeoutOrNull primary
            if (primary.code in listOf(200, 206) && !primary.restricted) {
                return@withTimeoutOrNull primary
            }
            val googleFallback = request(
                port,
                "https://ajax.googleapis.com/ajax/libs/angularjs/1.8.2/angular.min.js",
                targetBytes,
                payload = true,
                timeoutMs = 4_200L,
            )
            if (googleFallback.validPayload || (googleFallback.code in listOf(200, 206) && !googleFallback.restricted)) {
                return@withTimeoutOrNull googleFallback
            }
            request(
                port,
                "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js",
                targetBytes,
                payload = true,
                timeoutMs = 4_200L,
            )
        } ?: Response()

    /**
     * Pipelined / keep-alive sustained probe: reuses the open SOCKS5+TLS socket from Wave 1
     * when available so finalists skip a second cold TLS handshake. Falls back to a fresh
     * request on the already-running core port if the keep-alive socket was closed or stalls before headers.
     */
    suspend fun throughputSustainedOnSession(
        port: Int,
        session: KeepAliveSession?,
        targetBytes: Int = SUSTAINED_THROUGHPUT_BYTES,
    ): Response = withTimeoutOrNull(6_000L) {
        val reuseUrl = when (session?.host) {
            "ajax.googleapis.com" -> "https://ajax.googleapis.com/ajax/libs/angularjs/1.8.2/angular.min.js"
            "speed.cloudflare.com" -> "https://speed.cloudflare.com/__down?bytes=$targetBytes"
            "cdn.jsdelivr.net" -> "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js"
            else -> null
        }
        if (session != null && session.reusable && session.port == port && reuseUrl != null) {
            val warmRes = executeOnSession(
                session = session,
                urlString = reuseUrl,
                maxBytes = targetBytes,
                payload = true,
                timeoutMs = 4_800L,
                closeAfter = true,
            )
            if (warmRes.validPayload || (warmRes.code in listOf(200, 206) && !warmRes.restricted)) {
                return@withTimeoutOrNull warmRes
            }
            if (warmRes.code > 0) {
                return@withTimeoutOrNull warmRes
            }
            // Only fall back to a single direct probe if the keep-alive socket was closed before headers.
            return@withTimeoutOrNull request(
                port,
                reuseUrl,
                targetBytes,
                payload = true,
                timeoutMs = 4_500L,
            )
        } else {
            session?.close()
        }
        throughputSustained(port, targetBytes)
    } ?: Response()

    suspend fun youtubeReachable(port: Int, timeoutMs: Long = 3800L): Boolean {
        val yt = request(port, "https://www.youtube.com/generate_204", 0, payload = false, timeoutMs = timeoutMs)
        return yt.code == 204 || yt.code == 200
    }

    suspend fun search(port: Int): Response = request(
        port, "https://www.google.com/search?q=weather", 16_384, payload = false, timeoutMs = 6000L
    )

    internal suspend fun request(
        port: Int,
        urlString: String,
        maxBytes: Int,
        payload: Boolean,
        timeoutMs: Long = 12_000L
    ): Response = requestKeepAlive(
        port = port,
        urlString = urlString,
        maxBytes = maxBytes,
        payload = payload,
        timeoutMs = timeoutMs,
        keepAlive = false,
    ).response

    internal suspend fun requestKeepAlive(
        port: Int,
        urlString: String,
        maxBytes: Int,
        payload: Boolean,
        timeoutMs: Long = 12_000L,
        keepAlive: Boolean = true,
    ): SessionProbeResult = withTimeoutOrNull(timeoutMs + 350L) {
        withContext(Dispatchers.IO) {
            val parsedUrl = try { URL(urlString) } catch (_: Exception) { return@withContext SessionProbeResult(Response()) }
            val host = parsedUrl.host
            val isHttps = parsedUrl.protocol.equals("https", ignoreCase = true)
            val targetPort = if (parsedUrl.port > 0) parsedUrl.port else if (isHttps) 443 else 80

            val rawSocketRef = AtomicReference<Socket?>(null)
            val activeCloseableRef = AtomicReference<java.io.Closeable?>(null)
            var handoffSession: KeepAliveSession? = null
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    try { activeCloseableRef.get()?.close() } catch (_: Exception) {}
                    try { rawSocketRef.get()?.close() } catch (_: Exception) {}
                }
            }

            try {
                val rawSocket = Socket()
                rawSocketRef.set(rawSocket)
                activeCloseableRef.set(rawSocket)
                val connectTimeout = if (timeoutMs >= 4000L) minOf(timeoutMs.toInt(), 4500) else timeoutMs.toInt().coerceAtLeast(500)
                val socketTimeout = timeoutMs.toInt().coerceIn(4000, 9000)
                rawSocket.soTimeout = socketTimeout
                rawSocket.connect(InetSocketAddress("127.0.0.1", port), connectTimeout)
                val inStream: InputStream = rawSocket.getInputStream()
                val outStream: OutputStream = rawSocket.getOutputStream()

                // 1. SOCKS5 Greet: VER=5, NMETHODS=1, METHOD=0 (No Auth)
                outStream.write(byteArrayOf(0x05, 0x01, 0x00))
                outStream.flush()
                val ver = inStream.read()
                val meth = inStream.read()
                if (ver != 0x05 || meth != 0x00) return@withContext SessionProbeResult(Response())

                // 2. SOCKS5 Connect with ATYP=0x03 (DOMAINNAME) -> Remote proxy resolves DNS
                val hostBytes = host.toByteArray(Charsets.UTF_8)
                val req = ByteArray(4 + 1 + hostBytes.size + 2)
                req[0] = 0x05 // VER
                req[1] = 0x01 // CMD CONNECT
                req[2] = 0x00 // RSV
                req[3] = 0x03 // ATYP DOMAINNAME
                req[4] = hostBytes.size.toByte()
                System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
                req[req.size - 2] = (targetPort shr 8).toByte()
                req[req.size - 1] = (targetPort and 0xFF).toByte()
                outStream.write(req)
                outStream.flush()

                // 3. Read SOCKS5 Response header
                val repVer = inStream.read()
                val repCode = inStream.read()
                if (repVer != 0x05 || repCode != 0x00) return@withContext SessionProbeResult(Response())
                inStream.read() // RSV
                val atyp = inStream.read()
                val skipCount = when (atyp) {
                    0x01 -> 6
                    0x03 -> {
                        val dlen = inStream.read()
                        dlen + 2
                    }
                    0x04 -> 18
                    else -> 0
                }
                var skipped = 0
                while (skipped < skipCount) {
                    val r = inStream.read()
                    if (r < 0) break
                    skipped++
                }

                // 4. If HTTPS, wrap socket with TLS and enforce remote SNI
                val (finalIn, finalOut, sslCloseable) = if (isHttps) {
                    val sslSocket = ((SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(rawSocket, host, targetPort, true)) as javax.net.ssl.SSLSocket
                    activeCloseableRef.set(sslSocket)
                    sslSocket.soTimeout = socketTimeout
                    try {
                        val sslParams = sslSocket.sslParameters
                        sslParams.serverNames = listOf(javax.net.ssl.SNIHostName(host))
                        sslParams.endpointIdentificationAlgorithm = "HTTPS"
                        sslSocket.sslParameters = sslParams
                    } catch (e: Exception) {
                        LogUtil.w(AppConfig.TAG, "Failed to set SNI for $host: ${e.message}")
                    }
                    sslSocket.startHandshake()
                    Triple(sslSocket.getInputStream(), sslSocket.getOutputStream(), sslSocket as java.io.Closeable)
                } else {
                    Triple(inStream, outStream, rawSocket as java.io.Closeable)
                }

                val exchange = executeHttpExchange(
                    inStream = finalIn,
                    outStream = finalOut,
                    parsedUrl = parsedUrl,
                    maxBytes = maxBytes,
                    payload = payload,
                    keepAlive = keepAlive,
                )
                if (keepAlive && exchange.streamAlignedForReuse && !exchange.response.restricted) {
                    handoffSession = KeepAliveSession(
                        port = port,
                        host = host,
                        targetPort = targetPort,
                        rawSocket = rawSocket,
                        closeable = sslCloseable,
                        inStream = finalIn,
                        outStream = finalOut,
                    )
                }
                SessionProbeResult(exchange.response, handoffSession)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (currentCoroutineContext()[Job]?.isCancelled == true) {
                    throw CancellationException("Probe cancelled", e)
                }
                LogUtil.w(AppConfig.TAG, "Hotaru probe failed component=SOCKS operation=$urlString: ${e.message}")
                SessionProbeResult(Response())
            } finally {
                cancelHandle?.dispose()
                if (handoffSession == null) {
                    try { activeCloseableRef.get()?.close() } catch (_: Exception) {}
                    try { rawSocketRef.get()?.close() } catch (_: Exception) {}
                }
            }
        }
    } ?: SessionProbeResult(Response())

    internal suspend fun executeOnSession(
        session: KeepAliveSession,
        urlString: String,
        maxBytes: Int,
        payload: Boolean,
        timeoutMs: Long,
        closeAfter: Boolean,
    ): Response = withTimeoutOrNull(timeoutMs + 350L) {
        withContext(Dispatchers.IO) {
            val parsedUrl = try { URL(urlString) } catch (_: Exception) {
                session.close()
                return@withContext Response()
            }
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    session.close()
                }
            }
            try {
                val socketTimeout = minOf(timeoutMs.toInt(), 6000)
                session.getRawSocket().soTimeout = socketTimeout
                val closeable = session.getCloseable()
                if (closeable is javax.net.ssl.SSLSocket) {
                    closeable.soTimeout = socketTimeout
                }
                val exchange = executeHttpExchange(
                    inStream = session.inStream,
                    outStream = session.outStream,
                    parsedUrl = parsedUrl,
                    maxBytes = maxBytes,
                    payload = payload,
                    keepAlive = !closeAfter,
                )
                if (closeAfter || !exchange.streamAlignedForReuse || exchange.response.restricted) {
                    session.close()
                }
                exchange.response
            } catch (ce: CancellationException) {
                session.close()
                throw ce
            } catch (e: Exception) {
                session.close()
                if (currentCoroutineContext()[Job]?.isCancelled == true) {
                    throw CancellationException("Session probe cancelled", e)
                }
                Response()
            } finally {
                cancelHandle?.dispose()
                if (closeAfter) {
                    session.close()
                }
            }
        }
    } ?: run {
        session.close()
        Response()
    }

    private data class ExchangeResult(
        val response: Response,
        val streamAlignedForReuse: Boolean,
    )

    private fun readHttpLine(inStream: InputStream, maxLen: Int = 256): String? {
        val sb = StringBuilder()
        while (sb.length < maxLen) {
            val b = inStream.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun executeHttpExchange(
        inStream: InputStream,
        outStream: OutputStream,
        parsedUrl: URL,
        maxBytes: Int,
        payload: Boolean,
        keepAlive: Boolean,
    ): ExchangeResult {
        val startNs = System.nanoTime()
        val host = parsedUrl.host
        val path = if (parsedUrl.path.isNullOrEmpty()) "/" else parsedUrl.file
        var statusCode = -1
        var contentType = ""
        var location: String? = null
        var contentLength: Long = -1L
        var isChunked = false
        var serverRequestedClose = false
        var bytes = 0
        val bodyPrefix = StringBuilder()
        var bodyStartNs = startNs
        var warmStartNs = 0L
        var warmStartBytes = 0

        val httpStartNs = System.nanoTime()
        fun buildMeasuredResponse(endNs: Long, partialFailure: Boolean): Response {
            val prefixStr = bodyPrefix.toString()
            val restricted = HotaruHealthPolicy.isRestricted(statusCode, location, prefixStr)
            val elapsedMs = ((endNs - httpStartNs) / 1_000_000L).coerceAtLeast(1L)
            val rawBodyMs = ((endNs - bodyStartNs) / 1_000_000L).coerceAtLeast(10L)
            val floorSmallWireMs = maxOf(rawBodyMs, elapsedMs / 2L).coerceAtLeast(10L)
            val wireElapsedMs = if (warmStartNs > 0L && bytes > warmStartBytes + 32_768) {
                val steadyBytes = bytes - warmStartBytes
                val steadyNs = (endNs - warmStartNs).coerceAtLeast(1_000_000L)
                (((steadyNs.toDouble() / steadyBytes.toDouble()) * bytes.toDouble()) / 1_000_000.0)
                    .toLong()
                    .coerceAtLeast(10L)
            } else {
                floorSmallWireMs
            }
            val isValid = !partialFailure &&
                payload &&
                !restricted &&
                HotaruHealthPolicy.isValidPayload(statusCode, bytes, contentType, prefixStr)
            return Response(
                code = statusCode,
                bytes = bytes,
                elapsedMs = elapsedMs,
                wireElapsedMs = wireElapsedMs,
                validPayload = isValid,
                restricted = restricted,
            )
        }

        return try {
            val rangeHdr = if (payload && maxBytes > 0) "Range: bytes=0-${maxBytes - 1}\r\n" else ""
            val connHdr = if (keepAlive) "keep-alive" else "close"
            val httpReq = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64)\r\n${rangeHdr}Accept: */*\r\nAccept-Encoding: identity\r\nConnection: $connHdr\r\n\r\n"
            outStream.write(httpReq.toByteArray(Charsets.UTF_8))
            outStream.flush()

            val headerBuffer = ByteArray(8192)
            var headerLen = 0
            var headerComplete = false
            while (headerLen < headerBuffer.size) {
                val b = inStream.read()
                if (b < 0) break
                headerBuffer[headerLen++] = b.toByte()
                if (headerLen >= 4 &&
                    headerBuffer[headerLen - 4] == '\r'.code.toByte() &&
                    headerBuffer[headerLen - 3] == '\n'.code.toByte() &&
                    headerBuffer[headerLen - 2] == '\r'.code.toByte() &&
                    headerBuffer[headerLen - 1] == '\n'.code.toByte()
                ) {
                    headerComplete = true
                    break
                }
            }
            if (!headerComplete) {
                return ExchangeResult(Response(), streamAlignedForReuse = false)
            }
            val headers = String(headerBuffer, 0, headerLen, Charsets.UTF_8)
            val statusLine = headers.lineSequence().firstOrNull().orEmpty()
            val parts = statusLine.split(" ")
            statusCode = if (parts.size >= 2) parts[1].toIntOrNull() ?: -1 else -1

            for (line in headers.lines()) {
                val lower = line.lowercase()
                when {
                    lower.startsWith("content-type:") -> contentType = line.substringAfter(":").trim()
                    lower.startsWith("location:") -> location = line.substringAfter(":").trim()
                    lower.startsWith("content-length:") -> {
                        contentLength = line.substringAfter(":").trim().toLongOrNull() ?: -1L
                    }
                    lower.startsWith("transfer-encoding:") && lower.contains("chunked") -> {
                        isChunked = true
                    }
                    lower.startsWith("connection:") && lower.contains("close") -> {
                        serverRequestedClose = true
                    }
                }
            }

            bodyStartNs = System.nanoTime()
            var measuredEndNs = bodyStartNs
            var streamAligned = false
            var partialFailure = false
            if (statusCode == 204 || contentLength == 0L) {
                measuredEndNs = System.nanoTime()
                streamAligned = keepAlive && !serverRequestedClose
            } else if ((statusCode == 200 || statusCode == 206) && maxBytes > 0) {
                val buffer = ByteArray(16_384)
                if (isChunked) {
                    var reachedChunkEof = false
                    var activeChunkRem = 0
                    while (bytes < maxBytes) {
                        val sizeLine = readHttpLine(inStream) ?: run {
                            partialFailure = true
                            break
                        }
                        val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: run {
                            partialFailure = true
                            break
                        }
                        if (chunkSize == 0) {
                            // Consume trailers until blank line.
                            while (true) {
                                val trailer = readHttpLine(inStream) ?: break
                                if (trailer.isEmpty()) break
                            }
                            reachedChunkEof = true
                            break
                        }
                        var chunkRem = chunkSize
                        while (chunkRem > 0 && bytes < maxBytes) {
                            val toRead = minOf(buffer.size, chunkRem, maxBytes - bytes)
                            val count = inStream.read(buffer, 0, toRead)
                            if (count < 0) {
                                partialFailure = true
                                chunkRem = -1
                                break
                            }
                            if (bytes < 16_384) {
                                bodyPrefix.append(String(buffer, 0, minOf(count, 16_384 - bytes), Charsets.UTF_8))
                            }
                            bytes += count
                            chunkRem -= count
                            if (warmStartNs == 0L && maxBytes >= 131_072 && bytes >= 32_768 && bytes < maxBytes) {
                                warmStartNs = System.nanoTime()
                                warmStartBytes = bytes
                            }
                        }
                        if (chunkRem < 0) break
                        if (chunkRem > 0) {
                            activeChunkRem = chunkRem
                            break
                        }
                        // Consume CRLF after chunk payload
                        val cr = inStream.read()
                        val lf = inStream.read()
                        if (cr < 0 || lf < 0) {
                            partialFailure = bytes < maxBytes
                            break
                        }
                    }
                    measuredEndNs = System.nanoTime()
                    // Drain any tiny trailing chunked tail/EOF (<= 8 KiB) AFTER stopping the speed timer
                    // so exact-length chunked responses and small CDN files keep the TLS socket reusable.
                    if (keepAlive && !serverRequestedClose && !partialFailure && !reachedChunkEof && bytes == maxBytes && activeChunkRem <= 8192) {
                        var drained = 0
                        var drainOk = true
                        if (activeChunkRem > 0) {
                            var rem = activeChunkRem
                            while (rem > 0) {
                                val c = inStream.read(buffer, 0, minOf(buffer.size, rem))
                                if (c < 0) {
                                    drainOk = false
                                    break
                                }
                                rem -= c
                                drained += c
                            }
                            if (drainOk) {
                                val cr = inStream.read()
                                val lf = inStream.read()
                                if (cr < 0 || lf < 0) drainOk = false
                            }
                        }
                        while (drainOk && drained <= 8192) {
                            val sizeLine = readHttpLine(inStream) ?: break
                            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                            if (chunkSize == 0) {
                                while (true) {
                                    val trailer = readHttpLine(inStream) ?: break
                                    if (trailer.isEmpty()) break
                                }
                                reachedChunkEof = true
                                break
                            }
                            if (chunkSize > 8192 - drained) break
                            var rem = chunkSize
                            while (rem > 0) {
                                val c = inStream.read(buffer, 0, minOf(buffer.size, rem))
                                if (c < 0) {
                                    drainOk = false
                                    break
                                }
                                rem -= c
                                drained += c
                            }
                            if (!drainOk) break
                            val cr = inStream.read()
                            val lf = inStream.read()
                            if (cr < 0 || lf < 0) break
                        }
                    }
                    streamAligned = keepAlive && !serverRequestedClose && !partialFailure && reachedChunkEof
                } else {
                    val targetRead = if (contentLength > 0L) minOf(maxBytes.toLong(), contentLength).toInt() else maxBytes
                    while (bytes < targetRead) {
                        val count = inStream.read(buffer, 0, minOf(buffer.size, targetRead - bytes))
                        if (count < 0) {
                            partialFailure = true
                            break
                        }
                        if (bytes < 16_384) {
                            bodyPrefix.append(String(buffer, 0, minOf(count, 16_384 - bytes), Charsets.UTF_8))
                        }
                        bytes += count
                        if (warmStartNs == 0L && maxBytes >= 131_072 && bytes >= 32_768 && bytes < maxBytes) {
                            warmStartNs = System.nanoTime()
                            warmStartBytes = bytes
                        }
                    }
                    measuredEndNs = System.nanoTime()
                    var totalConsumed = bytes.toLong()
                    if (keepAlive && !serverRequestedClose && !partialFailure && contentLength > totalConsumed && contentLength - totalConsumed <= 8192L) {
                        var rem = (contentLength - totalConsumed).toInt()
                        while (rem > 0) {
                            val c = inStream.read(buffer, 0, minOf(buffer.size, rem))
                            if (c < 0) break
                            rem -= c
                            totalConsumed += c
                        }
                    }
                    streamAligned = keepAlive && !serverRequestedClose && !partialFailure && contentLength > 0L && totalConsumed == contentLength
                }
            } else {
                measuredEndNs = System.nanoTime()
            }
            ExchangeResult(buildMeasuredResponse(measuredEndNs, partialFailure = partialFailure), streamAligned)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Hotaru probe failed component=SOCKS operation=$parsedUrl: ${e.message}")
            val resp = if (statusCode in listOf(200, 206)) {
                buildMeasuredResponse(System.nanoTime(), partialFailure = true)
            } else {
                Response()
            }
            ExchangeResult(resp, streamAlignedForReuse = false)
        }
    }
}
