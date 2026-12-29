package com.v2ray.ang.fmt

import android.text.TextUtils
import android.util.Base64
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.handler.HotaruSmartEngine
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import java.util.Base64 as JavaBase64

class ParserCorpusTest {

    private lateinit var mockBase64: MockedStatic<Base64>
    private lateinit var mockLog: MockedStatic<Log>
    private lateinit var mockTextUtils: MockedStatic<TextUtils>

    @BeforeEach
    fun setUp() {
        mockLog = Mockito.mockStatic(Log::class.java, Mockito.RETURNS_DEFAULTS)
        mockTextUtils = Mockito.mockStatic(TextUtils::class.java)
        mockTextUtils.`when`<Boolean> { TextUtils.isEmpty(Mockito.any()) }.thenAnswer { inv ->
            val cs = inv.arguments[0] as? CharSequence
            cs == null || cs.isEmpty()
        }
        mockBase64 = Mockito.mockStatic(Base64::class.java)
        mockBase64.`when`<ByteArray> {
            Base64.decode(Mockito.anyString(), Mockito.anyInt())
        }.thenAnswer { inv ->
            val input = inv.arguments[0] as String
            val flags = inv.arguments[1] as Int
            val decoder = if ((flags and Base64.URL_SAFE) != 0) {
                JavaBase64.getUrlDecoder()
            } else {
                JavaBase64.getDecoder()
            }
            decoder.decode(input)
        }
        mockBase64.`when`<String> {
            Base64.encodeToString(Mockito.any(ByteArray::class.java), Mockito.anyInt())
        }.thenAnswer { inv ->
            val input = inv.arguments[0] as ByteArray
            val flags = inv.arguments[1] as Int
            var encoder = if ((flags and Base64.URL_SAFE) != 0) {
                JavaBase64.getUrlEncoder()
            } else {
                JavaBase64.getEncoder()
            }
            if ((flags and Base64.NO_PADDING) != 0) {
                encoder = encoder.withoutPadding()
            }
            encoder.encodeToString(input)
        }
    }

    @AfterEach
    fun tearDown() {
        mockBase64.close()
        mockTextUtils.close()
        mockLog.close()
    }

    @Test
    fun `vless corpus parses reality vision xhttp ws grpc and ipv6`() {
        val reality = VlessFmt.parse(
            "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?type=tcp&security=reality&flow=xtls-rprx-vision&sni=www.apple.com&fp=chrome&pbk=abc123&sid=0a1b#DE%20REALITY"
        )
        assertNotNull(reality)
        assertEquals(EConfigType.VLESS, reality!!.configType)
        assertEquals("198.51.100.10", reality.server)
        assertEquals("443", reality.serverPort)
        assertEquals(AppConfig.REALITY, reality.security)
        assertEquals("xtls-rprx-vision", reality.flow)
        assertEquals("www.apple.com", reality.sni)
        assertEquals("abc123", reality.publicKey)
        assertEquals("0a1b", reality.shortId)
        assertEquals("DE REALITY", reality.remarks)

        val xhttp = VlessFmt.parse(
            "vless://22222222-2222-2222-2222-222222222222@cdn.example.net:8443?type=xhttp&security=tls&sni=cdn.example.net&path=%2Fxhttp&mode=auto#XHTTP"
        )
        assertNotNull(xhttp)
        assertEquals(NetworkType.XHTTP.type, xhttp!!.network)
        assertEquals("/xhttp", xhttp.path)
        assertEquals("8443", xhttp.serverPort)

        val grpcIpv6 = VlessFmt.parse(
            "vless://33333333-3333-3333-3333-333333333333@[2001:db8::42]:443?type=grpc&security=reality&serviceName=tunSvc&pbk=pk&sni=dl.google.com#IPv6"
        )
        assertNotNull(grpcIpv6)
        assertEquals("2001:db8::42", grpcIpv6!!.server)
        assertEquals(NetworkType.GRPC.type, grpcIpv6.network)
        assertEquals("tunSvc", grpcIpv6.serviceName)

        assertNull(VlessFmt.parse("vless://44444444-4444-4444-4444-444444444444@198.51.100.10:443#NoQuery"))
    }

