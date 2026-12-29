package com.v2ray.ang.util

import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * OkHttp DNS with a hard-coded fallback for public feed/CDN hosts and a
 * TCP-DNS fallback for arbitrary node hostnames.
 *
 * Some Iranian home routers and mobile ISPs return NXDOMAIN for every external
 * host while raw TCP to public IPs still works. The fallback queries
 * 1.1.1.1/8.8.8.8 over TCP/53, which is reachable in that situation, and keeps
 * the real hostname for TLS SNI/certificate verification.
 */
object HotaruDns : Dns {

    private const val CACHE_TTL_MS = 5 * 60_000L
    private const val DNS_CONNECT_TIMEOUT_MS = 1500
    private const val DNS_READ_TIMEOUT_MS = 2000

    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    private fun ip(vararg octets: Int): ByteArray =
        ByteArray(octets.size) { octets[it].toByte() }

    private fun cdn24() = listOf(ip(104, 16, 179, 112), ip(104, 16, 180, 112))
    private fun fastly() = listOf(
        ip(151, 101, 1, 229),
        ip(151, 101, 65, 229),
        ip(151, 101, 129, 229),
        ip(151, 101, 193, 229),
    )
    private fun githubRaw() = listOf(
        ip(185, 199, 108, 133),
        ip(185, 199, 109, 133),
        ip(185, 199, 110, 133),
        ip(185, 199, 111, 133),
    )

    private val fallbacks: Map<String, List<ByteArray>> by lazy {
        mapOf(
            "cdn.jsdelivr.net" to cdn24(),
            "gcore.jsdelivr.net" to cdn24(),
            "testingcf.jsdelivr.net" to cdn24(),
            "fastly.jsdelivr.net" to fastly(),
            "quantil.jsdelivr.net" to fastly(),
            "raw.githubusercontent.com" to githubRaw(),
            "objects.githubusercontent.com" to githubRaw(),
            "cdn.statically.io" to listOf(ip(104, 20, 35, 99), ip(172, 66, 147, 148)),
            "rawcdn.githack.com" to listOf(ip(188, 114, 96, 3), ip(188, 114, 97, 3)),
            "ghproxy.net" to listOf(ip(5, 135, 5, 132)),
            "api.github.com" to listOf(ip(140, 82, 121, 6)),
            "github.com" to listOf(ip(140, 82, 121, 4)),
        )
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.lowercase()
        val now = System.currentTimeMillis()
        val cached = cache[key]
        if (cached != null && now - cached.first < CACHE_TTL_MS) {
            return cached.second
        }

        val hardcoded = fallbacks[key]?.mapNotNull { bytes ->
            runCatching { InetAddress.getByAddress(hostname, bytes) }.getOrNull()
        }.orEmpty()

        // Try OS/ISP DNS first so global users (and IPv6-only networks) get their fastest
        // local anycast IP, while filtering out poisoned/private sinkhole responses (e.g. 10.10.34.x,
        // 198.18.x.x, 100.64.x.x, fc00::/7) and appending hardcoded IPs as automatic fallback.
        val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
        val cleanSystem = filterCleanAddresses(system)
        if (cleanSystem.isNotEmpty()) {
            val combined = (cleanSystem + hardcoded).distinctBy { it.hostAddress }
            cache[key] = now to combined
            return combined
        }

        if (hardcoded.isNotEmpty()) {
            cache[key] = now to hardcoded
            return hardcoded
        }

        val resolved = filterCleanAddresses(resolveViaTcpDns(hostname))
        val all = (resolved + cleanSystem).distinctBy { it.hostAddress }
        if (all.isNotEmpty()) {
            cache[key] = now to all
            return all
        }
        if (system.isNotEmpty()) return system
        throw UnknownHostException(hostname)
    }

    internal fun isSuspiciousAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isSiteLocalAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // RFC 6598 CGNAT (100.64.0.0/10) and RFC 2544 / FakeDNS (198.18.0.0/15)
            if (b0 == 100 && (b1 and 0xC0) == 64) return true
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        } else if (bytes.size == 16) {
            // RFC 4193 IPv6 Unique Local Address (fc00::/7)
            if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
        }
        return false
    }

    internal fun filterCleanAddresses(addresses: List<InetAddress>): List<InetAddress> =
        addresses.filterNot(::isSuspiciousAddress)

    private fun resolveViaTcpDns(
        hostname: String,
        connectTimeoutMs: Int = DNS_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DNS_READ_TIMEOUT_MS,
    ): List<InetAddress> {
        for (server in listOf("1.1.1.1", "8.8.8.8", "8.8.4.4")) {
            val result = runCatching { queryTcp(hostname, server, connectTimeoutMs, readTimeoutMs) }
                .getOrDefault(emptyList())
            if (result.isNotEmpty()) return result
        }
        return emptyList()
    }

    private fun queryTcp(
        hostname: String,
        server: String,
        connectTimeoutMs: Int = DNS_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DNS_READ_TIMEOUT_MS,
    ): List<InetAddress> {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(server, 53), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val query = buildQuery(hostname)
            val out = socket.getOutputStream()
            out.write((query.size shr 8) and 0xFF)
            out.write(query.size and 0xFF)
            out.write(query)
            out.flush()

            val input = socket.getInputStream()
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) return emptyList()
            val length = (hi shl 8) or lo
            if (length <= 0 || length > 8192) return emptyList()
            val response = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(response, read, length - read)
                if (n <= 0) break
                read += n
            }
            if (read != length) return emptyList()
            parseAnswers(response)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun buildQuery(hostname: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (label in hostname.trim('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return ByteArray(0)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun skipName(data: ByteArray, start: Int): Int {
        var i = start
        while (i < data.size) {
            val len = data[i].toInt() and 0xFF
            if (len == 0) return i + 1
            if ((len and 0xC0) == 0xC0) return i + 2
            i += 1 + len
        }
        return i
    }

    private fun parseAnswers(data: ByteArray): List<InetAddress> {
        if (data.size < 12) return emptyList()
        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val anCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        var offset = 12
        repeat(qdCount) {
            offset = skipName(data, offset) + 4
        }
        val result = mutableListOf<InetAddress>()
        repeat(anCount) {
            offset = skipName(data, offset)
            if (offset + 10 > data.size) return result
            val type = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val rdLength = ((data[offset + 8].toInt() and 0xFF) shl 8) or (data[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLength > data.size) return result
            if (type == 1 && rdLength == 4) {
                val address = data.copyOfRange(offset, offset + 4)
                runCatching { InetAddress.getByAddress(address) }.getOrNull()?.let { result.add(it) }
            }
            offset += rdLength
        }
        return result
    }
}
