//! URI parsing, clean-harvest validation, and Xray JSON configuration builder (in-memory only).
//! Matches `VlessFmt`, `VmessFmt`, `TrojanFmt`, `ShadowsocksFmt`, `Hysteria2Fmt`, `WireguardFmt`,
//! `CoreOutboundBuilder`, and `HotaruSmartEngine.isCleanHarvestUri` / `isBogusOrFragileConfig`.

use base64::engine::general_purpose::{STANDARD, URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use url::Url;
use zeroize::Zeroizing;

use crate::storage::{with_state, SplitTunnelMode, TunnelMode};

const EXCLUDED_SELF_HOST_SHA256: &str =
    "2a73476777f0872d13ab8f79474ce5a394045371058f18381b145f7589fd0f99";
const EXCLUDED_SELF_NET24_SHA256: &str =
    "c58b3c1a9b6300df2123948e4a193dbba47d7a1de8ace6a9afa5826eed953564";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum ConfigType {
    Vless,
    Vmess,
    Trojan,
    Shadowsocks,
    Hysteria2,
    Hysteria,
    Tuic,
    AnyTls,
    ShadowTls,
    Wireguard,
    Masque,
    CustomOutbound,
}

pub const DEFAULT_UDP_NOISE_FINAL_MASK: &str = r#"{"udp":[{"type":"noise","settings":{"noise":[{"type":"exp","packet":"<b c00000000108><r 8><b 08><r 8><b 004000><r 16-32>","delay":"8-14"},{"type":"exp","packet":"<r 2><b 010000010000000000000377777706676f6f676c6503636f6d0000010001>","delay":"6-12"},{"rand":"10-20","delay":"10-16"}]}}]}"#;
pub const DEFAULT_TCP_FRAGMENT_FINAL_MASK: &str = r#"{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":"16-32","delay":"5-12","maxSplit":"4"}}]}"#;
pub const DEFAULT_OUTLINE_TCP_FRAGMENT_FINAL_MASK: &str = r#"{"tcp":[{"type":"fragment","settings":{"packets":"1-1","length":"16-32","delay":"5-12","maxSplit":"4"}}]}"#;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TransportTier {
    RealityVision,
    WsTls,
    Xhttp,
    Hysteria2,
    Grpc,
    WarpDedicated,
    MultiProto,
    DirectDpiShield,
}

