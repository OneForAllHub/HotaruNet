//! Physical Windows network detection & anti-loop interface identification.
//! Detects active non-VPN Ethernet / Wi-Fi adapters via `GetAdaptersAddresses`,
//! computes a privacy-preserving SHA-256 network key for per-ISP learning, and
//! identifies the physical interface name/index so TUN mode never loops back into itself.

use sha2::{Digest, Sha256};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NetworkKind {
    Wifi,
    Ethernet,
    Other,
}

impl NetworkKind {
    pub fn mtu(self) -> u16 {
        match self {
            Self::Wifi | Self::Ethernet => 1400,
            Self::Other => 1360,
        }
    }

    /// Derive optimal tunnel MTU from the physical adapter's real link MTU (e.g., 1500 -> 1400,
    /// PPPoE 1492 -> 1392, constrained 1420 -> 1320), matching Android's adaptive MTU policy.
    pub fn adaptive_mtu(self, link_mtu: u32) -> u16 {
        if (1280..=9000).contains(&link_mtu) {
            let overhead: u32 = match self {
                Self::Wifi | Self::Ethernet => 100,
                Self::Other => 140,
            };
            link_mtu.saturating_sub(overhead).clamp(1280, 1400) as u16
        } else {
            self.mtu()
        }
    }

    pub fn label_en(self) -> &'static str {
        match self {
            Self::Wifi => "Wi-Fi",
            Self::Ethernet => "Ethernet",
            Self::Other => "Auto Network",
        }
    }

    pub fn label_fa(self) -> &'static str {
        match self {
            Self::Wifi => "وای‌فای",
            Self::Ethernet => "شبکه سیمی",
            Self::Other => "شبکه خودکار",
        }
    }
}

#[derive(Debug, Clone)]
pub struct PhysicalNetworkInfo {
    pub kind: NetworkKind,
    pub mtu: u16,
    pub if_index: u32,
    pub local_ipv4: Option<std::net::Ipv4Addr>,
    pub friendly_name: String,
    pub adapter_guid: String,
    pub network_key: String,
    pub summary_en: String,
    pub summary_fa: String,
    pub has_internet: bool,
}

impl Default for PhysicalNetworkInfo {
    fn default() -> Self {
        Self {
            kind: NetworkKind::Other,
            mtu: 1380,
            if_index: 0,
            local_ipv4: None,
            friendly_name: String::new(),
            adapter_guid: String::new(),
            network_key: String::new(),
            summary_en: "Auto Network • MTU 1380".to_string(),
            summary_fa: "شبکه خودکار • MTU 1380".to_string(),
            has_internet: true,
        }
    }
}

pub fn hash_network_identity_with_gw(
    adapter_guid: &str,
    kind: NetworkKind,
    gateway_v4: Option<std::net::Ipv4Addr>,
) -> String {
    if adapter_guid.is_empty() {
        return String::new();
    }
    let mut hasher = Sha256::new();
    let gw = gateway_v4
        .map(|ip| ip.to_string())
        .unwrap_or_else(|| "nogw".to_string());
    hasher.update(format!("win-net:{}:{:?}:{}", adapter_guid, kind, gw).as_bytes());
    hex::encode(hasher.finalize())
}

pub fn hash_network_identity(adapter_guid: &str, kind: NetworkKind) -> String {
    hash_network_identity_with_gw(adapter_guid, kind, None)
}

fn is_virtual_or_vpn_adapter(friendly: &str, desc: &str) -> bool {
    let f = friendly.to_ascii_lowercase();
    let d = desc.to_ascii_lowercase();
    for prefix in ["wg", "tailscale", "ppp", "docker", "br-", "veth", "cni", "flannel"] {
        if f.starts_with(prefix) || d.starts_with(prefix) {
            return true;
        }
    }
    for needle in [
        "wintun",
        "hotaru",
        "wireguard",
        "tap-windows",
        "openvpn",
        "tun",
        "vethernet",
        "vmware",
        "virtualbox",
        "hyper-v",
        "loopback",
        "sing-box",
        "xray",
    ] {
        if f.contains(needle) || d.contains(needle) {
            return true;
        }
    }
    false
}

