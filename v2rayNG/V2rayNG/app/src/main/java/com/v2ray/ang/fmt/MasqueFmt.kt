package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.util.Utils
import java.net.URI

object MasqueFmt : FmtBase() {
    fun parse(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.MASQUE)

        val uri = URI(sanitizeUserInfoUrl(str, "masque"))
        if (uri.rawQuery.isNullOrEmpty()) return null
        val queryParam = getQueryParam(uri)

        getItemFormQuery(config, queryParam)

        config.remarks = Utils.decodeURIComponent(uri.rawFragment.orEmpty()).let { it.ifEmpty { "none" } }
        config.server = uri.idnHost
        config.serverPort = (if (uri.port > 0) uri.port else 443).toString()
        config.secretKey = Utils.decodeURIComponent(uri.rawUserInfo.orEmpty()).replace(" ", "+")
        config.publicKey = (queryParam["publickey"] ?: queryParam["pbk"] ?: queryParam["public_key"]).orEmpty().replace(" ", "+")
        config.sni = (config.sni ?: queryParam["host"])?.nullIfBlank() ?: "consumer-masque.cloudflareclient.com"
        config.security = AppConfig.TLS
        config.network = NetworkType.MASQUE.type
        config.insecure = false
        config.alpn = config.alpn?.trim()?.nullIfBlank() ?: "h3"
        if (config.alpn != "h2" && config.alpn != "h3") return null
        config.localAddress = queryParam["address"] ?: ""
        config.remoteDNS = queryParam["dns"] ?: ""
        config.headers = queryParam["headers"]?.nullIfBlank()
        config.finalMask = (queryParam["fm"] ?: queryParam["finalmask"] ?: queryParam["finalMask"] ?: config.finalMask)?.nullIfBlank()
            ?: DEFAULT_UDP_NOISE_FINAL_MASK

        return config
    }

    fun toUri(config: ProfileItem): String {
        val dicQuery = getQueryDic(config.copy(
            security = AppConfig.TLS,
            network = NetworkType.MASQUE.type,
            insecure = false,
            alpn = config.alpn?.trim()?.nullIfBlank() ?: "h3"
        ))
        // already have publickey in query
        dicQuery.remove("pbk")
        config.host?.nullIfBlank()?.let { dicQuery["host"] = it }
        config.path?.nullIfBlank()?.let { dicQuery["path"] = it }
        config.publicKey?.nullIfBlank()?.let { dicQuery["publickey"] = it }
        dicQuery["address"] = config.localAddress.orEmpty()
        dicQuery["dns"] = config.remoteDNS.orEmpty()
        config.headers?.nullIfBlank()?.let { dicQuery["headers"] = it }
        return toUri(config, config.secretKey, dicQuery)
    }
}