impl TransportTier {
    pub fn speed_bonus_ms(self) -> i64 {
        match self {
            Self::RealityVision => 400,
            Self::WsTls => 380,
            Self::Xhttp => 300,
            Self::Hysteria2 => 250,
            Self::WarpDedicated => 180,
            Self::Grpc => 150,
            Self::MultiProto => 50,
            Self::DirectDpiShield => -1000,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::RealityVision => "REALITY_VISION",
            Self::WsTls => "WS_TLS",
            Self::Xhttp => "XHTTP",
            Self::Hysteria2 => "HYSTERIA2",
            Self::Grpc => "GRPC",
            Self::WarpDedicated => "WARP_DEDICATED",
            Self::MultiProto => "MULTI_PROTO",
            Self::DirectDpiShield => "DIRECT_DPI_SHIELD",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProfileItem {
    pub guid: String,
    pub config_type: ConfigType,
    pub remarks: String,
    pub server: String,
    pub server_port: u16,
    pub password: String,
    pub method: Option<String>,
    pub flow: Option<String>,
    pub network: String,
    pub header_type: Option<String>,
    pub host: Option<String>,
    pub path: Option<String>,
    pub seed: Option<String>,
    pub kcp_mtu: Option<i32>,
    pub kcp_tti: Option<i32>,
    pub mode: Option<String>,
    pub service_name: Option<String>,
    pub authority: Option<String>,
    pub xhttp_mode: Option<String>,
    pub xhttp_extra: Option<String>,
    pub final_mask: Option<String>,
    pub security: Option<String>,
    pub insecure: bool,
    pub sni: Option<String>,
    pub fingerprint: Option<String>,
    pub alpn: Option<String>,
    pub ech: Option<String>,
    pub verify_peer_cert_by_name: Option<String>,
    pub pinned_ca256: Option<String>,
    pub public_key: Option<String>,
    pub short_id: Option<String>,
    pub spider_x: Option<String>,
    pub pqv: Option<String>,
    // Hysteria2
    pub obfs: Option<String>,
    pub obfs_password: Option<String>,
    pub port_hopping: Option<String>,
    #[serde(default)]
    pub port_hopping_interval: Option<String>,
    #[serde(default)]
    pub bandwidth_up: Option<String>,
    #[serde(default)]
    pub bandwidth_down: Option<String>,
    #[serde(default)]
    pub min_packet_size: Option<String>,
    #[serde(default)]
    pub max_packet_size: Option<String>,
    // WireGuard / WARP
    pub secret_key: Option<String>,
    pub pre_shared_key: Option<String>,
    pub local_address: Option<String>,
    pub reserved: Option<String>,
    pub mtu: Option<u16>,
    // Raw custom outbound JSON (e.g., Direct DPI Shield)
    pub custom_outbound_json: Option<String>,
}

impl ProfileItem {
    pub fn new(config_type: ConfigType) -> Self {
        Self {
            guid: String::new(),
            config_type,
            remarks: String::new(),
            server: String::new(),
            server_port: 443,
            password: String::new(),
            method: None,
            flow: None,
            network: "tcp".to_string(),
            header_type: None,
            host: None,
            path: None,
            seed: None,
            kcp_mtu: None,
            kcp_tti: None,
            mode: None,
            service_name: None,
            authority: None,
            xhttp_mode: None,
            xhttp_extra: None,
            final_mask: None,
            security: None,
            insecure: false,
            sni: None,
            fingerprint: None,
            alpn: None,
            ech: None,
            verify_peer_cert_by_name: None,
            pinned_ca256: None,
            public_key: None,
            short_id: None,
            spider_x: None,
            pqv: None,
            obfs: None,
            obfs_password: None,
            port_hopping: None,
            port_hopping_interval: None,
            bandwidth_up: None,
            bandwidth_down: None,
            min_packet_size: None,
            max_packet_size: None,
            secret_key: None,
            pre_shared_key: None,
            local_address: None,
            reserved: None,
            mtu: None,
            custom_outbound_json: None,
        }
    }

    pub fn identity_hash(&self) -> String {
        let mut clone = self.clone();
        clone.guid.clear();
        clone.remarks.clear();
        let json = serde_json::to_vec(&clone).unwrap_or_default();
        let mut h = Sha256::new();
        h.update(&json);
        hex::encode(h.finalize())
    }

    pub fn is_aether_masque(&self) -> bool {
        self.config_type == ConfigType::CustomOutbound
            && (self.guid == "hotaru_aether_masque"
                || self.remarks.to_ascii_lowercase().contains("aether masque"))
    }

    pub fn is_warp_in_warp(&self) -> bool {
        self.config_type == ConfigType::CustomOutbound
            && (self.guid.starts_with("hotaru_warp_in_warp")
                || self.remarks.to_ascii_lowercase().contains("warp-in-warp"))
    }

    pub fn is_byedpi_sos(&self) -> bool {
        self.config_type == ConfigType::CustomOutbound
            && (self.guid == "hotaru_byedpi_sos"
                || self.remarks.to_ascii_lowercase().contains("byedpi"))
    }

    pub fn transport_tier(&self) -> TransportTier {
        match self.config_type {
            ConfigType::CustomOutbound => {
                if self.is_warp_in_warp() || self.is_aether_masque() {
                    TransportTier::WarpDedicated
                } else {
                    TransportTier::DirectDpiShield
                }
            }
            ConfigType::Wireguard | ConfigType::Masque => TransportTier::WarpDedicated,
            ConfigType::Hysteria2 | ConfigType::Hysteria | ConfigType::Tuic => {
                TransportTier::Hysteria2
            }
            ConfigType::AnyTls | ConfigType::ShadowTls => TransportTier::RealityVision,
            _ => {
                if self.network.eq_ignore_ascii_case("xhttp") {
                    TransportTier::Xhttp
                } else if self.network.eq_ignore_ascii_case("grpc") {
                    TransportTier::Grpc
                } else if self
                    .security
                    .as_deref()
                    .map(|s| s.eq_ignore_ascii_case("reality"))
                    .unwrap_or(false)
                {
                    TransportTier::RealityVision
                } else if self.network.eq_ignore_ascii_case("ws")
                    || self.network.eq_ignore_ascii_case("httpupgrade")
                {
                    TransportTier::WsTls
                } else if self.config_type == ConfigType::Trojan
                    && self
                        .security
                        .as_deref()
                        .map(|s| s.eq_ignore_ascii_case("tls"))
                        .unwrap_or(false)
                {
                    TransportTier::WsTls
                } else if self
                    .security
                    .as_deref()
                    .map(|s| s.eq_ignore_ascii_case("tls"))
                    .unwrap_or(false)
                {
                    TransportTier::WsTls
                } else {
                    TransportTier::MultiProto
                }
            }
        }
    }

    pub fn is_fragile_or_bogus(&self) -> bool {
        if matches!(
            self.config_type,
            ConfigType::CustomOutbound
                | ConfigType::Wireguard
                | ConfigType::Masque
                | ConfigType::Tuic
                | ConfigType::AnyTls
                | ConfigType::ShadowTls
                | ConfigType::Hysteria
        ) {
            return false;
        }
        // Xray-core 26 removed legacy http/h2/quic transports.
        let net_lower = self.network.to_ascii_lowercase();
        if matches!(net_lower.as_str(), "h2" | "http" | "h3" | "quic") {
            return true;
        }
        let srv = self.server.trim();
        // Reject malformed "host:port" strings while keeping valid IPv6 literals
        // (`2001:db8::1` / `[2001:db8::1]`) selectable.
        let unbracketed = srv.trim_start_matches('[').trim_end_matches(']');
        let malformed_host_port = unbracketed.contains(':')
            && !unbracketed.contains("::")
            && unbracketed.matches(':').count() == 1;
        if srv.is_empty() || malformed_host_port || is_excluded_self_host_or_subnet(srv) {
            return true;
        }
        let rem = self.remarks.trim();
        let rem_lower = rem.to_ascii_lowercase();
        if rem.contains('@') || rem_lower.contains("channel") || rem_lower.contains("join") {
            return true;
        }
        let sni = self.sni.as_deref().unwrap_or("").trim();
        let host = self.host.as_deref().unwrap_or("").trim();
        if sni.to_ascii_lowercase().contains("v2raynplus")
            || host.to_ascii_lowercase().contains("v2raynplus")
        {
            return true;
        }
        if self
            .security
            .as_deref()
            .map(|s| s.eq_ignore_ascii_case("reality"))
            .unwrap_or(false)
            && !sni.contains('.')
        {
            return true;
        }
        false
    }

    pub fn is_udp_or_complex(&self) -> bool {
        self.is_warp_in_warp()
            || self.is_aether_masque()
            || matches!(
                self.config_type,
                ConfigType::Wireguard
                    | ConfigType::Hysteria2
                    | ConfigType::Hysteria
                    | ConfigType::Tuic
                    | ConfigType::Masque
            )
    }

    pub fn is_modern_or_outline_ss(&self) -> bool {
        if self.config_type != ConfigType::Shadowsocks {
            return false;
        }
        let m = self.method.as_deref().unwrap_or("").to_ascii_lowercase();
        m.starts_with("2022-blake3-")
    }

    pub fn is_aead_ss(&self) -> bool {
        if self.config_type != ConfigType::Shadowsocks {
            return false;
        }
        let m = self.method.as_deref().unwrap_or("").to_ascii_lowercase();
        self.is_modern_or_outline_ss()
            || m == "aes-128-gcm"
            || m == "aes-256-gcm"
            || m == "chacha20-ietf-poly1305"
            || m == "chacha20-poly1305"
    }

    pub fn describe_method(&self) -> String {
        if self.is_aether_masque() {
            return "Cloudflare Aether • MASQUE GFW".to_string();
        }
        if self.is_warp_in_warp() {
            return "Cloudflare WARP-in-WARP • WoW".to_string();
        }
        if self.is_byedpi_sos() {
            return "SOS ByeDPI • Local DPI Split".to_string();
        }
        if self.guid == "hotaru_direct_dpi_shield" || self.config_type == ConfigType::CustomOutbound
        {
            return "Direct DPI Shield • TLS Fragment".to_string();
        }
        let flag = extract_flag_emoji(&self.remarks);
        let rem_lower = self.remarks.to_ascii_lowercase();
        let core = match self.config_type {
            ConfigType::Masque => {
                if self
                    .alpn
                    .as_deref()
                    .map(|a| a.eq_ignore_ascii_case("h2"))
                    .unwrap_or(false)
                {
                    "Cloudflare MASQUE • HTTP/2 TCP443".to_string()
                } else {
                    "Cloudflare MASQUE • HTTP/3".to_string()
                }
            }
            ConfigType::Wireguard => {
                if self.guid.starts_with("hotaru_warp_") || rem_lower.contains("warp") {
                    "Cloudflare WARP • WireGuard".to_string()
                } else if rem_lower.contains("amnezia") || rem_lower.contains("awg") {
                    "AmneziaWG • UDP".to_string()
                } else {
                    "WireGuard + Noise • UDP".to_string()
                }
            }
            ConfigType::Hysteria2 => "Hysteria 2 • QUIC".to_string(),
            ConfigType::Hysteria => "Hysteria 1 • QUIC".to_string(),
            ConfigType::Tuic => "TUIC v5 • QUIC".to_string(),
            ConfigType::AnyTls => "AnyTLS • TLS".to_string(),
            ConfigType::ShadowTls => "ShadowTLS v3 • TLS".to_string(),
            ConfigType::Shadowsocks => {
                let cipher = self.method.as_deref().unwrap_or("").to_ascii_lowercase();
                if cipher.starts_with("2022-") {
                    "Shadowsocks 2022".to_string()
                } else if self
                    .final_mask
                    .as_deref()
                    .map(|s| !s.trim().is_empty())
                    .unwrap_or(false)
                    || rem_lower.contains("outline")
                {
                    "Outline / Shadowsocks".to_string()
                } else {
                    "Shadowsocks".to_string()
                }
            }
            ConfigType::Vless | ConfigType::Vmess | ConfigType::Trojan => {
                let proto = match self.config_type {
                    ConfigType::Vless => "VLESS",
                    ConfigType::Vmess => "VMess",
                    _ => "Trojan",
                };
                let sec = self
                    .security
                    .as_deref()
                    .unwrap_or("")
                    .trim()
                    .to_ascii_lowercase();
                let net = if self.network.trim().is_empty() {
                    "tcp".to_string()
                } else {
                    self.network.trim().to_ascii_lowercase()
                };
                let flow = self
                    .flow
                    .as_deref()
                    .unwrap_or("")
                    .trim()
                    .to_ascii_lowercase();
                match net.as_str() {
                    "xhttp" | "splithttp" => match sec.as_str() {
                        "reality" => format!("{proto} • XHTTP + REALITY"),
                        "tls" => format!("{proto} • XHTTP + TLS"),
                        _ => format!("{proto} • XHTTP"),
                    },
                    "ws" | "httpupgrade" => {
                        if sec == "tls" {
                            format!("{proto} • WS + TLS")
                        } else {
                            format!("{proto} • WS")
                        }
                    }
                    "grpc" => match sec.as_str() {
                        "reality" => format!("{proto} • gRPC + REALITY"),
                        "tls" => format!("{proto} • gRPC + TLS"),
                        _ => format!("{proto} • gRPC"),
                    },
                    "kcp" => format!("{proto} • mKCP"),
                    _ => {
                        if sec == "reality" && flow.contains("vision") {
                            format!("{proto} REALITY • Vision")
                        } else if sec == "reality" {
                            format!("{proto} REALITY • TCP")
                        } else if sec == "tls" {
                            format!("{proto} • TCP + TLS")
                        } else {
                            format!("{proto} • TCP")
                        }
                    }
                }
            }
            ConfigType::CustomOutbound => "Direct DPI Shield • TLS Fragment".to_string(),
        };
        if let Some(f) = flag {
            format!("{f} {core}")
        } else {
            core
        }
    }
}

pub fn extract_flag_emoji(s: &str) -> Option<String> {
    let chars: Vec<char> = s.chars().collect();
    for w in chars.windows(2) {
        let a = w[0] as u32;
        let b = w[1] as u32;
        if (0x1F1E6..=0x1F1FF).contains(&a) && (0x1F1E6..=0x1F1FF).contains(&b) {
            let mut out = String::with_capacity(8);
            out.push(w[0]);
            out.push(w[1]);
            return Some(out);
        }
    }
    None
}

pub fn infer_method_from_remarks(remarks: &str) -> String {
    let trim = remarks.trim();
    if trim.is_empty() {
        return String::new();
    }
    let flag = extract_flag_emoji(trim);
    let low = trim.to_ascii_lowercase();
    let core = if low.contains("masque") {
        "Cloudflare MASQUE • HTTP/3"
    } else if low.contains("warp") {
        "Cloudflare WARP • WireGuard"
    } else if low.contains("amnezia") || low.contains("awg") {
        "AmneziaWG • UDP"
    } else if low.contains("hysteria") || low.contains("hy2") {
        "Hysteria 2 • QUIC"
    } else if low.contains("xhttp+r") || (low.contains("xhttp") && low.contains("reality")) {
        "VLESS • XHTTP + REALITY"
    } else if low.contains("xhttp") {
        "VLESS • XHTTP"
    } else if low.contains("reality") {
        "VLESS REALITY • Vision"
    } else if low.contains("ws+tls") {
        "VLESS • WS + TLS"
    } else if low.contains("grpc") {
        "VLESS • gRPC + TLS"
    } else if low.contains("trojan") {
        "Trojan • TCP + TLS"
    } else if low.contains("outline") || low.contains(" ss ") || low.ends_with(" ss") {
        "Outline / Shadowsocks"
    } else {
        ""
    };
    if core.is_empty() {
        String::new()
    } else if let Some(f) = flag {
        format!("{f} {core}")
    } else {
        core.to_string()
    }
}

fn sha256_hex(s: &str) -> String {
    let mut h = Sha256::new();
    h.update(s.as_bytes());
    hex::encode(h.finalize())
}

pub fn is_excluded_self_host_or_subnet(raw_host: &str) -> bool {
    let host = raw_host
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    if host.is_empty() {
        return false;
    }
    if sha256_hex(&format!("hotaru-self-host:{host}")) == EXCLUDED_SELF_HOST_SHA256 {
        return true;
    }
    let parts: Vec<&str> = host.split('.').collect();
    if parts.len() == 4 && parts.iter().all(|p| p.parse::<u8>().is_ok()) {
        let prefix24 = format!("{}.{}.{}", parts[0], parts[1], parts[2]);
        if sha256_hex(&format!("hotaru-self-net:{prefix24}")) == EXCLUDED_SELF_NET24_SHA256 {
            return true;
        }
    }
    false
}

fn decode_b64_text(raw: &str) -> Option<String> {
    let clean: String = raw
        .trim()
        .chars()
        .filter(|c| !c.is_ascii_whitespace())
        .collect();
    if clean.is_empty() {
        return None;
    }
    let bytes = STANDARD
        .decode(&clean)
        .or_else(|_| URL_SAFE.decode(&clean))
        .or_else(|_| URL_SAFE_NO_PAD.decode(&clean))
        .or_else(|_| {
            let pad = (4 - clean.len() % 4) % 4;
            let padded = format!("{clean}{}", "=".repeat(pad));
            STANDARD
                .decode(&padded)
                .or_else(|_| URL_SAFE.decode(&padded))
        })
        .ok()?;
    String::from_utf8(bytes).ok()
}

fn percent_decode_raw(input: &str) -> String {
    let mut bytes = Vec::with_capacity(input.len());
    let raw = input.as_bytes();
    let mut i = 0;
    while i < raw.len() {
        if raw[i] == b'%' && i + 2 < raw.len() {
            if let Ok(val) =
                u8::from_str_radix(std::str::from_utf8(&raw[i + 1..i + 3]).unwrap_or(""), 16)
            {
                bytes.push(val);
                i += 3;
                continue;
            }
        }
        bytes.push(raw[i]);
        i += 1;
    }
    String::from_utf8_lossy(&bytes).to_string()
}

fn decode_fragment(raw: &str) -> String {
    let decoded = percent_decode_raw(raw);
    if decoded.is_empty() {
        "none".to_string()
    } else {
        decoded
    }
}

fn query_map(url: &Url) -> HashMap<String, String> {
    let mut map = HashMap::new();
    for (k, v) in url.query_pairs() {
        map.insert(k.to_string(), v.to_string());
    }
    map
}

fn apply_common_query(p: &mut ProfileItem, q: &HashMap<String, String>) {
    p.network = q.get("type").cloned().unwrap_or_else(|| "tcp".to_string());
    p.header_type = q.get("headerType").cloned();
    p.host = q.get("host").cloned();
    p.path = q.get("path").cloned();
    p.seed = q.get("seed").cloned();
    p.kcp_mtu = q.get("mtu").and_then(|v| v.parse().ok());
    p.kcp_tti = q.get("tti").and_then(|v| v.parse().ok());
    p.mode = q.get("mode").cloned();
    p.service_name = q.get("serviceName").cloned();
    p.authority = q.get("authority").cloned();
    p.xhttp_mode = q.get("mode").cloned();
    p.xhttp_extra = q.get("extra").cloned();
    p.final_mask = q.get("fm").cloned();

    let sec = q.get("security").map(|s| s.as_str());
    p.security = match sec {
        Some("tls") => Some("tls".to_string()),
        Some("reality") => Some("reality".to_string()),
        _ => None,
    };

    p.insecure = ["insecure", "allowInsecure", "allow_insecure"]
        .iter()
        .any(|k| {
            q.get(*k)
                .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
                .unwrap_or(false)
        });

    p.sni = q.get("sni").cloned();
    p.fingerprint = q.get("fp").cloned();
    p.alpn = q.get("alpn").cloned();
    p.ech = q.get("ech").cloned();
    p.verify_peer_cert_by_name = q.get("vcn").cloned();
    p.pinned_ca256 = q.get("pcs").cloned();
    p.public_key = q.get("pbk").cloned();
    p.short_id = q.get("sid").cloned();
    p.spider_x = q.get("spx").cloned();
    p.pqv = q.get("pqv").cloned();
    p.flow = q.get("flow").cloned();
}

pub fn is_clean_harvest_uri(uri: &str) -> bool {
    let lower = uri.to_ascii_lowercase();
    if lower.contains("v2raynplus") || lower.contains("127.0.0.1") || lower.contains("@[") {
        return false;
    }
    // Reject Outline/ssconf links; Universal Multi-Protocol accepts Xray + sing-box + WARP/MASQUE.
    if lower.starts_with("ssconf://") || lower.contains("outline=1") || lower.contains("prefix=") {
        return false;
    }
    if let Some(p) = parse_uri(uri) {
        if is_excluded_self_host_or_subnet(&p.server) {
            return false;
        }
        return !p.is_fragile_or_bogus();
    }
    false
}

#[derive(Deserialize)]
struct VmessJson {
    ps: Option<String>,
    add: Option<String>,
    port: Option<Value>,
    id: Option<String>,
    scy: Option<String>,
    net: Option<String>,
    #[serde(rename = "type")]
    header_type: Option<String>,
    host: Option<String>,
    path: Option<String>,
    tls: Option<String>,
    sni: Option<String>,
    fp: Option<String>,
    alpn: Option<String>,
    insecure: Option<Value>,
    vcn: Option<String>,
    pcs: Option<String>,
}

fn value_as_string(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

fn sanitize_userinfo_url(raw: &str, force_scheme: Option<&str>) -> String {
    let Some((orig_scheme, rest)) = raw.split_once("://") else {
        return raw.to_string();
    };
    let head_end = match (rest.find('?'), rest.find('#')) {
        (Some(q), Some(h)) => q.min(h),
        (Some(q), None) => q,
        (None, Some(h)) => h,
        (None, None) => rest.len(),
    };
    let head = &rest[..head_end];
    let tail = &rest[head_end..];
    let scheme = force_scheme.unwrap_or(orig_scheme);
    if let Some(at_idx) = head.rfind('@') {
        if at_idx > 0 {
            let safe_user = head[..at_idx].replace('+', "%2B").replace('/', "%2F");
            let host_port = &head[at_idx + 1..];
            return format!("{scheme}://{safe_user}@{host_port}{tail}");
        }
    }
    format!("{scheme}://{rest}")
}

impl ConfigType {
    /// Protocols accepted by the HotaruNet Universal Multi-Protocol selector.
    pub fn is_hotaru_supported(self) -> bool {
        matches!(
            self,
            ConfigType::Vless
                | ConfigType::Vmess
                | ConfigType::Trojan
                | ConfigType::Shadowsocks
                | ConfigType::Hysteria2
                | ConfigType::Hysteria
                | ConfigType::Tuic
                | ConfigType::AnyTls
                | ConfigType::ShadowTls
                | ConfigType::Wireguard
                | ConfigType::Masque
        )
    }

    /// True for protocols routed through the sing-box core rather than Xray-core.
    pub fn uses_singbox(self) -> bool {
        matches!(
            self,
            ConfigType::Tuic | ConfigType::AnyTls | ConfigType::ShadowTls | ConfigType::Hysteria
        )
    }
}

fn parse_hysteria2(raw: &str) -> Option<ProfileItem> {
    let normalized = if raw.to_ascii_lowercase().starts_with("hy2://") {
        format!("hysteria2://{}", &raw[6..])
    } else {
        raw.to_string()
    };
    let url = Url::parse(&normalized).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    if host.is_empty() || port == 0 {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Hysteria2);
    p.server = host;
    p.server_port = port;
    p.password = raw_userinfo(&url);
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    let q = query_map(&url);
    apply_common_query(&mut p, &q);
    p.network = "hysteria".to_string();
    p.security = Some(
        q.get("security")
            .cloned()
            .unwrap_or_else(|| "tls".to_string()),
    );
    p.obfs = q
        .get("obfs")
        .filter(|v| !v.eq_ignore_ascii_case("none"))
        .cloned();
    p.obfs_password = q
        .get("obfs-password")
        .or_else(|| q.get("obfs_password"))
        .cloned();
    p.min_packet_size = q
        .get("minPacketSize")
        .or_else(|| q.get("min_packet_size"))
        .cloned();
    p.max_packet_size = q
        .get("maxPacketSize")
        .or_else(|| q.get("max_packet_size"))
        .cloned();
    p.port_hopping = q.get("mport").cloned();
    p.port_hopping_interval = q
        .get("hop-interval")
        .or_else(|| q.get("hop_interval"))
        .cloned();
    p.bandwidth_up = q.get("up").or_else(|| q.get("upmbps")).cloned();
    p.bandwidth_down = q.get("down").or_else(|| q.get("downmbps")).cloned();
    if let Some(pin) = q.get("pinSHA256").or_else(|| q.get("pcs")) {
        p.pinned_ca256 = Some(pin.replace(':', "").to_ascii_lowercase());
    }
    if let Some(sni) = q.get("sni").or_else(|| q.get("peer")) {
        p.sni = Some(sni.clone());
    }
    Some(p)
}

fn parse_tuic(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    let uid = percent_decode_raw(url.username());
    if host.is_empty() || port == 0 || uid.is_empty() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Tuic);
    p.server = host;
    p.server_port = port;
    p.password = raw_userinfo(&url);
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    let q = query_map(&url);
    apply_common_query(&mut p, &q);
    p.network = "quic".to_string();
    p.security = Some("tls".to_string());
    if let Some(sni) = q.get("sni").or_else(|| q.get("peer")) {
        p.sni = Some(sni.clone());
    }
    p.mode = q
        .get("congestion_control")
        .or_else(|| q.get("cc"))
        .cloned()
        .or_else(|| Some("bbr".to_string()));
    p.header_type = q
        .get("udp_relay_mode")
        .cloned()
        .or_else(|| Some("native".to_string()));
    Some(p)
}

fn parse_anytls(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    let pwd = raw_userinfo(&url);
    if host.is_empty() || port == 0 || pwd.is_empty() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::AnyTls);
    p.server = host;
    p.server_port = port;
    p.password = pwd;
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    let q = query_map(&url);
    apply_common_query(&mut p, &q);
    p.network = "tcp".to_string();
    p.security = Some("tls".to_string());
    if let Some(sni) = q.get("sni").or_else(|| q.get("peer")) {
        p.sni = Some(sni.clone());
    }
    Some(p)
}

fn parse_shadowtls(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    let q = query_map(&url);
    let pwd = {
        let u = raw_userinfo(&url);
        if !u.is_empty() {
            u
        } else {
            q.get("password").cloned().unwrap_or_default()
        }
    };
    if host.is_empty() || port == 0 || pwd.is_empty() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::ShadowTls);
    p.server = host;
    p.server_port = port;
    p.password = pwd;
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    apply_common_query(&mut p, &q);
    p.network = "tcp".to_string();
    p.security = Some("tls".to_string());
    p.mode = q
        .get("version")
        .or_else(|| q.get("v"))
        .cloned()
        .or_else(|| Some("3".to_string()));
    if let Some(sni) = q.get("sni").or_else(|| q.get("host")) {
        p.sni = Some(sni.clone());
    }
    Some(p)
}

fn parse_hysteria1(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    let q = query_map(&url);
    let auth = {
        let u = raw_userinfo(&url);
        if !u.is_empty() {
            u
        } else {
            q.get("auth").cloned().unwrap_or_default()
        }
    };
    if host.is_empty() || port == 0 || auth.is_empty() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Hysteria);
    p.server = host;
    p.server_port = port;
    p.password = auth;
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    apply_common_query(&mut p, &q);
    p.network = "quic".to_string();
    p.security = Some("tls".to_string());
    if let Some(sni) = q.get("peer").or_else(|| q.get("sni")) {
        p.sni = Some(sni.clone());
    }
    p.bandwidth_up = q.get("upmbps").or_else(|| q.get("up")).cloned();
    p.bandwidth_down = q.get("downmbps").or_else(|| q.get("down")).cloned();
    p.obfs = q.get("obfsParam").or_else(|| q.get("obfs")).cloned();
    Some(p)
}

