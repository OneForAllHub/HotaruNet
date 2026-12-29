package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.RulesetItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.security.MessageDigest

class HotaruV2345UpgradeTest {

    @Test
    fun defaultRoutingKeepsOnlyLanDirectAndStripsAutoIranOrChinaRules() {
        val legacyRules = listOf(
            RulesetItem(remarks = "阻断udp443", outboundTag = AppConfig.TAG_BLOCKED, port = "443", network = "udp"),
            RulesetItem(remarks = "Bypass Iran domains", outboundTag = AppConfig.TAG_DIRECT, domain = listOf("domain:ir", "geosite:category-ir")),
            RulesetItem(remarks = "Bypass Iran IP", outboundTag = AppConfig.TAG_DIRECT, ip = listOf("geoip:ir")),
            RulesetItem(remarks = "绕过中国IP", outboundTag = AppConfig.TAG_DIRECT, ip = listOf("geoip:cn")),
        )

        val cleaned = SettingsManager.sanitizeDefaultRoutingRules(legacyRules)
        assertEquals(2, cleaned.size)
        assertTrue(cleaned.any { it.ip?.contains(AppConfig.GEOIP_PRIVATE) == true })
        assertTrue(cleaned.any { it.domain?.contains(AppConfig.GEOSITE_PRIVATE) == true })
        assertFalse(cleaned.any { it.domain?.contains("domain:ir") == true })
        assertFalse(cleaned.any { it.ip?.contains("geoip:ir") == true })
    }

    @Test
    fun apkUpdaterRestrictsDownloadDomainsStrictlyToHttpsGitHub() {
        assertTrue(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.45/HotaruNet_2.3.45_arm64-v8a.apk"
            )
        )
        assertTrue(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/HotaruNet_2.3.45_x86_64.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "http://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.45/HotaruNet.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://evil-github.com/HotaruNet_2.3.45_arm64-v8a.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://github.com/OneForAllHub/HotaruNet/releases/download/../../evil/repo/releases/download/x.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://raw.githubusercontent.com/attacker/repo/main/HotaruNet.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://user@github.com/OneForAllHub/HotaruNet/releases/download/v2.3.48/HotaruNet_2.3.48_universal.apk"
            )
        )
        assertFalse(
            HotaruApkUpdater.isPermittedDownloadUrl(
                "https://github.com/OneForAllHub/HotaruNet/releases/download/v2.3.48/HotaruNet.apk.exe"
            )
        )
    }

    @Test
    fun apkUpdaterRejectsTruncatedAndSha256MismatchedPayloads() {
        val tmp = File.createTempFile("hotaru_apk_test_", ".apk")
        try {
            val payload = ByteArray(600 * 1024) { 0x41 }
            payload[0] = 0x50
            payload[1] = 0x4B
            payload[2] = 0x03
            payload[3] = 0x04
            tmp.writeBytes(payload)

            val actualSha = MessageDigest.getInstance("SHA-256")
                .digest(payload)
                .joinToString("") { "%02x".format(it) }

            // Matching length + valid PK header + matching sha256 succeeds
            HotaruApkUpdater.verifyDownloadedPayload(
                file = tmp,
                expectedContentLength = payload.size.toLong(),
                downloadedBytes = payload.size.toLong(),
                expectedSha256 = "sha256:$actualSha",
            )

            // Truncated Content-Length fails
            assertThrows(IllegalStateException::class.java) {
                HotaruApkUpdater.verifyDownloadedPayload(
                    file = tmp,
                    expectedContentLength = payload.size.toLong() + 1024L,
                    downloadedBytes = payload.size.toLong(),
                    expectedSha256 = actualSha,
                )
            }

            // Mismatched SHA-256 fails
            assertThrows(IllegalStateException::class.java) {
                HotaruApkUpdater.verifyDownloadedPayload(
                    file = tmp,
                    expectedContentLength = payload.size.toLong(),
                    downloadedBytes = payload.size.toLong(),
                    expectedSha256 = "0".repeat(64),
                )
            }
        } finally {
            tmp.delete()
        }
    }
}
