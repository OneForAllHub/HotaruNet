package com.v2ray.ang.core

import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.roundToLong

enum class SpeedtestPhase {
    IDLE,
    PING,
    DOWNLOAD,
    UPLOAD,
    DONE,
    ERROR,
}

data class SpeedtestState(
    val phase: SpeedtestPhase = SpeedtestPhase.IDLE,
    val progress: Float = 0f,
    val liveMbps: Double = 0.0,
    val pingMs: Long = 0L,
    val downloadMbps: Double = 0.0,
    val uploadMbps: Double = 0.0,
    val errorMessage: String? = null,
)

/**
 * In-app live tunnel speedtest (Ping -> Download -> Upload).
 * Routes 100% of traffic through the active core's local SOCKS5 inbound (127.0.0.1:socksPort)
 * using ATYP=0x03 (DOMAINNAME) so DNS and payloads never bypass the VPN tunnel.
 */
object HotaruTunnelSpeedtest {
    private const val TAG = "HotaruSpeedtest"
    private const val DOWNLOAD_TARGET_BYTES = 8 * 1024 * 1024 // 8 MiB
    private const val DOWNLOAD_DURATION_CAP_MS = 7_500L
    private const val UPLOAD_DURATION_CAP_MS = 7_500L
    private const val SOCKET_TIMEOUT_MS = 12_000
    private const val CONNECT_TIMEOUT_MS = 5_000

    internal fun calculateMbps(bytes: Long, elapsedMs: Long): Double {
        if (bytes <= 0L || elapsedMs <= 0L) return 0.0
        return (bytes.toDouble() * 8.0) / (elapsedMs.toDouble() / 1000.0) / 1_000_000.0
    }