fn parse_wireguard(raw: &str) -> Option<ProfileItem> {
    let is_awg = raw.to_ascii_lowercase().starts_with("awg://");
    let sanitized = sanitize_userinfo_url(raw, Some("wireguard"));
    let url = Url::parse(&sanitized).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(2408);
    let secret = raw_userinfo(&url).replace(' ', "+");
    let q = query_map(&url);
    let pub_key = q
        .get("publickey")
        .or_else(|| q.get("pbk"))
        .or_else(|| q.get("public_key"))
        .map(|s| s.replace(' ', "+"))
        .unwrap_or_default();
    if host.is_empty() || port == 0 || secret.is_empty() || pub_key.is_empty() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Wireguard);
    p.server = host;
    p.server_port = port;
    p.secret_key = Some(secret);
    p.public_key = Some(pub_key);
    p.pre_shared_key = q
        .get("presharedkey")
        .or_else(|| q.get("psk"))
        .map(|s| s.replace(' ', "+"));
    p.local_address = q
        .get("address")
        .cloned()
        .or_else(|| Some("172.16.0.2/32".to_string()));
    p.reserved = q.get("reserved").cloned();
    p.mtu = q
        .get("mtu")
        .and_then(|s| s.parse::<u16>().ok())
        .map(|m| m.clamp(1200, 1500))
        .or(Some(1280));
    p.network = if is_awg { "awg" } else { "wg" }.to_string();
    p.final_mask = q
        .get("fm")
        .or_else(|| q.get("finalmask"))
        .cloned()
        .or_else(|| {
            if is_awg {
                Some(DEFAULT_UDP_NOISE_FINAL_MASK.to_string())
            } else {
                None
            }
        });
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    Some(p)
}

fn parse_masque(raw: &str) -> Option<ProfileItem> {
    let sanitized = sanitize_userinfo_url(raw, Some("masque"));
    let url = Url::parse(&sanitized).ok()?;
    let host = url.host_str()?.trim_matches(['[', ']']).to_string();
    let port = url.port().unwrap_or(443);
    let secret = raw_userinfo(&url).replace(' ', "+");
    let q = query_map(&url);
    let pub_key = q
        .get("pbk")
        .or_else(|| q.get("publickey"))
        .or_else(|| q.get("public_key"))
        .map(|s| s.replace(' ', "+"))
        .unwrap_or_default();
    if host.is_empty() || port == 0 || ((secret.is_empty() || pub_key.is_empty()) && q.get("path").is_none()) {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Masque);
    p.server = host;
    p.server_port = port;
    if !secret.is_empty() {
        p.secret_key = Some(secret);
    }
    if !pub_key.is_empty() {
        p.public_key = Some(pub_key);
    }
    p.local_address = q
        .get("address")
        .cloned()
        .or_else(|| Some("172.16.0.2/32".to_string()));
    p.sni = q
        .get("sni")
        .or_else(|| q.get("host"))
        .cloned()
        .or_else(|| Some("consumer-masque.cloudflareclient.com".to_string()));
    p.host = q.get("host").cloned();
    p.path = q.get("path").cloned();
    p.alpn = q.get("alpn").cloned().or_else(|| Some("h3".to_string()));
    p.network = "masque".to_string();
    p.security = Some("tls".to_string());
    p.final_mask = q.get("fm").or_else(|| q.get("finalmask")).cloned();
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    Some(p)
}

pub fn parse_uri(raw: &str) -> Option<ProfileItem> {
    let trimmed = trim_extracted_uri_suffix(raw);
    let lower = trimmed.to_ascii_lowercase();
    let mut item = if lower.starts_with("vless://") {
        parse_vless(trimmed)?
    } else if lower.starts_with("vmess://") {
        parse_vmess(trimmed)?
    } else if lower.starts_with("trojan://") {
        parse_trojan(trimmed)?
    } else if lower.starts_with("ss://") {
        parse_ss(trimmed)?
    } else if lower.starts_with("hysteria2://") || lower.starts_with("hy2://") {
        parse_hysteria2(trimmed)?
    } else if lower.starts_with("hysteria://") {
        parse_hysteria1(trimmed)?
    } else if lower.starts_with("tuic://") {
        parse_tuic(trimmed)?
    } else if lower.starts_with("anytls://") {
        parse_anytls(trimmed)?
    } else if lower.starts_with("shadowtls://") {
        parse_shadowtls(trimmed)?
    } else if lower.starts_with("wireguard://")
        || lower.starts_with("wg://")
        || lower.starts_with("awg://")
    {
        parse_wireguard(trimmed)?
    } else if lower.starts_with("masque://") {
        parse_masque(trimmed)?
    } else {
        return None;
    };

    if item.server.is_empty() || item.server_port == 0 {
        return None;
    }
    item.guid = item.identity_hash();
    Some(item)
}

fn raw_userinfo(url: &Url) -> String {
    match url.password() {
        Some(pw) => format!(
            "{}:{}",
            percent_decode_raw(url.username()),
            percent_decode_raw(pw)
        ),
        None => percent_decode_raw(url.username()),
    }
}

fn parse_vless(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    if url.query().is_none() {
        return None;
    }
    let mut p = ProfileItem::new(ConfigType::Vless);
    p.server = url.host_str()?.trim_matches(['[', ']']).to_string();
    p.server_port = url.port().unwrap_or(443);
    p.password = raw_userinfo(&url);
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    let q = query_map(&url);
    p.method = Some(
        q.get("encryption")
            .cloned()
            .unwrap_or_else(|| "none".to_string()),
    );
    apply_common_query(&mut p, &q);
    Some(p)
}

fn parse_trojan(raw: &str) -> Option<ProfileItem> {
    let url = Url::parse(raw).ok()?;
    let mut p = ProfileItem::new(ConfigType::Trojan);
    p.server = url.host_str()?.trim_matches(['[', ']']).to_string();
    p.server_port = url.port().unwrap_or(443);
    p.password = raw_userinfo(&url);
    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
    if url.query().is_none() {
        p.network = "tcp".to_string();
        p.security = Some("tls".to_string());
    } else {
        let q = query_map(&url);
        apply_common_query(&mut p, &q);
        if p.security.is_none() {
            p.security = Some("tls".to_string());
        }
    }
    Some(p)
}

fn parse_vmess(raw: &str) -> Option<ProfileItem> {
    if raw.contains('@') && raw.contains('?') {
        let url = Url::parse(raw).ok()?;
        let mut p = ProfileItem::new(ConfigType::Vmess);
        p.server = url.host_str()?.trim_matches(['[', ']']).to_string();
        p.server_port = url.port().unwrap_or(443);
        p.password = percent_decode_raw(url.username());
        p.remarks = decode_fragment(url.fragment().unwrap_or(""));
        let q = query_map(&url);
        p.method = Some(
            q.get("encryption")
                .cloned()
                .unwrap_or_else(|| "auto".to_string()),
        );
        apply_common_query(&mut p, &q);
        return Some(p);
    }

    let b64_part = raw.split_once("://")?.1.split('#').next()?.trim();
    let decoded = decode_b64_text(b64_part)?;
    let vj: VmessJson = serde_json::from_str(&decoded).ok()?;
    let add = vj.add?.trim().to_string();
    let port: u16 = value_as_string(vj.port.as_ref()).trim().parse().ok()?;
    let id = vj.id?;
    if add.is_empty() || id.is_empty() {
        return None;
    }

    let mut p = ProfileItem::new(ConfigType::Vmess);
    p.remarks = vj.ps.unwrap_or_else(|| "none".to_string());
    p.server = add;
    p.server_port = port;
    p.password = id;
    p.method = Some(
        vj.scy
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "auto".to_string()),
    );
    p.network = vj
        .net
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "tcp".to_string());
    p.header_type = vj.header_type;
    p.host = vj.host;
    p.path = vj.path;
    if p.network == "kcp" {
        p.seed = p.path.clone();
    } else if p.network == "grpc" {
        p.mode = p.header_type.clone();
        p.service_name = p.path.clone();
        p.authority = p.host.clone();
    }
    p.security = vj
        .tls
        .map(|s| s.to_ascii_lowercase())
        .filter(|s| s == "tls" || s == "reality");
    p.sni = vj.sni;
    p.fingerprint = vj.fp;
    p.alpn = vj.alpn;
    let insec_val = value_as_string(vj.insecure.as_ref());
    p.insecure = insec_val == "1" || insec_val.eq_ignore_ascii_case("true");
    p.verify_peer_cert_by_name = vj.vcn;
    p.pinned_ca256 = vj.pcs;
    Some(p)
}

fn apply_ss_plugin_query(p: &mut ProfileItem, q: &HashMap<String, String>) {
    if let Some(plugin) = q.get("plugin") {
        if plugin.contains("obfs=http") {
            let mut plugin_pairs = HashMap::new();
            for pair in plugin.split(';') {
                if let Some((k, v)) = pair.split_once('=') {
                    plugin_pairs.insert(k.trim(), v.trim());
                }
            }
            p.network = "tcp".to_string();
            p.header_type = Some("http".to_string());
            p.host = plugin_pairs.get("obfs-host").map(|s| (*s).to_string());
            p.path = plugin_pairs.get("path").map(|s| (*s).to_string());
        }
    }
}

