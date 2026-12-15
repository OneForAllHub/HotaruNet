package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HotaruTunnelSpeedtestTest {

    @Test
    fun calculateMbps_handlesNormalAndEdgeCases() {
        // 1,000,000 bytes in 1000 ms = 8.0 Mbps
        assertEquals(8.0, HotaruTunnelSpeedtest.calculateMbps(1_000_000L, 1_000L), 0.0001)
        // 500,000 bytes in 500 ms = 8.0 Mbps
        assertEquals(8.0, HotaruTunnelSpeedtest.calculateMbps(500_000L, 500L), 0.0001)
        // Zero / negative safety
        assertEquals(0.0, HotaruTunnelSpeedtest.calculateMbps(0L, 1_000L), 0.0001)
        assertEquals(0.0, HotaruTunnelSpeedtest.calculateMbps(1_000L, 0L), 0.0001)
        assertEquals(0.0, HotaruTunnelSpeedtest.calculateMbps(-5L, 100L), 0.0001)
    }

    @Test
    fun medianLong_computesOddEvenAndEmpty() {
        assertEquals(0L, HotaruTunnelSpeedtest.medianLong(emptyList()))
        assertEquals(42L, HotaruTunnelSpeedtest.medianLong(listOf(42L)))
        assertEquals(35L, HotaruTunnelSpeedtest.medianLong(listOf(120L, 25L, 35L)))
        assertEquals(40L, HotaruTunnelSpeedtest.medianLong(listOf(100L, 30L, 50L, 20L)))
    }

    @Test
    fun parseHttpHeaders_extractsStatusContentLengthAndClose() {
        val hdrs = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 8388608\r\nConnection: close\r\n\r\n"
        assertEquals(200, HotaruTunnelSpeedtest.parseHttpStatusCode(hdrs))
        assertEquals(8_388_608L, HotaruTunnelSpeedtest.parseContentLength(hdrs))
        assertTrue(HotaruTunnelSpeedtest.isConnectionClose(hdrs))

        val keepAliveHdrs = "HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n"
        assertEquals(204, HotaruTunnelSpeedtest.parseHttpStatusCode(keepAliveHdrs))
        assertEquals(-1L, HotaruTunnelSpeedtest.parseContentLength(keepAliveHdrs))
        assertFalse(HotaruTunnelSpeedtest.isConnectionClose(keepAliveHdrs))
    }
}