#[cfg(windows)]
pub fn detect_physical_network() -> PhysicalNetworkInfo {
    use std::ffi::CStr;
    use std::ptr;
    use windows_sys::Win32::Foundation::ERROR_BUFFER_OVERFLOW;
    use windows_sys::Win32::NetworkManagement::IpHelper::{
        GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, GAA_FLAG_SKIP_ANYCAST,
        GAA_FLAG_SKIP_MULTICAST, IP_ADAPTER_ADDRESSES_LH,
    };
    use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
    use windows_sys::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

    const IF_TYPE_ETHERNET_CSMACD: u32 = 6;
    const IF_TYPE_IEEE80211: u32 = 71;

    unsafe {
        let flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_INCLUDE_GATEWAYS;
        let mut buf_len: u32 = 32 * 1024;
        // Back the buffer with u64 words to guarantee 8-byte alignment for IP_ADAPTER_ADDRESSES_LH.
        let mut buf = vec![0u64; (buf_len as usize).div_ceil(8)];
        let mut ret = GetAdaptersAddresses(
            AF_INET as u32,
            flags,
            ptr::null_mut(),
            buf.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>(),
            &mut buf_len,
        );
        if ret == ERROR_BUFFER_OVERFLOW {
            buf.resize((buf_len as usize).div_ceil(8), 0);
            ret = GetAdaptersAddresses(
                AF_INET as u32,
                flags,
                ptr::null_mut(),
                buf.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>(),
                &mut buf_len,
            );
        }
        if ret != 0 {
            return PhysicalNetworkInfo::default();
        }

        let mut best: Option<(i32, PhysicalNetworkInfo)> = None;
        let mut cur = buf.as_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>();
        while !cur.is_null() {
            let adapter = &*cur;
            if adapter.OperStatus == IfOperStatusUp && !adapter.FirstUnicastAddress.is_null() {
                let friendly = pwstr_to_string(adapter.FriendlyName);
                let desc = pwstr_to_string(adapter.Description);
                if !is_virtual_or_vpn_adapter(&friendly, &desc) {
                    let mut gateway_ipv4: Option<std::net::Ipv4Addr> = None;
                    let mut gw = adapter.FirstGatewayAddress;
                    while !gw.is_null() {
                        let sockaddr = (*gw).Address.lpSockaddr;
                        if !sockaddr.is_null() && (*sockaddr).sa_family == AF_INET as u16 {
                            let sin = &*sockaddr.cast::<SOCKADDR_IN>();
                            let ip = std::net::Ipv4Addr::from(sin.sin_addr.S_un.S_addr.to_ne_bytes());
                            if !ip.is_unspecified() {
                                gateway_ipv4 = Some(ip);
                                break;
                            }
                        }
                        gw = (*gw).Next;
                    }
                    let has_gw = !adapter.FirstGatewayAddress.is_null();
                    let mut local_ipv4: Option<std::net::Ipv4Addr> = None;
                    let mut uc = adapter.FirstUnicastAddress;
                    while !uc.is_null() {
                        let sockaddr = (*uc).Address.lpSockaddr;
                        if !sockaddr.is_null() && (*sockaddr).sa_family == AF_INET as u16 {
                            let sin = &*sockaddr.cast::<SOCKADDR_IN>();
                            let ip = std::net::Ipv4Addr::from(sin.sin_addr.S_un.S_addr.to_ne_bytes());
                            if !ip.is_loopback() && !ip.is_link_local() && !ip.is_unspecified() {
                                local_ipv4 = Some(ip);
                                break;
                            }
                        }
                        uc = (*uc).Next;
                    }
                    let kind = match adapter.IfType {
                        IF_TYPE_IEEE80211 => NetworkKind::Wifi,
                        IF_TYPE_ETHERNET_CSMACD => NetworkKind::Ethernet,
                        _ => NetworkKind::Other,
                    };
                    let guid = if !adapter.AdapterName.is_null() {
                        CStr::from_ptr(adapter.AdapterName.cast())
                            .to_string_lossy()
                            .to_string()
                    } else {
                        friendly.clone()
                    };

                    // Rank: gateway + non-link-local IPv4 + Ethernet/Wi-Fi beats unrouted adapters.
                    let priority = (if has_gw && local_ipv4.is_some() { 100 } else { 0 })
                        + match kind {
                            NetworkKind::Ethernet => 30,
                            NetworkKind::Wifi => 25,
                            NetworkKind::Other => 5,
                        };
                    let mtu = kind.adaptive_mtu(adapter.Mtu);
                    let info = PhysicalNetworkInfo {
                        kind,
                        mtu,
                        if_index: adapter.Anonymous1.Anonymous.IfIndex,
                        local_ipv4,
                        friendly_name: friendly,
                        adapter_guid: guid.clone(),
                        network_key: hash_network_identity_with_gw(&guid, kind, gateway_ipv4),
                        summary_en: format!("{} • MTU {}", kind.label_en(), mtu),
                        summary_fa: format!("{} • MTU {}", kind.label_fa(), mtu),
                        has_internet: has_gw && local_ipv4.is_some(),
                    };
                    if best.as_ref().map(|(p, _)| priority > *p).unwrap_or(true) {
                        best = Some((priority, info));
                    }
                }
            }
            cur = adapter.Next;
        }

        best.map(|(_, i)| i).unwrap_or_else(|| PhysicalNetworkInfo {
            has_internet: false,
            ..Default::default()
        })
    }
}