fn parse_ss(raw: &str) -> Option<ProfileItem> {
    // Outline/ssconf-specific markers are not part of the V2Ray feed.
    let lower_raw = raw.to_ascii_lowercase();
    if lower_raw.contains("outline=") || lower_raw.contains("prefix=") {
        return None;
    }
    let sanitized = sanitize_userinfo_url(raw, None);
    if let Ok(url) = Url::parse(&sanitized) {
        if let (Some(host), Some(port)) = (url.host_str(), url.port()) {
            let user_info = raw_userinfo(&url);
            if !host.is_empty() && !user_info.is_empty() {
                let decoded = if user_info.contains(':') {
                    user_info
                } else {
                    decode_b64_text(&user_info)?
                };
                if let Some((method, pass)) = decoded.split_once(':') {
                    let mut p = ProfileItem::new(ConfigType::Shadowsocks);
                    p.server = host.trim_matches(['[', ']']).to_string();
                    p.server_port = port;
                    p.method = Some(method.to_ascii_lowercase());
                    p.password = pass.to_string();
                    p.remarks = decode_fragment(url.fragment().unwrap_or(""));
                    let q = query_map(&url);
                    apply_ss_plugin_query(&mut p, &q);
                    if let Some(fm) = q
                        .get("fm")
                        .or_else(|| q.get("finalmask"))
                        .filter(|v| !v.trim().is_empty())
                    {
                        p.final_mask = Some(fm.clone());
                    }
                    return Some(p);
                }
            }
        }
    }
    // Legacy ss://base64(method:pass@host:port)#remarks
    let rest = raw.split_once("://")?.1;
    let (body, frag) = rest.split_once('#').unwrap_or((rest, ""));
    let decoded = if let Some((left, right)) = body.split_once('@') {
        format!("{}@{right}", decode_b64_text(left)?)
    } else {
        decode_b64_text(body)?
    };
    let (creds, host_port) = decoded.rsplit_once('@')?;
    let (method, pass) = creds.split_once(':')?;
    let (host, port_str) = host_port.trim_end_matches('/').rsplit_once(':')?;
    let port: u16 = port_str.parse().ok()?;
    let mut p = ProfileItem::new(ConfigType::Shadowsocks);
    p.server = host.trim_matches(['[', ']']).to_string();
    p.server_port = port;
    p.method = Some(method.to_ascii_lowercase());
    p.password = pass.to_string();
    p.remarks = decode_fragment(frag);
    Some(p)
}

fn trim_extracted_uri_suffix(raw: &str) -> &str {
    let mut s = raw.trim();
    loop {
        let last = s.chars().last();
        match last {
            Some('.' | ',' | ';' | ')' | ']') => {
                s = &s[..s.len() - 1];
            }
            Some('}') => {
                // Preserve JSON query values like `extra={"xmux":{...}}` when `#remark` is omitted.
                let open_braces = s.bytes().filter(|b| *b == b'{').count();
                let close_braces = s.bytes().filter(|b| *b == b'}').count();
                if close_braces > open_braces {
                    s = &s[..s.len() - 1];
                } else {
                    break;
                }
            }
            _ => break,
        }
    }
    s
}

pub fn extract_uris_from_text(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for line in text.split_whitespace() {
        let candidate = trim_extracted_uri_suffix(line);
        let lower = candidate.to_ascii_lowercase();
        if (lower.starts_with("vless://")
            || lower.starts_with("vmess://")
            || lower.starts_with("trojan://")
            || lower.starts_with("ss://")
            || lower.starts_with("hysteria2://")
            || lower.starts_with("hy2://")
            || lower.starts_with("hysteria://")
            || lower.starts_with("tuic://")
            || lower.starts_with("anytls://")
            || lower.starts_with("shadowtls://")
            || lower.starts_with("wireguard://")
            || lower.starts_with("wg://")
            || lower.starts_with("awg://")
            || lower.starts_with("masque://"))
            && seen.insert(candidate.to_string())
        {
            out.push(candidate.to_string());
        }
    }
    out
}

pub fn create_direct_dpi_profile() -> ProfileItem {
    let mut p = ProfileItem::new(ConfigType::CustomOutbound);
    p.guid = "hotaru_direct_dpi_shield".to_string();
    p.remarks = "HotaruNet #000 | Direct DPI Shield | Zapret Zero-Hop (Fragment)".to_string();
    p.server = "speed.cloudflare.com".to_string();
    p.server_port = 443;
    p.custom_outbound_json = Some(
        json!({
            "tag": "proxy",
            "protocol": "freedom",
            "streamSettings": {
                "sockopt": { "domainStrategy": "AsIs" },
                "finalmask": {
                    "tcp": [{
                        "type": "fragment",
                        "settings": {
                            "packets": "tlshello",
                            "length": "100-200",
                            "delay": "10-20",
                            "maxSplit": "10"
                        }
                    }],
                    "udp": [{
                        "type": "noise",
                        "settings": {
                            "noise": [{ "rand": "10-20", "delay": "10-16" }]
                        }
                    }]
                }
            }
        })
        .to_string(),
    );
    p
}

pub fn create_aether_masque_profile(port: u16) -> ProfileItem {
    let mut p = ProfileItem::new(ConfigType::CustomOutbound);
    p.guid = "hotaru_aether_masque".to_string();
    p.remarks = "HotaruNet #000 | Aether MASQUE | GFW Opener (SOCKS5)".to_string();
    p.server = "127.0.0.1".to_string();
    p.server_port = port;
    // Xray-core v26+ requires flat `settings.address` / `settings.port` for `socks` outbounds
    // (legacy `settings.servers` was removed and fails JSON config loading).
    p.custom_outbound_json = Some(
        json!({
            "tag": "proxy",
            "protocol": "socks",
            "settings": {
                "address": "127.0.0.1",
                "port": port
            }
        })
        .to_string(),
    );
    p
}

pub fn create_byedpi_sos_profile(port: u16) -> ProfileItem {
    let mut p = ProfileItem::new(ConfigType::CustomOutbound);
    p.guid = "hotaru_byedpi_sos".to_string();
    p.remarks = "HotaruNet #000 | SOS ByeDPI | Local DPI Split (SOCKS5)".to_string();
    p.server = "127.0.0.1".to_string();
    p.server_port = port;
    p.custom_outbound_json = Some(
        json!({
            "tag": "proxy",
            "protocol": "socks",
            "targetStrategy": "UseIPv4",
            "settings": {
                "address": "127.0.0.1",
                "port": port
            }
        })
        .to_string(),
    );
    p
}

fn is_loopback_local_proxy(p: &ProfileItem) -> bool {
    p.is_aether_masque()
        || p.is_byedpi_sos()
        || matches!(p.server.trim(), "127.0.0.1" | "::1" | "localhost")
}

pub fn build_outbounds_json(p: &ProfileItem, bind_interface: Option<&str>) -> Option<Vec<Value>> {
    let eff_bind = if is_loopback_local_proxy(p) {
        None
    } else {
        bind_interface
    };
    if p.config_type == ConfigType::CustomOutbound {
        let v: Value = serde_json::from_str(p.custom_outbound_json.as_deref()?).ok()?;
        if let Value::Array(mut arr) = v {
            if arr.is_empty() {
                return None;
            }
            if let Some(iface) = eff_bind.filter(|s| !s.is_empty()) {
                if let Some(last) = arr.last_mut() {
                    last["streamSettings"]["sockopt"]["interface"] = Value::String(iface.to_string());
                }
            }
            return Some(arr);
        }
    }
    build_outbound_json(p, eff_bind).map(|v| vec![v])
}

pub fn build_outbound_json(p: &ProfileItem, bind_interface: Option<&str>) -> Option<Value> {
    let eff_bind = if is_loopback_local_proxy(p) {
        None
    } else {
        bind_interface
    };
    if p.config_type == ConfigType::CustomOutbound {
        let mut v: Value = serde_json::from_str(p.custom_outbound_json.as_deref()?).ok()?;
        if let Some(iface) = eff_bind.filter(|s| !s.is_empty()) {
            v["streamSettings"]["sockopt"]["interface"] = Value::String(iface.to_string());
        }
        return Some(v);
    }

    if p.config_type == ConfigType::Wireguard {
        let raw_addrs = p
            .local_address
            .as_deref()
            .unwrap_or("172.16.0.2/32")
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.contains(':'))
            .map(|s| {
                if s.contains('/') {
                    s.to_string()
                } else {
                    format!("{s}/32")
                }
            })
            .collect::<Vec<_>>();
        let addrs = if raw_addrs.is_empty() {
            vec!["172.16.0.2/32".to_string()]
        } else {
            raw_addrs
        };
        let reserved: Vec<u8> = p
            .reserved
            .as_deref()
            .unwrap_or("0,0,0")
            .split(',')
            .filter_map(|s| s.trim().parse::<u8>().ok())
            .collect();
        let endpoint = if p.server.contains(':') {
            format!("[{}]:{}", p.server, p.server_port)
        } else {
            format!("{}:{}", p.server, p.server_port)
        };
        let mut peer = json!({
            "publicKey": p.public_key.as_deref().unwrap_or(""),
            "endpoint": endpoint,
        });
        if let Some(psk) = p.pre_shared_key.as_deref().filter(|s| !s.is_empty()) {
            peer["preSharedKey"] = json!(psk);
        }
        let mut outbound = json!({
            "tag": "proxy",
            "protocol": "wireguard",
            "settings": {
                "secretKey": p.secret_key.as_deref().unwrap_or(""),
                "address": addrs,
                "peers": [peer],
                "mtu": p.mtu.unwrap_or(1280),
                "reserved": reserved,
                "remoteDNS": ["1.1.1.1", "1.0.0.1"],
            }
        });
        if let Some(iface) = bind_interface.filter(|s| !s.is_empty()) {
            outbound["streamSettings"]["sockopt"] = json!({ "interface": iface });
        }
        let fm_str = p
            .final_mask
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(DEFAULT_UDP_NOISE_FINAL_MASK);
        if let Ok(fm) = serde_json::from_str::<Value>(fm_str) {
            outbound["streamSettings"]["finalmask"] = fm;
        }
        return Some(outbound);
    }

    if p.config_type == ConfigType::Masque {
        let raw_addrs = p
            .local_address
            .as_deref()
            .unwrap_or("172.16.0.2/32")
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.contains(':'))
            .map(|s| {
                if s.contains('/') {
                    s.to_string()
                } else {
                    format!("{s}/32")
                }
            })
            .collect::<Vec<_>>();
        let addrs = if raw_addrs.is_empty() {
            vec!["172.16.0.2/32".to_string()]
        } else {
            raw_addrs
        };
        let sni = p
            .sni
            .as_deref()
            .or(p.host.as_deref())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("consumer-masque.cloudflareclient.com");
        let alpn_vec: Vec<String> = p
            .alpn
            .as_deref()
            .unwrap_or("h3")
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from)
            .collect();
        let alpn = if alpn_vec.is_empty() {
            vec!["h3".to_string()]
        } else {
            alpn_vec
        };
        let mut masque_settings = json!({});
        if let Some(h) = p.host.as_deref().filter(|s| !s.is_empty()) {
            masque_settings["host"] = json!(h);
        }
        if let Some(pa) = p.path.as_deref().filter(|s| !s.is_empty()) {
            masque_settings["path"] = json!(pa);
        }
        if let (Some(sk), Some(pk)) = (
            p.secret_key.as_deref().filter(|s| !s.is_empty()),
            p.public_key.as_deref().filter(|s| !s.is_empty()),
        ) {
            masque_settings["warp"] = json!({
                "privateKey": sk,
                "publicKey": pk,
                "address": addrs,
            });
        }
        let mut stream = json!({
            "network": "masque",
            "security": "tls",
            "tlsSettings": {
                "serverName": sni,
                "alpn": alpn,
            },
            "masqueSettings": masque_settings,
        });
        if let Some(iface) = bind_interface.filter(|s| !s.is_empty()) {
            stream["sockopt"] = json!({ "interface": iface });
        }
        let is_masque_h2 = alpn.iter().any(|a| a.eq_ignore_ascii_case("h2"))
            && !alpn.iter().any(|a| a.eq_ignore_ascii_case("h3"));
        let default_fm = if is_masque_h2 {
            DEFAULT_TCP_FRAGMENT_FINAL_MASK
        } else {
            DEFAULT_UDP_NOISE_FINAL_MASK
        };
        let fm_str = p
            .final_mask
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(default_fm);
        if let Ok(fm) = serde_json::from_str::<Value>(fm_str) {
            stream["finalmask"] = fm;
        }
        return Some(json!({
            "tag": "proxy",
            "protocol": "masque",
            "settings": {
                "address": p.server,
                "port": p.server_port,
                "remoteDNS": ["1.1.1.1", "1.0.0.1"],
            },
            "streamSettings": stream,
        }));
    }

    let settings = match p.config_type {
        ConfigType::Vless => json!({
            "address": p.server,
            "port": p.server_port,
            "id": p.password,
            "encryption": p.method.as_deref().unwrap_or("none"),
            "flow": p.flow.as_deref().unwrap_or(""),
            "level": 8
        }),
        ConfigType::Vmess => json!({
            "address": p.server,
            "port": p.server_port,
            "id": p.password,
            "security": p.method.as_deref().unwrap_or("auto"),
            "level": 8
        }),
        ConfigType::Trojan => json!({
            "address": p.server,
            "port": p.server_port,
            "password": p.password,
            "level": 8
        }),
        ConfigType::Shadowsocks => json!({
            "address": p.server,
            "port": p.server_port,
            "password": p.password,
            "method": p.method.as_deref().unwrap_or("aes-256-gcm"),
            "level": 8
        }),
        ConfigType::Hysteria2 => json!({
            "version": 2,
            "address": p.server,
            "port": p.server_port
        }),
        _ => return None,
    };

    let is_gaming = crate::storage::with_state(|s| s.gaming_mode);
    let mut stream = build_stream_settings(p, bind_interface, is_gaming)?;
    if p.config_type == ConfigType::Hysteria2 {
        stream["network"] = json!("hysteria");
        stream["hysteriaSettings"] = json!({
            "version": 2,
            "auth": p.password
        });
        let mut udp_masks = Vec::new();
        if let Some(obfs_pw) = p.obfs_password.as_deref().filter(|s| !s.is_empty()) {
            if !p
                .obfs
                .as_deref()
                .map(|o| o.eq_ignore_ascii_case("none"))
                .unwrap_or(false)
            {
                let mut mask_settings = json!({ "password": obfs_pw });
                if p.obfs
                    .as_deref()
                    .map(|o| o.eq_ignore_ascii_case("gecko"))
                    .unwrap_or(false)
                {
                    let min_p = p
                        .min_packet_size
                        .as_deref()
                        .and_then(|s| s.parse::<u16>().ok())
                        .unwrap_or(512);
                    let max_p = p
                        .max_packet_size
                        .as_deref()
                        .and_then(|s| s.parse::<u16>().ok())
                        .unwrap_or(1200);
                    mask_settings["packetSize"] = json!(format!("{min_p}-{max_p}"));
                }
                udp_masks.push(json!({
                    "type": "salamander",
                    "settings": mask_settings
                }));
            }
        }
        if let Some(mport) = p.port_hopping.as_deref().filter(|s| !s.is_empty()) {
            let interval = normalize_hop_interval(p.port_hopping_interval.as_deref());
            udp_masks.push(json!({
                "type": "udphop",
                "settings": {
                    "mode": "intervallocal,intervalremote",
                    "interval": interval,
                    "remotePorts": mport
                }
            }));
        }
        let mut fm = stream
            .get("finalmask")
            .cloned()
            .unwrap_or_else(|| json!({}));
        if p.final_mask
            .as_deref()
            .and_then(|s| serde_json::from_str::<Value>(s).ok())
            .is_none()
        {
            if !udp_masks.is_empty() {
                fm["udp"] = Value::Array(udp_masks);
            }
            let up = p.bandwidth_up.as_deref().filter(|s| !s.is_empty());
            let down = p.bandwidth_down.as_deref().filter(|s| !s.is_empty());
            if up.is_some() || down.is_some() {
                let mut qp = json!({ "congestion": "brutal" });
                if let Some(u) = up {
                    qp["brutalUp"] = json!(normalize_hysteria_bandwidth(u));
                }
                if let Some(d) = down {
                    qp["brutalDown"] = json!(normalize_hysteria_bandwidth(d));
                }
                fm["quicParams"] = qp;
            }
            if fm.as_object().map(|o| !o.is_empty()).unwrap_or(false) {
                stream["finalmask"] = fm;
            }
        }
    }

    let protocol = match p.config_type {
        ConfigType::Vless => "vless",
        ConfigType::Vmess => "vmess",
        ConfigType::Trojan => "trojan",
        ConfigType::Shadowsocks => "shadowsocks",
        ConfigType::Hysteria2 => "hysteria",
        _ => return None,
    };

    Some(json!({
        "tag": "proxy",
        "protocol": protocol,
        "settings": settings,
        "streamSettings": stream,
        "mux": { "enabled": false, "concurrency": -1 }
    }))
}

