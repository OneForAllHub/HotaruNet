package com.v2ray.ang.handler

import com.v2ray.ang.util.HotaruCrypto
import com.v2ray.ang.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class HotaruFeedEnvelopeTest {
    @Test fun `plain feed payload passes through untouched`() {
        val blob = "vless://00000000-0000-0000-0000-000000000000@a.invalid:443?security=tls"
        assertEquals(blob, HotaruSmartEngine.extractApiContent(blob))
        assertEquals("", HotaruSmartEngine.extractApiContent("  "))
    }

    @Test fun `feed urls race multiple iran accessible cdn channels`() {
        HotaruCrypto.testSecretProvider = { id ->
            when (id) {
                HotaruCrypto.ID_SUB_URL ->
                    "https://cdn.jsdelivr.net/gh/OneForAllHub/HotaruNet-Feed-Example@main/a/feed.dat".toByteArray()
                HotaruCrypto.ID_MIRROR_RAW ->
                    "https://raw.githubusercontent.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat".toByteArray()
                else -> null
            }
        }
        try {
            val urls = HotaruSmartEngine.buildFeedUrls()
            assertTrue(urls.any { it.contains("cdn.jsdelivr.net") })
            assertTrue(urls.any { it.contains("fastly.jsdelivr.net") })
            assertTrue(urls.any { it.contains("gcore.jsdelivr.net") })
            assertTrue(urls.any { it.contains("raw.githubusercontent.com") })
            assertTrue(urls.any { it.contains("cdn.statically.io") })
            assertTrue(urls.any { it.contains("ghproxy.net") })
            assertFalse(urls.any { it.contains("supabase.co/functions/v1/hotaru-feed") })
        } finally {
            HotaruCrypto.testSecretProvider = null
        }
    }

    @Test fun `no hardcoded production credentials exist in kotlin layer on jvm`() {
        HotaruCrypto.testSecretProvider = null
        assertEquals("", HotaruCrypto.getFeedSecret())
        assertEquals("", HotaruCrypto.getSubUrl())
        assertTrue(HotaruCrypto.getFeedMirrors().isEmpty())
        assertEquals(0, HotaruCrypto.getRawAesKey().size)
    }

    @Test fun `feed auth headers are a signed proxy request with no github token`() {
        val syntheticSecret = "test_feed_hmac_secret_only"
        HotaruCrypto.testSecretProvider = { id ->
            if (id == HotaruCrypto.ID_FEED_SECRET) syntheticSecret.toByteArray(Charsets.UTF_8) else null
        }
        try {
            val headers = HotaruSmartEngine.feedAuthHeaders()
            val parsed = JsonUtil.parseHeadersToMap(headers)
            assertNotNull(parsed["X-Hotaru-Ts"])
            assertNotNull(parsed["X-Hotaru-Nonce"])
            assertNotNull(parsed["X-Hotaru-Sig"])
            assertEquals("android", parsed["X-Hotaru-App"])
            assertFalse(parsed.containsKey("Authorization"))
            assertFalse(parsed.containsKey("Accept"))

            val ts = parsed["X-Hotaru-Ts"]!!
            val nonce = parsed["X-Hotaru-Nonce"]!!
            val expected = HotaruCrypto.hmacSha256Hex(syntheticSecret, "feed:$ts:$nonce")
            assertEquals(expected, parsed["X-Hotaru-Sig"])
            assertEquals(64, parsed["X-Hotaru-Sig"]!!.length)
            assertEquals(32, nonce.length)
            assertTrue(ts.all { it.isDigit() })
        } finally {
            HotaruCrypto.testSecretProvider = null
        }
    }

    @Test fun `decryptSubscriptionPayload decrypts aes-256-gcm envelope using vault key`() {
        val syntheticKey = ByteArray(32) { i -> (i + 7).toByte() }
        val nonce = ByteArray(12) { i -> (i * 3 + 1).toByte() }
        val plaintext = "vless://00000000-0000-0000-0000-000000000000@example.invalid:443#Node"

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(syntheticKey, "AES"), GCMParameterSpec(128, nonce))
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val envelope = Base64.getEncoder().encodeToString(nonce + sealed)

        HotaruCrypto.testSecretProvider = { id ->
            if (id == HotaruCrypto.ID_AES_KEY) syntheticKey.copyOf() else null
        }
        try {
            assertEquals(plaintext, HotaruCrypto.decryptSubscriptionPayload(envelope))
        } finally {
            HotaruCrypto.testSecretProvider = null
        }
    }

    @Test fun `authoritative raw feed always beats a larger stale cdn reply`() {
        val raw = HotaruSmartEngine.FeedFetchResult(
            uris = List(87) { "vless://raw-$it" },
            source = "raw.githubusercontent.com",
            priority = 0,
            authoritative = true,
        )
        val staleFastly = HotaruSmartEngine.FeedFetchResult(
            uris = List(95) { "vless://old-$it" },
            source = "fastly.jsdelivr.net",
            priority = 2,
            authoritative = false,
        )
        assertEquals(raw, HotaruSmartEngine.chooseBestFeed(listOf(staleFastly, raw)))
    }

    @Test fun `largest mirror wins when raw github is blocked`() {
        val stale = HotaruSmartEngine.FeedFetchResult(
            uris = List(42) { "vless://old-$it" },
            source = "fastly.jsdelivr.net",
            priority = 2,
            authoritative = false,
        )
        val fresh = HotaruSmartEngine.FeedFetchResult(
            uris = List(95) { "vless://new-$it" },
            source = "ghproxy.net",
            priority = 8,
            authoritative = false,
            rawProxy = true,
        )
        assertEquals(95, HotaruSmartEngine.chooseBestFeed(listOf(stale, fresh))?.uris?.size)
    }

    @Test fun `raw github proxy beats a larger but stale jsdelivr cache`() {
        val staleCdn = HotaruSmartEngine.FeedFetchResult(
            uris = List(95) { "vless://old-$it" },
            source = "fastly.jsdelivr.net",
            priority = 2,
            authoritative = false,
        )
        val freshProxy = HotaruSmartEngine.FeedFetchResult(
            uris = List(87) { "vless://new-$it" },
            source = "ghproxy.net",
            priority = 8,
            authoritative = false,
            rawProxy = true,
        )
        assertEquals("ghproxy.net", HotaruSmartEngine.chooseBestFeed(listOf(staleCdn, freshProxy))?.source)
    }

    @Test fun `lagging mirror cannot shrink an existing healthy pool`() {
        assertTrue(HotaruSmartEngine.shouldAcceptFeed(newCount = 95, existingCount = 91, authoritative = false))
        assertFalse(HotaruSmartEngine.shouldAcceptFeed(newCount = 42, existingCount = 91, authoritative = false))
        assertTrue(HotaruSmartEngine.shouldAcceptFeed(newCount = 87, existingCount = 91, authoritative = true))
        assertTrue(HotaruSmartEngine.shouldAcceptFeed(newCount = 10, existingCount = 0, authoritative = false))
    }

    @Test fun `cdn mirrors get a shared cache bucket but raw github does not`() {
        val cdn = HotaruSmartEngine.addFeedCacheBuster(
            "https://fastly.jsdelivr.net/gh/OneForAllHub/HotaruNet-Feed-Example@main/a/feed.dat"
        )
        assertTrue(cdn.contains("hotaru_feed="))
        assertEquals(cdn, HotaruSmartEngine.addFeedCacheBuster(cdn))

        val raw = "https://raw.githubusercontent.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat"
        assertEquals(raw, HotaruSmartEngine.addFeedCacheBuster(raw))
    }

    @Test fun `mirror stagger delays stay inside feed race grace window`() {
        val grace = HotaruSmartEngine.FEED_RACE_GRACE_MS
        val rawDelay = HotaruSmartEngine.feedRequestDelayMs(priority = 0, authoritative = true, rawProxy = false)
        val proxyDelay = HotaruSmartEngine.feedRequestDelayMs(priority = 9, authoritative = false, rawProxy = true)
        val cdnDelay = HotaruSmartEngine.feedRequestDelayMs(priority = 3, authoritative = false, rawProxy = false)
        assertEquals(0L, rawDelay)
        assertTrue(proxyDelay in 1L until grace, "rawProxy stagger ($proxyDelay) must fit inside grace ($grace)")
        assertTrue(cdnDelay < grace, "CDN stagger ($cdnDelay) must fit inside grace ($grace)")
    }
}