    internal fun medianLong(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            ((sorted[mid - 1] + sorted[mid]) / 2.0).roundToLong()
        }
    }

    internal fun parseHttpStatusCode(headers: String): Int {
        val statusLine = headers.lineSequence().firstOrNull().orEmpty()
        val parts = statusLine.trim().split(Regex("\\s+"))
        return if (parts.size >= 2) parts[1].toIntOrNull() ?: -1 else -1
    }

    internal fun parseContentLength(headers: String): Long {
        for (line in headers.lines()) {
            if (line.lowercase().startsWith("content-length:")) {
                return line.substringAfter(":").trim().toLongOrNull() ?: -1L
            }
        }
        return -1L
    }

    internal fun isConnectionClose(headers: String): Boolean {
        for (line in headers.lines()) {
            val lower = line.lowercase()
            if (lower.startsWith("connection:") && lower.contains("close")) {
                return true
            }
        }
        return false
    }

    private data class SocksTlsSocket(
        val rawSocket: Socket,
        val sslSocket: SSLSocket,
        val inStream: InputStream,
        val outStream: OutputStream,
    ) : java.io.Closeable {
        override fun close() {
            try { sslSocket.close() } catch (_: Exception) {}
            try { rawSocket.close() } catch (_: Exception) {}
        }
    }

    private fun openSocks5Tls(socksPort: Int, host: String, port: Int = 443): SocksTlsSocket {
        val rawSocket = Socket()
        rawSocket.soTimeout = SOCKET_TIMEOUT_MS
        rawSocket.connect(InetSocketAddress("127.0.0.1", socksPort), CONNECT_TIMEOUT_MS)
        try {
            val inStream = rawSocket.getInputStream()
            val outStream = rawSocket.getOutputStream()

            // SOCKS5 Greeting
            outStream.write(byteArrayOf(0x05, 0x01, 0x00))
            outStream.flush()
            val ver = inStream.read()
            val meth = inStream.read()
            if (ver != 0x05 || meth != 0x00) {
                throw IllegalStateException("SOCKS5 handshake rejected ($ver/$meth)")
            }

            // SOCKS5 Connect with ATYP=0x03 (remote DNS via tunnel)
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            val req = ByteArray(4 + 1 + hostBytes.size + 2)
            req[0] = 0x05
            req[1] = 0x01
            req[2] = 0x00
            req[3] = 0x03
            req[4] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
            req[req.size - 2] = (port shr 8).toByte()
            req[req.size - 1] = (port and 0xFF).toByte()
            outStream.write(req)
            outStream.flush()

            val repVer = inStream.read()
            val repCode = inStream.read()
            if (repVer != 0x05 || repCode != 0x00) {
                throw IllegalStateException("SOCKS5 connect failed ($repCode)")
            }
            inStream.read() // RSV
            val atyp = inStream.read()
            val skipCount = when (atyp) {
                0x01 -> 6
                0x03 -> inStream.read().coerceAtLeast(0) + 2
                0x04 -> 18
                else -> 0
            }
            repeat(skipCount) {
                if (inStream.read() < 0) return@repeat
            }

            val sslSocket = ((SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSocket, host, port, true)) as SSLSocket
            sslSocket.soTimeout = SOCKET_TIMEOUT_MS
            try {
                val sslParams = sslSocket.sslParameters
                sslParams.serverNames = listOf(SNIHostName(host))
                sslParams.endpointIdentificationAlgorithm = "HTTPS"
                sslSocket.sslParameters = sslParams
            } catch (_: Exception) {
            }
            sslSocket.startHandshake()

            return SocksTlsSocket(
                rawSocket = rawSocket,
                sslSocket = sslSocket,
                inStream = sslSocket.getInputStream(),
                outStream = sslSocket.getOutputStream(),
            )
        } catch (e: Exception) {
            try { rawSocket.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun readHttpHeaders(inStream: InputStream): String? {
        val buf = ByteArray(8192)
        var len = 0
        while (len < buf.size) {
            val b = inStream.read()
            if (b < 0) return if (len == 0) null else String(buf, 0, len, Charsets.UTF_8)
            buf[len++] = b.toByte()
            if (len >= 4 &&
                buf[len - 4] == '\r'.code.toByte() &&
                buf[len - 3] == '\n'.code.toByte() &&
                buf[len - 2] == '\r'.code.toByte() &&
                buf[len - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, len, Charsets.UTF_8)
            }
        }
        return String(buf, 0, len, Charsets.UTF_8)
    }

    private fun drainBody(inStream: InputStream, contentLength: Long) {
        val buf = ByteArray(4096)
        if (contentLength > 0L) {
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val n = inStream.read(buf, 0, toRead)
                if (n <= 0) break
                remaining -= n
            }
        }
    }

    fun runSpeedtest(socksPort: Int): Flow<SpeedtestState> = flow {
        val activeSocketRef = AtomicReference<SocksTlsSocket?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                try { activeSocketRef.get()?.close() } catch (_: Exception) {}
            }
        }

        try {
            var currentPingMs = 0L
            var currentDownloadMbps = 0.0
            var currentUploadMbps = 0.0

            // ==================== PHASE 1: PING ====================
            emit(SpeedtestState(phase = SpeedtestPhase.PING, progress = 0.08f))
            val pingHosts = listOf(
                "cp.cloudflare.com" to "/generate_204",
                "www.gstatic.com" to "/generate_204",
            )
            val rtts = mutableListOf<Long>()
            var pingHostUsed = pingHosts[0]
            var pingSock: SocksTlsSocket? = null

            for (candidate in pingHosts) {
                try {
                    val s = openSocks5Tls(socksPort, candidate.first, 443)
                    pingSock = s
                    activeSocketRef.set(s)
                    pingHostUsed = candidate
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    LogUtil.w(TAG, "Ping connect failed for ${candidate.first}: ${e.message}")
                }
            }

            if (pingSock != null) {
                try {
                    val attempts = 4
                    for (i in 0 until attempts) {
                        val s = pingSock ?: openSocks5Tls(socksPort, pingHostUsed.first, 443).also {
                            pingSock = it
                            activeSocketRef.set(it)
                        }
                        val reqStr = "GET ${pingHostUsed.second} HTTP/1.1\r\n" +
                            "Host: ${pingHostUsed.first}\r\n" +
                            "User-Agent: HotaruNet-Speedtest/1.0\r\n" +
                            "Connection: keep-alive\r\n\r\n"
                        val t0 = System.nanoTime()
                        s.outStream.write(reqStr.toByteArray(Charsets.UTF_8))
                        s.outStream.flush()
                        val hdrs = readHttpHeaders(s.inStream)
                        val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        if (hdrs != null) {
                            val code = parseHttpStatusCode(hdrs)
                            val cl = parseContentLength(hdrs)
                            if (cl > 0) drainBody(s.inStream, cl)
                            if (code in 200..299) {
                                // Skip first warm-up sample if we have multiple, or keep all if needed
                                if (i > 0 || attempts == 1) {
                                    rtts.add(rttMs)
                                } else if (rtts.isEmpty()) {
                                    // Keep as fallback if later requests fail
                                    rtts.add(rttMs)
                                }
                                currentPingMs = if (rtts.size > 1) medianLong(rtts.drop(1)) else rtts.first()
                                emit(
                                    SpeedtestState(
                                        phase = SpeedtestPhase.PING,
                                        progress = ((i + 1).toFloat() / attempts.toFloat()).coerceIn(0.15f, 1f),
                                        pingMs = currentPingMs,
                                    )
                                )
                            }
                            if (isConnectionClose(hdrs)) {
                                s.close()
                                pingSock = null
                            }
                        } else {
                            s.close()
                            pingSock = null
                        }
                    }
                    if (rtts.size > 1) {
                        currentPingMs = medianLong(rtts.drop(1))
                    }
                } finally {
                    pingSock?.close()
                    activeSocketRef.set(null)
                }
            }

            if (currentPingMs <= 0L) {
                emit(
                    SpeedtestState(
                        phase = SpeedtestPhase.ERROR,
                        errorMessage = "Tunnel ping failed",
                    )
                )
                return@flow
            }

            // ==================== PHASE 2: DOWNLOAD ====================
            emit(
                SpeedtestState(
                    phase = SpeedtestPhase.DOWNLOAD,
                    progress = 0.03f,
                    pingMs = currentPingMs,
                )
            )

            val downloadTargets = listOf(
                "https://speed.cloudflare.com/__down?bytes=$DOWNLOAD_TARGET_BYTES",
                "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js",
                "https://ajax.googleapis.com/ajax/libs/threejs/r84/three.min.js",
            )
            var downloadOk = false
            var bestDownloadMbps = 0.0
            for (urlStr in downloadTargets) {
                var dlSock: SocksTlsSocket? = null
                try {
                    val parsed = URL(urlStr)
                    val host = parsed.host
                    val path = if (parsed.file.isNullOrEmpty()) "/" else parsed.file
                    dlSock = openSocks5Tls(socksPort, host, 443)
                    activeSocketRef.set(dlSock)

                    val reqStr = "GET $path HTTP/1.1\r\n" +
                        "Host: $host\r\n" +
                        "User-Agent: HotaruNet-Speedtest/1.0\r\n" +
                        "Accept: */*\r\n" +
                        "Accept-Encoding: identity\r\n" +
                        "Connection: close\r\n\r\n"
                    dlSock.outStream.write(reqStr.toByteArray(Charsets.UTF_8))
                    dlSock.outStream.flush()

                    val hdrs = readHttpHeaders(dlSock.inStream) ?: continue
                    val code = parseHttpStatusCode(hdrs)
                    if (code !in 200..299) continue
                    val contentLength = parseContentLength(hdrs)
                    val expectedBytes = if (contentLength > 0L) contentLength else DOWNLOAD_TARGET_BYTES.toLong()

                    val buf = ByteArray(16 * 1024)
                    val startNs = System.nanoTime()
                    var lastEmitNs = startNs
                    var totalBytes = 0L

                    try {
                        while (true) {
                            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            if (elapsedMs >= DOWNLOAD_DURATION_CAP_MS) break
                            if (contentLength > 0L && totalBytes >= contentLength) break

                            val maxRead = if (contentLength > 0L) {
                                minOf(buf.size.toLong(), contentLength - totalBytes).toInt()
                            } else {
                                buf.size
                            }
                            val n = dlSock.inStream.read(buf, 0, maxRead)
                            if (n <= 0) break
                            totalBytes += n

                            val nowNs = System.nanoTime()
                            val nowElapsedMs = ((nowNs - startNs) / 1_000_000L).coerceAtLeast(1L)
                            if (nowNs - lastEmitNs >= 140_000_000L && nowElapsedMs >= 120L) {
                                lastEmitNs = nowNs
                                val mbps = calculateMbps(totalBytes, nowElapsedMs)
                                val displayMbps = maxOf(mbps, bestDownloadMbps)
                                currentDownloadMbps = displayMbps
                                val timeProg = nowElapsedMs.toFloat() / DOWNLOAD_DURATION_CAP_MS.toFloat()
                                val byteProg = totalBytes.toFloat() / expectedBytes.toFloat()
                                emit(
                                    SpeedtestState(
                                        phase = SpeedtestPhase.DOWNLOAD,
                                        progress = maxOf(timeProg, byteProg).coerceIn(0.05f, 0.98f),
                                        liveMbps = displayMbps,
                                        pingMs = currentPingMs,
                                        downloadMbps = displayMbps,
                                    )
                                )
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        LogUtil.w(TAG, "Download stream ended early ($urlStr): ${e.message}")
                    }

                    val finalElapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    if (totalBytes > 0L) {
                        val mbps = calculateMbps(totalBytes, finalElapsedMs)
                        if (mbps > bestDownloadMbps) {
                            bestDownloadMbps = mbps
                        }
                        currentDownloadMbps = bestDownloadMbps
                        downloadOk = true
                        val stalledSample = totalBytes < 64L * 1024L && urlStr != downloadTargets.last()
                        if (!stalledSample) {
                            emit(
                                SpeedtestState(
                                    phase = SpeedtestPhase.DOWNLOAD,
                                    progress = 1f,
                                    liveMbps = currentDownloadMbps,
                                    pingMs = currentPingMs,
                                    downloadMbps = currentDownloadMbps,
                                )
                            )
                            break
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    LogUtil.w(TAG, "Download attempt failed ($urlStr): ${e.message}")
                } finally {
                    dlSock?.close()
                    activeSocketRef.set(null)
                }
            }
            if (downloadOk && currentDownloadMbps > 0.0) {
                emit(
                    SpeedtestState(
                        phase = SpeedtestPhase.DOWNLOAD,
                        progress = 1f,
                        liveMbps = currentDownloadMbps,
                        pingMs = currentPingMs,
                        downloadMbps = currentDownloadMbps,
                    )
                )
            }

            if (!downloadOk) {
                emit(
                    SpeedtestState(
                        phase = SpeedtestPhase.ERROR,
                        pingMs = currentPingMs,
                        errorMessage = "Download test failed",
                    )
                )
                return@flow
            }

            // ==================== PHASE 3: UPLOAD ====================
            emit(
                SpeedtestState(
                    phase = SpeedtestPhase.UPLOAD,
                    progress = 0.03f,
                    pingMs = currentPingMs,
                    downloadMbps = currentDownloadMbps,
                )
            )

            val uploadTargets = listOf(
                "speed.cloudflare.com" to "/__up",
                "postman-echo.com" to "/post",
            )
            var uploadTargetIdx = 0
            val tinyChunk = ByteArray(16 * 1024) { 0x5A }
            val smallChunk = ByteArray(64 * 1024) { 0x5A }
            val medChunk = ByteArray(256 * 1024) { 0x5A }
            val largeChunk = ByteArray(512 * 1024) { 0x5A }
            var upSock: SocksTlsSocket? = null
            var uploadedBytes = 0L
            val uploadStartNs = System.nanoTime()
            var chunkIndex = 0
            var retriedFirstChunk = false

            try {
                while (true) {
                    val elapsedMs = (System.nanoTime() - uploadStartNs) / 1_000_000L
                    if (chunkIndex > 0 && elapsedMs >= UPLOAD_DURATION_CAP_MS) break
                    if (chunkIndex >= 12) break

                    val (uploadHost, uploadPath) = uploadTargets[uploadTargetIdx]
                    val payload = when {
                        chunkIndex == 0 -> tinyChunk
                        chunkIndex == 1 -> smallChunk
                        chunkIndex == 2 -> medChunk
                        else -> largeChunk
                    }
                    try {
                        val s = upSock ?: openSocks5Tls(socksPort, uploadHost, 443).also {
                            upSock = it
                            activeSocketRef.set(it)
                        }

                        val reqHeaders = "POST $uploadPath HTTP/1.1\r\n" +
                            "Host: $uploadHost\r\n" +
                            "User-Agent: HotaruNet-Speedtest/1.0\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "Connection: keep-alive\r\n\r\n"

                        val chunkStartNs = System.nanoTime()
                        s.outStream.write(reqHeaders.toByteArray(Charsets.UTF_8))
                        // Write in 32 KiB slices so cancellation is responsive
                        var offset = 0
                        while (offset < payload.size) {
                            val slice = minOf(32 * 1024, payload.size - offset)
                            s.outStream.write(payload, offset, slice)
                            offset += slice
                        }
                        s.outStream.flush()

                        val hdrs = readHttpHeaders(s.inStream)
                        if (hdrs == null) {
                            s.close()
                            upSock = null
                            if (chunkIndex == 0 && !retriedFirstChunk) {
                                retriedFirstChunk = true
                                continue
                            }
                            break
                        }
                        val code = parseHttpStatusCode(hdrs)
                        val cl = parseContentLength(hdrs)
                        if (cl > 0) drainBody(s.inStream, cl)
                        if (isConnectionClose(hdrs)) {
                            s.close()
                            upSock = null
                        }

                        if (code in 200..299) {
                            uploadedBytes += payload.size.toLong()
                            val totalElapsedMs = ((System.nanoTime() - uploadStartNs) / 1_000_000L).coerceAtLeast(1L)
                            val chunkElapsedMs = ((System.nanoTime() - chunkStartNs) / 1_000_000L).coerceAtLeast(1L)
                            val mbps = calculateMbps(uploadedBytes, totalElapsedMs)
                            val instantMbps = calculateMbps(payload.size.toLong(), chunkElapsedMs)
                            currentUploadMbps = if (chunkIndex == 0) instantMbps else mbps
                            val prog = (totalElapsedMs.toFloat() / UPLOAD_DURATION_CAP_MS.toFloat()).coerceIn(0.08f, 0.98f)
                            emit(
                                SpeedtestState(
                                    phase = SpeedtestPhase.UPLOAD,
                                    progress = prog,
                                    liveMbps = currentUploadMbps,
                                    pingMs = currentPingMs,
                                    downloadMbps = currentDownloadMbps,
                                    uploadMbps = currentUploadMbps,
                                )
                            )
                        } else if (chunkIndex == 0 && !retriedFirstChunk) {
                            s.close()
                            upSock = null
                            retriedFirstChunk = true
                            continue
                        } else {
                            break
                        }
                        chunkIndex++
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        LogUtil.w(TAG, "Upload chunk $chunkIndex failed ($uploadHost): ${e.message}")
                        upSock?.close()
                        upSock = null
                        if (chunkIndex == 0 && uploadTargetIdx + 1 < uploadTargets.size) {
                            uploadTargetIdx++
                            retriedFirstChunk = false
                            continue
                        }
                        if (chunkIndex == 0 && !retriedFirstChunk) {
                            retriedFirstChunk = true
                            continue
                        }
                        break
                    }
                }
            } finally {
                upSock?.close()
                activeSocketRef.set(null)
            }

            if (uploadedBytes <= 0L) {
                emit(
                    SpeedtestState(
                        phase = SpeedtestPhase.ERROR,
                        pingMs = currentPingMs,
                        downloadMbps = currentDownloadMbps,
                        errorMessage = "Upload test failed",
                    )
                )
                return@flow
            }

            // ==================== PHASE 4: DONE ====================
            emit(
                SpeedtestState(
                    phase = SpeedtestPhase.DONE,
                    progress = 1f,
                    liveMbps = currentDownloadMbps,
                    pingMs = currentPingMs,
                    downloadMbps = currentDownloadMbps,
                    uploadMbps = currentUploadMbps,
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            LogUtil.w(TAG, "Speedtest failed: ${e.message}")
            emit(
                SpeedtestState(
                    phase = SpeedtestPhase.ERROR,
                    errorMessage = e.message ?: "Speedtest failed",
                )
            )
        } finally {
            cancelHandle?.dispose()
            try { activeSocketRef.get()?.close() } catch (_: Exception) {}
        }
    }.flowOn(Dispatchers.IO)
}
