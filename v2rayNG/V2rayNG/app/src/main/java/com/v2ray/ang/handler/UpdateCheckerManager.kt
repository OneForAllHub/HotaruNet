package com.v2ray.ang.handler

import android.content.pm.PackageManager
import android.os.Build
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.CheckUpdateResult
import com.v2ray.ang.dto.GitHubRelease
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.extension.concatUrl
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.security.MessageDigest

object UpdateCheckerManager {
    private const val FALLBACK_REPO_URL = "https://github.com/OneForAllHub/HotaruNet"
    private const val FALLBACK_API_URL = "https://api.github.com/repos/OneForAllHub/HotaruNet/releases"
    private const val HOTARUNET_CERT_SHA256 =
        "849cfe776cfab326de249558d7e25a661c21d8e606edee857e378b1b8d579f73"

    internal fun isPermittedReleasePageUrl(
        rawUrl: String,
        repoUrl: String = FALLBACK_REPO_URL,
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { URI(trimmed).normalize() }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty() || uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.contains("..") || rawPath.contains("\\")) return false

        val repoCandidates = listOf(repoUrl, FALLBACK_REPO_URL)
            .mapNotNull { candidate -> runCatching { URI(candidate.trim()).normalize() }.getOrNull() }
            .filter { it.scheme.equals("https", ignoreCase = true) && it.host != null }

