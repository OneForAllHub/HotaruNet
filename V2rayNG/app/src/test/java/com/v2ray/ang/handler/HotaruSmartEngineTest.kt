package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.HotaruTunnelProbe
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.VlessFmt
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket

class HotaruSmartEngineTest {

    @Test
    fun `network profiles separate operator and network without storing identifiers`() {
        val profile = HotaruSmartEngine.networkProfileKey("43211", "123")
        assertEquals(profile, HotaruSmartEngine.networkProfileKey("43211", "123"))
        assertTrue(profile != HotaruSmartEngine.networkProfileKey("43235", "123"))
        assertTrue(profile != HotaruSmartEngine.networkProfileKey("43211", "456"))
        assertFalse(profile.contains("43211"))
        assertEquals("", HotaruSmartEngine.networkProfileKey("43211", ""))
    }

    @Test
    fun `configIdentity generates deterministic SHA-256 fingerprint`() {
        val p1 = ProfileItem(configType = EConfigType.VLESS, server = "1.2.3.4", serverPort = "443", remarks = "Node 1")
        val p2 = ProfileItem(configType = EConfigType.VLESS, server = "1.2.3.4", serverPort = "443", remarks = "Node 1")
        val p3 = ProfileItem(configType = EConfigType.VLESS, server = "5.6.7.8", serverPort = "443", remarks = "Node 2")

        val id1 = HotaruSmartEngine.configIdentity(p1)
        val id2 = HotaruSmartEngine.configIdentity(p2)
        val id3 = HotaruSmartEngine.configIdentity(p3)

        assertNotNull(id1)
        assertEquals(64, id1.length)
        assertEquals(id1, id2)
        assertTrue(id1 != id3)
    }

    @Test
    fun `network kind MTU and timeouts are tuned for high-throughput streaming`() {
        assertEquals(1380, HotaruSmartEngine.NetworkKind.WIFI.mtu)
        assertEquals(1380, HotaruSmartEngine.NetworkKind.ETHERNET.mtu)
        assertEquals(1360, HotaruSmartEngine.NetworkKind.CELLULAR.mtu)
        assertEquals("300,60", HotaruSmartEngine.NetworkKind.WIFI.hevTimeout)
        assertEquals("180,45", HotaruSmartEngine.NetworkKind.CELLULAR.hevTimeout)
    }

    @Test
    fun `extractPrebenchmarkedKilobytesPerSecond handles multi-megabit units accurately`() {
        assertEquals(1024L, HotaruSmartEngine.extractPrebenchmarkedKilobytesPerSecond("HotaruNet #001 | 1.0 MiB/s"))
        assertEquals(2000L, HotaruSmartEngine.extractPrebenchmarkedKilobytesPerSecond("HotaruNet #002 | 2.0 MB/s"))
        assertEquals(512L, HotaruSmartEngine.extractPrebenchmarkedKilobytesPerSecond("HotaruNet #003 | 500 KiB/s"))
        assertEquals(250L, HotaruSmartEngine.extractPrebenchmarkedKilobytesPerSecond("HotaruNet #004 | 250 KB/s"))
        assertEquals(0L, HotaruSmartEngine.extractPrebenchmarkedKilobytesPerSecond("HotaruNet #005 | No Speed"))
    }