fn normalize_hop_interval(raw: Option<&str>) -> String {
    let Some(s) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return "30".to_string();
    };
    if let Ok(v) = s.parse::<u32>() {
        return if v < 5 {
            "30".to_string()
        } else {
            s.to_string()
        };
    }
    if let Some((a, b)) = s.split_once('-') {
        if let (Ok(start), Ok(end)) = (a.trim().parse::<u32>(), b.trim().parse::<u32>()) {
            let min_s = start.max(5);
            let min_e = end.max(min_s);
            return format!("{min_s}-{min_e}");
        }
    }
    "30".to_string()
}

fn build_stream_settings(
    p: &ProfileItem,
    bind_interface: Option<&str>,
    is_gaming: bool,
) -> Option<Value> {
    let net = if p.network.is_empty() {
        "tcp"
    } else {
        &p.network
    };
    let net_lower = net.to_ascii_lowercase();
    if matches!(net_lower.as_str(), "http" | "h2" | "h3" | "quic") {
        // Legacy HTTP/2 and QUIC transports were removed in Xray-core 26.
        return None;
    }
    let mut stream = json!({ "network": net });
    let mut inferred_sni: Option<String> = None;

    match net_lower.as_str() {
        "tcp" => {
            if p.header_type.as_deref() == Some("http") {
                let hosts: Vec<String> = p
                    .host
                    .as_deref()
                    .unwrap_or("")
                    .split(',')
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(String::from)
                    .collect();
                inferred_sni = hosts.first().cloned();
                let paths: Vec<String> = p
                    .path
                    .as_deref()
                    .unwrap_or("/")
                    .split(',')
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(String::from)
                    .collect();
                stream["tcpSettings"] = json!({
                    "header": {
                        "type": "http",
                        "request": {
                            "version": "1.1",
                            "method": "GET",
                            "path": if paths.is_empty() { vec!["/".to_string()] } else { paths },
                            "headers": { "Host": hosts }
                        }
                    }
                });
            } else {
                inferred_sni = p
                    .host
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(String::from);
            }
        }
        "kcp" | "mkcp" => {
            stream["network"] = json!("kcp");
            let mut kcp = json!({});
            if let Some(mtu) = p.kcp_mtu {
                kcp["mtu"] = json!(mtu);
            }
            if let Some(tti) = p.kcp_tti {
                kcp["tti"] = json!(tti);
            }
            stream["kcpSettings"] = kcp;
            let mut udp_masks = Vec::new();
            if let Some(seed) = p.seed.as_deref().filter(|s| !s.is_empty()) {
                udp_masks.push(json!({
                    "type": "mkcp-legacy",
                    "settings": { "value": seed }
                }));
            } else {
                udp_masks.push(json!({ "type": "mkcp-legacy" }));
            }
            if let Some(ht) = p
                .header_type
                .as_deref()
                .filter(|s| !s.is_empty() && *s != "none")
            {
                let hdr = if ht == "wechat-video" { "wechat" } else { ht };
                let mut h_set = json!({ "header": hdr });
                if ht == "dns" {
                    if let Some(host) = p.host.as_deref().filter(|s| !s.is_empty()) {
                        h_set["value"] = json!(host);
                    }
                }
                udp_masks.push(json!({
                    "type": "mkcp-legacy",
                    "settings": h_set
                }));
            }
            stream["finalmask"] = json!({ "udp": udp_masks });
        }
        "ws" => {
            inferred_sni = p
                .host
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(String::from);
            stream["wsSettings"] = json!({
                "path": p.path.as_deref().unwrap_or("/"),
                "host": p.host.as_deref().unwrap_or("")
            });
        }
        "httpupgrade" => {
            inferred_sni = p
                .host
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(String::from);
            stream["httpupgradeSettings"] = json!({
                "path": p.path.as_deref().unwrap_or("/"),
                "host": p.host.as_deref().unwrap_or("")
            });
        }
        "xhttp" | "splithttp" => {
            stream["network"] = json!("xhttp");
            inferred_sni = p
                .host
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(String::from);
            let mut xhttp = json!({
                "path": p.path.as_deref().unwrap_or("/"),
                "host": p.host.as_deref().unwrap_or("")
            });
            if let Some(m) = p.xhttp_mode.as_deref().filter(|s| !s.is_empty()) {
                xhttp["mode"] = json!(m);
            }
            if let Some(extra) = p
                .xhttp_extra
                .as_deref()
                .and_then(|s| serde_json::from_str::<Value>(s).ok())
                .filter(|v| v.is_object())
            {
                xhttp["extra"] = extra;
            }
            stream["xhttpSettings"] = xhttp;
        }
        "grpc" => {
            inferred_sni = p
                .authority
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(String::from);
            stream["grpcSettings"] = json!({
                "multiMode": p.mode.as_deref() == Some("multi"),
                "serviceName": p.service_name.as_deref().unwrap_or(""),
                "authority": p.authority.as_deref().unwrap_or("")
            });
        }
        _ => {}
    }

    let sec = p.security.as_deref().unwrap_or("");
    if sec == "tls" || sec == "reality" {
        stream["security"] = json!(sec);
        let fallback_sni = if p.server.parse::<std::net::IpAddr>().is_err() {
            p.server.clone()
        } else {
            String::new()
        };
        let sni = p
            .sni
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from)
            .or_else(|| inferred_sni.filter(|s| !s.is_empty()))
            .unwrap_or(fallback_sni);
        let alpn: Option<Vec<String>> = if p.config_type == ConfigType::Hysteria2 {
            Some(vec!["h3".to_string()])
        } else {
            p.alpn.as_deref().map(|a| {
                a.split(',')
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(String::from)
                    .collect()
            })
        };
        let mut sec_obj = json!({});
        // Xray-core 26 hard-fails (rc=23) if `allowInsecure` is present in tlsSettings;
        // accept allowInsecure URIs at parse time and rely on pinnedPeerCertSha256/verifyPeerCertByName.
        if !sni.is_empty() {
            sec_obj["serverName"] = json!(sni);
        }
        if let Some(fp) = p.fingerprint.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["fingerprint"] = json!(fp);
        }
        if let Some(alpn_list) = alpn.filter(|v| !v.is_empty()) {
            sec_obj["alpn"] = json!(alpn_list);
        }
        if let Some(ech) = p.ech.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["echConfigList"] = json!(ech);
        }
        if let Some(vcn) = p
            .verify_peer_cert_by_name
            .as_deref()
            .filter(|s| !s.is_empty())
        {
            sec_obj["verifyPeerCertByName"] = json!(vcn);
        }
        if let Some(pbk) = p.public_key.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["publicKey"] = json!(pbk);
        }
        if let Some(sid) = p.short_id.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["shortId"] = json!(sid);
        }
        if let Some(spx) = p.spider_x.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["spiderX"] = json!(spx);
        }
        if let Some(pcs) = p.pinned_ca256.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["pinnedPeerCertSha256"] = json!(pcs);
        }
        if let Some(pqv) = p.pqv.as_deref().filter(|s| !s.is_empty()) {
            sec_obj["mldsa65Verify"] = json!(pqv);
        }

        if sec == "reality" {
            stream["realitySettings"] = sec_obj;
        } else {
            stream["tlsSettings"] = sec_obj;
            // Apply tlshello fragmentation strictly to TCP-based TLS outbounds (never REALITY, HY2, KCP, or MASQUE).
            if !matches!(p.config_type, ConfigType::Hysteria2 | ConfigType::Masque)
                && !matches!(net_lower.as_str(), "kcp" | "mkcp")
                && p.final_mask.is_none()
            {
                let mut fm_obj = stream
                    .get("finalmask")
                    .and_then(|v| v.as_object())
                    .cloned()
                    .unwrap_or_default();
                fm_obj.insert(
                    "tcp".to_string(),
                    json!([{
                        "type": "fragment",
                        "settings": {
                            "packets": "tlshello",
                            "length": if is_gaming { "120-240" } else { "100-200" },
                            "delay": if is_gaming { "1-3" } else { "5-10" },
                            "maxSplit": if is_gaming { "3" } else { "6" }
                        }
                    }]),
                );
                stream["finalmask"] = Value::Object(fm_obj);
            }
        }
    }

    if let Some(fm) = p
        .final_mask
        .as_deref()
        .and_then(|s| serde_json::from_str::<Value>(s).ok())
        .filter(|v| v.is_object())
    {
        stream["finalmask"] = fm;
    }

    let is_udp_transport = matches!(p.config_type, ConfigType::Hysteria2 | ConfigType::Masque)
        || matches!(net_lower.as_str(), "kcp" | "mkcp");
    let mut sockopt = if is_udp_transport {
        json!({})
    } else if is_gaming {
        json!({
            "tcpNoDelay": true,
            "tcpKeepAliveIdle": 12,
            "tcpKeepAliveInterval": 10,
            "tcpFastOpen": true,
            "tcpMptcp": false
        })
    } else {
        json!({
            "tcpNoDelay": true,
            "tcpKeepAliveIdle": 25
        })
    };
    if let Some(iface) = bind_interface.filter(|s| !s.is_empty()) {
        sockopt["interface"] = json!(iface);
    }
    if sockopt.as_object().map(|o| !o.is_empty()).unwrap_or(false) {
        stream["sockopt"] = sockopt;
    }
    Some(stream)
}