        return repoCandidates.any { base ->
            val baseHost = base.host?.lowercase() ?: return@any false
            val basePath = base.path.orEmpty().trimEnd('/')
            val targetPath = uri.path.orEmpty()
            host == baseHost &&
                (targetPath == basePath || targetPath.startsWith("$basePath/"))
        }
    }

    private fun preferHotaruNetOnlyForCurrentDevice(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return false
        return runCatching {
            val ctx = AngApplication.application
            @Suppress("DEPRECATION")
            val pkgInfo = ctx.packageManager.getPackageInfo(
                ctx.packageName,
                PackageManager.GET_SIGNATURES,
            )
            @Suppress("DEPRECATION")
            val sigs = pkgInfo.signatures ?: return@runCatching false
            val md = MessageDigest.getInstance("SHA-256")
            sigs.any { sig ->
                val hex = md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
                hex.equals(HOTARUNET_CERT_SHA256, ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    suspend fun checkForUpdateSilently(includePreRelease: Boolean = false): CheckUpdateResult =
        withContext(Dispatchers.IO) {
            runCatching {
                checkForUpdate(includePreRelease)
            }.getOrElse {
                CheckUpdateResult(hasUpdate = false, checkedOk = false)
            }
        }

    suspend fun checkForUpdate(includePreRelease: Boolean = false): CheckUpdateResult = withContext(Dispatchers.IO) {
        val apiBase = AppConfig.APP_API_URL.ifBlank { FALLBACK_API_URL }
        val url = if (includePreRelease) {
            apiBase
        } else {
            apiBase.concatUrl("latest")
        }

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()

        var response = HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = 5000
            )
        )
        if (response.isNullOrEmpty()) {
            val httpPort = SettingsManager.getHttpPort()
            response = HttpUtil.getUrlContent(
                UrlContentRequest(
                    url = url,
                    timeout = 5000,
                    httpPort = httpPort,
                    proxyUsername = proxyUsername,
                    proxyPassword = proxyPassword
                )
            )
                ?: throw IllegalStateException("Failed to get response")
        }

        parseUpdateResponse(response, includePreRelease)
    }

    internal fun parseUpdateResponse(
        response: String,
        includePreRelease: Boolean = false,
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): CheckUpdateResult {
        val latestRelease = if (includePreRelease) {
            JsonUtil.fromJsonSafe(response, Array<GitHubRelease>::class.java)
                ?.firstOrNull()
                ?: return CheckUpdateResult(hasUpdate = false, checkedOk = true)
        } else {
            JsonUtil.fromJsonSafe(response, GitHubRelease::class.java)
        }
        if (latestRelease == null || latestRelease.tagName.isBlank()) {
            return CheckUpdateResult(hasUpdate = false, checkedOk = true)
        }

        val latestVersion = normalizeVersionTag(latestRelease.tagName)
        val repoUrl = AppConfig.APP_URL.ifBlank { FALLBACK_REPO_URL }
        val releasePageUrl = latestRelease.htmlUrl
            .takeIf { isPermittedReleasePageUrl(it, repoUrl) }
            ?: repoUrl.concatUrl("releases/latest")

        return if (compareVersions(latestVersion, currentVersion) > 0) {
            val abi = runCatching { Build.SUPPORTED_ABIS.firstOrNull() }.getOrNull().orEmpty().ifBlank { "universal" }
            val preferHotaruOnly = preferHotaruNetOnlyForCurrentDevice()
            val selectedAsset = selectDownloadAsset(latestRelease, abi, preferHotaruOnly)
            val permittedDownloadUrl = selectedAsset?.browserDownloadUrl
                ?.takeIf { HotaruApkUpdater.isPermittedDownloadUrl(it) }
            val expectedSha256 = if (permittedDownloadUrl != null) {
                HotaruApkUpdater.normalizeSha256Hex(selectedAsset.digest)
                    ?: extractSha256FromReleaseBody(latestRelease.body, selectedAsset.name)
            } else {
                null
            }
            val downloadUrl = permittedDownloadUrl ?: releasePageUrl
            LogUtil.i(AppConfig.TAG, "Found new version: $latestVersion (current: $currentVersion)")
            CheckUpdateResult(
                hasUpdate = true,
                latestVersion = latestVersion,
                releaseNotes = latestRelease.body,
                downloadUrl = downloadUrl,
                expectedSha256 = expectedSha256,
                releasePageUrl = releasePageUrl,
                isPreRelease = latestRelease.prerelease,
                checkedOk = true,
            )
        } else {
            CheckUpdateResult(hasUpdate = false, checkedOk = true)
        }
    }

    internal fun extractSha256FromReleaseBody(body: String, assetName: String): String? {
        if (body.isBlank() || assetName.isBlank()) return null
        val escapedName = Regex.escape(assetName)
        val rx = Regex("""([0-9a-fA-F]{64})\s+\*?$escapedName\b""")
        val match = rx.find(body) ?: return null
        return HotaruApkUpdater.normalizeSha256Hex(match.groupValues[1])
    }

    internal fun normalizeVersionTag(raw: String): String {
        val stripped = raw.trim().removePrefix("v").removePrefix("V")
        val match = Regex("""\d+(?:\.\d+)*""").find(stripped)
        return match?.value ?: stripped
    }

    internal fun compareVersions(version1: String, version2: String): Int {
        val v1 = normalizeVersionTag(version1).split(".")
        val v2 = normalizeVersionTag(version2).split(".")

        for (i in 0 until maxOf(v1.size, v2.size)) {
            val num1 = if (i < v1.size) v1[i].takeWhile { it.isDigit() }.toIntOrNull() ?: 0 else 0
            val num2 = if (i < v2.size) v2[i].takeWhile { it.isDigit() }.toIntOrNull() ?: 0 else 0
            if (num1 != num2) return num1 - num2
        }
        return 0
    }

    internal fun selectDownloadAsset(
        release: GitHubRelease,
        abi: String,
        preferHotaruNetOnly: Boolean = false,
    ): GitHubRelease.Asset? {
        val fDroid = "fdroid"
        val assets = release.assets
        if (assets.isEmpty()) return null

        val isFdroidBuild = BuildConfig.APPLICATION_ID.contains(fDroid, ignoreCase = true)
        val channelFiltered = if (isFdroidBuild) {
            assets.filter { it.name.contains(fDroid, ignoreCase = true) }
        } else {
            assets.filter { !it.name.contains(fDroid, ignoreCase = true) }
        }.ifEmpty { assets }

        if (preferHotaruNetOnly) {
            val hotaruOnly = channelFiltered.firstOrNull {
                it.name.contains("hotarunet_only", ignoreCase = true) &&
                    it.name.endsWith(".apk", ignoreCase = true)
            }
            if (hotaruOnly != null) return hotaruOnly
        }

        val primaryFiltered = channelFiltered.filter {
            !it.name.contains("hotarunet_only", ignoreCase = true)
        }.ifEmpty { channelFiltered }

        return primaryFiltered.firstOrNull {
            it.name.contains(abi, ignoreCase = true) && it.name.endsWith(".apk", ignoreCase = true)
        }
            ?: primaryFiltered.firstOrNull {
                it.name.contains("universal", ignoreCase = true) && it.name.endsWith(".apk", ignoreCase = true)
            }
            ?: primaryFiltered.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
    }
}