    @Test
    fun `candidate scoring is geographically neutral across all countries`() {
        val euProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.1", serverPort = "443", remarks = "HotaruNet | 🇩🇪 Germany | REALITY 1500KB/s")
        val usProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.2", serverPort = "443", remarks = "HotaruNet | 🇺🇸 United States | REALITY 1500KB/s")
        val sgProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.3", serverPort = "443", remarks = "HotaruNet | 🇸🇬 Singapore | REALITY 1500KB/s")

        val euScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = euProfile,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            recentNetBps = 2_000_000L,
            recentNetLatencyMs = 90L,
        )
        val usScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = usProfile,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            recentNetBps = 2_000_000L,
            recentNetLatencyMs = 90L,
        )
        val sgScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = sgProfile,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            recentNetBps = 2_000_000L,
            recentNetLatencyMs = 90L,
        )
        assertEquals(euScore, usScore)
        assertEquals(euScore, sgScore)
    }

    @Test
    fun `scoreVerifiedCandidate favors high download speed over low ping`() {
        val slowLowPingProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.11", serverPort = "443", remarks = "🇩🇪 LowPing 700KB/s")
        val fastHighPingProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.12", serverPort = "443", remarks = "🇺🇸 HighSpeed 2000KB/s")
        val candSlowLowPing = HotaruSmartEngine.CandidatePotential("eu", slowLowPingProfile, 700L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)
        val candFastHighPing = HotaruSmartEngine.CandidatePotential("us", fastHighPingProfile, 2000L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)

        // 700 KB/s at 80ms = 56 KB in 80ms; 2000 KB/s at 400ms = 800 KB in 400ms (or same 32KB asset downloaded faster in 16ms vs 46ms, using equal payload delay/bytes check)
        val slowLowPingScore = HotaruSmartEngine.scoreVerifiedCandidate(candSlowLowPing, delay = 47L, bytes = 32_768) // ~697 KB/s, 47ms
        // Actually use realistic speeds: 700 KB/s over 32KB takes ~46ms; simulate 700 KB/s vs 2000 KB/s directly with 262KB/512KB payload or delay comparison:
        val fastRemote = HotaruSmartEngine.scoreVerifiedCandidate(candFastHighPing, delay = 200L, bytes = 400_000) // 2,000,000 B/s at 200ms
        val slowLocal = HotaruSmartEngine.scoreVerifiedCandidate(candSlowLowPing, delay = 50L, bytes = 35_000) // 700,000 B/s at 50ms
        assertTrue(fastRemote.finalScore > slowLocal.finalScore)
    }

    @Test
    fun `scoreVerifiedCandidate favors lower latency when throughput is comparable`() {
        val lowLatencyProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.21", serverPort = "443", remarks = "🇩🇪 Germany 1500KB/s")
        val highLatencyProfile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.22", serverPort = "443", remarks = "🇺🇸 USA 2000KB/s")
        val candLowLatency = HotaruSmartEngine.CandidatePotential("de", lowLatencyProfile, 1500L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)
        val candHighLatency = HotaruSmartEngine.CandidatePotential("us", highLatencyProfile, 2000L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)

        val lowLatencyVerified = HotaruSmartEngine.scoreVerifiedCandidate(candLowLatency, delay = 110L, bytes = 32_768, wireBpsOverride = 135_000L)
        val highLatencyVerified = HotaruSmartEngine.scoreVerifiedCandidate(candHighLatency, delay = 470L, bytes = 32_768, wireBpsOverride = 135_000L)
        assertTrue(lowLatencyVerified.finalScore > highLatencyVerified.finalScore)
    }

    @Test
    fun `classifyTransportTier maps protocols and shields correctly`() {
        val directDpi = ProfileItem(configType = EConfigType.CUSTOM_OUTBOUND, remarks = "HotaruNet #000 | ⚡ Direct DPI Shield | Zapret Zero-Hop")
        assertEquals(HotaruSmartEngine.TransportTier.DIRECT_DPI_SHIELD, HotaruSmartEngine.classifyTransportTier(directDpi))

        val warp = ProfileItem(configType = EConfigType.WIREGUARD, remarks = "HotaruNet #000 | 🇪🇺 Cloudflare WARP | Dedicated Turbo (WireGuard)")
        assertEquals(HotaruSmartEngine.TransportTier.MULTI_PROTO, HotaruSmartEngine.classifyTransportTier(warp))

        val reality = ProfileItem(configType = EConfigType.VLESS, security = AppConfig.REALITY, flow = "xtls-rprx-vision")
        assertEquals(HotaruSmartEngine.TransportTier.REALITY_VISION, HotaruSmartEngine.classifyTransportTier(reality))

        val hy2 = ProfileItem(configType = EConfigType.HYSTERIA2)
        assertEquals(HotaruSmartEngine.TransportTier.HYSTERIA2, HotaruSmartEngine.classifyTransportTier(hy2))

        val xhttp = ProfileItem(configType = EConfigType.VLESS, network = "xhttp", security = AppConfig.TLS)
        assertEquals(HotaruSmartEngine.TransportTier.XHTTP, HotaruSmartEngine.classifyTransportTier(xhttp))

        val xhttpReality = ProfileItem(configType = EConfigType.VLESS, network = "xhttp", security = AppConfig.REALITY)
        assertEquals(HotaruSmartEngine.TransportTier.XHTTP, HotaruSmartEngine.classifyTransportTier(xhttpReality))

        val grpcReality = ProfileItem(configType = EConfigType.VLESS, network = "grpc", security = AppConfig.REALITY)
        assertEquals(HotaruSmartEngine.TransportTier.GRPC, HotaruSmartEngine.classifyTransportTier(grpcReality))
    }

    @Test
    fun `extractHostAndRemarksForHarvest parses both vmess base64 JSON and standard URIs`() {
        val vmessJson = """{"v":"2","ps":"HotaruNet #015 | 🇩🇪 Germany | WS+TLS 1200KB/s","add":"172.66.0.1","port":"443","id":"60441548-b68e-43b2-8191-e3b884be4b3c","net":"ws","tls":"tls"}"""
        val vmessUri = "vmess://" + java.util.Base64.getEncoder().encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val (vmessHost, vmessRemarks) = HotaruSmartEngine.extractHostAndRemarksForHarvest(vmessUri)
        assertEquals("172.66.0.1", vmessHost)
        assertEquals("HotaruNet #015 | 🇩🇪 Germany | WS+TLS 1200KB/s", vmessRemarks)

        val vlessUri = "vless://00000000-0000-0000-0000-000000000000@198.51.100.42:443?type=tcp&security=reality#HotaruNet%20%23001%20%7C%20REALITY%202400KB/s"
        val (vlessHost, vlessRemarks) = HotaruSmartEngine.extractHostAndRemarksForHarvest(vlessUri)
        assertEquals("198.51.100.42", vlessHost)
        assertEquals("HotaruNet #001 | REALITY 2400KB/s", vlessRemarks)
    }

    @Test
    fun `isCleanHarvestUri rejects scanner server IP and bogus URIs`() {
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("vless://uuid@31.56.7.237:443?type=tcp&security=reality"))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("vless://uuid@31.56.7.99:443?type=tcp&security=reality"))
        val selfVmessJson = """{"v":"2","ps":"self","add":"31.56.7.237","port":"443","id":"00000000-0000-0000-0000-000000000000"}"""
        val selfVmessUri = "vmess://" + java.util.Base64.getEncoder().encodeToString(selfVmessJson.toByteArray(Charsets.UTF_8))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri(selfVmessUri))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("vless://uuid@127.0.0.1:443?type=tcp&security=reality"))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("trojan://pwd@[2607:9d00:2000:29c::9051:bd97]:2097?security=reality"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("vless://uuid@198.51.100.42:443?type=tcp&security=reality"))
    }

    @Test
    fun `stage1 queue orders by user-measured RTT before cloud score`() {
        fun candidate(id: String, rtt: Long, score: Long): HotaruSmartEngine.CandidatePotential =
            HotaruSmartEngine.CandidatePotential(
                id,
                ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.9", serverPort = "443", remarks = id),
                0L,
                false,
                HotaruSmartEngine.TransportTier.REALITY_VISION,
                443,
                "198.51.100.0/24",
                score,
                userRttMs = rtt,
            )

        val us = candidate("us", rtt = 280L, score = 20_000L)
        val eu = candidate("eu", rtt = 110L, score = 10_000L)
        val unknownUdp = candidate("udp", rtt = 0L, score = 30_000L)
        val ordered = HotaruSmartEngine.sortCandidatesByUserPing(listOf(us, eu, unknownUdp))
        assertEquals(listOf("eu", "us", "udp"), ordered.map { it.guid })
    }

    @Test
    fun `gaming stability prefers low-ping route over high-ping route`() {
        val lowPing = HotaruSmartEngine.evaluateGamingStability(
            listOf(100L, 104L, 99L, 102L, 101L, 103L, 100L, 98L), 8,
        )
        val highPing = HotaruSmartEngine.evaluateGamingStability(
            listOf(280L, 285L, 282L, 278L, 283L, 281L, 279L, 284L), 8,
        )
        assertTrue(lowPing.avgPingMs < highPing.avgPingMs)
        assertTrue(lowPing.stabilityScore > highPing.stabilityScore)
    }

    @Test
    fun `computeCandidatePotentialScore adapts to user network kind and empirical bandwidth`() {
        val profile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.42", serverPort = "443")
        val fastScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = profile,
            prebenchKbps = 2500L,
            isEuro = true,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            networkKind = HotaruSmartEngine.NetworkKind.CELLULAR,
            downstreamKbps = 12000,
            recentNetBps = 1_800_000L,
            recentNetLatencyMs = 140L,
        )
        val slowScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = profile,
            prebenchKbps = 120L,
            isEuro = true,
            tier = HotaruSmartEngine.TransportTier.MULTI_PROTO,
            port = 8443,
            isFragile = false,
            networkKind = HotaruSmartEngine.NetworkKind.CELLULAR,
            downstreamKbps = 12000,
            recentNetBps = 0L,
        )
        val throttledOnUserIspScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = profile,
            prebenchKbps = 2500L,
            isEuro = true,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            networkKind = HotaruSmartEngine.NetworkKind.CELLULAR,
            downstreamKbps = 12000,
            recentNetBps = 15_000L, // Throttled (< 64 KB/s) on user's ISP despite 2500 KB/s remark
        )
        val unprobedSameRemarkScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = profile,
            prebenchKbps = 2500L,
            isEuro = true,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            isFragile = false,
            networkKind = HotaruSmartEngine.NetworkKind.CELLULAR,
            downstreamKbps = 12000,
            recentNetBps = 0L,
        )
        assertTrue(fastScore > slowScore)
        assertTrue(fastScore > unprobedSameRemarkScore)
        assertTrue(throttledOnUserIspScore < unprobedSameRemarkScore)
    }

    @Test
    fun `scoreVerifiedCandidate prioritizes real payload download over 204-only fallback regardless of remark`() {
        val p1 = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.10", serverPort = "443", remarks = "Real Payload 400KB/s")
        val p2 = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.20", serverPort = "443", remarks = "204 Only 3000KB/s")
        val candPayload = HotaruSmartEngine.CandidatePotential("g1", p1, 400L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)
        val cand204Only = HotaruSmartEngine.CandidatePotential("g2", p2, 3000L, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 1000L)

        val verifiedPayload = HotaruSmartEngine.scoreVerifiedCandidate(candPayload, delay = 240L, bytes = 32768)
        val verified204Only = HotaruSmartEngine.scoreVerifiedCandidate(cand204Only, delay = 180L, bytes = 0)

        assertTrue(verifiedPayload.finalScore > verified204Only.finalScore)
    }

    @Test
    fun `computeAdaptiveTierBonus boosts fast user-network tiers and penalizes failing tiers`() {
        val now = 1_000_000_000L
        val fastStat = HotaruSmartEngine.TierNetworkStat(samples = 3, ewmaKbps = 1200L, failStreak = 0, updatedAt = now)
        val failingStat = HotaruSmartEngine.TierNetworkStat(samples = 3, ewmaKbps = 0L, failStreak = 3, updatedAt = now)
        val staleStat = HotaruSmartEngine.TierNetworkStat(samples = 3, ewmaKbps = 1200L, failStreak = 0, updatedAt = now - 48 * 60 * 60_000L)

        assertTrue(HotaruSmartEngine.computeAdaptiveTierBonus(fastStat, now) > 0L)
        assertTrue(HotaruSmartEngine.computeAdaptiveTierBonus(failingStat, now) < 0L)
        assertEquals(0L, HotaruSmartEngine.computeAdaptiveTierBonus(staleStat, now))
        assertEquals(0L, HotaruSmartEngine.computeAdaptiveTierBonus(null, now))
    }

    @Test
    fun `warp endpoints include non-standard clean Anycast ports`() {
        val endpoints = HotaruWarpManager.CLEAN_WARP_ENDPOINTS
        assertTrue(endpoints.isNotEmpty())
        val ports = endpoints.map { it.second }.toSet()
        // Must include key Iranian anti-censorship ports (500, 854, 894, 908, 1074, 1194, 2408, 4500)
        assertTrue(ports.contains(500))
        assertTrue(ports.contains(894))
        assertTrue(ports.contains(1074))
        assertTrue(ports.contains(4500))
    }

    @Test
    fun `normalizeHostOnly deduplicates IPv4 addresses into slash 24 subnets`() {
        val p1 = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.1")
        val p2 = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.254")
        val p3 = ProfileItem(configType = EConfigType.VLESS, server = "198.51.101.1")
        val domain = ProfileItem(configType = EConfigType.VLESS, server = "de.example.com")

        assertEquals("198.51.100.0/24", HotaruSmartEngine.normalizeHostOnly(p1))
        assertEquals("198.51.100.0/24", HotaruSmartEngine.normalizeHostOnly(p2))
        assertEquals("198.51.101.0/24", HotaruSmartEngine.normalizeHostOnly(p3))
        assertEquals("de.example.com", HotaruSmartEngine.normalizeHostOnly(domain))
    }

    @Test
    fun `buildRemainingVerifiedQueue evicts failed and blacklisted candidates while placing next winner last`() {
        val raw = listOf("g1", "g2", "g3", "g4", "g5")
        val blacklisted = setOf("g2", "g4")
        val queue = HotaruSmartEngine.buildRemainingVerifiedQueue(
            rawVerified = raw,
            failedGuid = "g1",
            nextGuid = "g5",
            blacklisted = blacklisted,
        )
        assertEquals(listOf("g3", "g5"), queue)
    }

    @Test
    fun `buildStratifiedCandidateBatch enforces slash 24 host diversity before repeating same subnet`() {
        val sameSubnetCands = (1..5).map { idx ->
            val p = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.$idx", serverPort = "443")
            HotaruSmartEngine.CandidatePotential("same-$idx", p, 2000L - idx, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "198.51.100.0/24", 5000L - idx)
        }
        val diverseSubnetCands = (1..4).map { idx ->
            val p = ProfileItem(configType = EConfigType.VLESS, server = "203.0.$idx.10", serverPort = "443")
            HotaruSmartEngine.CandidatePotential("div-$idx", p, 1000L - idx, false, HotaruSmartEngine.TransportTier.REALITY_VISION, 443, "203.0.$idx.0/24", 4000L - idx)
        }
        val batch = HotaruSmartEngine.buildStratifiedCandidateBatch(sameSubnetCands + diverseSubnetCands, targetSize = 5)
        val hosts = batch.map { it.hostKey }.toSet()
        assertEquals(5, batch.size)
        assertEquals(5, hosts.size)
    }

    @Test
    fun `normal mode stage1 ranking keeps high-bandwidth distant route ahead of slow low-ping node`() {
        val slowLowPing = HotaruSmartEngine.CandidatePotential(
            guid = "eu-slow",
            profile = ProfileItem(configType = EConfigType.VLESS, server = "198.51.100.1", serverPort = "443"),
            prebenchKbps = 250L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            hostKey = "198.51.100.0/24",
            potentialScore = 6000L - (80L * 6L),
            userRttMs = 80L,
        )
        val fastRemote = HotaruSmartEngine.CandidatePotential(
            guid = "us-fast",
            profile = ProfileItem(configType = EConfigType.VLESS, server = "203.0.113.1", serverPort = "443"),
            prebenchKbps = 5000L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            port = 443,
            hostKey = "203.0.113.0/24",
            potentialScore = 16000L - (210L * 6L),
            userRttMs = 210L,
        )
        val ordered = HotaruSmartEngine.sortNormalStage1Candidates(listOf(slowLowPing, fastRemote))
        assertEquals(listOf("us-fast", "eu-slow"), ordered.map { it.guid })
    }

    @Test
    fun `modern AEAD shadowsocks and sustained wire speed override boost high-bandwidth nodes`() {
        val ssAead = ProfileItem(configType = EConfigType.SHADOWSOCKS, method = "aes-256-gcm")
        assertTrue(HotaruSmartEngine.isAeadShadowsocks(ssAead))
        assertFalse(HotaruSmartEngine.isModernOrOutlineShadowsocks(ssAead))
        val ssLegacy = ProfileItem(configType = EConfigType.SHADOWSOCKS, method = "rc4-md5")
        assertFalse(HotaruSmartEngine.isAeadShadowsocks(ssLegacy))

        val candA = HotaruSmartEngine.CandidatePotential("slow", ssAead, 2000L, false, HotaruSmartEngine.TransportTier.MULTI_PROTO, 443, "1.1.1.0/24", 1000L)
        val candB = HotaruSmartEngine.CandidatePotential("fast", ssAead, 1500L, false, HotaruSmartEngine.TransportTier.MULTI_PROTO, 443, "2.2.2.0/24", 1000L)
        val slowVerified = HotaruSmartEngine.scoreVerifiedCandidate(candA, delay = 180L, bytes = 262_144, wireBpsOverride = 80_000L)
        val fastVerified = HotaruSmartEngine.scoreVerifiedCandidate(candB, delay = 220L, bytes = 262_144, wireBpsOverride = 850_000L)
        assertTrue(fastVerified.finalScore > slowVerified.finalScore)
        assertEquals(850_000L, fastVerified.wireBps)
    }

    @Test
    fun `selectFastPathGuids prioritizes last winner, deduplicates, filters inactive and blacklisted`() {
        val selected = HotaruSmartEngine.selectFastPathGuids(
            lastWinnerGuid = "g2",
            verifiedGuids = listOf("g1", "g2", "g3", "g-dead", "g-missing", "g4", "g5", "g6", "g7"),
            activeGuids = setOf("g1", "g2", "g3", "g-dead", "g4", "g5", "g6", "g7"),
            blacklisted = setOf("g-dead"),
            limit = 6,
        )
        assertEquals(listOf("g2", "g1", "g3", "g4", "g5", "g6"), selected)
        assertTrue(HotaruSmartEngine.selectFastPathGuids(
            lastWinnerGuid = "g-dead",
            verifiedGuids = emptyList(),
            activeGuids = setOf("g-dead"),
            blacklisted = setOf("g-dead"),
        ).isEmpty())
    }

    @Test
    fun `popValidHotBackupEntry enforces network, TTL, blacklist, and score priority`() {
        HotaruSmartEngine.clearHotBackupQueue()
        val now = 1_000_000L
        HotaruSmartEngine.seedHotBackupForTest(
            listOf(
                HotaruSmartEngine.HotBackupEntry("g-expired", "net-a", 120L, 500_000L, now - 130_000L, 99_999L),
                HotaruSmartEngine.HotBackupEntry("g-slow", "net-a", 180L, 200_000L, now - 5_000L, 20_000L),
                HotaruSmartEngine.HotBackupEntry("g-fast", "net-a", 150L, 900_000L, now - 5_000L, 80_000L),
            )
        )
        val first = HotaruSmartEngine.popValidHotBackupEntry(
            failedGuid = "g-current",
            scanNetwork = "net-a",
            blacklisted = emptySet(),
            nowMs = now,
        )
        assertNotNull(first)
        assertEquals("g-fast", first!!.guid)

        // Expired entry should have been purged; only g-slow remains.
        assertEquals(1, HotaruSmartEngine.peekHotBackupCount())
        val second = HotaruSmartEngine.popValidHotBackupEntry(
            failedGuid = "g-slow",
            scanNetwork = "net-a",
            blacklisted = emptySet(),
            nowMs = now,
        )
        assertNull(second)
        assertEquals(0, HotaruSmartEngine.peekHotBackupCount())

        // Also enforce network mismatch and blacklist filtering
        HotaruSmartEngine.seedHotBackupForTest(
            listOf(
                HotaruSmartEngine.HotBackupEntry("g-wrong-net", "net-b", 120L, 500_000L, now - 5_000L, 99_999L),
                HotaruSmartEngine.HotBackupEntry("g-blacklisted", "net-a", 120L, 500_000L, now - 5_000L, 99_999L),
                HotaruSmartEngine.HotBackupEntry("g-ok", "net-a", 140L, 700_000L, now - 5_000L, 50_000L),
            )
        )
        val picked = HotaruSmartEngine.popValidHotBackupEntry(
            failedGuid = null,
            scanNetwork = "net-a",
            blacklisted = setOf("g-blacklisted"),
            nowMs = now,
        )
        assertEquals("g-ok", picked?.guid)
        assertEquals(0, HotaruSmartEngine.peekHotBackupCount())
        HotaruSmartEngine.clearHotBackupQueue()
    }

    @Test
    fun `HotaruTunnelProbe reuses single SOCKS5 keep-alive socket across two payload requests`() {
        val serverSocket = ServerSocket(0)
        val serverPort = serverSocket.localPort
        val acceptedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val requestsOnSocket = java.util.concurrent.atomic.AtomicInteger(0)

        val serverThread = Thread {
            try {
                serverSocket.soTimeout = 5000
                val client = serverSocket.accept()
                acceptedCount.incrementAndGet()
                client.soTimeout = 5000
                val inp = client.getInputStream()
                val out = client.getOutputStream()
                // Read SOCKS5 greet (VER, NMETHODS, METHOD)
                inp.read(); inp.read(); inp.read()
                out.write(byteArrayOf(0x05, 0x00))
                out.flush()
                // Read SOCKS5 CONNECT (VER, CMD, RSV, ATYP=3, LEN, HOST..., PORT(2))
                inp.read(); inp.read(); inp.read(); inp.read()
                val hostLen = inp.read()
                repeat(hostLen + 2) { inp.read() }
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                out.flush()

                fun readHttpHeaders(): Boolean {
                    val buf = ByteArray(2048)
                    var len = 0
                    while (len < buf.size) {
                        val b = inp.read()
                        if (b < 0) return false
                        buf[len++] = b.toByte()
                        if (len >= 4 && buf[len - 4] == '\r'.code.toByte() && buf[len - 3] == '\n'.code.toByte() &&
                            buf[len - 2] == '\r'.code.toByte() && buf[len - 1] == '\n'.code.toByte()
                        ) {
                            return true
                        }
                    }
                    return false
                }

                // Request 1: exact Content-Length 16384 keep-alive
                if (readHttpHeaders()) {
                    requestsOnSocket.incrementAndGet()
                    val body1 = ByteArray(16_384) { 'A'.code.toByte() }
                    val hdr1 = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${body1.size}\r\nConnection: keep-alive\r\n\r\n"
                    out.write(hdr1.toByteArray(Charsets.US_ASCII))
                    out.write(body1)
                    out.flush()
                }
                // Request 2: chunked on the SAME TCP socket
                if (readHttpHeaders()) {
                    requestsOnSocket.incrementAndGet()
                    val body2 = ByteArray(32_768) { 'B'.code.toByte() }
                    val hdr2 = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    out.write(hdr2.toByteArray(Charsets.US_ASCII))
                    out.write("${Integer.toHexString(body2.size)}\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(body2)
                    out.write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
                client.close()
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        runBlocking {
            val first = HotaruTunnelProbe.requestKeepAlive(
                port = serverPort,
                urlString = "http://speed.cloudflare.com/__down?bytes=16384",
                maxBytes = 16_384,
                payload = true,
                timeoutMs = 4000L,
                keepAlive = true,
            )
            assertTrue(first.response.validPayload)
            assertEquals(16_384, first.response.bytes)
            assertNotNull(first.session)

            val second = HotaruTunnelProbe.executeOnSession(
                session = first.session!!,
                urlString = "http://speed.cloudflare.com/__down?bytes=32768",
                maxBytes = 32_768,
                payload = true,
                timeoutMs = 4000L,
                closeAfter = true,
            )
            assertTrue(second.validPayload)
            assertEquals(32_768, second.bytes)
        }
        serverThread.join(2000)
        assertEquals(1, acceptedCount.get())
        assertEquals(2, requestsOnSocket.get())
    }

    @Test
    fun `HotaruTunnelProbe reuses chunked keep-alive session across exact 32K and jsDelivr tail`() {
        val serverSocket = ServerSocket(0)
        val serverPort = serverSocket.localPort
        val acceptedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val requestsOnSocket = java.util.concurrent.atomic.AtomicInteger(0)

        val serverThread = Thread {
            try {
                serverSocket.soTimeout = 5000
                val client = serverSocket.accept()
                acceptedCount.incrementAndGet()
                client.soTimeout = 5000
                val inp = client.getInputStream()
                val out = client.getOutputStream()
                inp.read(); inp.read(); inp.read()
                out.write(byteArrayOf(0x05, 0x00))
                out.flush()
                inp.read(); inp.read(); inp.read(); inp.read()
                val hostLen = inp.read()
                repeat(hostLen + 2) { inp.read() }
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                out.flush()

                fun readHttpHeaders(): Boolean {
                    val buf = ByteArray(2048)
                    var len = 0
                    while (len < buf.size) {
                        val b = inp.read()
                        if (b < 0) return false
                        buf[len++] = b.toByte()
                        if (len >= 4 && buf[len - 4] == '\r'.code.toByte() && buf[len - 3] == '\n'.code.toByte() &&
                            buf[len - 2] == '\r'.code.toByte() && buf[len - 1] == '\n'.code.toByte()
                        ) {
                            return true
                        }
                    }
                    return false
                }

                // Request 1: chunked 35479-byte payload (like jsDelivr marked.min.js) with Connection: keep-alive
                if (readHttpHeaders()) {
                    requestsOnSocket.incrementAndGet()
                    val body1 = ByteArray(35_479) { 'J'.code.toByte() }
                    val hdr1 = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n"
                    out.write(hdr1.toByteArray(Charsets.US_ASCII))
                    out.write("${Integer.toHexString(body1.size)}\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(body1)
                    out.write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
                // Request 2: 131072-byte payload reused on the EXACT SAME TCP socket
                if (readHttpHeaders()) {
                    requestsOnSocket.incrementAndGet()
                    val body2 = ByteArray(131_072) { 'E'.code.toByte() }
                    val hdr2 = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript\r\nContent-Length: ${body2.size}\r\nConnection: close\r\n\r\n"
                    out.write(hdr2.toByteArray(Charsets.US_ASCII))
                    out.write(body2)
                    out.flush()
                }
                client.close()
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        runBlocking {
            val first = HotaruTunnelProbe.requestKeepAlive(
                port = serverPort,
                urlString = "http://cdn.jsdelivr.net/npm/marked@12.0.2/marked.min.js",
                maxBytes = 32_768,
                payload = true,
                timeoutMs = 4000L,
                keepAlive = true,
            )
            assertTrue(first.response.validPayload)
            assertEquals(32_768, first.response.bytes)
            assertNotNull(first.session, "chunked keep-alive response must retain reusable session")

            val second = HotaruTunnelProbe.executeOnSession(
                session = first.session!!,
                urlString = "http://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js",
                maxBytes = 131_072,
                payload = true,
                timeoutMs = 4000L,
                closeAfter = true,
            )
            assertTrue(second.validPayload)
            assertEquals(131_072, second.bytes)
        }
        serverThread.join(2000)
        assertEquals(1, acceptedCount.get())
        assertEquals(2, requestsOnSocket.get())
    }

    @Test
    fun `mergeVerifiedGuids retains non-blacklisted backups after single-winner fast-path hit`() {
        val merged = HotaruSmartEngine.mergeVerifiedGuids(
            freshGuids = listOf("g-winner"),
            existingGuids = listOf("g-winner", "g-dead", "g-backup1", "g-backup2"),
            blacklisted = setOf("g-dead"),
            limit = 16,
        )
        assertEquals(listOf("g-winner", "g-backup1", "g-backup2"), merged)
    }

    @Test
    fun `selectPrewarmCandidateBatch samples 12 reachable stratified candidates and excludes attempted across waves`() {
        val deadTop = (1..50).map { idx ->
            val p = ProfileItem(configType = EConfigType.VLESS, server = "198.51.1.$idx", serverPort = "443")
            HotaruSmartEngine.CandidatePotential(
                guid = "dead-$idx",
                profile = p,
                prebenchKbps = 3000L,
                tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
                port = 443,
                hostKey = "198.51.1.$idx",
                potentialScore = 20_000L - idx,
                tcpFailed = true,
            )
        }
        val reachableDiverse = (1..24).map { idx ->
            val tier = when (idx % 4) {
                0 -> HotaruSmartEngine.TransportTier.REALITY_VISION
                1 -> HotaruSmartEngine.TransportTier.XHTTP
                2 -> HotaruSmartEngine.TransportTier.WS_TLS
                else -> HotaruSmartEngine.TransportTier.HYSTERIA2
            }
            val p = ProfileItem(
                configType = if (tier == HotaruSmartEngine.TransportTier.HYSTERIA2) EConfigType.HYSTERIA2 else EConfigType.VLESS,
                server = "203.0.$idx.10",
                serverPort = "443",
            )
            HotaruSmartEngine.CandidatePotential(
                guid = "ok-$idx",
                profile = p,
                prebenchKbps = 1500L - idx,
                tier = tier,
                port = 443,
                hostKey = "203.0.$idx.0/24",
                potentialScore = 10_000L - idx,
                tcpFailed = false,
            )
        }
        val ranked = deadTop + reachableDiverse
        val wave1 = HotaruSmartEngine.selectPrewarmCandidateBatch(ranked, emptySet(), targetSize = 12)
        assertEquals(12, wave1.size)
        assertTrue(wave1.all { !it.tcpFailed })
        assertTrue(wave1.map { it.tier }.toSet().size >= 3)

        val attempted = wave1.map { it.guid }.toSet()
        val wave2 = HotaruSmartEngine.selectPrewarmCandidateBatch(ranked, attempted, targetSize = 12)
        assertEquals(12, wave2.size)
        assertTrue(wave2.all { !it.tcpFailed && it.guid !in attempted })

        val defaultBatch = HotaruSmartEngine.selectPrewarmCandidateBatch(ranked)
        assertEquals(20, defaultBatch.size)
        assertTrue(defaultBatch.all { !it.tcpFailed })
    }

    @Test
    fun `extractConfigUris preserves unencoded extra json and VlessFmt rejects missing port`() {
        val raw = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?type=xhttp&security=tls&sni=cdn.example.com&extra={\"xmux\":{\"maxConcurrency\":4}}"
        val extracted = HotaruSmartEngine.extractConfigUris(raw)
        assertEquals(1, extracted.size)
        assertTrue(extracted[0].endsWith("}}"))
        val parsed = VlessFmt.parse(extracted[0])
        assertNotNull(parsed)
        assertEquals("{\"xmux\":{\"maxConcurrency\":4}}", parsed?.xhttpExtra)

        val missingPort = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10?type=tcp&security=tls"
        assertNull(VlessFmt.parse(missingPort))
    }

    @Test
    fun `HotaruTunnelProbe rejects truncated HTTP body instead of marking validPayload`() {
        val serverSocket = ServerSocket(0)
        val serverPort = serverSocket.localPort
        val serverThread = Thread {
            try {
                val client = serverSocket.accept()
                client.soTimeout = 2500
                val inp = client.getInputStream()
                val out = client.getOutputStream()
                if (inp.read() == 0x05) {
                    val nmethods = inp.read().coerceAtLeast(0)
                    repeat(nmethods) { inp.read() }
                    out.write(byteArrayOf(0x05, 0x00))
                    out.flush()
                    val hdr = ByteArray(4)
                    inp.read(hdr)
                    if (hdr[3].toInt() == 0x03) {
                        val dlen = inp.read()
                        repeat(dlen + 2) { inp.read() }
                    }
                    out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                    out.flush()
                }
                val buf = ByteArray(2048)
                inp.read(buf)
                // Advertise 32768 bytes, write only 10000 bytes, then drop TCP abruptly!
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript\r\nContent-Length: 32768\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                out.write(ByteArray(10_000) { 'A'.code.toByte() })
                out.flush()
                client.close()
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        runBlocking {
            val res = HotaruTunnelProbe.request(
                port = serverPort,
                urlString = "http://cdn.jsdelivr.net/npm/marked@12.0.2/marked.min.js",
                maxBytes = 32_768,
                payload = true,
                timeoutMs = 4000L,
            )
            assertFalse(res.validPayload, "truncated 10KB/32KB response must not be accepted as validPayload")
        }
        serverThread.join(2000)
    }

    @Test
    fun `stablePhysicalNetworkToken normalizes DNS order and case without volatile NetId`() {
        val tok1 = HotaruSmartEngine.stablePhysicalNetworkToken(
            transport = "WIFI",
            iface = "wlan0",
            dnsServers = listOf("8.8.8.8", "192.168.1.1"),
            domain = "Home",
        )
        val tok2 = HotaruSmartEngine.stablePhysicalNetworkToken(
            transport = "WIFI",
            iface = "WLAN0",
            dnsServers = listOf("192.168.1.1", "8.8.8.8"),
            domain = "home",
        )
        assertEquals(tok1, tok2)
        assertEquals("WIFI|wlan0|192.168.1.1,8.8.8.8|home", tok1)
        assertEquals("", HotaruSmartEngine.stablePhysicalNetworkToken("WIFI", "", emptyList(), null))
    }

    @Test
    fun `evaluateGamingStability prefers zero-loss stable node over lower-ping lossy spiky node`() {
        val stableRtts = List(20) { if (it % 2 == 0) 92L else 95L }
        val lossySpikyRtts = listOf(70L, 72L, 380L, 75L, 71L, 420L, 74L, 73L, 70L, 350L, 71L, 72L, 73L, 74L, 70L, 72L)
        val stable = HotaruSmartEngine.evaluateGamingStability(stableRtts, totalSent = 20)
        val lossy = HotaruSmartEngine.evaluateGamingStability(lossySpikyRtts, totalSent = 20)

        assertEquals(0.0, stable.lossRatio)
        assertTrue(stable.stabilityPercent >= 95)
        assertTrue(lossy.lossRatio >= 0.19)
        assertTrue(stable.stabilityScore > lossy.stabilityScore, "zero-loss stable node must beat 20%-loss spiky node")
    }

    @Test
    fun `sortReserveWinnersBySpeed ranks YouTube-reachable node ahead of faster YouTube-blocked node`() {
        val blockedFast = HotaruSmartEngine.VerifiedCandidate(
            guid = "blocked-fast",
            profile = ProfileItem.create(EConfigType.VLESS).apply { remarks = "fast-yt-blocked" },
            delayMs = 80L,
            prebenchKbps = 5000L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            finalScore = 65_000L,
            wireBps = 4_000_000L,
            youtubeOk = false,
        )
        val ytReachable = HotaruSmartEngine.VerifiedCandidate(
            guid = "yt-ok",
            profile = ProfileItem.create(EConfigType.VLESS).apply { remarks = "yt-ok" },
            delayMs = 110L,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
            finalScore = 25_000L,
            wireBps = 1_000_000L,
            youtubeOk = true,
        )
        val sorted = HotaruSmartEngine.sortReserveWinnersBySpeed(listOf(blockedFast, ytReachable))
        assertEquals("yt-ok", sorted.first().guid)
    }
}
