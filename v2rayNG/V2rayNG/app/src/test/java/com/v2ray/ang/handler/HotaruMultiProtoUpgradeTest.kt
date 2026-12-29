package com.v2ray.ang.handler

import android.util.Base64
import android.util.Log
import com.v2ray.ang.core.HotaruSingboxManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.FmtBase
import com.v2ray.ang.fmt.MasqueFmt
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.SingboxMultiProtoFmt
import com.v2ray.ang.fmt.WireguardFmt
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mockStatic
import java.util.Base64 as JavaBase64

class HotaruMultiProtoUpgradeTest {

    private lateinit var mockLog: MockedStatic<Log>
    private lateinit var mockBase64: MockedStatic<Base64>

    @BeforeEach
    fun setUp() {
        mockLog = mockStatic(Log::class.java, Mockito.RETURNS_DEFAULTS)
        mockBase64 = mockStatic(Base64::class.java)
        mockBase64.`when`<ByteArray> {
            Base64.decode(Mockito.anyString(), Mockito.anyInt())
        }.thenAnswer { invocation ->
            val input = invocation.arguments[0] as String
            val flags = invocation.arguments[1] as Int
            val decoder = if ((flags and Base64.URL_SAFE) != 0) JavaBase64.getUrlDecoder() else JavaBase64.getDecoder()
            decoder.decode(input)
        }
        mockBase64.`when`<String> {
            Base64.encodeToString(Mockito.any(ByteArray::class.java), Mockito.anyInt())
        }.thenAnswer { invocation ->
            val input = invocation.arguments[0] as ByteArray
            val flags = invocation.arguments[1] as Int
            var encoder = if ((flags and Base64.URL_SAFE) != 0) JavaBase64.getUrlEncoder() else JavaBase64.getEncoder()
            if ((flags and Base64.NO_PADDING) != 0) encoder = encoder.withoutPadding()
            encoder.encodeToString(input)
        }
    }

    @AfterEach
    fun tearDown() {
        mockLog.close()
        mockBase64.close()
    }

    @Test
    fun `WireguardFmt parses unescaped slash and plus in secretKey and attaches UDP noise`() {
        val rawUri = "wireguard://+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=@162.159.195.8:8854" +
            "?publickey=bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=&address=172.16.0.2/32&mtu=1280#WG-Slash"
        val parsed = WireguardFmt.parse(rawUri)
        assertNotNull(parsed)
        assertEquals(EConfigType.WIREGUARD, parsed?.configType)
        assertEquals("162.159.195.8", parsed?.server)
        assertEquals("8854", parsed?.serverPort)
        assertEquals("+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=", parsed?.secretKey)
        assertEquals("bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=", parsed?.publicKey)
        assertEquals(FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK, parsed?.finalMask)

        val awgParsed = WireguardFmt.parse(rawUri.replaceFirst("wireguard://", "awg://"))
        assertNotNull(awgParsed)
        assertEquals("+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=", awgParsed?.secretKey)
    }

    @Test
    fun `MasqueFmt parses pbk and publickey aliases with slash in PKCS8 key and UDP noise`() {
        val mqUri = "masque://MIGHAgEA/test+priv=@162.159.198.2:1701" +
            "?sni=consumer-masque.cloudflareclient.com&pbk=MFkwEwYHKoZIzj0CAQ+test/key=&address=172.16.0.2/32&alpn=h3#CF-MASQUE"
        val parsed = MasqueFmt.parse(mqUri)
        assertNotNull(parsed)
        assertEquals(EConfigType.MASQUE, parsed?.configType)
        assertEquals("162.159.198.2", parsed?.server)
        assertEquals("1701", parsed?.serverPort)
        assertEquals("MIGHAgEA/test+priv=", parsed?.secretKey)
        assertEquals("MFkwEwYHKoZIzj0CAQ+test/key=", parsed?.publicKey)
        assertEquals("consumer-masque.cloudflareclient.com", parsed?.sni)
        assertEquals("h3", parsed?.alpn)
        assertEquals(FmtBase.DEFAULT_UDP_NOISE_FINAL_MASK, parsed?.finalMask)
        assertEquals(HotaruSmartEngine.TransportTier.WARP_DEDICATED, HotaruSmartEngine.classifyTransportTier(parsed!!))
    }