    @Test
    fun `vmess corpus parses json v2 ws tls and std uri`() {
        val jsonPayload = """{"v":"2","ps":"US WS","add":"203.0.113.55","port":"443","id":"55555555-5555-5555-5555-555555555555","aid":"0","scy":"auto","net":"ws","type":"none","host":"ws.example.org","path":"/ws","tls":"tls","sni":"ws.example.org"}"""
        val b64 = JavaBase64.getEncoder().encodeToString(jsonPayload.toByteArray())
        val ws = VmessFmt.parse("vmess://$b64")
        assertNotNull(ws)
        assertEquals(EConfigType.VMESS, ws!!.configType)
        assertEquals("203.0.113.55", ws.server)
        assertEquals("443", ws.serverPort)
        assertEquals(NetworkType.WS.type, ws.network)
        assertEquals(AppConfig.TLS, ws.security)
        assertEquals("ws.example.org", ws.sni)
        assertEquals("US WS", ws.remarks)

        val std = VmessFmt.parse(
            "vmess://55555555-5555-5555-5555-555555555555@203.0.113.56:8443?type=xhttp&security=tls&sni=edge.example.org&path=%2Fxh#StdVMess"
        )
        assertNotNull(std)
        assertEquals("203.0.113.56", std!!.server)
        assertEquals("8443", std.serverPort)
        assertEquals(NetworkType.XHTTP.type, std.network)

        assertNull(VmessFmt.parse("vmess://not-valid-base64!!!"))
    }

    @Test
    fun `trojan corpus parses tcp tls ws tls and grpc`() {
        val plain = TrojanFmt.parse("trojan://secretpass@198.51.100.20:443#TrojanTCP")
        assertEquals(EConfigType.TROJAN, plain.configType)
        assertEquals("198.51.100.20", plain.server)
        assertEquals("443", plain.serverPort)
        assertEquals("secretpass", plain.password)
        assertEquals(NetworkType.TCP.type, plain.network)
        assertEquals(AppConfig.TLS, plain.security)

        val ws = TrojanFmt.parse(
            "trojan://pass2@tr.example.com:2053?type=ws&security=tls&sni=tr.example.com&path=%2Ftrws#TrojanWS"
        )
        assertEquals(NetworkType.WS.type, ws.network)
        assertEquals("/trws", ws.path)
        assertEquals("tr.example.com", ws.sni)
    }

    @Test
    fun `hysteria2 and shadowsocks corpus preserve core parameters`() {
        val hy = Hysteria2Fmt.parse(
            "hy2://hySecret@203.0.113.88:443?sni=bing.com&obfs=salamander&obfs-password=obfpass&pinSHA256=deadbeef#Hy2Node"
        )
        assertEquals(EConfigType.HYSTERIA2, hy.configType)
        assertEquals("hySecret", hy.password)
        assertEquals("salamander", hy.obfs)
        assertEquals("obfpass", hy.obfsPassword)
        assertEquals("deadbeef", hy.pinnedCA256)

        val userInfo = JavaBase64.getUrlEncoder().withoutPadding()
            .encodeToString("2022-blake3-aes-128-gcm:oF3J2xK9mN1pQ4rS".toByteArray())
        val ss = ShadowsocksFmt.parse("ss://$userInfo@198.51.100.90:443#SS2022")
        assertNotNull(ss)
        assertEquals(EConfigType.SHADOWSOCKS, ss!!.configType)
        assertEquals("2022-blake3-aes-128-gcm", ss.method)
        assertEquals("198.51.100.90", ss.server)
    }

    @Test
    fun `harvest policy accepts v2ray protocols only and rejects removed schemes`() {
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("vless://id@198.51.100.10:443?security=reality&type=tcp&sni=www.apple.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("vmess://eyJhZGQiOiIxOTguNTEuMTAwLjEwIn0="))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("trojan://pw@198.51.100.10:443"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("ss://YWVzLTI1Ni1nY206cHc=@198.51.100.10:443"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("hysteria2://pw@198.51.100.10:443?sni=bing.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("hy2://pw@198.51.100.10:443?sni=bing.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("hysteria://198.51.100.10:443?auth=pw&peer=bing.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("tuic://11111111-1111-1111-1111-111111111111:pw@198.51.100.10:443?sni=cdn.cloudflare.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("anytls://pw@198.51.100.10:443?sni=www.microsoft.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("shadowtls://pw@198.51.100.10:443?version=3&sni=www.apple.com"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("wireguard://key@162.159.195.1:2408"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("wg://key@162.159.195.1:2408"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("awg://key@162.159.195.1:2408"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("masque://key@162.159.198.2:1701"))

        assertFalse(HotaruSmartEngine.isCleanHarvestUri("ssconf://example.com/key.json"))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("ss://YWVzLTI1Ni1nY206cHc=@198.51.100.10:443/?outline=1"))
        assertFalse(HotaruSmartEngine.isCleanHarvestUri("socks://user:pass@198.51.100.10:1080"))
        assertTrue(HotaruSmartEngine.isCleanHarvestUri("vless://id@198.51.100.10:443?security=reality&allowInsecure=1"))
    }
}