pub fn build_singbox_outbound_json(p: &ProfileItem) -> Option<Value> {
    let sni = p
        .sni
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or(&p.server);
    let fp = p
        .fingerprint
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("chrome");
    let alpn: Vec<String> = p
        .alpn
        .as_deref()
        .unwrap_or("")
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(String::from)
        .collect();

    match p.config_type {
        ConfigType::Tuic => {
            let (uuid, pwd) = match p.password.split_once(':') {
                Some((u, pw)) => (u.to_string(), pw.to_string()),
                None => (p.password.clone(), String::new()),
            };
            let cc = p
                .mode
                .as_deref()
                .filter(|m| matches!(*m, "cubic" | "new_reno" | "bbr"))
                .unwrap_or("bbr");
            let udp_mode = p
                .header_type
                .as_deref()
                .filter(|m| matches!(*m, "native" | "quic"))
                .unwrap_or("native");
            let alpn_eff = if alpn.is_empty() {
                vec!["h3".to_string()]
            } else {
                alpn
            };
            let mut out = json!({
                "type": "tuic",
                "tag": "proxy",
                "server": p.server,
                "server_port": p.server_port,
                "uuid": uuid,
                "congestion_control": cc,
                "udp_relay_mode": udp_mode,
                "tls": {
                    "enabled": true,
                    "server_name": sni,
                    "alpn": alpn_eff,
                    "insecure": p.insecure,
                }
            });
            if !pwd.is_empty() {
                out["password"] = json!(pwd);
            }
            Some(out)
        }
        ConfigType::AnyTls => {
            let mut tls = json!({
                "enabled": true,
                "server_name": sni,
                "utls": { "enabled": true, "fingerprint": fp },
                "insecure": p.insecure,
            });
            if !alpn.is_empty() {
                tls["alpn"] = json!(alpn);
            }
            Some(json!({
                "type": "anytls",
                "tag": "proxy",
                "server": p.server,
                "server_port": p.server_port,
                "password": p.password,
                "tls": tls,
            }))
        }
        ConfigType::ShadowTls => {
            let ver: u32 = p
                .mode
                .as_deref()
                .and_then(|v| v.parse().ok())
                .filter(|v| *v == 2 || *v == 3)
                .unwrap_or(3);
            Some(json!({
                "type": "shadowtls",
                "tag": "proxy",
                "server": p.server,
                "server_port": p.server_port,
                "version": ver,
                "password": p.password,
                "tls": {
                    "enabled": true,
                    "server_name": sni,
                    "utls": { "enabled": true, "fingerprint": fp },
                }
            }))
        }
        ConfigType::Hysteria => {
            let up: u32 = p
                .bandwidth_up
                .as_deref()
                .and_then(|s| s.parse().ok())
                .unwrap_or(20)
                .clamp(1, 1000);
            let down: u32 = p
                .bandwidth_down
                .as_deref()
                .and_then(|s| s.parse().ok())
                .unwrap_or(100)
                .clamp(1, 1000);
            let alpn_eff = if alpn.is_empty() {
                vec!["h3".to_string()]
            } else {
                alpn
            };
            let mut out = json!({
                "type": "hysteria",
                "tag": "proxy",
                "server": p.server,
                "server_port": p.server_port,
                "up_mbps": up,
                "down_mbps": down,
                "auth_str": p.password,
                "tls": {
                    "enabled": true,
                    "server_name": sni,
                    "alpn": alpn_eff,
                    "insecure": p.insecure,
                }
            });
            if let Some(obfs) = p.obfs.as_deref().filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("none")) {
                out["obfs"] = json!(obfs);
            }
            Some(out)
        }
        _ => None,
    }
}

pub fn build_probe_config_json(
    p: &ProfileItem,
    bind_interface: Option<&str>,
) -> Option<Zeroizing<String>> {
    if p.config_type.uses_singbox() {
        let proxy_out = build_singbox_outbound_json(p)?;
        let cfg = json!({
            "_hotaru_engine": "sing-box",
            "log": { "level": "error" },
            "dns": {
                "servers": [
                    { "tag": "dns-local", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query" }
                ],
                "final": "dns-local"
            },
            "outbounds": [proxy_out, { "type": "direct", "tag": "direct" }],
            "route": {
                "default_domain_resolver": "dns-local",
                "final": "proxy"
            }
        });
        return serde_json::to_string(&cfg).ok().map(Zeroizing::new);
    }
    let proxy_outs = build_outbounds_json(p, bind_interface)?;
    let cfg = if p.is_byedpi_sos() {
        // SOS ByeDPI is a local DPI-split SOCKS5 proxy; plaintext UDP/TCP:53 or ISP localhost DNS
        // gets poisoned (e.g. 10.10.34.34 in Iran). Force encrypted DoH through `proxy` (ciadpi).
        json!({
            "log": { "loglevel": "none" },
            "outbounds": proxy_outs,
            "routing": {
                "rules": [
                    { "type": "field", "inboundTag": ["dns-module"], "outboundTag": "proxy" }
                ]
            },
            "dns": {
                "tag": "dns-module",
                "servers": ["https://8.8.8.8/dns-query", "https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query"],
                "queryStrategy": "UseIPv4"
            }
        })
    } else {
        json!({
            "log": { "loglevel": "none" },
            "outbounds": proxy_outs,
            "dns": {
                "servers": ["localhost", "1.1.1.1", "8.8.8.8"],
                "queryStrategy": "UseIPv4"
            }
        })
    };
    serde_json::to_string(&cfg).ok().map(Zeroizing::new)
}

/// Hysteria2 URIs conventionally carry plain numeric Mbps values (`up=100&down=1000`),
/// while Xray's `bandwidth` parser treats a unit-less number as bytes/second and rejects
/// values below 65536. Normalize numeric-only values to Mbps and leave explicit units intact.
fn normalize_hysteria_bandwidth(raw: &str) -> String {
    let s = raw.trim();
    if !s.is_empty() && s.chars().all(|c| c.is_ascii_digit() || c == '.') {
        format!("{s} mbps")
    } else {
        s.to_string()
    }
}

fn push_unique(out: &mut Vec<String>, val: String) {
    if !val.is_empty() && !out.contains(&val) {
        out.push(val);
    }
}

fn is_self_executable(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "hotarunet"
            | "hotarunet.exe"
            | "hotaru_desktop"
            | "hotaru_desktop.exe"
            | "hotaru_service"
            | "hotaru_service.exe"
    )
}