#[cfg(windows)]
unsafe fn pwstr_to_string(ptr: *const u16) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let mut len = 0usize;
    while *ptr.add(len) != 0 {
        len += 1;
        if len > 512 {
            break;
        }
    }
    String::from_utf16_lossy(std::slice::from_raw_parts(ptr, len))
}

#[cfg(not(windows))]
pub fn detect_physical_network() -> PhysicalNetworkInfo {
    #[cfg(target_os = "linux")]
    {
        let local_ipv4 = (|| -> Option<std::net::Ipv4Addr> {
            let sock = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
            // UDP connect performs a local route lookup only; it sends no packets.
            sock.connect("1.1.1.1:80").ok()?;
            match sock.local_addr().ok()?.ip() {
                std::net::IpAddr::V4(v4) if !v4.is_loopback() && !v4.is_unspecified() => Some(v4),
                _ => None,
            }
        })();
        if let Ok(route_txt) = std::fs::read_to_string("/proc/net/route") {
            let mut best: Option<(u32, PhysicalNetworkInfo)> = None;
            for line in route_txt.lines().skip(1) {
                let cols: Vec<&str> = line.split_whitespace().collect();
                if cols.len() < 8 || cols[1] != "00000000" || cols[7] != "00000000" {
                    continue;
                }
                let iface = cols[0];
                if is_virtual_or_vpn_adapter(iface, iface) {
                    continue;
                }
                let flags = u32::from_str_radix(cols[3], 16).unwrap_or(0);
                if flags & 0x1 == 0 {
                    continue;
                }
                let metric = cols[6].parse::<u32>().unwrap_or(u32::MAX);
                let gw = u32::from_str_radix(cols[2], 16)
                    .ok()
                    .map(|raw| std::net::Ipv4Addr::from(raw.to_be()))
                    .filter(|ip| !ip.is_unspecified());
                let is_wifi = std::path::Path::new(&format!("/sys/class/net/{iface}/wireless")).exists()
                    || iface.starts_with("wl");
                let kind = if is_wifi { NetworkKind::Wifi } else { NetworkKind::Ethernet };
                let link_mtu = std::fs::read_to_string(format!("/sys/class/net/{iface}/mtu"))
                    .ok()
                    .and_then(|s| s.trim().parse::<u32>().ok())
                    .unwrap_or(0);
                let mtu = kind.adaptive_mtu(link_mtu);
                let if_index = std::fs::read_to_string(format!("/sys/class/net/{iface}/ifindex"))
                    .ok()
                    .and_then(|s| s.trim().parse::<u32>().ok())
                    .unwrap_or(0);
                let info = PhysicalNetworkInfo {
                    kind,
                    mtu,
                    if_index,
                    local_ipv4,
                    friendly_name: iface.to_string(),
                    adapter_guid: iface.to_string(),
                    network_key: hash_network_identity_with_gw(iface, kind, gw),
                    summary_en: format!("{} • MTU {}", kind.label_en(), mtu),
                    summary_fa: format!("{} • MTU {}", kind.label_fa(), mtu),
                    has_internet: gw.is_some() || local_ipv4.is_some(),
                };
                if best
                    .as_ref()
                    .map(|(best_metric, _)| metric < *best_metric)
                    .unwrap_or(true)
                {
                    best = Some((metric, info));
                }
            }
            if let Some((_, info)) = best {
                return info;
            }
            return PhysicalNetworkInfo {
                has_internet: false,
                ..Default::default()
            };
        }
    }
    PhysicalNetworkInfo::default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adaptive_mtu_derives_safe_tunnel_mtu_from_physical_link() {
        assert_eq!(NetworkKind::Wifi.adaptive_mtu(1500), 1400);
        assert_eq!(NetworkKind::Ethernet.adaptive_mtu(1492), 1392);
        assert_eq!(NetworkKind::Wifi.adaptive_mtu(1420), 1320);
        assert_eq!(NetworkKind::Wifi.adaptive_mtu(0), 1400);
        assert_eq!(NetworkKind::Other.adaptive_mtu(1500), 1360);
    }
}
