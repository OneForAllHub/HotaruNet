package com.v2ray.ang.handler

import com.google.gson.JsonParser
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.HotaruSingboxManager
import com.v2ray.ang.fmt.SingboxMultiProtoFmt
import com.v2ray.ang.util.HotaruDns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress

class HotaruGlobalAdaptiveSettingsTest {

    @Test
    fun `computeAdaptiveMtu adapts across global Wi-Fi, PPPoE, cellular, 464XLAT, and gaming links`() {
        // Standard 1500 Wi-Fi / Ethernet
        assertEquals(1400, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.WIFI, 1500, isGamingMode = false, hasGlobalIpv6 = false))
        assertEquals(1400, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.ETHERNET, 1500, isGamingMode = false, hasGlobalIpv6 = false))

        // PPPoE DSL (1492) Wi-Fi
        assertEquals(1380, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.WIFI, 1492, isGamingMode = false, hasGlobalIpv6 = false))

        // Unknown link MTU (0, common on Android wlan0) falls back to safe transport cap
        assertEquals(1400, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.WIFI, 0, isGamingMode = false, hasGlobalIpv6 = false))
        assertEquals(1360, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 0, isGamingMode = false, hasGlobalIpv6 = false))

        // Cellular IPv4 vs IPv6 / 464XLAT
        assertEquals(1360, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 1500, isGamingMode = false, hasGlobalIpv6 = false))
        assertEquals(1340, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 1500, isGamingMode = false, hasGlobalIpv6 = true))

        // Tight carrier / corporate MTU never causes PMTUD blackhole and floors at IPv6 minimum 1280
        assertEquals(1280, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 1380, isGamingMode = false, hasGlobalIpv6 = true))
        assertEquals(1280, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 1280, isGamingMode = false, hasGlobalIpv6 = false))
        assertEquals(1280, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.WIFI, 1360, isGamingMode = false, hasGlobalIpv6 = false))

        // Gaming mode caps at 1340, or lower if link MTU is tighter
        assertEquals(1340, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.WIFI, 1500, isGamingMode = true, hasGlobalIpv6 = false))
        assertEquals(1280, HotaruSmartEngine.computeAdaptiveMtu(HotaruSmartEngine.NetworkKind.CELLULAR, 1360, isGamingMode = true, hasGlobalIpv6 = true))
    }

    @Test
    fun `computeAdaptiveHevTimeout tunes per transport and gaming mode`() {
        assertEquals("300,60", HotaruSmartEngine.computeAdaptiveHevTimeout(HotaruSmartEngine.NetworkKind.WIFI, isGamingMode = false))
        assertEquals("180,45", HotaruSmartEngine.computeAdaptiveHevTimeout(HotaruSmartEngine.NetworkKind.CELLULAR, isGamingMode = false))
        assertEquals("180,30", HotaruSmartEngine.computeAdaptiveHevTimeout(HotaruSmartEngine.NetworkKind.WIFI, isGamingMode = true))
        assertEquals("180,30", HotaruSmartEngine.computeAdaptiveHevTimeout(HotaruSmartEngine.NetworkKind.CELLULAR, isGamingMode = true))
    }

    @Test
    fun `isGlobalIpv6Address distinguishes global IPv6 from ULA, link-local, loopback, and IPv4`() {
        assertTrue(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("2001:4860:4860::8888")))
        assertTrue(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("fd12:3456:789a::1")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("fc00::10:10:14:1")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("fe80::3482:3cff:fede:b3af")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("ff02::1")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("::1")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(InetAddress.getByName("192.168.1.234")))
        assertFalse(HotaruSmartEngine.isGlobalIpv6Address(null))
    }

    @Test
    fun `HotaruDns filters poisoned, CGNAT, FakeDNS, and ULA addresses out of mixed responses`() {
        val mixed = listOf(
            InetAddress.getByName("10.10.34.35"),
            InetAddress.getByName("198.18.0.1"),
            InetAddress.getByName("100.64.0.1"),
            InetAddress.getByName("fd00::1"),
            InetAddress.getByName("104.16.179.112"),
            InetAddress.getByName("2606:4700:4700::1111"),
        )
        val clean = HotaruDns.filterCleanAddresses(mixed).map { it.hostAddress }
        assertEquals(listOf("104.16.179.112", "2606:4700:4700:0:0:0:0:1111"), clean)

        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("10.10.34.35")))
        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("198.18.0.1")))
        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("198.19.255.1")))
        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("100.127.255.254")))
        assertTrue(HotaruDns.isSuspiciousAddress(InetAddress.getByName("fd12:3456::1")))
        assertFalse(HotaruDns.isSuspiciousAddress(InetAddress.getByName("100.63.255.254")))
        assertFalse(HotaruDns.isSuspiciousAddress(InetAddress.getByName("100.128.0.1")))
        assertFalse(HotaruDns.isSuspiciousAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun `isSinkholeOrPrivateIpv4 rejects full RFC1918, link-local, and censorship sinkholes`() {
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("10.10.34.34"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("127.0.0.1"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("0.0.0.0"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("169.254.10.20"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("172.16.0.1"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("172.31.255.254"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("192.168.1.1"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("198.18.0.1"))
        assertTrue(CoreConfigManager.isSinkholeOrPrivateIpv4("198.19.255.1"))

        assertFalse(CoreConfigManager.isSinkholeOrPrivateIpv4("1.1.1.1"))
        assertFalse(CoreConfigManager.isSinkholeOrPrivateIpv4("8.8.8.8"))
        assertFalse(CoreConfigManager.isSinkholeOrPrivateIpv4("172.15.0.1"))
        assertFalse(CoreConfigManager.isSinkholeOrPrivateIpv4("172.32.0.1"))
        assertFalse(CoreConfigManager.isSinkholeOrPrivateIpv4("104.16.179.112"))
    }

    @Test
    fun `singbox runtime config includes global LAN bypass, DoT block, QUIC block, and IPv6 shield`() {
        val item = SingboxMultiProtoFmt.parseAnyTls(
            "anytls://secret@example.com:443?sni=example.com#AnyTLS-Global"
        )
        assertNotNull(item)
        val cfgStr = HotaruSingboxManager.buildSingboxRuntimeConfigJson(item!!, 10808, 0)
        assertNotNull(cfgStr)
        val root = JsonParser.parseString(cfgStr!!).asJsonObject
        assertEquals("ipv4_only", root.getAsJsonObject("dns").get("strategy").asString)

        val rules = root.getAsJsonObject("route").getAsJsonArray("rules").map { it.asJsonObject }
        assertTrue(rules.any { it.get("ip_is_private")?.asBoolean == true && it.get("outbound")?.asString == "direct" })
        assertTrue(rules.any { it.get("port")?.asInt == 853 && it.get("action")?.asString == "reject" })
        assertTrue(rules.any { it.get("network")?.asString == "udp" && it.get("port")?.asInt == 443 && it.get("action")?.asString == "reject" })
        assertTrue(rules.any { it.getAsJsonArray("ip_cidr")?.any { c -> c.asString == "2000::/3" } == true && it.get("action")?.asString == "reject" })
    }
}
