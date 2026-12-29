package com.v2ray.ang.handler

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.fmt.FmtBase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * On-Device Dedicated Cloudflare WARP / WireGuard / MASQUE (H3 & H2) / WARP-in-WARP Engine.
 * Features a real WireGuard Noise_IKpsk2 Handshake RTT scanner, QUIC Version Negotiation RTT
 * scanner, and TCP 443 RTT scanner to find the fastest unblocked Cloudflare Anycast egress
 * path on Iranian networks.
 */
object HotaruWarpManager {
    private const val TAG = "HotaruWarpManager"
    const val MMKV_WARP_GUID = "hotaru_warp_profile_guid"
    private const val MMKV_WARP_PRIV_KEY = "hotaru_warp_priv_key"
    private const val MMKV_WARP_CLIENT_ID = "hotaru_warp_client_id"
    private const val MMKV_WARP_IPV4 = "hotaru_warp_ipv4"
    private const val MMKV_WARP_IPV6 = "hotaru_warp_ipv6"

    const val MMKV_MASQUE_GUID = "hotaru_masque_profile_guid"
    const val MMKV_MASQUE_H2_GUID = "hotaru_masque_h2_profile_guid"
    const val MMKV_WARP_IN_WARP_GUID = "hotaru_warp_in_warp_profile_guid"
    private const val MMKV_MASQUE_PRIV_KEY = "hotaru_masque_priv_key"
    private const val MMKV_MASQUE_PEER_PUB_KEY = "hotaru_masque_peer_pub_key"
    private const val MMKV_MASQUE_IPV4 = "hotaru_masque_ipv4"
    private const val MMKV_MASQUE_IPV6 = "hotaru_masque_ipv6"
    private const val MMKV_WARP_REG_COOLDOWN_UNTIL = "hotaru_warp_reg_cooldown_until_ms"
    private const val WARP_REG_COOLDOWN_MS = 10 * 60 * 1000L
    private const val MMKV_MASQUE_H3_CACHED_EP = "hotaru_masque_h3_cached_ep"
    private const val MMKV_MASQUE_H2_CACHED_EP = "hotaru_masque_h2_cached_ep"
    private const val MASQUE_CACHE_TTL_MS = 10 * 60 * 1000L

    private val MASQUE_SCOUT_PREFIXES = listOf("162.159.198", "162.159.197")
    private val MASQUE_H3_SCOUT_PORTS = listOf(443, 500, 1701, 4500, 4443, 8095, 8443)

    private val cachedMasqueH3ByNet = java.util.concurrent.ConcurrentHashMap<String, Triple<String, Int, Long>>()
    private val cachedMasqueH2ByNet = java.util.concurrent.ConcurrentHashMap<String, Triple<String, Int, Long>>()

    internal fun sanitizeNetworkKey(networkKey: String?): String {
        val clean = networkKey?.trim()?.lowercase()?.replace(Regex("[^a-z0-9._-]"), "_").orEmpty()
        return if (clean.isEmpty()) "default" else clean.take(48)
    }

    internal fun loadCachedMasqueEndpoint(
        isH3: Boolean,
        networkKey: String = "default",
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<String, Int>? {
        val normNet = sanitizeNetworkKey(networkKey)
        val memMap = if (isH3) cachedMasqueH3ByNet else cachedMasqueH2ByNet
        val mem = memMap[normNet]
        if (mem != null && nowMs - mem.third in 0..MASQUE_CACHE_TTL_MS) {
            return mem.first to mem.second
        }
        val baseKey = if (isH3) MMKV_MASQUE_H3_CACHED_EP else MMKV_MASQUE_H2_CACHED_EP
        val raw = runCatching { MmkvManager.decodeSettingsString("${baseKey}_$normNet") }.getOrNull().orEmpty()
        val parts = raw.split("|")
        if (parts.size == 3) {
            val host = parts[0].trim()
            val port = parts[1].toIntOrNull()
            val ts = parts[2].toLongOrNull()
            if (host.isNotEmpty() && port != null && port in 1..65535 && ts != null && nowMs - ts in 0..MASQUE_CACHE_TTL_MS) {
                memMap[normNet] = Triple(host, port, ts)
                return host to port
            }
        }
        return null
    }

    internal fun saveCachedMasqueEndpoint(
        ep: Pair<String, Int>,
        isH3: Boolean,
        networkKey: String = "default",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val normNet = sanitizeNetworkKey(networkKey)
        val entry = Triple(ep.first, ep.second, nowMs)
        val memMap = if (isH3) cachedMasqueH3ByNet else cachedMasqueH2ByNet
        memMap[normNet] = entry
        val baseKey = if (isH3) MMKV_MASQUE_H3_CACHED_EP else MMKV_MASQUE_H2_CACHED_EP
        runCatching { MmkvManager.encodeSettings("${baseKey}_$normNet", "${ep.first}|${ep.second}|$nowMs") }
    }

    /**
     * Generates a broad-range Cloudflare MASQUE HTTP/3 UDP scout pool combining curated seeds
     * with randomized IPs across `162.159.198.1..254` and `162.159.197.1..254`.
     */
    internal fun generateMasqueH3ScoutPool(
        sampleCount: Int = 24,
        cachedWinner: Pair<String, Int>? = null,
    ): List<Pair<String, Int>> {
        val out = LinkedHashSet<Pair<String, Int>>()
        if (cachedWinner != null) out.add(cachedWinner)
        out.addAll(CLEAN_MASQUE_ENDPOINTS.take(4))
        val target = sampleCount.coerceAtLeast(out.size)
        val rng = SecureRandom()
        var attempts = 0
        while (out.size < target && attempts < target * 4) {
            attempts++
            val prefix = MASQUE_SCOUT_PREFIXES[rng.nextInt(MASQUE_SCOUT_PREFIXES.size)]
            val octet = 1 + rng.nextInt(254)
            val port = MASQUE_H3_SCOUT_PORTS[rng.nextInt(MASQUE_H3_SCOUT_PORTS.size)]
            out.add("$prefix.$octet" to port)
        }
        return out.toList()
    }

    /**
     * Generates a broad-range Cloudflare MASQUE HTTP/2-over-TCP (443) scout pool across
     * `162.159.198.1..254` and `162.159.197.1..254`.
     */
    internal fun generateMasqueH2ScoutPool(
        sampleCount: Int = 16,
        cachedWinner: Pair<String, Int>? = null,
    ): List<Pair<String, Int>> {
        val out = LinkedHashSet<Pair<String, Int>>()
        if (cachedWinner != null) out.add(cachedWinner)
        out.addAll(CLEAN_MASQUE_H2_ENDPOINTS)
        val target = sampleCount.coerceAtLeast(out.size)
        val rng = SecureRandom()
        var attempts = 0
        while (out.size < target && attempts < target * 4) {
            attempts++
            val prefix = MASQUE_SCOUT_PREFIXES[rng.nextInt(MASQUE_SCOUT_PREFIXES.size)]
            val octet = 1 + rng.nextInt(254)
            out.add("$prefix.$octet" to 443)
        }
        return out.toList()
    }

    private fun isRegistrationInCooldown(nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = MmkvManager.decodeSettingsString(MMKV_WARP_REG_COOLDOWN_UNTIL)?.toLongOrNull() ?: 0L
        return until > nowMs
    }

    private fun markRegistrationCooldown(nowMs: Long = System.currentTimeMillis()) {
        MmkvManager.encodeSettings(MMKV_WARP_REG_COOLDOWN_UNTIL, (nowMs + WARP_REG_COOLDOWN_MS).toString())
    }

    const val WARP_PEER_PUBLIC_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

    // Pre-provisioned fallback credentials in case api.cloudflareclient.com is DNS poisoned or blocked
    private const val FALLBACK_PRIV_KEY = "QLRIGCkOEK9cjH8rnKgzy3Mrz0DA0X5CM+4TU9FizHg="
    private const val FALLBACK_PUB_KEY = "5fdt0ewe9+qnrIaw8P1NAjBUFGkVc+xIYkcNKUwsLSA="
    private const val FALLBACK_CLIENT_ID = "aMjr"
    private const val FALLBACK_IPV4 = "172.16.0.2"
    private const val FALLBACK_IPV6 = "2606:4700:110:8537:935:592f:f6d7:1087"

    // Pre-provisioned live-verified Cloudflare MASQUE (warp_enabled=true) fallback credentials
    private const val FALLBACK_MASQUE_PRIV_KEY =
        "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgwFTHK6DYigD7pw1sE9SoVnslb4M20XfBxwMNoAol/26hRANCAAQtWfe10MgaoSIAXy+GSf5P3ifdQkjNFJ8TyJ9VVNIygK5O8FZaUmksh0XHDy6aEX1DVSBxjhpecmz5GGjQjiqv"
    private const val FALLBACK_MASQUE_PEER_PUB_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIaU7MToJm9NKp8YfGxR6r+/h4mcG7SxI8tsW8OR1A5tv/zCzVbCRRh2t87/kxnP6lAy0lkr7qYwu+ox+k3dr6w=="
    private const val FALLBACK_MASQUE_IPV4 = "172.16.0.2/32"
    private const val FALLBACK_MASQUE_IPV6 = "2606:4700:110:8bc5:9210:9dd4:d3f0:e3a"

    // Clean Anycast Cloudflare MASQUE HTTP/3 UDP endpoints
    val CLEAN_MASQUE_ENDPOINTS = listOf(
        Pair("162.159.198.1", 443),
        Pair("162.159.198.2", 500),
        Pair("162.159.198.1", 4500),
        Pair("162.159.198.2", 1701),
        Pair("162.159.198.1", 8095),
        Pair("162.159.198.1", 8443),
        Pair("162.159.198.1", 4443),
        Pair("162.159.198.2", 443),
    )

    // Clean Anycast Cloudflare MASQUE HTTP/2-over-TCP (443) endpoints for UDP-blocked networks
    // (162.159.198.2 and 162.159.197.2 serve CN=masque.cloudflareclient.com; .1 serves non-MASQUE 530)
    val CLEAN_MASQUE_H2_ENDPOINTS = listOf(
        Pair("162.159.198.2", 443),
        Pair("162.159.197.2", 443),
        Pair("162.159.198.1", 443),
    )

    // Clean Anycast Cloudflare IPs for Iran (MCI, Irancell, Wi-Fi) prioritizing non-2408 unblocked ports
    val CLEAN_WARP_ENDPOINTS = listOf(
        Pair("162.159.195.8", 8854),
        Pair("188.114.99.100", 1014),
        Pair("162.159.195.1", 500),
        Pair("188.114.99.1", 4500),
        Pair("188.114.96.1", 894),
        Pair("188.114.97.1", 1074),
        Pair("188.114.98.1", 1194),
        Pair("162.159.192.3", 854),
        Pair("188.114.96.3", 908),
        Pair("188.114.97.2", 894),
        Pair("162.159.195.3", 4500),
        Pair("162.159.193.5", 1074),
        Pair("162.159.192.5", 500),
        Pair("188.114.96.7", 1074),
        Pair("188.114.97.8", 854),
        Pair("188.114.98.5", 908),
        Pair("162.159.195.9", 894),
        Pair("162.159.192.1", 2408),
    )

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .build()
    }