pub fn sanitize_direct_app_list(apps: &[String]) -> Vec<String> {
    let mut out = Vec::new();
    for raw in apps {
        let mut s = raw.trim().trim_matches('"').trim().to_string();
        if s.is_empty() {
            continue;
        }
        if s.contains('/') || s.contains('\\') {
            if let Ok(canon) = std::fs::canonicalize(&s) {
                let c_str = canon.to_string_lossy();
                s = c_str.strip_prefix(r"\\?\").unwrap_or(&c_str).to_string();
            }
            s = s.replace('\\', "/");
            let fname = s.rsplit('/').next().unwrap_or(&s);
            if is_self_executable(fname) {
                continue;
            }
            push_unique(&mut out, s);
        } else {
            if is_self_executable(&s) {
                continue;
            }
            #[cfg(windows)]
            if !s.to_ascii_lowercase().ends_with(".exe") {
                s.push_str(".exe");
            }
            push_unique(&mut out, s);
        }
    }
    out
}

/// Expands user-selected split-tunnel apps into Xray `routing.rules[].process` match tokens.
/// Emits normalized slash paths (when given) plus platform-appropriate process names
/// so Xray's `ProcessNameMatcher` matches reliably across Windows and Linux.
pub fn expand_direct_process_tokens(enabled: bool, apps: &[String]) -> Vec<String> {
    if !enabled || apps.is_empty() {
        return Vec::new();
    }
    let mut tokens = Vec::new();
    for clean in sanitize_direct_app_list(apps) {
        let fname = if clean.contains('/') {
            let f = clean.rsplit('/').next().unwrap_or("").to_string();
            push_unique(&mut tokens, clean);
            f
        } else {
            clean
        };
        if fname.is_empty() || is_self_executable(&fname) {
            continue;
        }
        #[cfg(windows)]
        {
            // Use an ASCII-only suffix check so slicing never lands inside a multi-byte
            // UTF-8 character (release builds use panic=abort).
            let has_exe_suffix = fname.len() >= 4
                && fname
                    .get(fname.len() - 4..)
                    .map(|s| s.eq_ignore_ascii_case(".exe"))
                    .unwrap_or(false);
            let stem = if has_exe_suffix {
                &fname[..fname.len() - 4]
            } else {
                fname.as_str()
            };
            if stem.is_empty() {
                continue;
            }
            push_unique(&mut tokens, format!("{stem}.exe"));
            let lower = stem.to_ascii_lowercase();
            push_unique(&mut tokens, format!("{lower}.exe"));
            let mut chars = lower.chars();
            if let Some(first) = chars.next() {
                let cap = format!("{}{}.exe", first.to_ascii_uppercase(), chars.as_str());
                push_unique(&mut tokens, cap);
            }
        }
        #[cfg(not(windows))]
        {
            let lower = fname.to_ascii_lowercase();
            push_unique(&mut tokens, fname);
            push_unique(&mut tokens, lower);
        }
    }
    tokens
}

pub fn build_runtime_config_json(
    p: &ProfileItem,
    mode: TunnelMode,
    socks_port: u16,
    http_port: u16,
    mtu: u16,
    bind_interface: Option<&str>,
) -> Option<Zeroizing<String>> {
    let (split_mode, split_procs) = with_state(|s| {
        let m = s.effective_split_tunnel_mode();
        let enabled = m != SplitTunnelMode::Off;
        (m, expand_direct_process_tokens(enabled, &s.direct_apps))
    });
    build_runtime_config_json_with_split(
        p,
        mode,
        socks_port,
        http_port,
        mtu,
        bind_interface,
        split_mode,
        &split_procs,
    )
}

pub fn build_runtime_config_json_with_options(
    p: &ProfileItem,
    mode: TunnelMode,
    socks_port: u16,
    http_port: u16,
    mtu: u16,
    bind_interface: Option<&str>,
    direct_processes: &[String],
) -> Option<Zeroizing<String>> {
    let split_mode = if direct_processes.is_empty() {
        SplitTunnelMode::Off
    } else {
        SplitTunnelMode::AllExceptSelected
    };
    build_runtime_config_json_with_split(
        p,
        mode,
        socks_port,
        http_port,
        mtu,
        bind_interface,
        split_mode,
        direct_processes,
    )
}

pub fn build_runtime_config_json_with_split(
    p: &ProfileItem,
    mode: TunnelMode,
    socks_port: u16,
    http_port: u16,
    mtu: u16,
    bind_interface: Option<&str>,
    split_mode: SplitTunnelMode,
    split_processes: &[String],
) -> Option<Zeroizing<String>> {
    if p.config_type.uses_singbox() {
        let proxy_out = build_singbox_outbound_json(p)?;
        let mut inbounds = vec![
            json!({
                "type": "socks",
                "tag": "socks-in",
                "listen": "127.0.0.1",
                "listen_port": socks_port
            }),
            json!({
                "type": "http",
                "tag": "http-in",
                "listen": "127.0.0.1",
                "listen_port": http_port
            }),
        ];
        if mode == TunnelMode::Tun {
            inbounds.push(json!({
                "type": "tun",
                "tag": "tun-in",
                "interface_name": "HotaruNet",
                "address": ["172.19.0.1/30"],
                "mtu": mtu.clamp(1280, 1500),
                "auto_route": true,
                "strict_route": true,
                "stack": "system"
            }));
        }
        let mut route_rules = vec![json!({ "ip_is_private": true, "outbound": "direct" })];
        if !split_processes.is_empty() {
            match split_mode {
                SplitTunnelMode::AllExceptSelected => {
                    route_rules.push(json!({ "process_name": split_processes, "outbound": "direct" }));
                }
                SplitTunnelMode::OnlySelected => {
                    route_rules.push(json!({ "process_name": split_processes, "outbound": "proxy" }));
                }
                SplitTunnelMode::Off => {}
            }
        }
        let final_out = if split_mode == SplitTunnelMode::OnlySelected && !split_processes.is_empty() {
            "direct"
        } else {
            "proxy"
        };
        let cfg = json!({
            "_hotaru_engine": "sing-box",
            "log": { "level": "error" },
            "dns": {
                "servers": [
                    { "tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy" },
                    { "tag": "dns-local", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query" }
                ],
                "final": "dns-remote"
            },
            "inbounds": inbounds,
            "outbounds": [
                proxy_out,
                { "type": "direct", "tag": "direct" }
            ],
            "route": {
                "auto_detect_interface": true,
                "default_domain_resolver": "dns-local",
                "rules": route_rules,
                "final": final_out
            }
        });
        return serde_json::to_string(&cfg).ok().map(Zeroizing::new);
    }

    // In TUN mode, Xray's `autoOutboundsInterface: "auto"` dynamically binds
    // sockets to the active default NIC; static pinning is unnecessary and hurts Wi-Fi<->LAN switching.
    let runtime_bind = if mode == TunnelMode::Tun {
        None
    } else {
        bind_interface
    };
    let mut runtime_outbounds = build_outbounds_json(p, runtime_bind)?;
    let mut direct_sockopt = json!({
        "domainStrategy": "UseIP",
        "happyEyeballs": { "tryDelayMs": 250, "interleave": 2 }
    });
    if let Some(iface) = runtime_bind.filter(|s| !s.is_empty()) {
        direct_sockopt["interface"] = json!(iface);
    }

    let is_gaming = crate::storage::with_state(|s| s.gaming_mode);
    let eff_mtu = if is_gaming { 1340 } else { mtu };
    let sniff_cfg = if mode == TunnelMode::Tun {
        json!({ "enabled": true, "routeOnly": true, "destOverride": ["http", "tls", "quic", "fakedns"] })
    } else if is_gaming {
        json!({ "enabled": true, "routeOnly": true, "destOverride": ["http", "tls", "quic"] })
    } else {
        json!({ "enabled": true, "destOverride": ["http", "tls", "quic"] })
    };

    let mut inbounds = vec![
        json!({
            "tag": "socks",
            "listen": "127.0.0.1",
            "port": socks_port,
            "protocol": "socks",
            "settings": { "auth": "noauth", "udp": true, "userLevel": 8 },
            "sniffing": sniff_cfg.clone()
        }),
        json!({
            "tag": "http",
            "listen": "127.0.0.1",
            "port": http_port,
            "protocol": "http",
            "settings": { "userLevel": 8 },
            "sniffing": sniff_cfg.clone()
        }),
    ];

    if mode == TunnelMode::Tun {
        inbounds.push(json!({
            "tag": "tun",
            "protocol": "tun",
            "settings": {
                "name": "HotaruTun",
                "desc": "HotaruNet Wintun Adapter",
                "mtu": eff_mtu,
                "gateway": ["172.19.0.1/30"],
                "dns": ["1.1.1.1", "8.8.8.8"],
                "userLevel": 8,
                "autoSystemRoutingTable": ["0.0.0.0/0"],
                "autoOutboundsInterface": "auto",
                "autoSystemWfpBlockLeak": ["allexceptlan", "dns", "windnsclient"],
                "autoSystemDnsToGateway": false
            },
            "sniffing": sniff_cfg
        }));
    }

    // 5-Rule Shield + optional user-selected Per-App Direct Bypass (`process` -> `direct`)
    // Block ALL inbound udp:443 (QUIC/HTTP3) so browsers/YouTube fall back cleanly to TCP HTTP/2
    // instead of stalling mid-page on TCP-based V2Ray servers (outbound Hysteria2 QUIC is unaffected).
    let split_enabled = !split_processes.is_empty()
        && matches!(
            split_mode,
            SplitTunnelMode::OnlySelected | SplitTunnelMode::AllExceptSelected
        );
    let mut rule_list = Vec::new();
    if mode == TunnelMode::Tun && (p.is_aether_masque() || p.is_byedpi_sos()) {
        // Bypass the active local transport helper process (Aether MASQUE / ByeDPI) BEFORE the
        // `block udp:443` and TUN DNS rules so its own Cloudflare MASQUE QUIC/H2 packets
        // exit directly via the physical NIC instead of looping back into HotaruTun.
        let helper_procs: &[&str] = if cfg!(windows) {
            if p.is_aether_masque() {
                &["aether.exe"]
            } else {
                &["ciadpi.exe"]
            }
        } else if p.is_aether_masque() {
            &["aether"]
        } else {
            &["ciadpi"]
        };
        rule_list.push(json!({
            "type": "field",
            "outboundTag": "direct",
            "process": helper_procs
        }));
    }
    rule_list.extend([
        json!({ "type": "field", "outboundTag": "block", "port": "853" }),
        json!({
            "type": "field",
            "outboundTag": "block",
            "network": "udp",
            "port": "443"
        }),
        json!({ "type": "field", "outboundTag": "block", "ip": ["2000::/3"] }),
        json!({ "type": "field", "inboundTag": ["dns-module"], "outboundTag": "proxy" }),
    ]);

    if mode == TunnelMode::Tun {
        if split_enabled && split_mode == SplitTunnelMode::AllExceptSelected {
            // Excluded apps must resolve DNS on their direct path too; match their port-53
            // queries before the generic TUN DNS hijack rule below.
            rule_list.push(json!({
                "type": "field",
                "outboundTag": "direct",
                "network": "tcp,udp",
                "port": "53",
                "process": split_processes
            }));
            rule_list.push(json!({
                "type": "field",
                "inboundTag": ["tun"],
                "port": "53",
                "network": "tcp,udp",
                "outboundTag": "dns-out"
            }));
        } else if split_enabled && split_mode == SplitTunnelMode::OnlySelected {
            // Only selected apps use the tunnel DNS module; every other app falls through
            // to the direct default rule in the OnlySelected split branch.
            rule_list.push(json!({
                "type": "field",
                "inboundTag": ["tun"],
                "port": "53",
                "network": "tcp,udp",
                "process": split_processes,
                "outboundTag": "dns-out"
            }));
        } else {
            rule_list.push(json!({
                "type": "field",
                "inboundTag": ["tun"],
                "port": "53",
                "network": "tcp,udp",
                "outboundTag": "dns-out"
            }));
        }
    }
    rule_list.push(json!({ "type": "field", "outboundTag": "direct", "ip": ["geoip:private"] }));
    rule_list
        .push(json!({ "type": "field", "outboundTag": "direct", "domain": ["geosite:private"] }));
    match split_mode {
        SplitTunnelMode::OnlySelected if !split_processes.is_empty() => {
            rule_list.push(json!({
                "type": "field",
                "outboundTag": "proxy",
                "process": split_processes
            }));
            rule_list.push(json!({ "type": "field", "outboundTag": "direct", "network": "tcp,udp" }));
        }
        SplitTunnelMode::AllExceptSelected if !split_processes.is_empty() => {
            rule_list.push(json!({
                "type": "field",
                "outboundTag": "direct",
                "process": split_processes
            }));
            rule_list.push(json!({ "type": "field", "outboundTag": "proxy", "network": "tcp,udp" }));
        }
        _ => {
            rule_list.push(json!({ "type": "field", "outboundTag": "proxy", "network": "tcp,udp" }));
        }
    }

    let mut dns_servers = if p.is_byedpi_sos() {
        // SOS ByeDPI opens direct TCP sockets with TLS ClientHello split; never fall back to
        // plaintext TCP:53 which is DNS-poisoned on Iranian ISPs.
        vec![
            json!({ "address": "https://1.1.1.1/dns-query" }),
            json!({ "address": "https://1.0.0.1/dns-query" }),
            json!({ "address": "https://8.8.8.8/dns-query" }),
        ]
    } else {
        vec![
            json!({ "address": "https://1.1.1.1/dns-query" }),
            json!({ "address": "tcp://1.1.1.1" }),
            json!({ "address": "tcp://8.8.8.8" }),
        ]
    };
    if mode == TunnelMode::Tun {
        dns_servers.insert(0, json!("fakedns"));
    }

    runtime_outbounds.push(json!({
        "tag": "direct",
        "protocol": "freedom",
        "streamSettings": { "sockopt": direct_sockopt }
    }));
    runtime_outbounds.push(json!({
        "tag": "block",
        "protocol": "blackhole",
        "settings": { "response": { "type": "http" } }
    }));
    runtime_outbounds.push(json!({
        "tag": "dns-out",
        "protocol": "dns"
    }));

    let mut cfg = json!({
        "stats": {},
        "log": { "loglevel": "warning" },
        "policy": {
            "levels": {
                "8": { "handshake": 6, "connIdle": 300, "uplinkOnly": 2, "downlinkOnly": 5 }
            },
            "system": {
                "statsOutboundUplink": true,
                "statsOutboundDownlink": true
            }
        },
        "inbounds": inbounds,
        "outbounds": runtime_outbounds,
        "routing": {
            "domainStrategy": "IPIfNonMatch",
            "rules": rule_list
        },
        "dns": {
            "tag": "dns-module",
            "queryStrategy": "UseIPv4",
            "servers": dns_servers
        }
    });
    if mode == TunnelMode::Tun {
        cfg["fakedns"] = json!([{ "ipPool": "198.18.0.0/15", "poolSize": 65535 }]);
    }

    serde_json::to_string(&cfg).ok().map(Zeroizing::new)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_vless_reality_and_builds_in_memory_json() {
        let uri = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.google.com&fp=chrome&pbk=abcd1234&sid=01&type=tcp#Hotaru%20%23001%20|%20950%20KB/s";
        assert!(is_clean_harvest_uri(uri));
        let item = parse_uri(uri).expect("parse vless");
        assert_eq!(item.transport_tier(), TransportTier::RealityVision);
        let cfg =
            build_runtime_config_json(&item, TunnelMode::SystemProxy, 10808, 10809, 1380, None)
                .expect("build runtime json");
        assert!(cfg.contains("realitySettings"));
        assert!(!cfg.contains("tlshello")); // REALITY must stay unfragmented!
    }

    #[test]
    fn rejects_self_host_and_allows_insecure_tls() {
        let bad = "vless://11111111-1111-1111-1111-111111111111@198.51.100.237:443?security=reality&sni=a.com&type=tcp#Self";
        assert!(!is_clean_harvest_uri(bad));
        let insec_tls = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls&allowInsecure=1&sni=a.com&type=tcp#InsecTls";
        assert!(is_clean_harvest_uri(insec_tls));
        let parsed = parse_uri(insec_tls).expect("parse insecure tls");
        assert!(parsed.insecure);
        let out = build_outbound_json(&parsed, None).expect("build insecure tls");
        // Xray 26 rejects any serialized `allowInsecure` key; it must be omitted so valid certs work.
        assert!(out["streamSettings"]["tlsSettings"].get("allowInsecure").is_none());
        let insec_reality = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=reality&allowInsecure=1&sni=a.com&type=tcp#InsecReality";
        assert!(is_clean_harvest_uri(insec_reality));
    }

    #[test]
    fn parses_trojan_ss_kcp_and_wintun_lan_safe_schema() {
        let trojan = "trojan://user:pw@203.0.113.21:443?sni=ex.com&flow=xtls-rprx-vision#Tj";
        let tj_item = parse_uri(trojan).expect("parse trojan");
        assert_eq!(tj_item.password, "user:pw");
        let tj_out = build_outbound_json(&tj_item, None).expect("build trojan");
        assert!(tj_out["settings"].get("flow").is_none());

        let ss = "ss://YWVzLTI1Ni1nY206cGFzcw==@203.0.113.22:443?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dcdn.ex.com%3Bpath%3D%2Fws#SS";
        let ss_item = parse_uri(ss).expect("parse ss");
        assert_eq!(ss_item.header_type.as_deref(), Some("http"));
        assert_eq!(ss_item.host.as_deref(), Some("cdn.ex.com"));

        let vless = parse_uri("vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls&sni=ex.com&ech=dGVzdA==&type=kcp&mtu=1350&tti=20#Kcp").expect("vless");
        let kcp_out = build_outbound_json(&vless, None).expect("kcp");
        assert_eq!(kcp_out["streamSettings"]["network"], "kcp");
        assert_eq!(kcp_out["streamSettings"]["kcpSettings"]["mtu"], 1350);
        assert_eq!(
            kcp_out["streamSettings"]["tlsSettings"]["echConfigList"],
            "dGVzdA=="
        );

        let h2_bad = parse_uri(
            "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls&type=h2#H2",
        );
        assert!(h2_bad
            .as_ref()
            .map(|p| p.is_fragile_or_bogus())
            .unwrap_or(true));
        if let Some(p) = h2_bad {
            assert!(build_outbound_json(&p, None).is_none());
        }

        let tun_cfg = build_runtime_config_json(
            &vless,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            Some("Ethernet"),
        )
        .expect("tun");
        assert!(tun_cfg.contains("allexceptlan"));

        let no_proxy_cfg =
            build_runtime_config_json(&vless, TunnelMode::NoProxy, 10808, 10809, 1380, None)
                .expect("no_proxy");
        assert!(no_proxy_cfg.contains("\"port\":10808"));
        assert!(no_proxy_cfg.contains("\"port\":10809"));
        assert!(!no_proxy_cfg.contains("\"protocol\":\"tun\""));

        let full_tunnel = build_runtime_config_json_with_options(
            &vless,
            TunnelMode::SystemProxy,
            10808,
            10809,
            1380,
            None,
            &[],
        )
        .expect("full_tunnel");
        assert!(!full_tunnel.contains("geosite:category-ir"));
        assert!(!full_tunnel.contains("geoip:ir"));
        assert!(!full_tunnel.contains("\"process\""));
        assert!(full_tunnel.contains("geoip:private"));

        let procs = expand_direct_process_tokens(
            true,
            &[
                "Rubika.exe".to_string(),
                r"C:\Program Files\AnyDesk\AnyDesk.exe".to_string(),
                "HotaruNet.exe".to_string(),
            ],
        );
        assert!(procs.contains(&"Rubika.exe".to_string()));
        assert!(procs.contains(&"rubika.exe".to_string()));
        assert!(procs.contains(&"C:/Program Files/AnyDesk/AnyDesk.exe".to_string()));
        assert!(!procs
            .iter()
            .any(|p| p.to_ascii_lowercase().contains("hotarunet")));

        let with_direct = build_runtime_config_json_with_options(
            &vless,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            None,
            &procs,
        )
        .expect("with_direct");
        assert!(with_direct.contains("\"process\""));
        assert!(with_direct.contains("Rubika.exe"));
    }

    #[test]
    fn parses_hysteria2_uri_and_builds_outbound() {
        let hy = "hysteria2://user:pass123@198.51.100.20:8443?sni=example.com&obfs=salamander&obfs-password=ssec&mport=20000-20050#Hy2";
        let item = parse_uri(hy).expect("parse hysteria2");
        assert_eq!(item.config_type, ConfigType::Hysteria2);
        assert_eq!(item.password, "user:pass123");
        assert_eq!(item.obfs.as_deref(), Some("salamander"));
        assert_eq!(item.obfs_password.as_deref(), Some("ssec"));
        assert_eq!(item.port_hopping.as_deref(), Some("20000-20050"));
        let out = build_outbound_json(&item, None).expect("build hysteria2");
        assert_eq!(out["settings"]["version"], 2);
        assert_eq!(out["streamSettings"]["network"], "hysteria");
    }

    #[test]
    fn normalizes_numeric_hysteria2_bandwidth_to_mbps() {
        let hy = "hy2://pass@198.51.100.20:443?sni=example.com&up=100&down=1000#Hy2Mbps";
        let item = parse_uri(hy).expect("parse hy2 numeric bandwidth");
        let out = build_outbound_json(&item, None).expect("build hy2 numeric bandwidth");
        let qp = &out["streamSettings"]["finalmask"]["quicParams"];
        assert_eq!(qp["brutalUp"], "100 mbps");
        assert_eq!(qp["brutalDown"], "1000 mbps");
        assert_eq!(normalize_hysteria_bandwidth("50 mbps"), "50 mbps");
    }

    #[test]
    fn rejects_masque_wireguard_conf_and_outline() {
        // Universal Multi-Protocol accepts WG/AWG/MASQUE/TUIC/AnyTLS/ShadowTLS/Hysteria1,
        // while still rejecting raw `.conf` blocks and Outline/ssconf links.
        let wg = "wireguard://+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=@162.159.195.8:8854?publickey=bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=&address=172.16.0.2/32&mtu=1280#WG-Slash";
        assert!(is_clean_harvest_uri(wg));
        let wg_item = parse_uri(wg).expect("parse wireguard");
        assert_eq!(wg_item.config_type, ConfigType::Wireguard);
        assert!(build_outbound_json(&wg_item, None).is_some());

        let conf = "[Interface]\nPrivateKey = aB1+cD2/eF3=\nAddress = 10.66.66.2/32\nMTU = 1320\n[Peer]\nPublicKey = xY9+zW8/qR7=\nEndpoint = 198.51.100.44:51820\n";
        assert!(parse_uri(conf).is_none());

        let mq = "masque://MIGHAgEA/test+priv=@162.159.198.2:1701?sni=consumer-masque.cloudflareclient.com&pbk=MFkwEwYHKoZIzj0CAQ+test/key=&address=172.16.0.2/32&alpn=h3#CF-MASQUE";
        assert!(is_clean_harvest_uri(mq));
        let mq_item = parse_uri(mq).expect("parse masque");
        assert_eq!(mq_item.config_type, ConfigType::Masque);
        assert!(build_outbound_json(&mq_item, None).is_some());

        let outline = "ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpzZWNyZXQ@198.51.100.88:9443/?outline=1&prefix=%16%03%01#OutlineDE";
        assert!(parse_uri(outline).is_none());
        assert!(!is_clean_harvest_uri("ssconf://example.com/key.json#Outline"));

        // sing-box multi-protocol URIs parse and emit `_hotaru_engine: sing-box` configs
        // with native sing-box 1.12 DNS + `default_domain_resolver` so domain servers resolve.
        let tuic = parse_uri("tuic://11111111-1111-1111-1111-111111111111:pw@tuic.example.com:443?sni=cdn.cloudflare.com#TUIC").expect("tuic");
        assert!(tuic.config_type.uses_singbox());
        let tuic_cfg = build_probe_config_json(&tuic, None).expect("tuic probe json");
        assert!(tuic_cfg.contains("\"_hotaru_engine\":\"sing-box\""));
        assert!(tuic_cfg.contains("\"type\":\"tuic\""));
        assert!(tuic_cfg.contains("\"default_domain_resolver\":\"dns-local\""));
        assert!(tuic_cfg.contains("\"type\":\"https\""));
        assert!(tuic_cfg.contains("\"/dns-query\""));
        let tuic_rt = build_runtime_config_json_with_split(
            &tuic,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            None,
            SplitTunnelMode::Off,
            &[],
        )
        .expect("tuic runtime json");
        assert!(tuic_rt.contains("\"default_domain_resolver\":\"dns-local\""));
        assert!(tuic_rt.contains("\"type\":\"https\""));
        assert!(tuic_rt.contains("\"/dns-query\""));

        let anytls = parse_uri("anytls://secret@198.51.102.10:443?sni=www.microsoft.com#AnyTLS").expect("anytls");
        assert!(anytls.config_type.uses_singbox());
        let anytls_cfg = build_probe_config_json(&anytls, None).expect("anytls probe json");
        assert!(anytls_cfg.contains("\"type\":\"anytls\""));
        assert!(anytls_cfg.contains("\"default_domain_resolver\":\"dns-local\""));

        let stls = parse_uri("shadowtls://secret@198.51.103.10:443?version=3&sni=www.apple.com#STLS").expect("shadowtls");
        assert!(stls.config_type.uses_singbox());
        let stls_cfg = build_probe_config_json(&stls, None).expect("shadowtls probe json");
        assert!(stls_cfg.contains("\"type\":\"shadowtls\""));
        assert!(stls_cfg.contains("\"default_domain_resolver\":\"dns-local\""));

        let hy1 = parse_uri("hysteria://198.51.104.10:443?auth=secret&peer=bing.com#HY1").expect("hysteria1");
        assert!(hy1.config_type.uses_singbox());
        let hy1_cfg = build_probe_config_json(&hy1, None).expect("hy1 probe json");
        assert!(hy1_cfg.contains("\"type\":\"hysteria\""));
        assert!(hy1_cfg.contains("\"default_domain_resolver\":\"dns-local\""));

        // Classic Shadowsocks remains accepted and buildable.
        let ss = "ss://YWVzLTI1Ni1nY206cGFzcw==@203.0.113.22:8388#SS-OK";
        let ss_item = parse_uri(ss).expect("classic ss");
        assert_eq!(ss_item.config_type, ConfigType::Shadowsocks);
        assert!(build_outbound_json(&ss_item, None).is_some());
    }

    #[test]
    fn preserves_hysteria2_userinfo_single_param_vmess_and_xhttp_extra() {
        let hy_empty_user = "hy2://:secretpass@198.51.100.20:443?sni=example.com#HyNoUser";
        let hy_item = parse_uri(hy_empty_user).expect("parse hy2 empty user");
        assert_eq!(hy_item.password, ":secretpass");

        let hy_none = "hy2://198.51.100.20:443?sni=example.com";
        let hy_none_item = parse_uri(hy_none).expect("parse hy2 no creds");
        assert_eq!(hy_none_item.password, "");

        let vm_single_q = "vmess://11111111-1111-1111-1111-111111111111@203.0.113.15:443?type=ws#Vm1Q";
        let vm_item = parse_uri(vm_single_q).expect("parse 1-param vmess");
        assert_eq!(vm_item.network, "ws");

        let kcp_tls = parse_uri("vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls&sni=ex.com&type=kcp&seed=s1#KcpTls").expect("kcp");
        let kcp_out = build_outbound_json(&kcp_tls, None).expect("kcp out");
        assert!(kcp_out["streamSettings"]["finalmask"]["udp"].is_array());
        assert!(kcp_out["streamSettings"]["finalmask"].get("tcp").is_none());

        let xhttp_uri = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?type=xhttp&security=tls&sni=cdn.example.com&extra={\"xmux\":{\"maxConcurrency\":4}}";
        let extracted = extract_uris_from_text(xhttp_uri);
        assert_eq!(extracted.len(), 1);
        assert!(extracted[0].ends_with("}}"));
        let xhttp_item = parse_uri(&extracted[0]).expect("parse xhttp with extra");
        let xhttp_out = build_outbound_json(&xhttp_item, None).expect("build xhttp");
        assert_eq!(
            xhttp_out["streamSettings"]["xhttpSettings"]["extra"]["xmux"]["maxConcurrency"],
            4
        );
    }

    #[test]
    fn split_tunnel_modes_generate_correct_xray_rules() {
        let item = parse_uri("vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?type=tcp&security=tls&sni=cdn.example.com#TestSplit").expect("parse");
        let procs = vec!["curl.exe".to_string()];

        // 1. Off -> default catch-all is proxy, no process rule
        let off_raw = build_runtime_config_json_with_split(
            &item,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            None,
            SplitTunnelMode::Off,
            &procs,
        )
        .expect("off");
        let off_json: Value = serde_json::from_str(&off_raw).expect("json");
        let off_rules = off_json["routing"]["rules"].as_array().unwrap();
        assert!(!off_rules.iter().any(|r| r.get("process").is_some()));
        assert_eq!(off_rules.last().unwrap()["outboundTag"], "proxy");

        // 2. AllExceptSelected -> selected processes go direct, catch-all goes proxy
        let except_raw = build_runtime_config_json_with_split(
            &item,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            None,
            SplitTunnelMode::AllExceptSelected,
            &procs,
        )
        .expect("all except");
        let except_json: Value = serde_json::from_str(&except_raw).expect("json");
        let except_rules = except_json["routing"]["rules"].as_array().unwrap();
        let proc_rule = except_rules
            .iter()
            .find(|r| r.get("process").is_some() && r.get("port").is_none())
            .unwrap();
        assert_eq!(proc_rule["outboundTag"], "direct");
        // Excluded apps' port-53 queries also bypass the tunnel DNS hijack.
        let proc_dns_rule = except_rules
            .iter()
            .find(|r| r.get("process").is_some() && r["port"] == "53")
            .unwrap();
        assert_eq!(proc_dns_rule["outboundTag"], "direct");
        assert_eq!(except_rules.last().unwrap()["outboundTag"], "proxy");

        // 3. OnlySelected -> selected processes go proxy, catch-all goes direct
        let only_raw = build_runtime_config_json_with_split(
            &item,
            TunnelMode::Tun,
            10808,
            10809,
            1380,
            None,
            SplitTunnelMode::OnlySelected,
            &procs,
        )
        .expect("only selected");
        let only_json: Value = serde_json::from_str(&only_raw).expect("json");
        let only_rules = only_json["routing"]["rules"].as_array().unwrap();
        let proc_rule_only = only_rules
            .iter()
            .find(|r| {
                r.get("process").is_some()
                    && r.get("outboundTag").and_then(|v| v.as_str()) == Some("proxy")
            })
            .unwrap();
        assert_eq!(proc_rule_only["outboundTag"], "proxy");
        // Only selected apps' port-53 queries are hijacked into the tunnel DNS module.
        let proc_dns_only = only_rules
            .iter()
            .find(|r| r.get("process").is_some() && r["port"] == "53")
            .unwrap();
        assert_eq!(proc_dns_only["outboundTag"], "dns-out");
        let tun_dns_hijack = only_rules
            .iter()
            .find(|r| r["inboundTag"] == json!(["tun"]) && r["port"] == "53")
            .unwrap();
        assert!(tun_dns_hijack.get("process").is_some());
        assert_eq!(only_rules.last().unwrap()["outboundTag"], "direct");
    }

    #[test]
    fn tun_mode_bypasses_aether_and_byedpi_before_udp443_block() {
        let aether = create_aether_masque_profile(10891);
        let raw = build_runtime_config_json(
            &aether,
            TunnelMode::Tun,
            10808,
            10809,
            1400,
            Some("Ethernet"),
        )
        .expect("aether tun runtime json");
        let parsed: Value = serde_json::from_str(&raw).expect("valid json");
        let out0 = &parsed["outbounds"][0];
        assert_eq!(out0["protocol"], "socks");
        assert_eq!(out0["settings"]["address"], "127.0.0.1");
        assert_eq!(out0["settings"]["port"], 10891);
        assert!(out0["settings"].get("servers").is_none());
        assert!(out0.get("streamSettings").is_none());

        let rules = parsed["routing"]["rules"].as_array().unwrap();
        let helper_idx = rules
            .iter()
            .position(|r| {
                r["outboundTag"] == "direct"
                    && r["process"]
                        .as_array()
                        .map(|a| {
                            a.iter()
                                .any(|v| v.as_str().map(|s| s.starts_with("aether")).unwrap_or(false))
                        })
                        .unwrap_or(false)
            })
            .expect("missing direct bypass rule for aether helper");
        let udp443_idx = rules
            .iter()
            .position(|r| r["outboundTag"] == "block" && r["network"] == "udp" && r["port"] == "443")
            .expect("missing udp 443 block rule");
        assert!(
            helper_idx < udp443_idx,
            "aether helper bypass must precede udp:443 block rule"
        );
    }
}
