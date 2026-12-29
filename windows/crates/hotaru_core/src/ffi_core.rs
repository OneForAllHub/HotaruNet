//! Safe FFI bridge to `libhotarucore.dll` (obfuscated Go Xray-core engine).
//! All configurations are passed exclusively in RAM and immediately zeroed after handoff.

use libloading::{Library, Symbol};
use std::ffi::{c_char, c_int, CString};
use std::mem::ManuallyDrop;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use zeroize::{Zeroize, Zeroizing};

#[derive(Debug, Clone, Default)]
pub struct LiveProbeResult {
    pub code: i32,
    pub bytes: i32,
    pub elapsed_ms: i64,
    pub valid_payload: bool,
    pub restricted: bool,
}

#[derive(Debug, Clone, Default)]
pub struct OutboundProbeResult {
    pub ok: bool,
    pub latency_ms: i64,
    pub bytes: i32,
    pub elapsed_ms: i64,
    pub valid_payload: bool,
}

#[derive(Debug, Clone, Default)]
pub struct TwoPhaseProbeResult {
    pub wave: OutboundProbeResult,
    pub sustained: OutboundProbeResult,
}

type FnInitEnv = unsafe extern "C" fn(asset_dir: *const c_char) -> c_int;
type FnStartCore = unsafe extern "C" fn(config_json: *mut c_char) -> c_int;
type FnReloadCore = unsafe extern "C" fn(config_json: *mut c_char) -> c_int;
type FnStopCore = unsafe extern "C" fn() -> c_int;
type FnQueryTraffic = unsafe extern "C" fn(out_up: *mut u64, out_down: *mut u64, out_running: *mut i32) -> c_int;
type FnProbeLive = unsafe extern "C" fn(
    target_url: *const c_char,
    max_bytes: i32,
    timeout_ms: i32,
    out_code: *mut i32,
    out_bytes: *mut i32,
    out_elapsed_ms: *mut i64,
    out_valid: *mut i32,
    out_restricted: *mut i32,
) -> c_int;
type FnProbeOutbound = unsafe extern "C" fn(
    config_json: *mut c_char,
    target_url: *const c_char,
    max_bytes: i32,
    timeout_ms: i32,
    out_latency_ms: *mut i64,
    out_bytes: *mut i32,
    out_elapsed_ms: *mut i64,
    out_valid: *mut i32,
) -> c_int;
type FnProbeOutboundTwoPhase = unsafe extern "C" fn(
    config_json: *mut c_char,
    wave_url: *const c_char,
    wave_bytes: i32,
    wave_timeout_ms: i32,
    sustained_url: *const c_char,
    sustained_bytes: i32,
    sustained_timeout_ms: i32,
    out_wave_latency_ms: *mut i64,
    out_wave_bytes: *mut i32,
    out_wave_elapsed_ms: *mut i64,
    out_wave_valid: *mut i32,
    out_sust_latency_ms: *mut i64,
    out_sust_bytes: *mut i32,
    out_sust_elapsed_ms: *mut i64,
    out_sust_valid: *mut i32,
) -> c_int;
type FnProbeGaming = unsafe extern "C" fn(
    config_json: *mut c_char,
    target_url: *const c_char,
    duration_ms: i32,
    interval_ms: i32,
    out_rtts: *mut i64,
    max_rtts: i32,
    out_sent: *mut i32,
    out_received: *mut i32,
) -> c_int;
type FnLastError = unsafe extern "C" fn(buf: *mut c_char, buf_len: i32) -> c_int;

pub struct CoreLibrary {
    _lib: ManuallyDrop<Library>,
    fn_init_env: FnInitEnv,
    fn_start_core: FnStartCore,
    fn_reload_core: FnReloadCore,
    fn_stop_core: FnStopCore,
    fn_query_traffic: FnQueryTraffic,
    fn_probe_live: FnProbeLive,
    fn_probe_outbound: FnProbeOutbound,
    fn_probe_outbound_two_phase: Option<FnProbeOutboundTwoPhase>,
    fn_probe_gaming: Option<FnProbeGaming>,
    fn_last_error: FnLastError,
}