    @Test
    fun `SingboxMultiProtoFmt and HotaruSingboxManager parse and build TUIC AnyTLS ShadowTLS and Hysteria1`() {
        val tuic = SingboxMultiProtoFmt.parseTuic("tuic://11111111-1111-1111-1111-111111111111:pw@198.51.101.1:443?sni=cdn.cloudflare.com#TUIC")
        val anytls = SingboxMultiProtoFmt.parseAnyTls("anytls://secret@198.51.102.1:443?sni=www.microsoft.com#AnyTLS")
        val stls = SingboxMultiProtoFmt.parseShadowTls("shadowtls://secret@198.51.103.1:443?version=3&sni=www.apple.com#STLS")
        val hy1 = SingboxMultiProtoFmt.parseHysteria1("hysteria://198.51.104.1:443?auth=secret&peer=bing.com#HY1")

        assertNotNull(tuic)
        assertNotNull(anytls)
        assertNotNull(stls)
        assertNotNull(hy1)
        assertTrue(EConfigType.usesSingbox(tuic!!.configType))
        assertTrue(EConfigType.usesSingbox(anytls!!.configType))
        assertTrue(EConfigType.usesSingbox(stls!!.configType))
        assertTrue(EConfigType.usesSingbox(hy1!!.configType))

        val tuicCfg = HotaruSingboxManager.buildSingboxRuntimeConfigJson(tuic, 10808, 10809)
        val anytlsCfg = HotaruSingboxManager.buildSingboxRuntimeConfigJson(anytls, 10808, 10809)
        val stlsCfg = HotaruSingboxManager.buildSingboxRuntimeConfigJson(stls, 10808, 10809)
        val hy1Cfg = HotaruSingboxManager.buildSingboxRuntimeConfigJson(hy1, 10808, 10809)

        assertTrue(tuicCfg!!.contains("\"type\":\"tuic\""))
        assertTrue(anytlsCfg!!.contains("\"type\":\"anytls\""))
        assertTrue(stlsCfg!!.contains("\"type\":\"shadowtls\""))
        assertTrue(hy1Cfg!!.contains("\"type\":\"hysteria\""))
    }