    // --- Pure-Kotlin RFC 7693 BLAKE2s (for WireGuard Noise_IKpsk2 & MAC1) ---
    private val BLAKE2S_IV = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19
    )
    private val BLAKE2S_SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0)
    )

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun blake2sCompress(h: IntArray, block: ByteArray, t: Long, last: Boolean) {
        val m = IntArray(16) { i -> leInt(block, i * 4) }
        val v = IntArray(16)
        System.arraycopy(h, 0, v, 0, 8)
        System.arraycopy(BLAKE2S_IV, 0, v, 8, 8)
        v[12] = v[12] xor t.toInt()
        v[13] = v[13] xor (t ushr 32).toInt()
        if (last) v[14] = v[14].inv()

        fun g(a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
            v[a] = v[a] + v[b] + x
            v[d] = Integer.rotateRight(v[d] xor v[a], 16)
            v[c] = v[c] + v[d]
            v[b] = Integer.rotateRight(v[b] xor v[c], 12)
            v[a] = v[a] + v[b] + y
            v[d] = Integer.rotateRight(v[d] xor v[a], 8)
            v[c] = v[c] + v[d]
            v[b] = Integer.rotateRight(v[b] xor v[c], 7)
        }

        for (s in BLAKE2S_SIGMA) {
            g(0, 4, 8, 12, m[s[0]], m[s[1]])
            g(1, 5, 9, 13, m[s[2]], m[s[3]])
            g(2, 6, 10, 14, m[s[4]], m[s[5]])
            g(3, 7, 11, 15, m[s[6]], m[s[7]])
            g(0, 5, 10, 15, m[s[8]], m[s[9]])
            g(1, 6, 11, 12, m[s[10]], m[s[11]])
            g(2, 7, 8, 13, m[s[12]], m[s[13]])
            g(3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    internal fun blake2s(key: ByteArray, data: ByteArray, outLen: Int): ByteArray {
        val h = BLAKE2S_IV.copyOf()
        h[0] = h[0] xor (0x01010000 or (key.size shl 8) or outLen)
        val buf = ByteArray(64)
        var bufLen = 0
        var t = 0L
        if (key.isNotEmpty()) {
            val kLen = minOf(key.size, 32)
            System.arraycopy(key, 0, buf, 0, kLen)
            bufLen = 64
        }
        for (b in data) {
            if (bufLen == 64) {
                t += 64L
                blake2sCompress(h, buf, t, false)
                bufLen = 0
            }
            buf[bufLen++] = b
        }
        t += bufLen.toLong()
        for (i in bufLen until 64) buf[i] = 0
        blake2sCompress(h, buf, t, true)

        val out = ByteArray(outLen)
        for (i in 0 until outLen) {
            out[i] = ((h[i ushr 2] ushr ((i and 3) * 8)) and 0xFF).toByte()
        }
        return out
    }

    private fun blake2s256(a: ByteArray, b: ByteArray? = null): ByteArray {
        val input = if (b == null) a else ByteArray(a.size + b.size).also {
            System.arraycopy(a, 0, it, 0, a.size)
            System.arraycopy(b, 0, it, a.size, b.size)
        }
        return blake2s(ByteArray(0), input, 32)
    }

    private fun hmacBlake2s(key: ByteArray, data: ByteArray): ByteArray {
        val kPad = ByteArray(64)
        if (key.size > 64) {
            val hk = blake2s256(key)
            System.arraycopy(hk, 0, kPad, 0, 32)
        } else {
            System.arraycopy(key, 0, kPad, 0, key.size)
        }
        val ipad = ByteArray(64) { i -> (kPad[i].toInt() xor 0x36).toByte() }
        val opad = ByteArray(64) { i -> (kPad[i].toInt() xor 0x5c).toByte() }
        val inner = blake2s256(ipad, data)
        return blake2s256(opad, inner)
    }

    private fun wgKdf1(key: ByteArray, input: ByteArray): ByteArray {
        val t0 = hmacBlake2s(key, input)
        return hmacBlake2s(t0, byteArrayOf(0x01))
    }

    private fun wgKdf2(key: ByteArray, input: ByteArray): Pair<ByteArray, ByteArray> {
        val t0 = hmacBlake2s(key, input)
        val t1 = hmacBlake2s(t0, byteArrayOf(0x01))
        val m2 = ByteArray(33)
        System.arraycopy(t1, 0, m2, 0, 32)
        m2[32] = 0x02
        val t2 = hmacBlake2s(t0, m2)
        return t1 to t2
    }

    // --- Pure-Kotlin RFC 8439 ChaCha20-Poly1305 AEAD ---
    private fun chacha20Block(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val st = IntArray(16)
        st[0] = 0x61707865
        st[1] = 0x3320646e
        st[2] = 0x79622d32
        st[3] = 0x6b206574
        for (i in 0 until 8) st[4 + i] = leInt(key, i * 4)
        st[12] = counter
        st[13] = leInt(nonce, 0)
        st[14] = leInt(nonce, 4)
        st[15] = leInt(nonce, 8)

        val w = st.copyOf()
        fun qr(a: Int, b: Int, c: Int, d: Int) {
            w[a] += w[b]; w[d] = Integer.rotateLeft(w[d] xor w[a], 16)
            w[c] += w[d]; w[b] = Integer.rotateLeft(w[b] xor w[c], 12)
            w[a] += w[b]; w[d] = Integer.rotateLeft(w[d] xor w[a], 8)
            w[c] += w[d]; w[b] = Integer.rotateLeft(w[b] xor w[c], 7)
        }
        repeat(10) {
            qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
            qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = w[i] + st[i]
            out[4 * i] = (v and 0xFF).toByte()
            out[4 * i + 1] = ((v ushr 8) and 0xFF).toByte()
            out[4 * i + 2] = ((v ushr 16) and 0xFF).toByte()
            out[4 * i + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun poly1305Mac(key: ByteArray, msg: ByteArray): ByteArray {
        val r = key.copyOfRange(0, 16)
        r[3] = (r[3].toInt() and 15).toByte()
        r[7] = (r[7].toInt() and 15).toByte()
        r[11] = (r[11].toInt() and 15).toByte()
        r[15] = (r[15].toInt() and 15).toByte()
        r[4] = (r[4].toInt() and 252).toByte()
        r[8] = (r[8].toInt() and 252).toByte()
        r[12] = (r[12].toInt() and 252).toByte()

        val p = java.math.BigInteger.ONE.shiftLeft(130).subtract(java.math.BigInteger.valueOf(5))
        fun leBig(bytes: ByteArray, len: Int, appendOne: Boolean): java.math.BigInteger {
            val out = ByteArray(len + if (appendOne) 1 else 0)
            val offset = if (appendOne) {
                out[0] = 1
                1
            } else 0
            for (i in 0 until len) {
                out[offset + i] = bytes[len - 1 - i]
            }
            return java.math.BigInteger(1, out)
        }
        val rBig = leBig(r, 16, false)
        val sBig = leBig(key.copyOfRange(16, 32), 16, false)
        var acc = java.math.BigInteger.ZERO
        var pos = 0
        while (pos < msg.size) {
            val take = minOf(16, msg.size - pos)
            val n = leBig(msg.copyOfRange(pos, pos + take), take, true)
            acc = acc.add(n).multiply(rBig).mod(p)
            pos += take
        }
        acc = acc.add(sBig)
        val tag = ByteArray(16)
        for (i in 0 until 16) {
            tag[i] = acc.shiftRight(i * 8).and(java.math.BigInteger.valueOf(0xFF)).toByte()
        }
        return tag
    }

    internal fun chacha20Poly1305Encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        val polyKey = chacha20Block(key, 0, nonce).copyOfRange(0, 32)
        val ct = ByteArray(plaintext.size)
        var offset = 0
        var counter = 1
        while (offset < plaintext.size) {
            val ks = chacha20Block(key, counter++, nonce)
            val take = minOf(64, plaintext.size - offset)
            for (i in 0 until take) {
                ct[offset + i] = (plaintext[offset + i].toInt() xor ks[i].toInt()).toByte()
            }
            offset += take
        }
        val aadPad = (16 - (aad.size % 16)) % 16
        val ctPad = (16 - (ct.size % 16)) % 16
        val macBuf = ByteBuffer.allocate(aad.size + aadPad + ct.size + ctPad + 16)
            .order(ByteOrder.LITTLE_ENDIAN)
        macBuf.put(aad)
        repeat(aadPad) { macBuf.put(0) }
        macBuf.put(ct)
        repeat(ctPad) { macBuf.put(0) }
        macBuf.putLong(aad.size.toLong())
        macBuf.putLong(ct.size.toLong())
        val tag = poly1305Mac(polyKey, macBuf.array())
        return ByteArray(ct.size + 16).also {
            System.arraycopy(ct, 0, it, 0, ct.size)
            System.arraycopy(tag, 0, it, ct.size, 16)
        }
    }

    private fun decodeBase64Safe(b64: String): ByteArray? = runCatching {
        java.util.Base64.getDecoder().decode(b64.trim())
    }.getOrNull()

    /**
     * Builds a real 148-byte WireGuard Noise_IKpsk2 Handshake Initiation packet with
     * Cloudflare `reserved` routing tag and valid `MAC1`.
     */
    internal fun buildWgHandshakeInitiation(
        privateKeyB64: String,
        peerPublicKeyB64: String = WARP_PEER_PUBLIC_KEY,
        reserved: ByteArray = byteArrayOf(0, 0, 0)
    ): ByteArray? {
        val clientPriv = decodeBase64Safe(privateKeyB64) ?: return null
        val peerPub = decodeBase64Safe(peerPublicKeyB64) ?: return null
        if (clientPriv.size != 32 || peerPub.size != 32) return null

        val clientPub = Curve25519Math.scalarmultBase(clientPriv)
        val ephPriv = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val ephPub = Curve25519Math.scalarmultBase(ephPriv)

        val construction = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.US_ASCII)
        val identifier = "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray(Charsets.US_ASCII)
        val labelMac1 = "mac1----".toByteArray(Charsets.US_ASCII)

        var c = blake2s256(construction)
        var h = blake2s256(c, identifier)
        h = blake2s256(h, peerPub)

        c = wgKdf1(c, ephPub)
        h = blake2s256(h, ephPub)

        val dhEs = Curve25519Math.scalarmultBytes(ephPriv, peerPub)
        val (c1, k1) = wgKdf2(c, dhEs)
        c = c1
        val zeroNonce = ByteArray(12)
        val encStatic = chacha20Poly1305Encrypt(k1, zeroNonce, clientPub, h)
        h = blake2s256(h, encStatic)

        val dhSs = Curve25519Math.scalarmultBytes(clientPriv, peerPub)
        val (_, k2) = wgKdf2(c, dhSs)

        val nowMs = System.currentTimeMillis()
        val taiSecs = (nowMs / 1000L) + 0x400000000000000aL
        val taiNanos = ((nowMs % 1000L) * 1_000_000L).toInt()
        val tai64n = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putLong(taiSecs).putInt(taiNanos).array()
        val encTs = chacha20Poly1305Encrypt(k2, zeroNonce, tai64n, h)

        val pkt = ByteArray(148)
        pkt[0] = 0x01
        val senderIdx = SecureRandom().nextInt()
        pkt[4] = (senderIdx and 0xFF).toByte()
        pkt[5] = ((senderIdx ushr 8) and 0xFF).toByte()
        pkt[6] = ((senderIdx ushr 16) and 0xFF).toByte()
        pkt[7] = ((senderIdx ushr 24) and 0xFF).toByte()
        System.arraycopy(ephPub, 0, pkt, 8, 32)
        System.arraycopy(encStatic, 0, pkt, 40, 48)
        System.arraycopy(encTs, 0, pkt, 88, 28)

        val mac1Key = blake2s256(labelMac1, peerPub)
        val mac1 = blake2s(mac1Key, pkt.copyOfRange(0, 116), 16)
        System.arraycopy(mac1, 0, pkt, 116, 16)
        // Stamp Cloudflare WARP 3-byte routing tag after MAC1 calculation (matches wireguard-go/xray).
        pkt[1] = if (reserved.isNotEmpty()) reserved[0] else 0
        pkt[2] = if (reserved.size > 1) reserved[1] else 0
        pkt[3] = if (reserved.size > 2) reserved[2] else 0
        return pkt
    }

    internal fun buildQuicVersionProbe(): ByteArray {
        val pkt = ByteArray(1200)
        pkt[0] = 0xc0.toByte()
        pkt[1] = 0x0a; pkt[2] = 0x0a; pkt[3] = 0x0a; pkt[4] = 0x0a
        pkt[5] = 8
        val rnd = SecureRandom()
        val dcid = ByteArray(8).also { rnd.nextBytes(it) }
        val scid = ByteArray(8).also { rnd.nextBytes(it) }
        System.arraycopy(dcid, 0, pkt, 6, 8)
        pkt[14] = 8
        System.arraycopy(scid, 0, pkt, 15, 8)
        return pkt
    }

    internal fun isValidQuicVnResponse(buf: ByteArray, len: Int): Boolean {
        return len >= 15 &&
            (buf[0].toInt() and 0x80) != 0 &&
            buf[1] == 0.toByte() && buf[2] == 0.toByte() &&
            buf[3] == 0.toByte() && buf[4] == 0.toByte()
    }

    private fun parseReservedBytes(reservedStr: String?): ByteArray {
        val parts = reservedStr.orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }
        return if (parts.size >= 3) {
            byteArrayOf(parts[0].toByte(), parts[1].toByte(), parts[2].toByte())
        } else {
            byteArrayOf(0, 0, 0)
        }
    }

    // Broad Cloudflare WARP Anycast /24 prefixes & official UDP ports for WARP Scout Clean-IP discovery
    private val WARP_SCOUT_CIDR_PREFIXES = listOf(
        "162.159.192", "162.159.193", "162.159.195", "162.159.197", "162.159.198",
        "188.114.96", "188.114.97", "188.114.98", "188.114.99",
    )

    private val WARP_SCOUT_PORTS = listOf(
        500, 854, 859, 864, 878, 880, 890, 891, 894, 903, 908, 928, 934, 939,
        942, 943, 945, 946, 955, 968, 987, 988, 1002, 1010, 1014, 1018, 1070,
        1074, 1180, 1387, 1701, 1843, 2371, 2408, 2506, 3138, 3476, 3581,
        3854, 4177, 4198, 4233, 4500, 5279, 5956, 7103, 7152, 7156, 7281,
        7559, 8319, 8742, 8854, 8886,
    )

    internal fun generateWarpScoutCandidates(extraCount: Int = 36): List<Pair<String, Int>> {
        val out = LinkedHashSet<Pair<String, Int>>(CLEAN_WARP_ENDPOINTS.size + extraCount)
        out.addAll(CLEAN_WARP_ENDPOINTS)
        val rng = SecureRandom()
        var attempts = 0
        while (out.size < CLEAN_WARP_ENDPOINTS.size + extraCount && attempts < extraCount * 3) {
            attempts++
            val prefix = WARP_SCOUT_CIDR_PREFIXES[rng.nextInt(WARP_SCOUT_CIDR_PREFIXES.size)]
            val host = "$prefix.${1 + rng.nextInt(254)}"
            val port = WARP_SCOUT_PORTS[rng.nextInt(WARP_SCOUT_PORTS.size)]
            out.add(Pair(host, port))
        }
        return out.toList()
    }

    /**
     * Real parallel WARP Scout (Clean-IP CIDR + Multi-Port WireGuard Noise_IKpsk2 Handshake RTT scanner).
     * Combines proven clean endpoints with randomized CIDR+port pairs across Cloudflare's full WARP ranges.
     * Returns responsive `(host, port, rttMs)` sorted ascending by RTT.
     */
    internal suspend fun scanRankedWarpEndpoints(
        privKeyB64: String,
        reserved: ByteArray,
        timeoutMs: Int = 1400,
    ): List<Triple<String, Int, Long>> = withContext(Dispatchers.IO) {
        val timeout = timeoutMs.coerceIn(600, 2500)
        val candidates = generateWarpScoutCandidates(extraCount = 36)
        coroutineScope {
            candidates.map { ep ->
                async(Dispatchers.IO) {
                    probeWireGuardEndpointRtt(ep.first, ep.second, privKeyB64, reserved, timeout)
                        ?.let { rtt -> Triple(ep.first, ep.second, rtt) }
                }
            }.awaitAll().filterNotNull().sortedBy { it.third }
        }
    }

    /**
     * Real On-Device WireGuard Handshake RTT Scanner.
     * Sends genuine 148-byte WireGuard Noise_IKpsk2 Handshake Initiation packets in parallel
     * across candidate Cloudflare Anycast endpoints and selects the lowest-RTT responder.
     */
    suspend fun scanAndSelectBestAnycastEndpoint(
        context: Context,
        guid: String,
        testTimeoutMs: Long = 1500L,
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        val profile = MmkvManager.decodeServerConfig(guid)
        val privKey = profile?.secretKey?.takeIf { it.isNotBlank() }
            ?: MmkvManager.decodeSettingsString(MMKV_WARP_PRIV_KEY)?.takeIf { it.isNotBlank() }
            ?: FALLBACK_PRIV_KEY
        val reserved = parseReservedBytes(profile?.reserved)
        val ranked = scanRankedWarpEndpoints(privKey, reserved, testTimeoutMs.toInt())

        val best = ranked.firstOrNull()?.let { it.first to it.second }
            ?: rotateToNextEndpoint()
            ?: CLEAN_WARP_ENDPOINTS.first()

        if (ranked.isNotEmpty()) {
            Log.i(
                TAG,
                "Real WG Handshake scanner found ${ranked.size}/${CLEAN_WARP_ENDPOINTS.size} live endpoints; best=${best.first}:${best.second} (${ranked.first().third}ms)"
            )
            updateWarpEndpoint(best)
        } else {
            Log.w(TAG, "WG Handshake scanner got 0 replies; fell back to ${best.first}:${best.second}")
        }
        best
    }

    private fun probeWireGuardEndpointRtt(
        host: String,
        port: Int,
        privKeyB64: String,
        reserved: ByteArray,
        timeoutMs: Int
    ): Long? {
        val pkt = buildWgHandshakeInitiation(privKeyB64, WARP_PEER_PUBLIC_KEY, reserved) ?: return null
        return runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val addr = InetAddress.getByName(host)
                val t0 = System.nanoTime()
                sock.send(DatagramPacket(pkt, pkt.size, addr, port))
                val respBuf = ByteArray(256)
                val respPkt = DatagramPacket(respBuf, respBuf.size)
                sock.receive(respPkt)
                val len = respPkt.length
                val type = respBuf[0].toInt() and 0xFF
                if ((len >= 92 && type == 0x02) || (len >= 64 && type == 0x03)) {
                    ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                } else null
            }
        }.getOrNull()
    }

    /**
     * Real On-Device QUIC Version Negotiation RTT Scanner for MASQUE HTTP/3 UDP endpoints.
     * Fast-verifies the cached clean IP first; if stale or blocked, sweeps a broad randomized
     * pool across `162.159.198.1..254` and `162.159.197.1..254` and caches the winner.
     */
    suspend fun scanAndSelectBestMasqueH3Endpoint(
        timeoutMs: Int = 1400,
        networkKey: String = "default",
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        val cached = loadCachedMasqueEndpoint(isH3 = true, networkKey = networkKey)
        if (cached != null) {
            val fastOk = runCatching {
                val pkt = buildQuicVersionProbe()
                DatagramSocket().use { sock ->
                    sock.soTimeout = minOf(timeoutMs, 650)
                    val addr = InetAddress.getByName(cached.first)
                    sock.send(DatagramPacket(pkt, pkt.size, addr, cached.second))
                    val resp = ByteArray(512)
                    val dp = DatagramPacket(resp, resp.size)
                    sock.receive(dp)
                    isValidQuicVnResponse(resp, dp.length)
                }
            }.getOrDefault(false)
            if (fastOk) {
                Log.i(TAG, "MASQUE H3 cache hit ($networkKey): ${cached.first}:${cached.second}")
                return@withContext cached
            }
        }
        val pool = generateMasqueH3ScoutPool(sampleCount = 24, cachedWinner = cached)
        val ranked = coroutineScope {
            pool.map { ep ->
                async(Dispatchers.IO) {
                    runCatching {
                        val pkt = buildQuicVersionProbe()
                        DatagramSocket().use { sock ->
                            sock.soTimeout = timeoutMs
                            val addr = InetAddress.getByName(ep.first)
                            val t0 = System.nanoTime()
                            sock.send(DatagramPacket(pkt, pkt.size, addr, ep.second))
                            val resp = ByteArray(512)
                            val dp = DatagramPacket(resp, resp.size)
                            sock.receive(dp)
                            if (isValidQuicVnResponse(resp, dp.length)) {
                                Triple(ep.first, ep.second, ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L))
                            } else null
                        }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull().sortedBy { it.third }
        }
        val winner = ranked.firstOrNull()?.let { it.first to it.second }
        if (winner != null) {
            saveCachedMasqueEndpoint(winner, isH3 = true, networkKey = networkKey)
        }
        val best = winner ?: CLEAN_MASQUE_ENDPOINTS.first()
        Log.i(TAG, "MASQUE H3 QUIC scout ($networkKey): ${ranked.size}/${pool.size} live; best=${best.first}:${best.second}")
        best
    }

    /**
     * Real On-Device TCP 443 RTT Scanner for MASQUE HTTP/2-over-TCP fallback endpoints.
     * Fast-verifies the cached clean IP first; if stale or blocked, sweeps a broad randomized
     * pool across `162.159.198.1..254` and `162.159.197.1..254` and caches the winner.
     */
    suspend fun scanAndSelectBestMasqueH2Endpoint(
        timeoutMs: Int = 1400,
        networkKey: String = "default",
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        val cached = loadCachedMasqueEndpoint(isH3 = false, networkKey = networkKey)
        if (cached != null) {
            val fastOk = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(cached.first, cached.second), minOf(timeoutMs, 650))
                }
                true
            }.getOrDefault(false)
            if (fastOk) {
                Log.i(TAG, "MASQUE H2 cache hit ($networkKey): ${cached.first}:${cached.second}")
                return@withContext cached
            }
        }
        val pool = generateMasqueH2ScoutPool(sampleCount = 16, cachedWinner = cached)
        val ranked = coroutineScope {
            pool.map { ep ->
                async(Dispatchers.IO) {
                    runCatching {
                        val t0 = System.nanoTime()
                        Socket().use { s ->
                            s.connect(InetSocketAddress(ep.first, ep.second), timeoutMs)
                        }
                        Triple(ep.first, ep.second, ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L))
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull().sortedBy { it.third }
        }
        val winner = ranked.firstOrNull()?.let { it.first to it.second }
        if (winner != null) {
            saveCachedMasqueEndpoint(winner, isH3 = false, networkKey = networkKey)
        }
        val best = winner ?: CLEAN_MASQUE_H2_ENDPOINTS.first()
        Log.i(TAG, "MASQUE H2 TCP scout ($networkKey): ${ranked.size}/${pool.size} live; best=${best.first}:${best.second}")
        best
    }

    /**
     * Rotates the dedicated Cloudflare WARP profile to the next clean Anycast endpoint.
     */
    fun rotateToNextEndpoint(subId: String = AppConfig.HOTARU_SUB_ID): Pair<String, Int>? {
        val guid = MmkvManager.decodeSettingsString(MMKV_WARP_GUID) ?: return null
        val profile = MmkvManager.decodeServerConfig(guid) ?: return null
        val currentServer = profile.server.orEmpty()
        val currentPort = profile.serverPort?.toIntOrNull() ?: 894
        val currentIndex = CLEAN_WARP_ENDPOINTS.indexOfFirst { it.first == currentServer && it.second == currentPort }
        val nextIndex = if (currentIndex >= 0) (currentIndex + 1) % CLEAN_WARP_ENDPOINTS.size else 0
        val nextEndpoint = CLEAN_WARP_ENDPOINTS[nextIndex]
        profile.server = nextEndpoint.first
        profile.serverPort = nextEndpoint.second.toString()
        MmkvManager.encodeServerConfig(guid, profile)
        Log.i(TAG, "Rotated WARP endpoint to ${nextEndpoint.first}:${nextEndpoint.second}")
        return nextEndpoint
    }

    /**
     * Updates the dedicated Cloudflare WARP profile to a specific endpoint.
     */
    fun updateWarpEndpoint(endpoint: Pair<String, Int>) {
        val guid = MmkvManager.decodeSettingsString(MMKV_WARP_GUID) ?: return
        val profile = MmkvManager.decodeServerConfig(guid) ?: return
        profile.server = endpoint.first
        profile.serverPort = endpoint.second.toString()
        profile.remarks = "HotaruNet #000 | 🇪🇺 Cloudflare WARP | Dedicated Anycast (${endpoint.first}:${endpoint.second})"
        MmkvManager.encodeServerConfig(guid, profile)
        Log.i(TAG, "Updated WARP endpoint: ${endpoint.first}:${endpoint.second}")
    }

    /**
     * Ensures that the dedicated Cloudflare WARP profile is registered and injected
     * into the Hotaru subscription pool. Returns the ProfileItem GUID.
     */
    suspend fun ensureDedicatedWarpProfile(subId: String = AppConfig.HOTARU_SUB_ID): String? = withContext(Dispatchers.IO) {
        try {
            var guid = MmkvManager.decodeSettingsString(MMKV_WARP_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                if (existingProfile.finalMask.isNullOrBlank() || !existingProfile.finalMask!!.contains("\"exp\"")) {
                    existingProfile.finalMask = FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK
                    MmkvManager.encodeServerConfig(guid, existingProfile)
                }
                val currentList = MmkvManager.decodeServerList(subId)
                if (guid !in currentList) {
                    currentList.add(0, guid)
                    MmkvManager.encodeServerList(currentList, subId)
                }
                return@withContext guid
            }

            var privKey = MmkvManager.decodeSettingsString(MMKV_WARP_PRIV_KEY)
            var clientId = MmkvManager.decodeSettingsString(MMKV_WARP_CLIENT_ID)
            var ipv4 = MmkvManager.decodeSettingsString(MMKV_WARP_IPV4)
            var ipv6 = MmkvManager.decodeSettingsString(MMKV_WARP_IPV6)

            if (privKey.isNullOrBlank() || ipv4.isNullOrBlank()) {
                val reg = registerWarpAccount()
                if (reg != null) {
                    privKey = reg.privateKey
                    clientId = reg.clientId
                    ipv4 = reg.ipv4
                    ipv6 = reg.ipv6
                } else {
                    Log.w(TAG, "Live WARP registration failed; engaging pre-provisioned credentials fallback")
                    privKey = FALLBACK_PRIV_KEY
                    clientId = FALLBACK_CLIENT_ID
                    ipv4 = FALLBACK_IPV4
                    ipv6 = FALLBACK_IPV6
                }
                MmkvManager.encodeSettings(MMKV_WARP_PRIV_KEY, privKey)
                MmkvManager.encodeSettings(MMKV_WARP_CLIENT_ID, clientId)
                MmkvManager.encodeSettings(MMKV_WARP_IPV4, ipv4)
                MmkvManager.encodeSettings(MMKV_WARP_IPV6, ipv6)
            }

            val reserved = parseReserved(clientId)
            val rankedEps = scanRankedWarpEndpoints(privKey, parseReservedBytes(reserved))
            val endpoint = rankedEps.firstOrNull()?.let { it.first to it.second }
                ?: CLEAN_WARP_ENDPOINTS.first()

            guid = UUID.randomUUID().toString().replace("-", "")
            val profile = ProfileItem.create(EConfigType.WIREGUARD).apply {
                remarks = "HotaruNet #000 | 🇪🇺 Cloudflare WARP | Dedicated Anycast (${endpoint.first}:${endpoint.second})"
                server = endpoint.first
                serverPort = endpoint.second.toString()
                secretKey = privKey
                publicKey = WARP_PEER_PUBLIC_KEY
                localAddress = listOfNotNull(ipv4, ipv6).joinToString(",")
                mtu = 1280
                this.reserved = reserved
                remoteDNS = "1.1.1.1,1.0.0.1"
                finalMask = FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK
                subscriptionId = subId
            }

            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_WARP_GUID, guid)

            val currentList = MmkvManager.decodeServerList(subId)
            if (guid !in currentList) {
                currentList.add(0, guid)
                MmkvManager.encodeServerList(currentList, subId)
            }
            Log.i(TAG, "Dedicated Cloudflare WARP registered and injected: guid=$guid endpoint=${endpoint.first}:${endpoint.second}")
            guid
        } catch (e: Exception) {
            Log.e(TAG, "Failed in ensureDedicatedWarpProfile", e)
            null
        }
    }

    fun ensureDedicatedWarpProfileSync(subId: String = AppConfig.HOTARU_SUB_ID): String? {
        val guid = MmkvManager.decodeSettingsString(MMKV_WARP_GUID)
        if (!guid.isNullOrBlank() && MmkvManager.decodeServerConfig(guid) != null) {
            return guid
        }
        return runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                ensureDedicatedWarpProfile(subId)
            }
        }.getOrNull()
    }

    /**
     * Rotates the dedicated Cloudflare MASQUE profile to the next clean HTTP/3 Anycast endpoint.
     */
    fun rotateToNextMasqueEndpoint(): Pair<String, Int>? {
        val guid = MmkvManager.decodeSettingsString(MMKV_MASQUE_GUID) ?: return null
        val profile = MmkvManager.decodeServerConfig(guid) ?: return null
        val currentServer = profile.server.orEmpty()
        val currentPort = profile.serverPort?.toIntOrNull() ?: 443
        val currentIndex = CLEAN_MASQUE_ENDPOINTS.indexOfFirst { it.first == currentServer && it.second == currentPort }
        val nextIndex = if (currentIndex >= 0) (currentIndex + 1) % CLEAN_MASQUE_ENDPOINTS.size else 0
        val nextEndpoint = CLEAN_MASQUE_ENDPOINTS[nextIndex]
        profile.server = nextEndpoint.first
        profile.serverPort = nextEndpoint.second.toString()
        profile.remarks = "HotaruNet #000 | 🛡️ Cloudflare MASQUE | Dedicated HTTP/3 (${nextEndpoint.first}:${nextEndpoint.second})"
        profile.finalMask = FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK
        MmkvManager.encodeServerConfig(guid, profile)
        Log.i(TAG, "Rotated MASQUE endpoint to ${nextEndpoint.first}:${nextEndpoint.second}")
        return nextEndpoint
    }

    /**
     * Ensures that a dedicated Cloudflare MASQUE (HTTP/3 + I1 CPS UDP Noise) profile is registered
     * and injected into the Hotaru subscription pool.
     */
    suspend fun ensureDedicatedMasqueProfile(
        subId: String = AppConfig.HOTARU_SUB_ID,
        networkKey: String = "default",
    ): String? = withContext(Dispatchers.IO) {
        try {
            var guid = MmkvManager.decodeSettingsString(MMKV_MASQUE_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                if (existingProfile.finalMask.isNullOrBlank() || !existingProfile.finalMask!!.contains("\"exp\"")) {
                    existingProfile.finalMask = FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK
                    MmkvManager.encodeServerConfig(guid, existingProfile)
                }
                val currentList = MmkvManager.decodeServerList(subId)
                if (guid !in currentList) {
                    currentList.add(0, guid)
                    MmkvManager.encodeServerList(currentList, subId)
                }
                return@withContext guid
            }

            val (privKey, peerPubKey, ipv4, ipv6) = resolveMasqueCredentials()
            val endpoint = scanAndSelectBestMasqueH3Endpoint(networkKey = networkKey)
            guid = UUID.randomUUID().toString().replace("-", "")
            val v4Cidr = if (ipv4.contains("/")) ipv4 else "$ipv4/32"
            val profile = ProfileItem.create(EConfigType.MASQUE).apply {
                remarks = "HotaruNet #000 | 🛡️ Cloudflare MASQUE | Dedicated HTTP/3 (${endpoint.first}:${endpoint.second})"
                server = endpoint.first
                serverPort = endpoint.second.toString()
                secretKey = privKey
                publicKey = peerPubKey
                sni = "consumer-masque.cloudflareclient.com"
                alpn = "h3"
                security = AppConfig.TLS
                network = NetworkType.MASQUE.type
                insecure = false
                localAddress = listOfNotNull(v4Cidr, ipv6.takeIf { it.isNotBlank() }).joinToString(",")
                remoteDNS = "1.1.1.1,1.0.0.1"
                finalMask = FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK
                subscriptionId = subId
            }

            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_MASQUE_GUID, guid)

            val currentList = MmkvManager.decodeServerList(subId)
            if (guid !in currentList) {
                currentList.add(0, guid)
                MmkvManager.encodeServerList(currentList, subId)
            }
            Log.i(TAG, "Dedicated Cloudflare MASQUE H3 registered: guid=$guid endpoint=${endpoint.first}:${endpoint.second}")
            guid
        } catch (e: Exception) {
            Log.e(TAG, "Failed in ensureDedicatedMasqueProfile", e)
            null
        }
    }

    /**
     * Ensures a dedicated Cloudflare MASQUE HTTP/2-over-TCP (443) fallback profile for
     * networks where UDP/QUIC is blocked or heavily throttled.
     */
    suspend fun ensureDedicatedMasqueH2Profile(
        subId: String = AppConfig.HOTARU_SUB_ID,
        networkKey: String = "default",
    ): String? = withContext(Dispatchers.IO) {
        try {
            var guid = MmkvManager.decodeSettingsString(MMKV_MASQUE_H2_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                var needsSave = false
                if (existingProfile.finalMask.isNullOrBlank() || existingProfile.finalMask!!.contains("\"maxSplit\":\"4\"")) {
                    existingProfile.finalMask = FmtBase.DEFAULT_TCP_FRAGMENT_FINAL_MASK
                    needsSave = true
                }
                if (existingProfile.server == "162.159.198.1" || existingProfile.server == "162.159.197.1") {
                    existingProfile.server = "162.159.198.2"
                    existingProfile.remarks = "HotaruNet #000 | 🛡️ Cloudflare MASQUE-H2 | TCP443 (162.159.198.2:443)"
                    needsSave = true
                }
                if (needsSave) {
                    MmkvManager.encodeServerConfig(guid, existingProfile)
                }
                val currentList = MmkvManager.decodeServerList(subId)
                if (guid !in currentList) {
                    currentList.add(0, guid)
                    MmkvManager.encodeServerList(currentList, subId)
                }
                return@withContext guid
            }

            val (privKey, peerPubKey, ipv4, ipv6) = resolveMasqueCredentials()
            val endpoint = scanAndSelectBestMasqueH2Endpoint(networkKey = networkKey)
            guid = UUID.randomUUID().toString().replace("-", "")
            val v4Cidr = if (ipv4.contains("/")) ipv4 else "$ipv4/32"
            val profile = ProfileItem.create(EConfigType.MASQUE).apply {
                remarks = "HotaruNet #000 | 🛡️ Cloudflare MASQUE-H2 | TCP443 (${endpoint.first}:${endpoint.second})"
                server = endpoint.first
                serverPort = endpoint.second.toString()
                secretKey = privKey
                publicKey = peerPubKey
                sni = "consumer-masque.cloudflareclient.com"
                alpn = "h2"
                security = AppConfig.TLS
                network = NetworkType.MASQUE.type
                insecure = false
                localAddress = listOfNotNull(v4Cidr, ipv6.takeIf { it.isNotBlank() }).joinToString(",")
                remoteDNS = "1.1.1.1,1.0.0.1"
                finalMask = FmtBase.DEFAULT_TCP_FRAGMENT_FINAL_MASK
                subscriptionId = subId
            }

            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_MASQUE_H2_GUID, guid)

            val currentList = MmkvManager.decodeServerList(subId)
            if (guid !in currentList) {
                currentList.add(0, guid)
                MmkvManager.encodeServerList(currentList, subId)
            }
            Log.i(TAG, "Dedicated Cloudflare MASQUE H2 registered: guid=$guid endpoint=${endpoint.first}:${endpoint.second}")
            guid
        } catch (e: Exception) {
            Log.e(TAG, "Failed in ensureDedicatedMasqueH2Profile", e)
            null
        }
    }

    internal fun buildWarpInWarpOutboundsJson(
        privKey: String,
        ipv4: String,
        reservedCsv: String,
        entryEndpoint: Pair<String, Int>,
        exitEndpoint: Pair<String, Int>,
    ): String {
        val v4Cidr = if (ipv4.contains("/")) ipv4 else "$ipv4/32"
        val resArr = reservedCsv.split(",").mapNotNull { it.trim().toIntOrNull() }
            .let { if (it.size >= 3) it.take(3) else listOf(0, 0, 0) }
            .joinToString(",")
        return """
            [
              {
                "tag": "${AppConfig.TAG_PROXY}",
                "protocol": "wireguard",
                "settings": {
                  "secretKey": "$privKey",
                  "address": ["$v4Cidr"],
                  "peers": [{"publicKey": "$WARP_PEER_PUBLIC_KEY", "endpoint": "${exitEndpoint.first}:${exitEndpoint.second}"}],
                  "mtu": 1240,
                  "reserved": [$resArr],
                  "remoteDNS": ["1.1.1.1", "1.0.0.1"]
                },
                "streamSettings": {
                  "sockopt": {
                    "dialerProxy": "warp-entry"
                  }
                }
              },
              {
                "tag": "warp-entry",
                "protocol": "wireguard",
                "settings": {
                  "secretKey": "$privKey",
                  "address": ["$v4Cidr"],
                  "peers": [{"publicKey": "$WARP_PEER_PUBLIC_KEY", "endpoint": "${entryEndpoint.first}:${entryEndpoint.second}"}],
                  "mtu": 1280,
                  "reserved": [$resArr],
                  "remoteDNS": ["1.1.1.1", "1.0.0.1"]
                },
                "streamSettings": {
                  "finalmask": ${FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK}
                }
              }
            ]
        """.trimIndent()
    }

    /**
     * Ensures a dedicated WARP-in-WARP (WoW) chained profile (`dialerProxy`) across two Anycast endpoints.
     */
    suspend fun ensureDedicatedWarpInWarpProfile(subId: String = AppConfig.HOTARU_SUB_ID): String? = withContext(Dispatchers.IO) {
        try {
            val warpGuid = ensureDedicatedWarpProfile(subId) ?: return@withContext null
            val baseWarp = MmkvManager.decodeServerConfig(warpGuid) ?: return@withContext null
            val privKey = baseWarp.secretKey?.takeIf { it.isNotBlank() } ?: FALLBACK_PRIV_KEY
            val ipv4 = baseWarp.localAddress?.split(",")?.firstOrNull { !it.contains(":") }?.trim() ?: FALLBACK_IPV4
            val reservedCsv = baseWarp.reserved ?: "0,0,0"

            val entryEp = Pair(baseWarp.server ?: CLEAN_WARP_ENDPOINTS[0].first, baseWarp.serverPort?.toIntOrNull() ?: CLEAN_WARP_ENDPOINTS[0].second)
            val ranked = scanRankedWarpEndpoints(privKey, parseReservedBytes(reservedCsv), timeoutMs = 1100)
            val exitEp = ranked.firstOrNull { it.first != entryEp.first || it.second != entryEp.second }
                ?.let { it.first to it.second }
                ?: CLEAN_WARP_ENDPOINTS.firstOrNull { it != entryEp }
                ?: CLEAN_WARP_ENDPOINTS.last()
            val rawJson = buildWarpInWarpOutboundsJson(privKey, ipv4, reservedCsv, entryEp, exitEp)

            var guid = MmkvManager.decodeSettingsString(MMKV_WARP_IN_WARP_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                MmkvManager.encodeServerRaw(guid, rawJson)
                val currentList = MmkvManager.decodeServerList(subId)
                if (guid !in currentList) {
                    currentList.add(0, guid)
                    MmkvManager.encodeServerList(currentList, subId)
                }
                return@withContext guid
            }

            guid = UUID.randomUUID().toString().replace("-", "")
            val profile = ProfileItem.create(EConfigType.CUSTOM_OUTBOUND).apply {
                remarks = "HotaruNet #000 | ☁️ WARP-in-WARP | WoW (${entryEp.first}->${exitEp.first})"
                server = entryEp.first
                serverPort = entryEp.second.toString()
                subscriptionId = subId
            }
            MmkvManager.encodeServerRaw(guid, rawJson)
            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_WARP_IN_WARP_GUID, guid)

            val currentList = MmkvManager.decodeServerList(subId)
            if (guid !in currentList) {
                currentList.add(0, guid)
                MmkvManager.encodeServerList(currentList, subId)
            }
            Log.i(TAG, "Dedicated WARP-in-WARP registered: guid=$guid entry=${entryEp.first}:${entryEp.second} exit=${exitEp.first}:${exitEp.second}")
            guid
        } catch (e: Exception) {
            Log.e(TAG, "Failed in ensureDedicatedWarpInWarpProfile", e)
            null
        }
    }

    private fun resolveMasqueCredentials(): MasqueRegResult {
        var privKey = MmkvManager.decodeSettingsString(MMKV_MASQUE_PRIV_KEY)
        var peerPubKey = MmkvManager.decodeSettingsString(MMKV_MASQUE_PEER_PUB_KEY)
        var ipv4 = MmkvManager.decodeSettingsString(MMKV_MASQUE_IPV4)
        var ipv6 = MmkvManager.decodeSettingsString(MMKV_MASQUE_IPV6)

        if (privKey.isNullOrBlank() || peerPubKey.isNullOrBlank() || ipv4.isNullOrBlank()) {
            val reg = registerMasqueAccount()
            if (reg != null) {
                privKey = reg.privateKeyPkcs8B64
                peerPubKey = reg.peerPublicKeySpkiB64
                ipv4 = reg.ipv4
                ipv6 = reg.ipv6
            } else {
                Log.w(TAG, "Live MASQUE registration unavailable; using verified MASQUE credentials fallback")
                privKey = FALLBACK_MASQUE_PRIV_KEY
                peerPubKey = FALLBACK_MASQUE_PEER_PUB_KEY
                ipv4 = FALLBACK_MASQUE_IPV4
                ipv6 = FALLBACK_MASQUE_IPV6
            }
            MmkvManager.encodeSettings(MMKV_MASQUE_PRIV_KEY, privKey)
            MmkvManager.encodeSettings(MMKV_MASQUE_PEER_PUB_KEY, peerPubKey)
            MmkvManager.encodeSettings(MMKV_MASQUE_IPV4, ipv4)
            MmkvManager.encodeSettings(MMKV_MASQUE_IPV6, ipv6)
        }
        return MasqueRegResult(privKey, peerPubKey, ipv4, ipv6.orEmpty())
    }

    private data class MasqueRegResult(
        val privateKeyPkcs8B64: String,
        val peerPublicKeySpkiB64: String,
        val ipv4: String,
        val ipv6: String,
    )

    private fun registerMasqueAccount(): MasqueRegResult? {
        return try {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val kp = kpg.generateKeyPair()
            val privPkcs8B64 = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP)
            val pubSpkiB64 = Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)

            val regJson = JsonObject().apply {
                addProperty("key", pubSpkiB64)
                addProperty("key_type", "secp256r1")
                addProperty("tunnel_type", "masque")
                addProperty("tos", "2025-01-01T00:00:00.000Z")
                addProperty("model", "Android")
                addProperty("locale", "en_US")
            }
            val mediaType = "application/json; charset=UTF-8".toMediaType()
            val regReq = Request.Builder()
                .url("https://api.cloudflareclient.com/v0a4005/reg")
                .post(regJson.toString().toRequestBody(mediaType))
                .header("User-Agent", "1.1.1.1/6.81 (Android 14)")
                .header("CF-Client-Version", "a-6.81-2410011852.0")
                .build()

            val (regId, token) = httpClient.newCall(regReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JsonParser.parseString(resp.body.string()).asJsonObject
                val id = root.get("id")?.asString?.takeIf { it.isNotBlank() } ?: return null
                val tok = root.get("token")?.asString?.takeIf { it.isNotBlank() } ?: return null
                id to tok
            }

            val patchJson = JsonObject().apply { addProperty("warp_enabled", true) }
            val patchReq = Request.Builder()
                .url("https://api.cloudflareclient.com/v0a4005/reg/$regId")
                .patch(patchJson.toString().toRequestBody(mediaType))
                .header("Authorization", "Bearer $token")
                .header("User-Agent", "1.1.1.1/6.81 (Android 14)")
                .header("CF-Client-Version", "a-6.81-2410011852.0")
                .build()

            httpClient.newCall(patchReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JsonParser.parseString(resp.body.string()).asJsonObject
                val cfg = root.getAsJsonObject("config") ?: return null
                val peers = cfg.getAsJsonArray("peers") ?: return null
                if (peers.size() == 0) return null
                val rawPeerPem = peers[0].asJsonObject.get("public_key")?.asString ?: return null
                val cleanPeerB64 = rawPeerPem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replace("\\s+".toRegex(), "")
                if (cleanPeerB64.isEmpty()) return null
                val addrs = cfg.getAsJsonObject("interface")?.getAsJsonObject("addresses") ?: return null
                val v4 = addrs.get("v4")?.asString ?: "172.16.0.2/32"
                val v6 = addrs.get("v6")?.asString ?: ""
                MasqueRegResult(privPkcs8B64, cleanPeerB64, v4, v6)
            }
        } catch (e: Exception) {
            Log.w(TAG, "registerMasqueAccount failed: ${e.message}")
            null
        }
    }

    private data class WarpRegResult(
        val privateKey: String,
        val publicKey: String,
        val clientId: String,
        val ipv4: String,
        val ipv6: String
    )

    private fun registerWarpAccount(): WarpRegResult? {
        if (isRegistrationInCooldown()) {
            Log.i(TAG, "registerWarpAccount skipped during rate-limit cooldown")
            return null
        }
        val (privRaw, pubRaw) = generateX25519()
        val pubB64 = Base64.encodeToString(pubRaw, Base64.NO_WRAP)
        val privB64 = Base64.encodeToString(privRaw, Base64.NO_WRAP)

        val json = JsonObject().apply {
            addProperty("key", pubB64)
            addProperty("install_id", "")
            addProperty("fcm_token", "")
            addProperty("tos", "2024-01-01T00:00:00.000Z")
            addProperty("model", "Android")
            addProperty("locale", "en_US")
        }

        val req = Request.Builder()
            .url("https://api.cloudflareclient.com/v0a5641/reg")
            .post(json.toString().toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .header("User-Agent", "1.1.1.1/6.38.9-5641 (Android 16.0.0)")
            .header("CF-Client-Version", "a-6.38.9-5641")
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "registerWarpAccount HTTP error: ${resp.code}")
                    markRegistrationCooldown()
                    return null
                }
                val body = resp.body.string()
                val root = JsonParser.parseString(body).asJsonObject
                val cfg = root.getAsJsonObject("config") ?: return null
                val clientId = cfg.get("client_id")?.asString ?: ""
                val iface = cfg.getAsJsonObject("interface") ?: return null
                val addrs = iface.getAsJsonObject("addresses") ?: return null
                val v4 = addrs.get("v4")?.asString ?: "172.16.0.2/32"
                val v6 = addrs.get("v6")?.asString ?: "2606:4700:110:8537:935:592f:f6d7:1087/128"
                WarpRegResult(privB64, pubB64, clientId, v4, v6)
            }
        } catch (e: Exception) {
            Log.w(TAG, "registerWarpAccount network call failed: ${e.message}")
            null
        }
    }

    private fun parseReserved(clientId: String?): String {
        if (clientId.isNullOrBlank()) return "0,0,0"
        return try {
            val bytes = Base64.decode(clientId, Base64.DEFAULT)
            if (bytes.size >= 3) {
                "${bytes[0].toInt() and 0xFF},${bytes[1].toInt() and 0xFF},${bytes[2].toInt() and 0xFF}"
            } else "0,0,0"
        } catch (e: Exception) {
            "0,0,0"
        }
    }

    private fun generateX25519(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(32)
        SecureRandom().nextBytes(priv)
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = (priv[31].toInt() and 127).toByte()
        priv[31] = (priv[31].toInt() or 64).toByte()
        val pub = Curve25519Math.scalarmultBase(priv)
        return Pair(priv, pub)
    }
}
