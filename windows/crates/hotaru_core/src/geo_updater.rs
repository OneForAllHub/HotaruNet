//! Runtime weekly auto-updater for Xray geo routing databases (`geoip.dat`, `geosite.dat`).
//! Stores writable copies in `app_data_dir()/assets` so `/usr/lib/hotarunet/assets` (Linux)
//! and `Program Files` (Windows) never block updates.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::crypto_http::{build_anti_sniff_direct_client_bound, build_socks_client};
use crate::network::detect_physical_network;
use crate::storage::{app_data_dir, mutate_state, with_state};

const SYNC_INTERVAL_MS: i64 = 7 * 24 * 60 * 60 * 1000; // Weekly
const GEO_ASSETS: [(&str, u64, [&str; 2]); 2] = [
    (
        "geoip.dat",
        100_000,
        [
            "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat",
            "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip.dat",
        ],
    ),
    (
        "geosite.dat",
        100_000,
        [
            "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat",
            "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat",
        ],
    ),
];

static SYNCING: AtomicBool = AtomicBool::new(false);

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn writable_assets_dir() -> PathBuf {
    let dir = app_data_dir().join("assets");
    let _ = fs::create_dir_all(&dir);
    dir
}

/// Ensures `writable_assets_dir()` has `geoip.dat` and `geosite.dat`, seeding from bundled
/// assets when missing or older than the bundled copy.
pub fn seed_writable_assets_from(bundled_dir: &Path) -> PathBuf {
    let dst_dir = writable_assets_dir();
    for (name, min_bytes, _) in GEO_ASSETS {
        let src = bundled_dir.join(name);
        let dst = dst_dir.join(name);
        let src_meta = match fs::metadata(&src) {
            Ok(m) if m.len() >= min_bytes => m,
            _ => continue,
        };
        let should_copy = match fs::metadata(&dst) {
            Err(_) => true,
            Ok(d_meta) => {
                if d_meta.len() < min_bytes {
                    true
                } else {
                    match (src_meta.modified(), d_meta.modified()) {
                        (Ok(sm), Ok(dm)) => sm > dm,
                        _ => false,
                    }
                }
            }
        };
        if should_copy {
            let tmp = dst_dir.join(format!("{name}.seed.tmp"));
            if fs::copy(&src, &tmp).is_ok() {
                let _ = fs::rename(&tmp, &dst);
            } else {
                let _ = fs::remove_file(&tmp);
            }
        }
    }
    dst_dir
}

pub fn is_geo_sync_due() -> bool {
    let now = now_ms();
    let last_sync = with_state(|s| s.last_geo_sync_ms);
    if last_sync <= 0 || now < last_sync || now - last_sync >= SYNC_INTERVAL_MS {
        return true;
    }
    let dir = writable_assets_dir();
    GEO_ASSETS.iter().any(|(name, min_bytes, _)| {
        fs::metadata(dir.join(name))
            .map(|m| m.len() < *min_bytes)
            .unwrap_or(true)
    })
}

pub async fn sync_geo_assets_if_due(socks_port: u16) {
    if !is_geo_sync_due() {
        return;
    }
    if SYNCING
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }
    let _reset = SyncResetGuard;
    let dst_dir = writable_assets_dir();
    let local_ip = detect_physical_network()
        .local_ipv4
        .map(std::net::IpAddr::V4);

    let mut clients = Vec::new();
    if socks_port > 0 {
        if let Ok(c) = build_socks_client(socks_port, 25_000) {
            clients.push(c);
        }
    }
    if let Ok(c) = build_anti_sniff_direct_client_bound(25_000, local_ip) {
        clients.push(c);
    }
    if clients.is_empty() {
        return;
    }

    let mut updated = 0usize;
    for (name, min_bytes, urls) in GEO_ASSETS {
        if download_and_install(&dst_dir, name, min_bytes, &urls, &clients).await {
            updated += 1;
        }
    }
    if updated == GEO_ASSETS.len() {
        let ts = now_ms();
        mutate_state(|s| s.last_geo_sync_ms = ts);
    }
}

async fn download_and_install(
    dst_dir: &Path,
    name: &str,
    min_bytes: u64,
    urls: &[&str],
    clients: &[reqwest::Client],
) -> bool {
    let target = dst_dir.join(name);
    let tmp = dst_dir.join(format!("{name}.hotaru.tmp"));
    for url in urls {
        for client in clients {
            let Ok(Ok(resp)) = tokio::time::timeout(
                Duration::from_secs(30),
                client
                    .get(*url)
                    .header("User-Agent", "HotaruNet-Desktop")
                    .send(),
            )
            .await
            else {
                continue;
            };
            if !resp.status().is_success() {
                continue;
            }
            let Ok(Ok(bytes)) =
                tokio::time::timeout(Duration::from_secs(45), resp.bytes()).await
            else {
                continue;
            };
            if (bytes.len() as u64) < min_bytes {
                continue;
            }
            if fs::write(&tmp, &bytes).is_ok() {
                if fs::rename(&tmp, &target).is_err() {
                    let _ = fs::remove_file(&target);
                    if fs::rename(&tmp, &target).is_err() {
                        let _ = fs::remove_file(&tmp);
                        continue;
                    }
                }
                return true;
            }
            let _ = fs::remove_file(&tmp);
        }
    }
    false
}

struct SyncResetGuard;
impl Drop for SyncResetGuard {
    fn drop(&mut self) {
        SYNCING.store(false, Ordering::SeqCst);
    }
}