unsafe impl Send for CoreLibrary {}
unsafe impl Sync for CoreLibrary {}

static GLOBAL_CORE: OnceLock<Result<Arc<CoreLibrary>, String>> = OnceLock::new();

#[cfg(windows)]
const CORE_LIB_NAME: &str = "libhotarucore.dll";
#[cfg(not(windows))]
const CORE_LIB_NAME: &str = "libhotarucore.so";

fn candidate_dll_paths() -> Vec<PathBuf> {
    let mut paths = Vec::new();
    if let Ok(explicit) = std::env::var("HOTARU_CORE_DLL") {
        paths.push(PathBuf::from(explicit));
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            paths.push(dir.join(CORE_LIB_NAME));
            paths.push(dir.join("bin").join(CORE_LIB_NAME));
            #[cfg(not(windows))]
            {
                paths.push(dir.join("../lib/hotarunet").join(CORE_LIB_NAME));
                paths.push(dir.join("../lib").join(CORE_LIB_NAME));
            }
        }
    }
    #[cfg(not(windows))]
    {
        paths.push(PathBuf::from("/usr/lib/hotarunet").join(CORE_LIB_NAME));
        paths.push(PathBuf::from("/usr/local/lib/hotarunet").join(CORE_LIB_NAME));
    }
    paths.push(PathBuf::from(CORE_LIB_NAME));
    paths.push(PathBuf::from("bin").join(CORE_LIB_NAME));
    paths.push(PathBuf::from("../../bin").join(CORE_LIB_NAME));
    paths.push(PathBuf::from("go_core/build").join(CORE_LIB_NAME));
    paths
}

fn load_symbol<T: Copy>(lib: &Library, name: &[u8]) -> Result<T, String> {
    unsafe {
        let sym: Symbol<T> = lib
            .get(name)
            .map_err(|e| format!("Missing symbol {}: {e}", String::from_utf8_lossy(name)))?;
        Ok(*sym)
    }
}

impl CoreLibrary {
    pub fn load_from(path: &Path) -> Result<Self, String> {
        let lib = unsafe { Library::new(path) }
            .map_err(|e| format!("Failed loading {}: {e}", path.display()))?;
        Ok(Self {
            fn_init_env: load_symbol(&lib, b"HotaruInitEnv\0")?,
            fn_start_core: load_symbol(&lib, b"HotaruStartCore\0")?,
            fn_reload_core: load_symbol(&lib, b"HotaruReloadCore\0")?,
            fn_stop_core: load_symbol(&lib, b"HotaruStopCore\0")?,
            fn_query_traffic: load_symbol(&lib, b"HotaruQueryTraffic\0")?,
            fn_probe_live: load_symbol(&lib, b"HotaruProbeLive\0")?,
            fn_probe_outbound: load_symbol(&lib, b"HotaruProbeOutbound\0")?,
            fn_probe_outbound_two_phase: load_symbol(&lib, b"HotaruProbeOutboundTwoPhase\0").ok(),
            fn_probe_gaming: load_symbol(&lib, b"HotaruProbeGaming\0").ok(),
            fn_last_error: load_symbol(&lib, b"HotaruLastError\0")?,
            _lib: ManuallyDrop::new(lib),
        })
    }

    pub fn global() -> Result<Arc<CoreLibrary>, String> {
        GLOBAL_CORE
            .get_or_init(|| {
                let mut last_load_err: Option<String> = None;
                for cand in candidate_dll_paths() {
                    if cand.exists() {
                        match Self::load_from(&cand) {
                            Ok(loaded) => return Ok(Arc::new(loaded)),
                            Err(e) => last_load_err = Some(e),
                        }
                    }
                }
                Err(last_load_err
                    .unwrap_or_else(|| format!("{CORE_LIB_NAME} not found next to executable")))
            })
            .clone()
    }

