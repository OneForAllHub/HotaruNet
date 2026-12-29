package com.v2ray.ang.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HotaruTunnelProbeTest {
    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(out, off, count - off)
            if (n < 0) throw IllegalStateException("EOF")
            off += n
        }
        return out
    }

    @Test fun `whole request timeout returns error response when proxy is unreachable`() = runBlocking {
        val result = HotaruTunnelProbe.request(59999, "https://probe.invalid", 65_536, true, timeoutMs = 1_500L)
        assertEquals(-1, result.code)
        assertEquals(0, result.bytes)
        assertFalse(result.validPayload)
    }

    @Test fun `connectivity returns error quickly when proxy port has no listener`() = runBlocking {
        val result = HotaruTunnelProbe.connectivity(59999, timeoutMs = 1_500L)
        assertEquals(-1, result.code)
    }

    @Test fun `outer cancellation closes a blocked probe socket immediately`() = runBlocking {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val acceptedRef = AtomicReference<java.net.Socket?>(null)
        val acceptor = thread(start = true, isDaemon = true) {
            try {
                acceptedRef.set(server.accept())
                Thread.sleep(15_000)
            } catch (_: Exception) {
            }
        }
        val startedNs = System.nanoTime()
        val result = withTimeoutOrNull(650L) {
            HotaruTunnelProbe.request(
                port = port,
                urlString = "http://example.test/stall-cancel",
                maxBytes = 0,
                payload = false,
                timeoutMs = 10_000L,
            )
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        runCatching { server.close() }
        val accepted = acceptedRef.get()
        val closed = accepted?.let { s ->
            try {
                s.setSoTimeout(500)
                val input = s.getInputStream()
                var reads = 0
                var eof = false
                while (reads < 8) {
                    val b = input.read()
                    reads++
                    if (b < 0) {
                        eof = true
                        break
                    }
                }
                eof
            } catch (_: Exception) {
                true
            }
        } ?: true
        runCatching { accepted?.close() }
        acceptor.interrupt()
        acceptor.join(1_000)
        assertNull(result)
        assertTrue(elapsedMs < 2_500L, "cancelled probe lingered ${elapsedMs}ms")
        assertTrue(closed, "stalled server socket was not closed promptly")
    }

    private fun startMockHttpOverSocks(
        sendBytesBeforeStall: Int,
        stallMs: Long,
        resumeBytes: Int = 0,
    ): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val worker = thread(start = true, isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val greet = readExact(input, 2)
                    readExact(input, greet[1].toInt())
                    output.write(byteArrayOf(0x05, 0x00))
                    output.flush()
                    val req = readExact(input, 4)
                    if (req[3].toInt() == 0x03) {
                        val hostLen = input.read()
                        readExact(input, hostLen + 2)
                    } else {
                        readExact(input, 6)
                    }
                    output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                    output.flush()
                    var matched = 0
                    val terminator = byteArrayOf(13, 10, 13, 10)
                    while (matched < 4) {
                        val b = input.read()
                        if (b < 0) return@use
                        matched = if (b.toByte() == terminator[matched]) matched + 1
                        else if (b.toByte() == 13.toByte()) 1 else 0
                    }
                    output.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/javascript\r\n" +
                            "Content-Length: 3000000\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    output.flush()
                    val chunk = ByteArray(8192) { 'a'.code.toByte() }
                    var sent = 0
                    while (sent < sendBytesBeforeStall) {
                        val n = minOf(chunk.size, sendBytesBeforeStall - sent)
                        output.write(chunk, 0, n)
                        output.flush()
                        sent += n
                    }
                    if (stallMs > 0) Thread.sleep(stallMs)
                    var resumed = 0
                    while (resumeBytes > 0 && resumed < resumeBytes) {
                        val n = minOf(chunk.size, resumeBytes - resumed)
                        output.write(chunk, 0, n)
                        output.flush()
                        resumed += n
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { server.close() }
            }
        }
        return server to worker
    }

    @Test fun `contiguous 64 KiB probe succeeds when full payload streams cleanly`() = runBlocking {
        val (server, worker) = startMockHttpOverSocks(65_536, 0L)
        val res = HotaruTunnelProbe.request(
            port = server.localPort,
            urlString = "http://example.test/full.js",
            maxBytes = 65_536,
            payload = true,
            timeoutMs = 4_000L,
        )
        runCatching { server.close() }
        worker.join(1_000)
        assertTrue(res.validPayload)
        assertEquals(65_536, res.bytes)
    }

    @Test fun `contiguous 64 KiB probe rejects DPI mid-stream cut at 32 KiB`() = runBlocking {
        val (server, worker) = startMockHttpOverSocks(32_768, 5_000L)
        val res = HotaruTunnelProbe.request(
            port = server.localPort,
            urlString = "http://example.test/cut.js",
            maxBytes = 65_536,
            payload = true,
            timeoutMs = 4_500L,
        )
        runCatching { server.close() }
        worker.join(1_000)
        assertFalse(res.validPayload)
    }

    @Test fun `socks5 username password authentication is negotiated and used`() = runBlocking {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val worker = thread(start = true, isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val greet = readExact(input, 2)
                    assertEquals(5, greet[0].toInt())
                    val methods = readExact(input, greet[1].toInt())
                    assertTrue(methods.contains(0x02.toByte()))
                    output.write(byteArrayOf(0x05, 0x02))
                    output.flush()
                    val authVer = input.read()
                    val userLen = input.read()
                    val user = String(readExact(input, userLen), Charsets.UTF_8)
                    val passLen = input.read()
                    val pass = String(readExact(input, passLen), Charsets.UTF_8)
                    val authOk = authVer == 1 && user == "hotaru" && pass == "secret"
                    output.write(byteArrayOf(0x01, if (authOk) 0x00 else 0x01))
                    output.flush()
                    if (!authOk) return@use
                    val req = readExact(input, 4)
                    assertEquals(5, req[0].toInt())
                    assertEquals(0x03, req[3].toInt())
                    val hostLen = input.read()
                    readExact(input, hostLen + 2)
                    output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                    output.flush()
                    var matched = 0
                    val terminator = byteArrayOf(13, 10, 13, 10)
                    while (matched < 4) {
                        val b = input.read()
                        if (b < 0) break
                        matched = if (b.toByte() == terminator[matched]) matched + 1
                        else if (b.toByte() == 13.toByte()) 1 else 0
                    }
                    output.write(
                        "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    )
                    output.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { server.close() }
            }
        }
        val result = HotaruTunnelProbe.request(
            port = port,
            urlString = "http://example.test/generate_204",
            maxBytes = 0,
            payload = false,
            timeoutMs = 2_000L,
            auth = HotaruTunnelProbe.SocksAuth(username = "hotaru", password = "secret"),
        )
        worker.join(3_000)
        assertEquals(204, result.code)
    }
}
