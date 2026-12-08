package com.v2ray.ang.handler

import android.util.Base64
import android.util.Log
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.FmtBase
import com.v2ray.ang.fmt.MasqueFmt
import com.v2ray.ang.fmt.ShadowsocksFmt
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
        // The parser still exists for legacy import compatibility, but the
        // selector must treat non-V2Ray protocols as unsupported.
        assertEquals(HotaruSmartEngine.TransportTier.MULTI_PROTO, HotaruSmartEngine.classifyTransportTier(parsed!!))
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
        assertEquals("🇩🇪 VLESS REALITY • Vision", HotaruSmartEngine.describeProfileMethod("g1", realityNode))

        val masqueNode = ProfileItem(
            configType = EConfigType.MASQUE,
            remarks = "HotaruNet #00 | Cloudflare MASQUE",
        )
        assertEquals("Unsupported protocol", HotaruSmartEngine.describeProfileMethod("hotaru_masque_1", masqueNode))

        assertTrue(HotaruSmartEngine.ConnectStage.entries.none { it.name.contains("WARM", ignoreCase = true) })
    }
}