    pub fn init_env(&self, asset_dir: &Path) -> Result<(), String> {
        let s = CString::new(asset_dir.to_string_lossy().as_ref()).map_err(|e| e.to_string())?;
        let rc = unsafe { (self.fn_init_env)(s.as_ptr()) };
        if rc == 0 {
            Ok(())
        } else {
            Err("HotaruInitEnv failed".to_string())
        }
    }

    fn to_nul_terminated_buf(config_json: Zeroizing<String>) -> Result<Vec<u8>, String> {
        let bytes = config_json.as_bytes();
        if bytes.contains(&0) {
            return Err("Config JSON contains interior NUL byte".to_string());
        }
        let mut buf = Vec::with_capacity(bytes.len() + 1);
        buf.extend_from_slice(bytes);
        buf.push(0);
        Ok(buf)
    }

    pub fn start_core(&self, config_json: Zeroizing<String>) -> Result<(), String> {
        let mut buf = Self::to_nul_terminated_buf(config_json)?;
        let rc = unsafe { (self.fn_start_core)(buf.as_mut_ptr().cast::<c_char>()) };
        buf.zeroize();
        if rc == 0 {
            Ok(())
        } else {
            Err(self.last_error())
        }
    }

    pub fn reload_core(&self, config_json: Zeroizing<String>) -> Result<(), String> {
        let mut buf = Self::to_nul_terminated_buf(config_json)?;
        let rc = unsafe { (self.fn_reload_core)(buf.as_mut_ptr().cast::<c_char>()) };
        buf.zeroize();
        if rc == 0 {
            Ok(())
        } else {
            Err(self.last_error())
        }
    }

    pub fn stop_core(&self) {
        unsafe {
            (self.fn_stop_core)();
        }
    }

    pub fn query_traffic(&self) -> (u64, u64, bool) {
        let mut up = 0u64;
        let mut down = 0u64;
        let mut running = 0i32;
        unsafe {
            (self.fn_query_traffic)(&mut up, &mut down, &mut running);
        }
        (up, down, running != 0)
    }

    pub fn probe_live(&self, url: &str, max_bytes: i32, timeout_ms: i32) -> LiveProbeResult {
        let Ok(c_url) = CString::new(url) else {
            return LiveProbeResult::default();
        };
        let mut code = -1i32;
        let mut bytes = 0i32;
        let mut elapsed = 0i64;
        let mut valid = 0i32;
        let mut restricted = 0i32;
        let rc = unsafe {
            (self.fn_probe_live)(
                c_url.as_ptr(),
                max_bytes,
                timeout_ms,
                &mut code,
                &mut bytes,
                &mut elapsed,
                &mut valid,
                &mut restricted,
            )
        };
        if rc != 0 {
            return LiveProbeResult::default();
        }
        LiveProbeResult {
            code,
            bytes,
            elapsed_ms: elapsed,
            valid_payload: valid != 0,
            restricted: restricted != 0,
        }
    }

    pub fn probe_outbound(
        &self,
        config_json: Zeroizing<String>,
        url: &str,
        max_bytes: i32,
        timeout_ms: i32,
    ) -> OutboundProbeResult {
        let Ok(c_url) = CString::new(url) else {
            return OutboundProbeResult::default();
        };
        let Ok(mut buf) = Self::to_nul_terminated_buf(config_json) else {
            return OutboundProbeResult::default();
        };
        let mut latency = 0i64;
        let mut bytes = 0i32;
        let mut elapsed = 0i64;
        let mut valid = 0i32;
        let rc = unsafe {
            (self.fn_probe_outbound)(
                buf.as_mut_ptr().cast::<c_char>(),
                c_url.as_ptr(),
                max_bytes,
                timeout_ms,
                &mut latency,
                &mut bytes,
                &mut elapsed,
                &mut valid,
            )
        };
        buf.zeroize();
        if rc != 0 {
            return OutboundProbeResult::default();
        }
        OutboundProbeResult {
            ok: true,
            latency_ms: latency,
            bytes,
            elapsed_ms: elapsed,
            valid_payload: valid != 0,
        }
    }

