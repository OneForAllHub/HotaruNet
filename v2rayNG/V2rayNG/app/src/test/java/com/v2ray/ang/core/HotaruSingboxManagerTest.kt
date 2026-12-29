package com.v2ray.ang.core

import android.content.Context
import android.content.ContextWrapper
import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.fmt.SingboxMultiProtoFmt
import com.v2ray.ang.handler.HotaruSmartEngine
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

class HotaruSingboxManagerTest {

    @AfterEach
    fun tearDown() {
        HotaruSingboxManager.ephemeralProbeRunnerForTest = null
    }

    private fun dummyContext(): Context = ContextWrapper(null)

    /**
     * Minimal RFC1928 SOCKS5 server accepting ATYP=0x03 and serving a synthetic HTTP response
     * directly over the accepted socket (for plain HTTP probe tests on loopback).
     */
    private fun startMockSocks5HttpServer(
        statusLine: String,
        contentType: String,
        bodyBytes: ByteArray,
    ): Pair<Int, () -> Unit> {
        val ss = ServerSocket(0)
        val port = ss.localPort
        val worker = thread(isDaemon = true, name = "mock-socks5-$port") {
            runCatching {
                while (!ss.isClosed) {
                    val sock = ss.accept()
                    thread(isDaemon = true) {
                        sock.use { s ->
                            runCatching {
                                val ins = s.getInputStream()
                                val outs = s.getOutputStream()
                                // SOCKS5 greeting
                                val ver = ins.read()
                                val nMeth = ins.read()
                                if (ver != 0x05 || nMeth <= 0) return@runCatching
                                repeat(nMeth) { ins.read() }
                                outs.write(byteArrayOf(0x05, 0x00))
                                outs.flush()
                                // SOCKS5 CONNECT
                                val rVer = ins.read()
                                val cmd = ins.read()
                                ins.read() // RSV
                                val atyp = ins.read()
                                if (rVer != 0x05 || cmd != 0x01) return@runCatching
                                when (atyp) {
                                    0x01 -> repeat(6) { ins.read() }
                                    0x03 -> {
                                        val dLen = ins.read()
                                        repeat(dLen + 2) { ins.read() }
                                    }
                                    0x04 -> repeat(18) { ins.read() }
                                }
                                // Reply OK (0.0.0.0:0)
                                outs.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                                outs.flush()
                                // Read HTTP request headers
                                val reqBuf = ByteArrayOutputStream()
                                var prev = 0
                                var matched = 0
                                while (matched < 4) {
                                    val b = ins.read()
                                    if (b < 0) break
                                    reqBuf.write(b)
                                    val expected = when (matched) {
                                        0, 2 -> '\r'.code
                                        else -> '\n'.code
                                    }
                                    matched = if (b == expected) matched + 1 else if (b == '\r'.code) 1 else 0
                                    prev = b
                                }
                                val hdr = buildString {
                                    append("HTTP/1.1 ").append(statusLine).append("\r\n")
                                    if (contentType.isNotEmpty()) {
                                        append("Content-Type: ").append(contentType).append("\r\n")
                                    }
                                    append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                outs.write(hdr.toByteArray(Charsets.UTF_8))
                                if (bodyBytes.isNotEmpty()) outs.write(bodyBytes)
                                outs.flush()
                                @Suppress("UNUSED_EXPRESSION")
                                prev
                            }
                        }
                    }
                }
            }
        }
        return port to {
            runCatching { ss.close() }
            worker.interrupt()
        }
    }

    @Test
    fun tuicRuntimeConfigIncludesSingbox112DohDnsAndDefaultDomainResolver() {
        val item = SingboxMultiProtoFmt.parseTuic(
            "tuic://11111111-1111-1111-1111-111111111111:secretpw@tuic.example.com:443?sni=cdn.cloudflare.com&congestion_control=bbr#TUIC-Test"
        )
        assertNotNull(item)
        assertEquals(EConfigType.TUIC, item!!.configType)
        assertTrue(EConfigType.usesSingbox(item.configType))

        val cfgStr = HotaruSingboxManager.buildSingboxRuntimeConfigJson(item, 10808, 10809)
        assertNotNull(cfgStr)
        val root = JsonParser.parseString(cfgStr!!).asJsonObject
        val route = root.getAsJsonObject("route")
        assertEquals("dns-local", route.get("default_domain_resolver").asString)
        assertEquals("proxy", route.get("final").asString)

        val servers = root.getAsJsonObject("dns").getAsJsonArray("servers")
        assertEquals(2, servers.size())
        assertEquals("https", servers[0].asJsonObject.get("type").asString)
        assertEquals("https", servers[1].asJsonObject.get("type").asString)
        assertEquals("dns-local", servers[1].asJsonObject.get("tag").asString)
        assertEquals("1.1.1.1", servers[1].asJsonObject.get("server").asString)
        assertEquals(443, servers[1].asJsonObject.get("server_port").asInt)
        assertEquals("/dns-query", servers[1].asJsonObject.get("path").asString)

        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("tuic", outbound.get("type").asString)
        assertEquals("tuic.example.com", outbound.get("server").asString)
        assertEquals("11111111-1111-1111-1111-111111111111", outbound.get("uuid").asString)
        assertEquals("secretpw", outbound.get("password").asString)
    }

    @Test
    fun anyTlsShadowTlsAndHysteria1BuildValidSingboxConfigs() {
        val anyTls = SingboxMultiProtoFmt.parseAnyTls(
            "anytls://mypwd@anytls.example.com:443?sni=www.microsoft.com&fp=chrome#AnyTLS"
        )
        val stls = SingboxMultiProtoFmt.parseShadowTls(
            "shadowtls://stlspwd@stls.example.com:443?version=3&sni=www.apple.com#STLS"
        )
        val hy1 = SingboxMultiProtoFmt.parseHysteria1(
            "hysteria://hy1.example.com:443?auth=hyauth&peer=bing.com&upmbps=30&downmbps=150#HY1"
        )

        listOf(
            anyTls to "anytls",
            stls to "shadowtls",
            hy1 to "hysteria"
        ).forEach { (profile, expectedType) ->
            assertNotNull(profile, "Expected parsed profile for $expectedType")
            val cfgStr = HotaruSingboxManager.buildSingboxRuntimeConfigJson(profile!!, 10808, 0)
            assertNotNull(cfgStr, "Expected config JSON for $expectedType")
            val root = JsonParser.parseString(cfgStr!!).asJsonObject
            assertEquals("dns-local", root.getAsJsonObject("route").get("default_domain_resolver").asString)
            assertEquals(1, root.getAsJsonArray("inbounds").size())
            assertEquals(expectedType, root.getAsJsonArray("outbounds")[0].asJsonObject.get("type").asString)
        }
    }

    @Test
    fun invalidOrNonSingboxProfilesReturnNull() {
        val vless = ProfileItem.create(EConfigType.VLESS).apply {
            server = "1.2.3.4"
            serverPort = "443"
            password = "uuid"
        }
        assertNull(HotaruSingboxManager.buildSingboxRuntimeConfigJson(vless, 10808, 10809))

        val emptyAnyTls = ProfileItem.create(EConfigType.ANYTLS).apply {
            server = "anytls.example.com"
            serverPort = "443"
            password = ""
        }
        assertNull(HotaruSingboxManager.buildSingboxRuntimeConfigJson(emptyAnyTls, 10808, 10809))
    }

    @Test
    fun ephemeralProbeDispatchesSingboxProtocolsAndRejectsNonSingbox() = runBlocking {
        val payload = ByteArray(32_768) { 'A'.code.toByte() }
        val (port, stopServer) = startMockSocks5HttpServer(
            statusLine = "200 OK",
            contentType = "application/octet-stream",
            bodyBytes = payload,
        )
        try {
            val probedTypes = mutableListOf<EConfigType>()
            HotaruSingboxManager.ephemeralProbeRunnerForTest = { profile, block ->
                probedTypes.add(profile.configType)
                block(port)
            }
            val ctx = dummyContext()
            val vless = ProfileItem.create(EConfigType.VLESS).apply {
                server = "1.2.3.4"
                serverPort = "443"
                password = "uuid"
            }
            assertNull(HotaruSingboxManager.probePayload(ctx, vless, "http://speed.test/payload", 32_768, 4_000L))
            assertTrue(probedTypes.isEmpty(), "Non-sing-box profile must not invoke sing-box ephemeral probe")

            val tuic = SingboxMultiProtoFmt.parseTuic(
                "tuic://11111111-1111-1111-1111-111111111111:pw@tuic.example.com:443?sni=cdn.cloudflare.com#TUIC"
            )!!
            val anyTls = SingboxMultiProtoFmt.parseAnyTls(
                "anytls://mypwd@anytls.example.com:443?sni=www.microsoft.com#AnyTLS"
            )!!
            val stls = SingboxMultiProtoFmt.parseShadowTls(
                "shadowtls://stlspwd@stls.example.com:443?version=3&sni=www.apple.com#STLS"
            )!!
            val hy1 = SingboxMultiProtoFmt.parseHysteria1(
                "hysteria://hy1.example.com:443?auth=hyauth&peer=bing.com#HY1"
            )!!

            for (profile in listOf(tuic, anyTls, stls, hy1)) {
                val cand = HotaruSmartEngine.CandidatePotential(
                    guid = "guid-${profile.configType.name}",
                    profile = profile,
                    prebenchKbps = 1_500L,
                    tier = HotaruSmartEngine.TransportTier.HYSTERIA2,
                    port = 443,
                    hostKey = profile.server.orEmpty(),
                    potentialScore = 1_000L,
                )
                val verified = HotaruSmartEngine.probeSingboxCandidateForBatch(
                    appContext = ctx,
                    cand = cand,
                    scanNetwork = "test-net",
                    payloadUrl = "http://speed.test/payload",
                    timeoutMs = 2_000L, // deliberately below 4000ms to verify clamping
                    stageLabel = "UnitTest",
                    isPayload = true,
                    persistMetrics = false,
                )
                assertNotNull(verified, "Expected verified sing-box candidate for ${profile.configType}")
                assertTrue(verified!!.delayMs > 0L)
                assertTrue(verified.wireBps > 0L)
            }
            assertEquals(
                listOf(EConfigType.TUIC, EConfigType.ANYTLS, EConfigType.SHADOWTLS, EConfigType.HYSTERIA),
                probedTypes,
            )
        } finally {
            stopServer()
        }
    }

    @Test
    fun singboxSustainedProbeUpdatesProtocolHealthMatrixForPassAndFail() {
        val tuic = SingboxMultiProtoFmt.parseTuic(
            "tuic://11111111-1111-1111-1111-111111111111:pw@tuic.example.com:443#TUIC"
        )!!
        val anyTls = SingboxMultiProtoFmt.parseAnyTls(
            "anytls://mypwd@anytls.example.com:443#AnyTLS"
        )!!
        val stls = SingboxMultiProtoFmt.parseShadowTls(
            "shadowtls://stlspwd@stls.example.com:443?version=3#STLS"
        )!!
        val hy1 = SingboxMultiProtoFmt.parseHysteria1(
            "hysteria://hy1.example.com:443?auth=hyauth#HY1"
        )!!

        HotaruSmartEngine.seedProtocolHealthMatrixFromConfigs(
            configs = listOf(tuic, anyTls, stls, hy1),
            markTesting = true,
        )

        HotaruSmartEngine.recordSingboxSustainedOutcome(
            profile = tuic,
            delayMs = 120L,
            result = HotaruSingboxManager.SingboxSustainedProbeResult(
                ok = true,
                bytes = 65_536,
                elapsedMs = 200L,
                speedBps = 327_680L,
                youtubeOk = true,
            ),
        )
        HotaruSmartEngine.recordSingboxSustainedOutcome(
            profile = anyTls,
            delayMs = 150L,
            result = HotaruSingboxManager.SingboxSustainedProbeResult(
                ok = false,
                bytes = 4_096,
                elapsedMs = 4_000L,
                speedBps = 1_024L,
                youtubeOk = false,
            ),
        )
        HotaruSmartEngine.recordSingboxSustainedOutcome(
            profile = stls,
            delayMs = 110L,
            result = HotaruSingboxManager.SingboxSustainedProbeResult(
                ok = true,
                bytes = 65_536,
                elapsedMs = 300L,
                speedBps = 218_453L,
                youtubeOk = true,
            ),
        )
        HotaruSmartEngine.recordSingboxSustainedOutcome(
            profile = hy1,
            delayMs = 95L,
            result = HotaruSingboxManager.SingboxSustainedProbeResult(
                ok = false,
                bytes = 0,
                elapsedMs = 0L,
                speedBps = 0L,
                youtubeOk = false,
            ),
        )

        HotaruSmartEngine.finalizeProtocolHealthScan()
        val matrix = HotaruSmartEngine.protocolHealthMatrixFlow.value.associateBy { it.family }
        val tuicEntry = matrix[HotaruSmartEngine.ProtocolFamily.TUIC]!!
        assertEquals("working", tuicEntry.status)
        assertEquals(327_680L, tuicEntry.bestSpeedBps)
        assertEquals(120L, tuicEntry.bestDelayMs)
        assertTrue(tuicEntry.youtubeOk)

        val anyTlsEntry = matrix[HotaruSmartEngine.ProtocolFamily.ANYTLS]!!
        assertEquals("blocked", anyTlsEntry.status)
        assertFalse(anyTlsEntry.youtubeOk)

        val stlsEntry = matrix[HotaruSmartEngine.ProtocolFamily.SHADOWTLS]!!
        assertEquals("working", stlsEntry.status)
        assertEquals(218_453L, stlsEntry.bestSpeedBps)
        assertTrue(stlsEntry.youtubeOk)

        val hyEntry = matrix[HotaruSmartEngine.ProtocolFamily.HYSTERIA2]!!
        assertEquals("blocked", hyEntry.status)
    }

    @Test
    fun failedSingboxBatchProbeRecordsProtocolFailureInMatrix() = runBlocking {
        val (port, stopServer) = startMockSocks5HttpServer(
            statusLine = "403 Forbidden",
            contentType = "text/html",
            bodyBytes = "<html>blocked</html>".toByteArray(Charsets.UTF_8),
        )
        try {
            HotaruSingboxManager.ephemeralProbeRunnerForTest = { _, block -> block(port) }
            val anyTls = SingboxMultiProtoFmt.parseAnyTls(
                "anytls://mypwd@anytls.example.com:443?sni=www.microsoft.com#AnyTLS-Blocked"
            )!!
            HotaruSmartEngine.seedProtocolHealthMatrixFromConfigs(
                configs = listOf(anyTls),
                markTesting = true,
            )
            val cand = HotaruSmartEngine.CandidatePotential(
                guid = "guid-anytls-403",
                profile = anyTls,
                prebenchKbps = 1_500L,
                tier = HotaruSmartEngine.TransportTier.REALITY_VISION,
                port = 443,
                hostKey = anyTls.server.orEmpty(),
                potentialScore = 1_000L,
            )
            val result = HotaruSmartEngine.probeSingboxCandidateForBatch(
                appContext = dummyContext(),
                cand = cand,
                scanNetwork = "test-net",
                payloadUrl = "http://speed.test/payload",
                timeoutMs = 4_000L,
                stageLabel = "UnitTest",
                isPayload = true,
                persistMetrics = false,
            )
            assertNull(result, "HTTP 403 restricted response must fail sing-box batch verification")
            HotaruSmartEngine.finalizeProtocolHealthScan()
            val entry = HotaruSmartEngine.protocolHealthMatrixFlow.value
                .first { it.family == HotaruSmartEngine.ProtocolFamily.ANYTLS }
            assertEquals("blocked", entry.status)
            assertEquals(1, entry.testedNodes)
            assertEquals(0, entry.workingNodes)
        } finally {
            stopServer()
        }
    }

    @Test
    fun hysteria2UsesSingboxAndBuildsValidOutboundConfig() {
        assertTrue(EConfigType.usesSingbox(EConfigType.HYSTERIA2))
        val hy2 = Hysteria2Fmt.parse(
            "hysteria2://hy2secret@hy2.example.com:8443?sni=www.cloudflare.com&insecure=1&obfs=salamander&obfs-password=salpwd&alpn=h3#HY2-Test"
        )
        hy2.bandwidthUp = "50"
        hy2.bandwidthDown = "200"

        val cfgStr = HotaruSingboxManager.buildSingboxRuntimeConfigJson(hy2, 10808, 10809)
        assertNotNull(cfgStr)
        val root = JsonParser.parseString(cfgStr!!).asJsonObject
        val outbound = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("hysteria2", outbound.get("type").asString)
        assertEquals("proxy", outbound.get("tag").asString)
        assertEquals("hy2.example.com", outbound.get("server").asString)
        assertEquals(8443, outbound.get("server_port").asInt)
        assertEquals("hy2secret", outbound.get("password").asString)
        assertEquals(50, outbound.get("up_mbps").asInt)
        assertEquals(200, outbound.get("down_mbps").asInt)
        val obfs = outbound.getAsJsonObject("obfs")
        assertNotNull(obfs)
        assertEquals("salamander", obfs.get("type").asString)
        assertEquals("salpwd", obfs.get("password").asString)
        val tls = outbound.getAsJsonObject("tls")
        assertTrue(tls.get("enabled").asBoolean)
        assertEquals("www.cloudflare.com", tls.get("server_name").asString)
        assertTrue(tls.get("insecure").asBoolean)

        // Gecko obfs must NOT be mislabeled as salamander in sing-box
        val hy2Gecko = Hysteria2Fmt.parse(
            "hysteria2://hy2secret@hy2.example.com:8443?obfs=gecko&obfs-password=geckopwd#HY2-Gecko"
        )
        val geckoCfg = JsonParser.parseString(
            HotaruSingboxManager.buildSingboxRuntimeConfigJson(hy2Gecko, 10808, 0)!!
        ).asJsonObject
        assertFalse(geckoCfg.getAsJsonArray("outbounds")[0].asJsonObject.has("obfs"))
    }

    @Test
    fun shadowTlsWithInnerShadowsocksBuildsDetourChainAndHijackDns() {
        val stls = SingboxMultiProtoFmt.parseShadowTls(
            "shadowtls://stls-pass@10.0.2.2:18443?version=3&sni=www.apple.com&ss_method=aes-256-gcm&ss_password=inner-ss-pass&insecure=1#STLS-Detour"
        )
        assertNotNull(stls)
        assertEquals(EConfigType.SHADOWTLS, stls!!.configType)
        assertEquals("aes-256-gcm", stls.method)
        assertEquals("inner-ss-pass", stls.obfsPassword)
        assertEquals(true, stls.insecure)

        val cfgStr = HotaruSingboxManager.buildSingboxRuntimeConfigJson(stls, 10808, 0)
        assertNotNull(cfgStr)
        val root = JsonParser.parseString(cfgStr!!).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds")
        assertEquals(3, outbounds.size())

        val ssOut = outbounds[0].asJsonObject
        assertEquals("shadowsocks", ssOut.get("type").asString)
        assertEquals("proxy", ssOut.get("tag").asString)
        assertEquals("aes-256-gcm", ssOut.get("method").asString)
        assertEquals("inner-ss-pass", ssOut.get("password").asString)
        assertEquals("shadowtls-out", ssOut.get("detour").asString)

        val stlsOut = outbounds[1].asJsonObject
        assertEquals("shadowtls", stlsOut.get("type").asString)
        assertEquals("shadowtls-out", stlsOut.get("tag").asString)
        assertEquals(3, stlsOut.get("version").asInt)
        assertEquals("stls-pass", stlsOut.get("password").asString)
        assertTrue(stlsOut.getAsJsonObject("tls").get("insecure").asBoolean)

        val rules = root.getAsJsonObject("route").getAsJsonArray("rules")
        assertEquals("sniff", rules[0].asJsonObject.get("action").asString)
        assertEquals("dns", rules[1].asJsonObject.get("protocol").asString)
        assertEquals("hijack-dns", rules[1].asJsonObject.get("action").asString)
    }
}
