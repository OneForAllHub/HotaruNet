package com.v2ray.ang.handler

import com.google.gson.JsonParser
import com.v2ray.ang.fmt.FmtBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HotaruWarpUpgradeTest {

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun defaultUdpNoiseFinalMaskUsesI1CpsExpPackets() {
        val parsed = JsonParser.parseString(FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK).asJsonObject
        val udp = parsed.getAsJsonArray("udp")
        assertEquals(1, udp.size())
        val noise = udp[0].asJsonObject.getAsJsonObject("settings").getAsJsonArray("noise")
        assertEquals(3, noise.size())
        assertEquals("exp", noise[0].asJsonObject.get("type").asString)
        assertTrue(noise[0].asJsonObject.get("packet").asString.contains("c00000000108"))
        assertEquals("exp", noise[1].asJsonObject.get("type").asString)
        assertEquals("10-20", noise[2].asJsonObject.get("rand").asString)
    }

    @Test
    fun blake2sMatchesRfc7693AbcVector() {
        val digest = HotaruWarpManager.blake2s(ByteArray(0), "abc".toByteArray(Charsets.US_ASCII), 32)
        assertEquals(
            "508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982",
            digest.toHex()
        )
    }

    @Test
    fun chacha20Poly1305MatchesRfc8439TestVector() {
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = byteArrayOf(0x07, 0x00, 0x00, 0x00, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47)
        val aad = byteArrayOf(
            0x50, 0x51, 0x52, 0x53,
            0xc0.toByte(), 0xc1.toByte(), 0xc2.toByte(), 0xc3.toByte(),
            0xc4.toByte(), 0xc5.toByte(), 0xc6.toByte(), 0xc7.toByte()
        )
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
            .toByteArray(Charsets.US_ASCII)
        val out = HotaruWarpManager.chacha20Poly1305Encrypt(key, nonce, pt, aad)
        val tag = out.copyOfRange(out.size - 16, out.size)
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", tag.toHex())
    }

    @Test
    fun wgHandshakeInitiationProducesValid148BytePacket() {
        val pkt = HotaruWarpManager.buildWgHandshakeInitiation(
            privateKeyB64 = "QLRIGCkOEK9cjH8rnKgzy3Mrz0DA0X5CM+4TU9FizHg=",
            peerPublicKeyB64 = HotaruWarpManager.WARP_PEER_PUBLIC_KEY,
            reserved = byteArrayOf(12, 34, 56)
        )
        assertNotNull(pkt)
        assertEquals(148, pkt!!.size)
        assertEquals(0x01.toByte(), pkt[0])
        assertEquals(12.toByte(), pkt[1])
        assertEquals(34.toByte(), pkt[2])
        assertEquals(56.toByte(), pkt[3])
        assertTrue(pkt.copyOfRange(116, 132).any { it != 0.toByte() })
        assertTrue(pkt.copyOfRange(132, 148).all { it == 0.toByte() })
    }

    @Test
    fun quicVersionProbeIs1200BytesAndValidatorMatchesVn() {
        val probe = HotaruWarpManager.buildQuicVersionProbe()
        assertEquals(1200, probe.size)
        assertEquals(0xc0.toByte(), probe[0])
        val vn = ByteArray(27).apply { this[0] = 0x90.toByte() }
        assertTrue(HotaruWarpManager.isValidQuicVnResponse(vn, vn.size))
        vn[1] = 1
        assertFalse(HotaruWarpManager.isValidQuicVnResponse(vn, vn.size))
    }

    @Test
    fun warpInWarpBuildsTwoHopDialerProxyJsonArray() {
        val raw = HotaruWarpManager.buildWarpInWarpOutboundsJson(
            privKey = "QLRIGCkOEK9cjH8rnKgzy3Mrz0DA0X5CM+4TU9FizHg=",
            ipv4 = "172.16.0.2",
            reservedCsv = "1,2,3",
            entryEndpoint = "162.159.195.8" to 8854,
            exitEndpoint = "162.159.192.1" to 2408
        )
        val arr = JsonParser.parseString(raw).asJsonArray
        assertEquals(2, arr.size())
        assertEquals("proxy", arr[0].asJsonObject.get("tag").asString)
        assertEquals(
            "warp-entry",
            arr[0].asJsonObject.getAsJsonObject("streamSettings")
                .getAsJsonObject("sockopt").get("dialerProxy").asString
        )
        assertEquals("warp-entry", arr[1].asJsonObject.get("tag").asString)
    }

    @Test
    fun byeDpiSosOutboundTargetsLoopbackSocks5() {
        val raw = HotaruByeDpiManager.buildSosOutboundJson(10889)
        val obj = JsonParser.parseString(raw).asJsonObject
        assertEquals("socks", obj.get("protocol").asString)
        assertEquals("UseIPv4", obj.get("targetStrategy").asString)
        val settings = obj.getAsJsonObject("settings")
        assertEquals("127.0.0.1", settings.get("address").asString)
        assertEquals(10889, settings.get("port").asInt)

        // Regression test: Gson deserialization into V2rayConfig.OutboundBean must NOT drop address/port!
        val parsed = com.v2ray.ang.util.JsonUtil.fromJsonSafe(raw, com.v2ray.ang.dto.V2rayConfig.OutboundBean::class.java)
        assertNotNull(parsed)
        assertEquals("socks", parsed?.protocol)
        assertEquals("UseIPv4", parsed?.targetStrategy)
        assertEquals("127.0.0.1", parsed?.settings?.address)
        assertEquals(10889, parsed?.settings?.port)
    }

    @Test
    fun warpInWarpAndByeDpiAreClassifiedAndLabeledCorrectly() {
        val wow = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.CUSTOM_OUTBOUND).apply {
            remarks = "HotaruNet #000 | ☁️ WARP-in-WARP | WoW (162.159.195.8->188.114.99.100)"
        }
        assertEquals(HotaruSmartEngine.ProtocolFamily.WARP_MASQUE, HotaruSmartEngine.classifyProtocolFamily(wow))
        assertEquals(HotaruSmartEngine.TransportTier.WARP_DEDICATED, HotaruSmartEngine.classifyTransportTier(wow))
        assertEquals("Cloudflare WARP-in-WARP • WoW", HotaruSmartEngine.describeProfileMethod("wow_guid", wow))

        val masqueH2 = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.MASQUE).apply {
            remarks = "HotaruNet #000 | 🛡️ Cloudflare MASQUE-H2 | TCP443 (162.159.198.1:443)"
            alpn = "h2"
        }
        assertEquals("Cloudflare MASQUE • H2", HotaruSmartEngine.describeProfileMethod("h2_guid", masqueH2))

        val bye = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.CUSTOM_OUTBOUND).apply {
            remarks = HotaruByeDpiManager.BYEDPI_REMARKS
        }
        assertEquals("SOS ByeDPI • Local DPI Split", HotaruSmartEngine.describeProfileMethod("bye_guid", bye))
    }

    @Test
    fun masqueH3AndH2ScoutPoolsCoverBroadCloudflareRangesAndPreserveCachedWinner() {
        val cachedH3 = "162.159.198.77" to 8095
        val h3Pool = HotaruWarpManager.generateMasqueH3ScoutPool(sampleCount = 24, cachedWinner = cachedH3)
        assertEquals(24, h3Pool.size)
        assertEquals(cachedH3, h3Pool.first())
        assertTrue(h3Pool.all { (host, port) ->
            (host.startsWith("162.159.198.") || host.startsWith("162.159.197.")) && port > 0
        })

        val cachedH2 = "162.159.197.42" to 443
        val h2Pool = HotaruWarpManager.generateMasqueH2ScoutPool(sampleCount = 16, cachedWinner = cachedH2)
        assertEquals(16, h2Pool.size)
        assertEquals(cachedH2, h2Pool.first())
        assertTrue(h2Pool.all { (host, port) ->
            (host.startsWith("162.159.198.") || host.startsWith("162.159.197.")) && port == 443
        })
    }

    @Test
    fun masqueCacheIsolatesWinnersPerNetwork() {
        val now = 1_700_000_000_000L
        HotaruWarpManager.saveCachedMasqueEndpoint("162.159.198.11" to 443, isH3 = true, networkKey = "wifi:isp_a", nowMs = now)
        HotaruWarpManager.saveCachedMasqueEndpoint("162.159.197.22" to 8095, isH3 = true, networkKey = "cell:isp_b", nowMs = now)

        assertEquals(
            "162.159.198.11" to 443,
            HotaruWarpManager.loadCachedMasqueEndpoint(isH3 = true, networkKey = "wifi:isp_a", nowMs = now + 5_000L)
        )
        assertEquals(
            "162.159.197.22" to 8095,
            HotaruWarpManager.loadCachedMasqueEndpoint(isH3 = true, networkKey = "cell:isp_b", nowMs = now + 5_000L)
        )
        // Expired cache (>10 minutes) must return null
        assertEquals(
            null,
            HotaruWarpManager.loadCachedMasqueEndpoint(isH3 = true, networkKey = "wifi:isp_a", nowMs = now + 11 * 60 * 1000L)
        )
    }

    @Test
    fun byeDpiSosIsIsolatedFromPrimaryProtocolMatrixAndSupportsDedicatedLock() {
        val bye = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.CUSTOM_OUTBOUND).apply {
            remarks = HotaruByeDpiManager.BYEDPI_REMARKS
        }
        val ws = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.VLESS).apply {
            remarks = "WS Node"
            network = "ws"
            security = "tls"
        }

        // Normalize supports isolated sos_byedpi lock
        assertEquals(
            HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI,
            HotaruSmartEngine.normalizeProtocolLock("sos_byedpi")
        )

        // Filtering by ws_grpc_tls must NEVER include SOS ByeDPI
        val wsOnly = HotaruSmartEngine.filterConfigsByProtocolLock(listOf(bye, ws), "ws_grpc_tls")
        assertEquals(1, wsOnly.size)
        assertEquals("WS Node", wsOnly.first().remarks)

        // Filtering by sos_byedpi returns ONLY SOS ByeDPI
        val sosOnly = HotaruSmartEngine.filterConfigsByProtocolLock(listOf(bye, ws), HotaruSmartEngine.PROTOCOL_LOCK_SOS_BYEDPI)
        assertEquals(1, sosOnly.size)
        assertTrue(HotaruSmartEngine.isByeDpiSosProfile(sosOnly.first()))

        // Protocol health matrix must NOT count SOS ByeDPI under WS/gRPC+TLS
        HotaruSmartEngine.seedProtocolHealthMatrixFromConfigs(listOf(bye), markTesting = false)
        val wsEntry = HotaruSmartEngine.protocolHealthMatrixFlow.value.first {
            it.family == HotaruSmartEngine.ProtocolFamily.WS_GRPC_TLS
        }
        assertEquals(0, wsEntry.availableNodes)

        // Regression test: SOS ByeDPI (127.0.0.1 CUSTOM_OUTBOUND) and WARP-in-WARP must be selectable
        // and NEVER rejected by isBogusOrFragileConfig or EConfigType.isHotaruSupported.
        bye.server = "127.0.0.1"
        bye.serverPort = "10889"
        assertTrue(HotaruSmartEngine.isHotaruSelectableProfile(bye, emergencyAllowed = true))
        assertFalse(HotaruSmartEngine.isHotaruSelectableProfile(bye, emergencyAllowed = false))
        assertFalse(HotaruSmartEngine.isBogusOrFragileConfig(bye))

        val wow = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.CUSTOM_OUTBOUND).apply {
            remarks = "HotaruNet #000 | ☁️ WARP-in-WARP | WoW"
            server = "162.159.195.8"
            serverPort = "2408"
        }
        assertTrue(HotaruSmartEngine.isHotaruSelectableProfile(wow, emergencyAllowed = false))
        assertFalse(HotaruSmartEngine.isBogusOrFragileConfig(wow))
    }

    @Test
    fun coreConfigManagerPostProcessForSpeedtestForcesDoHThroughProxyForByeDpiSos() {
        val cfg = com.v2ray.ang.dto.V2rayConfig(
            log = com.v2ray.ang.dto.V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(),
            routing = com.v2ray.ang.dto.V2rayConfig.RoutingBean(domainStrategy = "IPIfNonMatch", rules = arrayListOf()),
        )
        com.v2ray.ang.core.CoreConfigManager.postProcessForSpeedtest(cfg, isByeDpiSos = true)

        val servers = cfg.dns?.servers.orEmpty().map { it.toString() }
        assertTrue(servers.contains("https://1.1.1.1/dns-query"), "Expected Cloudflare DoH 1.1.1.1")
        assertTrue(servers.contains("https://1.0.0.1/dns-query"), "Expected Cloudflare DoH 1.0.0.1")
        assertTrue(servers.none { it == "1.1.1.1" }, "Must not contain plaintext 1.1.1.1")
        assertTrue(servers.none { it == "localhost" }, "Must not contain localhost")
        assertEquals(com.v2ray.ang.AppConfig.TAG_DNS, cfg.dns?.tag)
        assertEquals("UseIPv4", cfg.dns?.queryStrategy)
        assertTrue(
            cfg.routing.rules.any {
                it.outboundTag == com.v2ray.ang.AppConfig.TAG_PROXY &&
                    it.inboundTag?.contains(com.v2ray.ang.AppConfig.TAG_DNS) == true
            },
            "Expected TAG_DNS -> TAG_PROXY routing rule"
        )
    }

    @Test
    fun defaultTcpFragmentFinalMaskSplitsThroughSniAndMasqueH2PrioritizesRealMasqueEndpoints() {
        val parsed = JsonParser.parseString(FmtBase.DEFAULT_TCP_FRAGMENT_FINAL_MASK).asJsonObject
        val tcp = parsed.getAsJsonArray("tcp")
        assertEquals(1, tcp.size())
        val settings = tcp[0].asJsonObject.getAsJsonObject("settings")
        assertEquals("tlshello", settings.get("packets").asString)
        assertEquals("10-20", settings.get("length").asString)
        assertTrue(settings.get("maxSplit").asString.toInt() >= 12, "maxSplit must reach SNI extension")

        assertEquals("162.159.198.2", HotaruWarpManager.CLEAN_MASQUE_H2_ENDPOINTS.first().first)
        assertEquals(443, HotaruWarpManager.CLEAN_MASQUE_H2_ENDPOINTS.first().second)
    }
}
