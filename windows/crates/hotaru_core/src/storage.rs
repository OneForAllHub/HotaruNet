//! Encrypted local persistence via Windows DPAPI (`CryptProtectData` / `CryptUnprotectData`).
//! Ensures cached feeds, per-network speed history, telemetry sequence state, and proxy backups
//! are never left in readable plaintext on disk.

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use zeroize::Zeroize;

use crate::health_policy::ThroughputSample;

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum TunnelMode {
    SystemProxy,
    NoProxy,
    Tun,
}

impl Default for TunnelMode {
    fn default() -> Self {
        Self::SystemProxy
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum SplitTunnelMode {
    Off,
    OnlySelected,
    AllExceptSelected,
}

impl Default for SplitTunnelMode {
    fn default() -> Self {
        Self::Off
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct TunnelEvidence {
    pub fingerprint: String,
    pub network: String,
    pub samples: Vec<ThroughputSample>,
    pub measured_at: i64,
    pub bytes: i32,
    pub elapsed_ms: i64,
    pub latency_ms: i64,
    #[serde(default)]
    pub latency_measured_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct TierNetworkStat {
    pub samples: i32,
    pub ewma_kbps: i64,
    pub fail_streak: i32,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct WarmWinnerEntry {
    pub guid: String,
    pub identity: String,
    #[serde(default)]
    pub network: String,
    #[serde(default)]
    pub speed_bps: i64,
    #[serde(default)]
    pub saved_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ProxyBackup {
    pub active: bool,
    pub prev_enable: u32,
    pub prev_server: Option<String>,
    pub prev_override: Option<String>,
    #[serde(default)]
    pub prev_autoconfig_url: Option<String>,
    #[serde(default)]
    pub prev_gnome_mode: Option<String>,
    #[serde(default)]
    pub prev_gnome_http_host: Option<String>,
    #[serde(default)]
    pub prev_gnome_http_port: Option<String>,
    #[serde(default)]
    pub prev_gnome_https_host: Option<String>,
    #[serde(default)]
    pub prev_gnome_https_port: Option<String>,
    #[serde(default)]
    pub prev_gnome_ignore_hosts: Option<String>,
    #[serde(default)]
    pub prev_kde_proxy_type: Option<String>,
    #[serde(default)]
    pub prev_kde_http_proxy: Option<String>,
    #[serde(default)]
    pub prev_kde_https_proxy: Option<String>,
    #[serde(default)]
    pub prev_kde_noproxy: Option<String>,
    /// Which desktop backends were actually modified by the current backup (Linux).
    #[serde(default)]
    pub gnome_applied: bool,
    #[serde(default)]
    pub kde_applied: bool,
    /// True when the backup captured every GNOME/KDE field (new-format Linux backup).
    #[serde(default)]
    pub linux_exact_fields: bool,
}

fn default_true() -> bool {
    true
}

fn default_auto() -> String {
    "auto".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HotaruPersistedState {
    pub language: String,
    pub first_run_language_chosen: bool,
    pub first_connect_guide_shown: bool,
    #[serde(default)]
    pub successful_connect_count: u32,
    pub tunnel_mode: TunnelMode,
    #[serde(default)]
    pub direct_apps_enabled: bool,
    #[serde(default)]
    pub direct_apps: Vec<String>,
    #[serde(default)]
    pub split_tunnel_mode: Option<SplitTunnelMode>,
    #[serde(default)]
    pub security_notice_shown: bool,
    #[serde(default)]
    pub gaming_mode: bool,
    #[serde(default)]
    pub emergency_mode: bool,
    #[serde(default = "default_auto")]
    pub protocol_lock: String,
    #[serde(default)]
    pub last_winner_guid: String,
    #[serde(default = "default_true")]
    pub close_to_tray: bool,
    #[serde(default = "default_true")]
    pub auto_install_tun_service: bool,
    pub client_id: String,
    pub telemetry_seq: u64,
    pub pending_bytes: u64,
    pub inflight_seq: u64,
    pub inflight_bytes: u64,
    pub live_online: u64,
    #[serde(default)]
    pub live_online_updated_at_ms: u64,
    #[serde(default)]
    pub last_harvest_ms: i64,
    #[serde(default)]
    pub last_geo_sync_ms: i64,
    #[serde(default)]
    pub last_feed_sha256: String,
    #[serde(default)]
    pub last_scan_ms: i64,
    #[serde(default)]
    pub verified_guids: Vec<String>,
    #[serde(default)]
    pub warm_winners: Vec<WarmWinnerEntry>,
    pub cached_uris: Vec<String>,
    pub warp_priv_key: Option<String>,
    pub warp_client_id: Option<String>,
    pub warp_ipv4: Option<String>,
    pub warp_ipv6: Option<String>,
    #[serde(default)]
    pub masque_priv_key: Option<String>,
    #[serde(default)]
    pub masque_peer_pub_key: Option<String>,
    #[serde(default)]
    pub masque_ipv4: Option<String>,
    #[serde(default)]
    pub masque_ipv6: Option<String>,
    pub evidence: HashMap<String, TunnelEvidence>,
    pub tier_stats: HashMap<String, TierNetworkStat>,
    #[serde(default)]
    pub aether_h2_by_network: HashMap<String, bool>,
    pub proxy_backup: ProxyBackup,
}

impl HotaruPersistedState {
    pub fn effective_split_tunnel_mode(&self) -> SplitTunnelMode {
        match self.split_tunnel_mode {
            Some(m) => m,
            None => {
                if self.direct_apps_enabled && !self.direct_apps.is_empty() {
                    SplitTunnelMode::AllExceptSelected
                } else {
                    SplitTunnelMode::Off
                }
            }
        }
    }
}

impl Default for HotaruPersistedState {
    fn default() -> Self {
        Self {
            language: "en".to_string(),
            first_run_language_chosen: false,
            first_connect_guide_shown: false,
            successful_connect_count: 0,
            tunnel_mode: TunnelMode::SystemProxy,
            direct_apps_enabled: false,
            direct_apps: Vec::new(),
            split_tunnel_mode: Some(SplitTunnelMode::Off),
            security_notice_shown: false,
            gaming_mode: false,
            emergency_mode: false,
            protocol_lock: "auto".to_string(),
            last_winner_guid: String::new(),
            close_to_tray: true,
            auto_install_tun_service: true,
            client_id: uuid::Uuid::new_v4().to_string(),
            telemetry_seq: 0,
            pending_bytes: 0,
            inflight_seq: 0,
            inflight_bytes: 0,
            live_online: 0,
            live_online_updated_at_ms: 0,
            last_harvest_ms: 0,
            last_geo_sync_ms: 0,
            last_feed_sha256: String::new(),
            last_scan_ms: 0,
            verified_guids: Vec::new(),
            warm_winners: Vec::new(),
            cached_uris: Vec::new(),
            warp_priv_key: None,
            warp_client_id: None,
            warp_ipv4: None,
            warp_ipv6: None,
            masque_priv_key: None,
            masque_peer_pub_key: None,
            masque_ipv4: None,
            masque_ipv6: None,
            evidence: HashMap::new(),
            tier_stats: HashMap::new(),
            aether_h2_by_network: HashMap::new(),
            proxy_backup: ProxyBackup::default(),
        }
    }
}

#[cfg(windows)]
mod dpapi {
    use std::ffi::c_void;
    use std::ptr;

    #[repr(C)]
    struct DataBlob {
        cb_data: u32,
        pb_data: *mut u8,
    }

    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 0x1;

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            pDataIn: *const DataBlob,
            szDataDescr: *const u16,
            pOptionalEntropy: *const DataBlob,
            pvReserved: *mut c_void,
            pPromptStruct: *mut c_void,
            dwFlags: u32,
            pDataOut: *mut DataBlob,
        ) -> i32;

        fn CryptUnprotectData(
            pDataIn: *const DataBlob,
            ppszDataDescr: *mut *mut u16,
            pOptionalEntropy: *const DataBlob,
            pvReserved: *mut c_void,
            pPromptStruct: *mut c_void,
            dwFlags: u32,
            pDataOut: *mut DataBlob,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(hMem: *mut c_void) -> *mut c_void;
    }

    pub fn protect(plain: &[u8]) -> Option<Vec<u8>> {
        if plain.is_empty() {
            return Some(Vec::new());
        }
        let mut in_buf = plain.to_vec();
        let in_blob = DataBlob {
            cb_data: in_buf.len() as u32,
            pb_data: in_buf.as_mut_ptr(),
        };
        let mut out_blob = DataBlob {
            cb_data: 0,
            pb_data: ptr::null_mut(),
        };
        let ok = unsafe {
            CryptProtectData(
                &in_blob,
                ptr::null(),
                ptr::null(),
                ptr::null_mut(),
                ptr::null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        if ok == 0 || out_blob.pb_data.is_null() {
            return None;
        }
        let slice = unsafe { std::slice::from_raw_parts(out_blob.pb_data, out_blob.cb_data as usize) };
        let res = slice.to_vec();
        unsafe {
            LocalFree(out_blob.pb_data.cast::<c_void>());
        }
        Some(res)
    }

    pub fn unprotect(cipher: &[u8]) -> Option<Vec<u8>> {
        if cipher.is_empty() {
            return None;
        }
        let mut in_buf = cipher.to_vec();
        let in_blob = DataBlob {
            cb_data: in_buf.len() as u32,
            pb_data: in_buf.as_mut_ptr(),
        };
        let mut out_blob = DataBlob {
            cb_data: 0,
            pb_data: ptr::null_mut(),
        };
        let ok = unsafe {
            CryptUnprotectData(
                &in_blob,
                ptr::null_mut(),
                ptr::null(),
                ptr::null_mut(),
                ptr::null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        if ok == 0 || out_blob.pb_data.is_null() {
            return None;
        }
        let slice = unsafe { std::slice::from_raw_parts(out_blob.pb_data, out_blob.cb_data as usize) };
        let res = slice.to_vec();
        unsafe {
            ptr::write_bytes(out_blob.pb_data, 0, out_blob.cb_data as usize);
            LocalFree(out_blob.pb_data.cast::<c_void>());
        }
        Some(res)
    }
}

#[cfg(not(windows))]
mod dpapi {
    pub fn protect(plain: &[u8]) -> Option<Vec<u8>> {
        Some(plain.to_vec())
    }
    pub fn unprotect(cipher: &[u8]) -> Option<Vec<u8>> {
        Some(cipher.to_vec())
    }
}

static STATE_LOCK: OnceLock<Mutex<HotaruPersistedState>> = OnceLock::new();
static LAST_KNOWN_MTIME: OnceLock<Mutex<Option<std::time::SystemTime>>> = OnceLock::new();

#[cfg(windows)]
struct CrossProcessLock(windows_sys::Win32::Foundation::HANDLE);

#[cfg(windows)]
impl CrossProcessLock {
    fn acquire() -> Option<Self> {
        use std::ptr;
        use windows_sys::Win32::System::Threading::{CreateMutexW, WaitForSingleObject};
        let name: Vec<u16> = "Local\\HotaruNetStateLockV1\0".encode_utf16().collect();
        let h = unsafe { CreateMutexW(ptr::null(), 0, name.as_ptr()) };
        if h.is_null() {
            return None;
        }
        unsafe {
            WaitForSingleObject(h, 2000);
        }
        Some(Self(h))
    }
}

#[cfg(windows)]
impl Drop for CrossProcessLock {
    fn drop(&mut self) {
        use windows_sys::Win32::Foundation::CloseHandle;
        use windows_sys::Win32::System::Threading::ReleaseMutex;
        unsafe {
            ReleaseMutex(self.0);
            CloseHandle(self.0);
        }
    }
}

#[cfg(not(windows))]
struct CrossProcessLock;
#[cfg(not(windows))]
impl CrossProcessLock {
    fn acquire() -> Option<Self> {
        Some(Self)
    }
}

pub fn app_data_dir() -> PathBuf {
    #[cfg(windows)]
    let base = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    #[cfg(not(windows))]
    let base = std::env::var_os("XDG_DATA_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME")
                .filter(|s| !s.is_empty())
                .map(|h| PathBuf::from(h).join(".local").join("share"))
        })
        .unwrap_or_else(std::env::temp_dir);
    let dir = base.join("HotaruNet");
    let _ = fs::create_dir_all(&dir);
    dir
}

fn state_file_path() -> PathBuf {
    #[cfg(windows)]
    {
        app_data_dir().join("hotaru_state.dpapi")
    }
    #[cfg(not(windows))]
    {
        app_data_dir().join("hotaru_state.json")
    }
}

fn current_disk_mtime() -> Option<std::time::SystemTime> {
    fs::metadata(state_file_path()).ok()?.modified().ok()
}

fn load_from_disk() -> HotaruPersistedState {
    let path = state_file_path();
    let mtime = fs::metadata(&path).ok().and_then(|m| m.modified().ok());
    let Ok(blob) = fs::read(&path) else {
        return HotaruPersistedState::default();
    };
    let Some(mut plain) = dpapi::unprotect(&blob) else {
        return HotaruPersistedState::default();
    };
    let parsed = serde_json::from_slice::<HotaruPersistedState>(&plain).unwrap_or_default();
    plain.zeroize();
    if let Ok(mut g) = LAST_KNOWN_MTIME.get_or_init(|| Mutex::new(None)).lock() {
        *g = mtime;
    }
    parsed
}

fn refresh_if_newer(guard: &mut HotaruPersistedState) {
    let disk_mtime = current_disk_mtime();
    let known = LAST_KNOWN_MTIME
        .get_or_init(|| Mutex::new(None))
        .lock()
        .ok()
        .and_then(|g| *g);
    if disk_mtime.is_some() && disk_mtime != known {
        *guard = load_from_disk();
    }
}

fn prune_state_limits(state: &mut HotaruPersistedState) {
    const MAX_EVIDENCE_ENTRIES: usize = 250;
    if state.evidence.len() > MAX_EVIDENCE_ENTRIES {
        let mut keys: Vec<(String, i64)> = state
            .evidence
            .iter()
            .map(|(k, v)| (k.clone(), v.measured_at.max(v.latency_measured_at)))
            .collect();
        keys.sort_by_key(|(_, ts)| *ts);
        let remove_count = keys.len() - MAX_EVIDENCE_ENTRIES;
        for (k, _) in keys.into_iter().take(remove_count) {
            state.evidence.remove(&k);
        }
    }
}

fn save_to_disk(state: &HotaruPersistedState) {
    let Ok(mut json) = serde_json::to_vec(state) else {
        return;
    };
    if let Some(blob) = dpapi::protect(&json) {
        let path = state_file_path();
        let tmp = app_data_dir().join(format!("hotaru_state_{}.tmp", std::process::id()));
        if fs::write(&tmp, &blob).is_ok() {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
            }
            let _ = fs::rename(&tmp, &path);
            if let Ok(mut g) = LAST_KNOWN_MTIME.get_or_init(|| Mutex::new(None)).lock() {
                *g = current_disk_mtime();
            }
        }
    }
    json.zeroize();
}

pub fn with_state<R>(f: impl FnOnce(&HotaruPersistedState) -> R) -> R {
    let _ipc = CrossProcessLock::acquire();
    let lock = STATE_LOCK.get_or_init(|| Mutex::new(load_from_disk()));
    let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
    refresh_if_newer(&mut guard);
    f(&guard)
}

pub fn mutate_state<R>(f: impl FnOnce(&mut HotaruPersistedState) -> R) -> R {
    let _ipc = CrossProcessLock::acquire();
    let lock = STATE_LOCK.get_or_init(|| Mutex::new(load_from_disk()));
    let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
    refresh_if_newer(&mut guard);
    let out = f(&mut guard);
    prune_state_limits(&mut guard);
    save_to_disk(&guard);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(windows)]
    #[test]
    fn dpapi_roundtrip_encrypts_and_decrypts() {
        let msg = b"hotaru-secret-node-cache-v1";
        let protected = dpapi::protect(msg).expect("protect");
        assert_ne!(protected.as_slice(), msg);
        let recovered = dpapi::unprotect(&protected).expect("unprotect");
        assert_eq!(recovered.as_slice(), msg);
    }
}