    @Test
    fun `ShadowsocksFmt rejects ssconf and Outline URIs and lifts legacy penalty for SS-2022`() {
        val outlineProfile = ShadowsocksFmt.parseSsconf("ssconf://s3.amazonaws.com/outline/key.json#OutlineDE") {
            """{"server":"198.51.100.88","server_port":9443,"password":"secret","method":"chacha20-ietf-poly1305","prefix":"\u0016\u0003\u0001"}"""
        }
        assertNull(outlineProfile)
        assertNull(ShadowsocksFmt.parse("ssconf://example.com/key.json"))
        assertNull(
            ShadowsocksFmt.parse("ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpzZWNyZXQ=@198.51.100.88:9443/?outline=1&prefix=%16%03%01#Outline")
        )

        val ss2022 = ProfileItem(
            configType = EConfigType.SHADOWSOCKS,
            server = "198.51.100.88",
            serverPort = "8388",
            method = "2022-blake3-aes-128-gcm",
        )
        assertTrue(HotaruSmartEngine.isModernOrOutlineShadowsocks(ss2022))

        val legacySs = ProfileItem(
            configType = EConfigType.SHADOWSOCKS,
            server = "198.51.100.89",
            serverPort = "8388",
            method = "aes-256-gcm",
        )
        val modernScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = ss2022,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.MULTI_PROTO,
            port = 443,
            isFragile = false,
        )
        val legacyScore = HotaruSmartEngine.computeCandidatePotentialScore(
            profile = legacySs,
            prebenchKbps = 1500L,
            tier = HotaruSmartEngine.TransportTier.MULTI_PROTO,
            port = 443,
            isFragile = false,
        )
        assertTrue(modernScore > legacyScore)
        assertTrue(HotaruWarpManager.CLEAN_MASQUE_ENDPOINTS.any { it.second == 1701 })
    }

    @Test
    fun `GamingMode stability scoring prefers steady zero-loss server over spiky or lossy server`() {
        val steadyLowJitter = HotaruSmartEngine.evaluateGamingStability(
            rtts = listOf(92L, 95L, 94L, 93L, 96L, 94L, 95L, 93L, 94L, 95L),
            totalSent = 10,
        )
        val spikyHighJitter = HotaruSmartEngine.evaluateGamingStability(
            rtts = listOf(78L, 390L, 80L, 460L, 82L, 410L, 79L, 380L, 85L, 420L),
            totalSent = 10,
        )
        val packetLossServer = HotaruSmartEngine.evaluateGamingStability(
            rtts = listOf(88L, 90L, 89L, 91L, 90L, 88L),
            totalSent = 10, // 40% packet loss
        )

        assertEquals(0.0, steadyLowJitter.lossRatio, 0.0001)
        assertTrue(steadyLowJitter.stabilityPercent >= 95)
        assertTrue(steadyLowJitter.stabilityScore > spikyHighJitter.stabilityScore)
        assertTrue(steadyLowJitter.stabilityScore > packetLossServer.stabilityScore)

        val lowerIspPing = HotaruSmartEngine.evaluateGamingStability(
            rtts = listOf(78L, 82L, 80L, 84L, 79L, 125L, 81L, 80L, 83L, 79L),
            totalSent = 10,
        )
        val higherIspPing = HotaruSmartEngine.evaluateGamingStability(
            rtts = listOf(158L, 162L, 160L, 164L, 159L, 161L, 163L, 160L, 162L, 161L),
            totalSent = 10,
        )
        assertTrue(lowerIspPing.stabilityScore > higherIspPing.stabilityScore)

        val realityNode = ProfileItem(
            configType = EConfigType.VLESS,
            remarks = "HotaruNet #01 | 🇩🇪 Germany | 1800KB/s",
            security = "reality",
            network = "tcp",
            flow = "xtls-rprx-vision",
        )
        assertEquals("VLESS REALITY • Vision", HotaruSmartEngine.describeProfileMethod("g1", realityNode))

        val masqueNode = ProfileItem(
            configType = EConfigType.MASQUE,
            remarks = "HotaruNet #00 | Cloudflare MASQUE",
        )
        assertEquals("Cloudflare MASQUE • H3", HotaruSmartEngine.describeProfileMethod("hotaru_masque_1", masqueNode))

        val tuicNode = ProfileItem(configType = EConfigType.TUIC, remarks = "TUIC")
        assertEquals("TUIC v5 • QUIC", HotaruSmartEngine.describeProfileMethod("g-tuic", tuicNode))

        assertTrue(HotaruSmartEngine.ConnectStage.entries.none { it.name.contains("WARM", ignoreCase = true) })
    }

    @Test
    fun `buildStratifiedCandidateBatch includes WARP and MASQUE candidates with normal scores`() {
        val warp = ProfileItem(
            configType = EConfigType.WIREGUARD,
            server = "162.159.195.8",
            serverPort = "8854",
            remarks = "WARP AWG",
        )
        val masque = ProfileItem(
            configType = EConfigType.MASQUE,
            server = "162.159.198.2",
            serverPort = "1701",
            remarks = "WARP MASQUE",
        )
        val queue = listOf(
            HotaruSmartEngine.CandidatePotential(
                guid = "warp-1",
                profile = warp,
                prebenchKbps = 0L,
                tier = HotaruSmartEngine.TransportTier.WARP_DEDICATED,
                port = 8854,
                hostKey = "162.159.195.8",
                potentialScore = 3000L,
            ),
            HotaruSmartEngine.CandidatePotential(
                guid = "masque-1",
                profile = masque,
                prebenchKbps = 0L,
                tier = HotaruSmartEngine.TransportTier.WARP_DEDICATED,
                port = 1701,
                hostKey = "162.159.198.2",
                potentialScore = 3350L,
            ),
        )
        val batch = HotaruSmartEngine.buildStratifiedCandidateBatch(queue, targetSize = 4)
        assertEquals(2, batch.size)
        assertTrue(batch.any { it.guid == "warp-1" })
        assertTrue(batch.any { it.guid == "masque-1" })
    }

    @Test
    fun `anti-fake status classification and zero-skip representatives cover every available protocol`() {
        val reality = ProfileItem(
            configType = EConfigType.VLESS,
            server = "1.1.1.1",
            security = "reality",
            publicKey = "pk1",
            remarks = "REL | 1200KB/s",
        )
        val hy2 = ProfileItem(
            configType = EConfigType.HYSTERIA2,
            server = "2.2.2.2",
            remarks = "HY2 | 900KB/s",
        )
        val tuic = ProfileItem(
            configType = EConfigType.TUIC,
            server = "3.3.3.3",
            remarks = "TUIC | 800KB/s",
        )
        val masque = ProfileItem(
            configType = EConfigType.MASQUE,
            server = "162.159.198.1",
            remarks = "MASQUE",
        )

        val pairs = listOf("g1" to reality, "g2" to hy2, "g3" to tuic, "g4" to masque)
        val reps = HotaruSmartEngine.selectZeroSkipProtocolRepresentatives(pairs, maxPerFamily = 2)
        assertEquals(4, reps.size)
        assertTrue(reps.containsKey(HotaruSmartEngine.ProtocolFamily.VLESS_REALITY))
        assertTrue(reps.containsKey(HotaruSmartEngine.ProtocolFamily.HYSTERIA2))
        assertTrue(reps.containsKey(HotaruSmartEngine.ProtocolFamily.TUIC))
        assertTrue(reps.containsKey(HotaruSmartEngine.ProtocolFamily.WARP_MASQUE))

        HotaruSmartEngine.seedProtocolHealthMatrixFromConfigs(pairs.map { it.second }, markTesting = true)
        HotaruSmartEngine.recordProtocolProbe(reality, ok = true, speedBps = 280_000L, delayMs = 95L, youtubeOk = true, webOk = true, fakeDetected = false)
        HotaruSmartEngine.recordProtocolProbe(hy2, ok = false, speedBps = 180_000L, delayMs = 130L, youtubeOk = false, webOk = true, fakeDetected = false)
        // Hollow 204 proxy that even passes YouTube 204 but fails real payload must still be classified FAKE
        HotaruSmartEngine.recordProtocolProbe(tuic, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = true, webOk = false, fakeDetected = true)
        HotaruSmartEngine.recordProtocolProbe(masque, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false, webOk = false, fakeDetected = false)
        HotaruSmartEngine.finalizeProtocolHealthScan()

        val matrix = HotaruSmartEngine.protocolHealthMatrixFlow.value.associateBy { it.family }
        assertEquals("working", matrix[HotaruSmartEngine.ProtocolFamily.VLESS_REALITY]?.status)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.VLESS_REALITY]?.webOk == true)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.VLESS_REALITY]?.youtubeOk == true)

        assertEquals("degraded", matrix[HotaruSmartEngine.ProtocolFamily.HYSTERIA2]?.status)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.HYSTERIA2]?.webOk == true)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.HYSTERIA2]?.youtubeOk == false)

        assertEquals("fake", matrix[HotaruSmartEngine.ProtocolFamily.TUIC]?.status)
        assertEquals(0, matrix[HotaruSmartEngine.ProtocolFamily.TUIC]?.workingNodes)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.TUIC]?.fakeDetected == true)

        assertEquals("blocked", matrix[HotaruSmartEngine.ProtocolFamily.WARP_MASQUE]?.status)
        assertTrue(matrix[HotaruSmartEngine.ProtocolFamily.WARP_MASQUE]?.fakeDetected == false)
    }
}
