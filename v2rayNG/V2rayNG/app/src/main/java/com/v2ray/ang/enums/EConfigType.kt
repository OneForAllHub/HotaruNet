package com.v2ray.ang.enums

import com.v2ray.ang.AppConfig

enum class EConfigType(val value: Int, val protocolScheme: String) {
    VMESS(1, AppConfig.VMESS),
    CUSTOM(2, AppConfig.CUSTOM),
    SHADOWSOCKS(3, AppConfig.SHADOWSOCKS),
    SOCKS(4, AppConfig.SOCKS),
    VLESS(5, AppConfig.VLESS),
    TROJAN(6, AppConfig.TROJAN),
    WIREGUARD(7, AppConfig.WIREGUARD),
    TUIC(8, AppConfig.TUIC),
    HYSTERIA2(9, AppConfig.HYSTERIA2),
    HYSTERIA(900, AppConfig.HYSTERIA),
    HTTP(10, AppConfig.HTTP),
    MASQUE(11, AppConfig.MASQUE),
    ANYTLS(12, AppConfig.ANYTLS),
    SHADOWTLS(13, AppConfig.SHADOWTLS),
    POLICYGROUP(101, AppConfig.CUSTOM),
    PROXYCHAIN(102, AppConfig.CUSTOM),
    CUSTOM_OUTBOUND(103, AppConfig.CUSTOM);

    companion object {
        fun fromInt(value: Int) = entries.firstOrNull { it.value == value }

        /**
         * Protocols that the HotaruNet Universal Multi-Protocol auto-feed and auto-selector accept:
         * Xray-core (VLESS, VMess, Trojan, Shadowsocks AEAD/2022, Hysteria2, WireGuard/AmneziaWG, MASQUE),
         * sing-box (TUIC v5, AnyTLS, ShadowTLS v3, Hysteria v1), plus manual local SOCKS/HTTP profiles.
         * Outline/ssconf remains excluded from the auto-feed.
         */
        fun isHotaruSupported(type: EConfigType?): Boolean = when (type) {
            VMESS, VLESS, TROJAN, SHADOWSOCKS, SOCKS, HTTP,
            HYSTERIA2, HYSTERIA, TUIC, ANYTLS, SHADOWTLS,
            WIREGUARD, MASQUE -> true
            else -> false
        }

        /** Protocols handled by the sing-box core rather than Xray-core. */
        fun usesSingbox(type: EConfigType?): Boolean = when (type) {
            TUIC, ANYTLS, SHADOWTLS, HYSTERIA, HYSTERIA2 -> true
            else -> false
        }
    }
}
