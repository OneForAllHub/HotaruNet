package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.Utils
import java.net.URI
import java.net.URLDecoder

/**
 * URI parsers for sing-box-backed Universal Multi-Protocol schemes:
 * TUIC v5, AnyTLS, ShadowTLS v3, and Hysteria v1.
 */
object SingboxMultiProtoFmt : FmtBase() {

    private fun decodeComponent(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun safeQueryParam(uri: URI): Map<String, String> =
        if (uri.rawQuery.isNullOrEmpty()) emptyMap() else getQueryParam(uri)

    fun parseTuic(str: String): ProfileItem? {
        return runCatching {
            val uri = URI(Utils.fixIllegalUrl(str))
            val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val rawUser = decodeComponent(uri.rawUserInfo)
            if (rawUser.isBlank()) return null
            val q = safeQueryParam(uri)
            ProfileItem.create(EConfigType.TUIC).apply {
                remarks = decodeComponent(uri.rawFragment).ifEmpty { "TUIC $host" }
                server = host
                serverPort = port.toString()
                password = rawUser
                network = "quic"
                security = AppConfig.TLS
                sni = q["sni"] ?: q["peer"] ?: host
                alpn = q["alpn"] ?: "h3"
                mode = q["congestion_control"] ?: q["cc"] ?: "bbr"
                headerType = q["udp_relay_mode"] ?: "native"
                insecure = (q["allow_insecure"] ?: q["insecure"]).let { it == "1" || it.equals("true", true) }
            }
        }.getOrNull()
    }

    fun parseAnyTls(str: String): ProfileItem? {
        return runCatching {
            val uri = URI(Utils.fixIllegalUrl(str))
            val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val pwd = decodeComponent(uri.rawUserInfo)
            if (pwd.isBlank()) return null
            val q = safeQueryParam(uri)
            ProfileItem.create(EConfigType.ANYTLS).apply {
                remarks = decodeComponent(uri.rawFragment).ifEmpty { "AnyTLS $host" }
                server = host
                serverPort = port.toString()
                password = pwd
                network = "tcp"
                security = AppConfig.TLS
                sni = q["sni"] ?: q["peer"] ?: host
                fingerPrint = q["fp"] ?: q["fingerprint"] ?: "chrome"
                alpn = q["alpn"]
                insecure = (q["insecure"] ?: q["allowInsecure"]).let { it == "1" || it.equals("true", true) }
            }
        }.getOrNull()
    }

    fun parseShadowTls(str: String): ProfileItem? {
        return runCatching {
            val uri = URI(Utils.fixIllegalUrl(str))
            val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val q = safeQueryParam(uri)
            val pwd = decodeComponent(uri.rawUserInfo).ifBlank { q["password"].orEmpty() }
            if (pwd.isBlank()) return null
            ProfileItem.create(EConfigType.SHADOWTLS).apply {
                remarks = decodeComponent(uri.rawFragment).ifEmpty { "ShadowTLS $host" }
                server = host
                serverPort = port.toString()
                password = pwd
                network = "tcp"
                security = AppConfig.TLS
                sni = q["sni"] ?: q["host"] ?: host
                fingerPrint = q["fp"] ?: q["fingerprint"] ?: "chrome"
                mode = q["version"] ?: q["v"] ?: "3"
                method = q["ss_method"] ?: q["method"] ?: q["cipher"]
                obfsPassword = q["ss_password"] ?: q["ss_pass"] ?: q["inner_password"]
                insecure = (q["insecure"] ?: q["allowInsecure"]).let { it == "1" || it.equals("true", true) }
            }
        }.getOrNull()
    }

    fun parseHysteria1(str: String): ProfileItem? {
        return runCatching {
            val uri = URI(Utils.fixIllegalUrl(str))
            val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val q = safeQueryParam(uri)
            val auth = decodeComponent(uri.rawUserInfo).ifBlank { q["auth"].orEmpty() }
            if (auth.isBlank()) return null
            ProfileItem.create(EConfigType.HYSTERIA).apply {
                remarks = decodeComponent(uri.rawFragment).ifEmpty { "Hysteria1 $host" }
                server = host
                serverPort = port.toString()
                password = auth
                network = "quic"
                security = AppConfig.TLS
                sni = q["peer"] ?: q["sni"] ?: host
                alpn = q["alpn"] ?: "h3"
                bandwidthUp = q["upmbps"] ?: q["up"] ?: "20"
                bandwidthDown = q["downmbps"] ?: q["down"] ?: "100"
                obfs = q["obfsParam"] ?: q["obfs"]
                insecure = (q["insecure"]).let { it == "1" || it.equals("true", true) }
            }
        }.getOrNull()
    }
}