    pub fn probe_outbound_two_phase(
        &self,
        config_json: Zeroizing<String>,
        wave_url: &str,
        wave_bytes: i32,
        wave_timeout_ms: i32,
        sustained_url: &str,
        sustained_bytes: i32,
        sustained_timeout_ms: i32,
    ) -> Option<TwoPhaseProbeResult> {
        let two_phase_fn = self.fn_probe_outbound_two_phase?;
        let c_wave_url = CString::new(wave_url).ok()?;
        let c_sust_url = CString::new(sustained_url).ok()?;
        let mut buf = Self::to_nul_terminated_buf(config_json).ok()?;
        let mut w_lat = 0i64;
        let mut w_bytes = 0i32;
        let mut w_elapsed = 0i64;
        let mut w_valid = 0i32;
        let mut s_lat = 0i64;
        let mut s_bytes = 0i32;
        let mut s_elapsed = 0i64;
        let mut s_valid = 0i32;
        let rc = unsafe {
            two_phase_fn(
                buf.as_mut_ptr().cast::<c_char>(),
                c_wave_url.as_ptr(),
                wave_bytes,
                wave_timeout_ms,
                c_sust_url.as_ptr(),
                sustained_bytes,
                sustained_timeout_ms,
                &mut w_lat,
                &mut w_bytes,
                &mut w_elapsed,
                &mut w_valid,
                &mut s_lat,
                &mut s_bytes,
                &mut s_elapsed,
                &mut s_valid,
            )
        };
        buf.zeroize();
        if rc != 0 {
            return Some(TwoPhaseProbeResult::default());
        }
        Some(TwoPhaseProbeResult {
            wave: OutboundProbeResult {
                ok: w_bytes > 0 || w_elapsed > 0,
                latency_ms: w_lat,
                bytes: w_bytes,
                elapsed_ms: w_elapsed,
                valid_payload: w_valid != 0,
            },
            sustained: OutboundProbeResult {
                ok: s_bytes > 0 || s_elapsed > 0,
                latency_ms: s_lat,
                bytes: s_bytes,
                elapsed_ms: s_elapsed,
                valid_payload: s_valid != 0,
            },
        })
    }

    pub fn probe_gaming_10s(
        &self,
        config_json: Zeroizing<String>,
        url: &str,
        duration_ms: i32,
        interval_ms: i32,
    ) -> Option<(Vec<i64>, usize)> {
        let probe_fn = self.fn_probe_gaming?;
        let c_url = CString::new(url).ok()?;
        let mut buf = Self::to_nul_terminated_buf(config_json).ok()?;
        let mut raw_rtts = [0i64; 32];
        let mut sent = 0i32;
        let mut received = 0i32;
        let rc = unsafe {
            probe_fn(
                buf.as_mut_ptr().cast::<c_char>(),
                c_url.as_ptr(),
                duration_ms,
                interval_ms,
                raw_rtts.as_mut_ptr(),
                raw_rtts.len() as i32,
                &mut sent,
                &mut received,
            )
        };
        buf.zeroize();
        if rc != 0 || sent <= 0 {
            return None;
        }
        let n = (received.max(0) as usize).min(raw_rtts.len());
        Some((raw_rtts[..n].to_vec(), sent as usize))
    }

    pub fn last_error(&self) -> String {
        let mut buf = vec![0u8; 1024];
        let n = unsafe { (self.fn_last_error)(buf.as_mut_ptr().cast::<c_char>(), buf.len() as i32) };
        if n <= 0 {
            return "Unknown core error".to_string();
        }
        String::from_utf8_lossy(&buf[..n as usize]).to_string()
    }
}
