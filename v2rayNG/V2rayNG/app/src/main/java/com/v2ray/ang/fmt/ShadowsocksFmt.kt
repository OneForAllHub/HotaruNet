package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.net.URI

object ShadowsocksFmt : FmtBase() {
    /**
     * Parses a Shadowsocks or Outline dynamic ssconf:// URI string into a ProfileItem object.
     *
     * @param str the Shadowsocks URI string to parse
     * @return the parsed ProfileItem object, or null if parsing fails
     */
    fun parse(str: String): ProfileItem? {
        if (str.startsWith("ssconf://", ignoreCase = true)) {
            return null
        }
        return parseSip002(str) ?: parseLegacy(str)
    }

    /**
     * Outline ssconf:// dynamic access keys are rejected under the V2Ray-only policy.
     */
    @Suppress("UNUSED_PARAMETER")
    fun parseSsconf(str: String, fetcher: ((String) -> String?)? = null): ProfileItem? = null

    /**
     * Parses a SIP002 Shadowsocks URI string into a ProfileItem object.
     *
     * @param str the SIP002 Shadowsocks URI string to parse
     * @return the parsed ProfileItem object, or null if parsing fails
     */
    fun parseSip002(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.SHADOWSOCKS)

        val uri = URI(sanitizeUserInfoUrl(str))
        if (uri.idnHost.isEmpty()) return null
        if (uri.port <= 0) return null
        val decodedUserInfo = Utils.decodeURIComponent(uri.rawUserInfo.orEmpty())
        if (decodedUserInfo.isEmpty()) return null

        config.remarks = Utils.decodeURIComponent(uri.rawFragment.orEmpty()).let { it.ifEmpty { "none" } }
        config.server = uri.idnHost
        config.serverPort = uri.port.toString()

        val result = if (decodedUserInfo.contains(":")) {
            decodedUserInfo.split(":", limit = 2)
        } else {
            Utils.decode(decodedUserInfo).split(":", limit = 2)
        }
        if (result.count() == 2) {
            config.method = result.first()
            config.password = result.last()
        }

        if (!uri.rawQuery.isNullOrEmpty()) {
            val queryParam = getQueryParam(uri)
            val pluginRaw = queryParam["plugin"].orEmpty()
            if (pluginRaw.startsWith("shadow-tls", ignoreCase = true)) {
                val pluginPairs = HashMap<String, String>()
                for (pair in pluginRaw.split(";")) {
                    val idx = pair.split("=", limit = 2)
                    if (idx.count() == 2) {
                        pluginPairs[idx.first().trim()] = idx.last().trim()
                    }
                }
                val stlsPassword = pluginPairs["password"].orEmpty()
                if (result.count() != 2 || stlsPassword.isBlank()) {
                    return null
                }
                return ProfileItem.create(EConfigType.SHADOWTLS).apply {
                    remarks = config.remarks
                    server = config.server
                    serverPort = config.serverPort
                    password = stlsPassword
                    network = NetworkType.TCP.type
                    security = AppConfig.TLS
                    sni = pluginPairs["host"] ?: pluginPairs["sni"] ?: config.server
                    fingerPrint = pluginPairs["fp"] ?: pluginPairs["fingerprint"] ?: "chrome"
                    mode = pluginPairs["version"] ?: pluginPairs["v"] ?: "3"
                    method = result.first()
                    obfsPassword = result.last()
                    insecure = (pluginPairs["insecure"] ?: queryParam["insecure"] ?: queryParam["allowInsecure"])
                        .let { it == "1" || it.equals("true", ignoreCase = true) }
                }
            }
            if (pluginRaw.contains("obfs=http")) {
                val queryPairs = HashMap<String, String>()
                for (pair in pluginRaw.split(";")) {
                    val idx = pair.split("=")
                    if (idx.count() == 2) {
                        queryPairs.put(idx.first(), idx.last())
                    }
                }
                config.network = NetworkType.TCP.type
                config.headerType = "http"
                config.host = queryPairs["obfs-host"]
                config.path = queryPairs["path"]
            }
            val isOutline = queryParam["outline"] == "1" ||
                queryParam["outline"].equals("true", ignoreCase = true) ||
                !queryParam["prefix"].isNullOrEmpty()
            if (isOutline) {
                return null
            }
            val explicitFm = (queryParam["fm"] ?: queryParam["finalmask"] ?: queryParam["finalMask"])?.nullIfBlank()
            if (explicitFm != null) {
                config.finalMask = explicitFm
            }
        }

        return config
    }

    /**
     * Parses a legacy Shadowsocks URI string into a ProfileItem object.
     *
     * @param str the legacy Shadowsocks URI string to parse
     * @return the parsed ProfileItem object, or null if parsing fails
     */
    fun parseLegacy(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.SHADOWSOCKS)
        var result = str.replace(EConfigType.SHADOWSOCKS.protocolScheme, "")
        val indexSplit = result.indexOf("#")
        if (indexSplit > 0) {
            try {
                config.remarks =
                    Utils.decodeURIComponent(result.substring(indexSplit + 1, result.length))
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to decode remarks in SS legacy URL", e)
            }

            result = result.substring(0, indexSplit)
        }

        //part decode
        val indexS = result.indexOf("@")
        result = if (indexS > 0) {
            Utils.decode(result.substring(0, indexS)) + result.substring(
                indexS,
                result.length
            )
        } else {
            Utils.decode(result)
        }

        val legacyPattern = "^(.+?):(.*)@(.+?):(\\d+?)/?$".toRegex()
        val match = legacyPattern.matchEntire(result) ?: return null

        config.server = match.groupValues[3].removeSurrounding("[", "]")
        config.serverPort = match.groupValues[4]
        config.password = match.groupValues[2]
        config.method = match.groupValues[1].lowercase()

        return config
    }

    /**
     * Converts a ProfileItem object to a URI string.
     *
     * @param config the ProfileItem object to convert
     * @return the converted URI string
     */
    fun toUri(config: ProfileItem): String {
        val pw = "${config.method}:${config.password}"
        val dicQuery = config.finalMask?.nullIfBlank()?.let { hashMapOf("fm" to it) }

        return toUri(config, Utils.encode(pw, true), dicQuery)
    }
}