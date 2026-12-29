//! System proxy manager for Windows (`HKCU` Internet Settings + `InternetSetOptionW`)
//! and Linux (GNOME `gsettings` + KDE `kwriteconfig5/6`).
//! Saves the prior user proxy configuration into DPAPI-encrypted storage (Windows) or
//! user-only state (Linux) and restores it cleanly on disconnect, shutdown, or crash recovery.

use crate::storage::{mutate_state, with_state, ProxyBackup};

#[cfg(windows)]
const DEFAULT_BYPASS: &str = "localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;192.168.*;<local>";

#[cfg(windows)]
mod win_proxy {
    use std::ffi::c_void;
    use std::ptr;

    use crate::storage::ProxyBackup;

    type Hkey = isize;
    type Dword = u32;
    type Lstatus = i32;

    const HKEY_CURRENT_USER: Hkey = -2147483647i32 as isize;
    const KEY_READ: u32 = 0x20019;
    const KEY_WRITE: u32 = 0x20006;
    const REG_SZ: u32 = 1;
    const REG_DWORD: u32 = 4;
    const ERROR_SUCCESS: i32 = 0;

    const INTERNET_OPTION_REFRESH: u32 = 37;
    const INTERNET_OPTION_SETTINGS_CHANGED: u32 = 39;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hKey: Hkey,
            lpSubKey: *const u16,
            ulOptions: Dword,
            samDesired: u32,
            phkResult: *mut Hkey,
        ) -> Lstatus;
        fn RegCloseKey(hKey: Hkey) -> Lstatus;
        fn RegQueryValueExW(
            hKey: Hkey,
            lpValueName: *const u16,
            lpReserved: *mut Dword,
            lpType: *mut Dword,
            lpData: *mut u8,
            lpcbData: *mut Dword,
        ) -> Lstatus;
        fn RegSetValueExW(
            hKey: Hkey,
            lpValueName: *const u16,
            Reserved: Dword,
            dwType: Dword,
            lpData: *const u8,
            cbData: Dword,
        ) -> Lstatus;
        fn RegDeleteValueW(hKey: Hkey, lpValueName: *const u16) -> Lstatus;
    }

    #[link(name = "wininet")]
    extern "system" {
        fn InternetSetOptionW(
            hInternet: *mut c_void,
            dwOption: Dword,
            lpBuffer: *mut c_void,
            dwBufferLength: Dword,
        ) -> i32;
    }

    fn to_wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    fn subkey() -> Vec<u16> {
        to_wide(r"Software\Microsoft\Windows\CurrentVersion\Internet Settings")
    }

    fn read_dword(hkey: Hkey, name: &str) -> Option<u32> {
        let wname = to_wide(name);
        let mut val: u32 = 0;
        let mut size: u32 = std::mem::size_of::<u32>() as u32;
        let mut ty: u32 = 0;
        let st = unsafe {
            RegQueryValueExW(
                hkey,
                wname.as_ptr(),
                ptr::null_mut(),
                &mut ty,
                (&mut val as *mut u32).cast::<u8>(),
                &mut size,
            )
        };
        if st == ERROR_SUCCESS && ty == REG_DWORD {
            Some(val)
        } else {
            None
        }
    }

    fn read_sz(hkey: Hkey, name: &str) -> Option<String> {
        let wname = to_wide(name);
        let mut size: u32 = 0;
        let mut ty: u32 = 0;
        let st = unsafe {
            RegQueryValueExW(
                hkey,
                wname.as_ptr(),
                ptr::null_mut(),
                &mut ty,
                ptr::null_mut(),
                &mut size,
            )
        };
        if st != ERROR_SUCCESS || size == 0 || ty != REG_SZ {
            return None;
        }
        let mut buf = vec![0u16; (size as usize) / 2 + 1];
        let st2 = unsafe {
            RegQueryValueExW(
                hkey,
                wname.as_ptr(),
                ptr::null_mut(),
                &mut ty,
                buf.as_mut_ptr().cast::<u8>(),
                &mut size,
            )
        };
        if st2 != ERROR_SUCCESS {
            return None;
        }
        let len = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
        Some(String::from_utf16_lossy(&buf[..len]))
    }

    fn write_dword(hkey: Hkey, name: &str, value: u32) -> bool {
        let wname = to_wide(name);
        let st = unsafe {
            RegSetValueExW(
                hkey,
                wname.as_ptr(),
                0,
                REG_DWORD,
                (&value as *const u32).cast::<u8>(),
                std::mem::size_of::<u32>() as Dword,
            )
        };
        st == ERROR_SUCCESS
    }

    fn write_sz(hkey: Hkey, name: &str, value: &str) -> bool {
        let wname = to_wide(name);
        let wval = to_wide(value);
        let st = unsafe {
            RegSetValueExW(
                hkey,
                wname.as_ptr(),
                0,
                REG_SZ,
                wval.as_ptr().cast::<u8>(),
                (wval.len() * std::mem::size_of::<u16>()) as Dword,
            )
        };
        st == ERROR_SUCCESS
    }

    fn delete_value(hkey: Hkey, name: &str) {
        let wname = to_wide(name);
        unsafe {
            RegDeleteValueW(hkey, wname.as_ptr());
        }
    }

    fn notify_wininet() {
        unsafe {
            InternetSetOptionW(ptr::null_mut(), INTERNET_OPTION_SETTINGS_CHANGED, ptr::null_mut(), 0);
            InternetSetOptionW(ptr::null_mut(), INTERNET_OPTION_REFRESH, ptr::null_mut(), 0);
        }
    }

    pub fn read_current_proxy() -> Result<(u32, Option<String>, Option<String>), String> {
        let sk = subkey();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, sk.as_ptr(), 0, KEY_READ, &mut hkey) };
        if st != ERROR_SUCCESS {
            return Err(format!("RegOpenKeyExW read failed: {st}"));
        }
        let enable = read_dword(hkey, "ProxyEnable").unwrap_or(0);
        let server = read_sz(hkey, "ProxyServer");
        let bypass = read_sz(hkey, "ProxyOverride");
        unsafe {
            RegCloseKey(hkey);
        }
        Ok((enable, server, bypass))
    }

    pub(super) fn read_autoconfig_url() -> Option<String> {
        let sk = subkey();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, sk.as_ptr(), 0, KEY_READ, &mut hkey) };
        if st != ERROR_SUCCESS {
            return None;
        }
        let value = read_sz(hkey, "AutoConfigURL");
        unsafe {
            RegCloseKey(hkey);
        }
        value
    }

    pub fn read_full_backup() -> Result<ProxyBackup, String> {
        let (enable, server, bypass) = read_current_proxy()?;
        Ok(ProxyBackup {
            active: true,
            prev_enable: enable,
            prev_server: server,
            prev_override: bypass,
            prev_autoconfig_url: read_autoconfig_url(),
            ..Default::default()
        })
    }

    pub fn apply_proxy(enable: u32, server: Option<&str>, bypass: Option<&str>) -> Result<(), String> {
        let sk = subkey();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, sk.as_ptr(), 0, KEY_WRITE, &mut hkey) };
        if st != ERROR_SUCCESS {
            return Err(format!("RegOpenKeyExW write failed: {st}"));
        }
        let ok_enable = write_dword(hkey, "ProxyEnable", enable);
        let ok_server = if let Some(s) = server {
            write_sz(hkey, "ProxyServer", s)
        } else {
            delete_value(hkey, "ProxyServer");
            true
        };
        let ok_bypass = if let Some(b) = bypass {
            write_sz(hkey, "ProxyOverride", b)
        } else {
            delete_value(hkey, "ProxyOverride");
            true
        };
        unsafe {
            RegCloseKey(hkey);
        }
        notify_wininet();
        if ok_enable && ok_server && ok_bypass {
            Ok(())
        } else {
            Err("Failed to write Windows system proxy registry values".to_string())
        }
    }

    pub(super) fn set_autoconfig_url(value: Option<&str>) -> Result<(), String> {
        let sk = subkey();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, sk.as_ptr(), 0, KEY_WRITE, &mut hkey) };
        if st != ERROR_SUCCESS {
            return Err(format!("RegOpenKeyExW write failed: {st}"));
        }
        let ok = if let Some(v) = value {
            write_sz(hkey, "AutoConfigURL", v)
        } else {
            // Absence of AutoConfigURL is the normal state; deletion failure is not fatal.
            delete_value(hkey, "AutoConfigURL");
            true
        };
        unsafe {
            RegCloseKey(hkey);
        }
        notify_wininet();
        if ok {
            Ok(())
        } else {
            Err("Failed to update AutoConfigURL".to_string())
        }
    }

    /// Applies HotaruNet's manual HTTP/HTTPS proxy and clears any PAC URL that would
    /// otherwise take precedence over the manual proxy in WinINET.
    pub fn apply_manual_proxy(endpoint: &str) -> Result<(), String> {
        apply_proxy(1, Some(endpoint), Some(super::DEFAULT_BYPASS))?;
        set_autoconfig_url(None)?;
        // Read back to make sure no policy/redirector silently rejected the values.
        let (enabled, server, _) = read_current_proxy()?;
        if enabled != 1 || server.as_deref() != Some(endpoint) {
            return Err("Windows did not retain the HotaruNet system proxy settings".to_string());
        }
        Ok(())
    }

    pub fn restore_backup(backup: &ProxyBackup) -> Result<(), String> {
        apply_proxy(
            backup.prev_enable,
            backup.prev_server.as_deref(),
            backup.prev_override.as_deref(),
        )?;
        set_autoconfig_url(backup.prev_autoconfig_url.as_deref())
    }

    pub fn capture_backup() -> Result<ProxyBackup, String> {
        read_full_backup()
    }
}

#[cfg(not(windows))]
mod win_proxy {
    use std::process::Command;

    use crate::storage::{mutate_state, with_state, ProxyBackup};

    #[derive(Default, Clone)]
    struct LinuxProxyState {
        gnome_mode: Option<String>,
        gnome_http_host: Option<String>,
        gnome_http_port: Option<String>,
        gnome_https_host: Option<String>,
        gnome_https_port: Option<String>,
        gnome_ignore_hosts: Option<String>,
        kde_proxy_type: Option<String>,
        kde_http_proxy: Option<String>,
        kde_https_proxy: Option<String>,
        kde_noproxy: Option<String>,
    }

    fn has_gsettings() -> bool {
        Command::new("gsettings").arg("--version").output().is_ok()
    }

    fn gsettings_get(schema: &str, key: &str) -> Option<String> {
        let out = Command::new("gsettings")
            .args(["get", schema, key])
            .output()
            .ok()?;
        if !out.status.success() {
            return None;
        }
        Some(String::from_utf8_lossy(&out.stdout).trim().trim_matches('\'').to_string())
    }

    fn set_gsettings(args: &[&str]) -> Result<(), String> {
        let out = Command::new("gsettings")
            .args(args)
            .output()
            .map_err(|e| format!("gsettings unavailable: {e}"))?;
        if !out.status.success() {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            return Err(format!(
                "gsettings failed ({}): {}",
                args.join(" "),
                if err.is_empty() { "unknown error".to_string() } else { err }
            ));
        }
        Ok(())
    }

    fn run_kde_kread(args: &[&str]) -> Option<String> {
        for bin in ["kreadconfig6", "kreadconfig5"] {
            if let Ok(out) = Command::new(bin).args(args).output() {
                if out.status.success() {
                    return Some(String::from_utf8_lossy(&out.stdout).trim().to_string());
                }
            }
        }
        None
    }

    fn run_kde_kwrite(args: &[&str]) -> bool {
        for bin in ["kwriteconfig6", "kwriteconfig5"] {
            if let Ok(out) = Command::new(bin).args(args).output() {
                if out.status.success() {
                    return true;
                }
            }
        }
        false
    }

    fn kde_tool_available() -> bool {
        ["kwriteconfig6", "kwriteconfig5"]
            .iter()
            .any(|bin| Command::new(bin).arg("--help").output().is_ok())
    }

    fn run_kde_set_key(key: &str, value: Option<&str>) -> bool {
        match value {
            Some(v) => run_kde_kwrite(&[
                "--file", "kioslaverc", "--group", "Proxy Settings", "--key", key, v,
            ]),
            None => run_kde_kwrite(&[
                "--file",
                "kioslaverc",
                "--group",
                "Proxy Settings",
                "--key",
                key,
                "--delete",
            ]),
        }
    }

    fn has_gnome_proxy_schema() -> bool {
        has_gsettings() && gsettings_get("org.gnome.system.proxy", "mode").is_some()
    }

    fn non_empty(v: Option<String>) -> Option<String> {
        v.filter(|s| !s.trim().is_empty())
    }

    fn port_value(v: Option<String>) -> Option<String> {
        let raw = v?;
        let cleaned = raw
            .trim()
            .trim_start_matches("uint32")
            .trim()
            .trim_matches('\'')
            .to_string();
        if cleaned.is_empty() { None } else { Some(cleaned) }
    }

    fn read_linux_state() -> LinuxProxyState {
        let mut st = LinuxProxyState::default();
        if has_gsettings() {
            // Capture every field regardless of the current mode so restore can put back
            // the exact configuration after switching to manual and back.
            st.gnome_mode = non_empty(gsettings_get("org.gnome.system.proxy", "mode"));
            st.gnome_http_host = non_empty(gsettings_get("org.gnome.system.proxy.http", "host"));
            st.gnome_http_port = port_value(gsettings_get("org.gnome.system.proxy.http", "port"));
            st.gnome_https_host = non_empty(gsettings_get("org.gnome.system.proxy.https", "host"));
            st.gnome_https_port = port_value(gsettings_get("org.gnome.system.proxy.https", "port"));
            st.gnome_ignore_hosts = non_empty(gsettings_get("org.gnome.system.proxy", "ignore-hosts"));
        }
        st.kde_proxy_type = non_empty(run_kde_kread(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "ProxyType"]));
        st.kde_http_proxy = non_empty(run_kde_kread(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "httpProxy"]));
        st.kde_https_proxy = non_empty(run_kde_kread(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "httpsProxy"]));
        st.kde_noproxy = non_empty(run_kde_kread(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "NoProxyFor"]));
        st
    }

    fn is_manual_state(st: &LinuxProxyState) -> bool {
        let gnome_manual = st.gnome_mode.as_deref() == Some("manual");
        let kde_manual = st
            .kde_proxy_type
            .as_deref()
            .map(|v| !v.is_empty() && v != "0")
            .unwrap_or(false);
        gnome_manual || kde_manual
    }

    pub fn read_current_proxy() -> Result<(u32, Option<String>, Option<String>), String> {
        let st = read_linux_state();
        let enable = if st.gnome_mode.as_deref() == Some("manual") { 1 } else { 0 };
        let server = match (
            st.gnome_http_host.as_deref(),
            st.gnome_http_port.as_deref(),
        ) {
            (Some(h), Some(p)) if !h.is_empty() && p != "0" => Some(format!("{h}:{p}")),
            _ => st.kde_http_proxy.clone(),
        };
        Ok((enable, server, st.gnome_ignore_hosts.clone()))
    }

    pub fn capture_backup() -> Result<ProxyBackup, String> {
        let st = read_linux_state();
        let manual = is_manual_state(&st);
        let server = match (
            st.gnome_http_host.as_deref(),
            st.gnome_http_port.as_deref(),
        ) {
            (Some(h), Some(p)) if !h.is_empty() && p != "0" => Some(format!("{h}:{p}")),
            _ => st.kde_http_proxy.clone(),
        };
        Ok(ProxyBackup {
            active: true,
            prev_enable: if manual { 1 } else { 0 },
            prev_server: server,
            prev_override: st.gnome_ignore_hosts.clone(),
            prev_gnome_mode: st.gnome_mode,
            prev_gnome_http_host: st.gnome_http_host,
            prev_gnome_http_port: st.gnome_http_port,
            prev_gnome_https_host: st.gnome_https_host,
            prev_gnome_https_port: st.gnome_https_port,
            prev_gnome_ignore_hosts: st.gnome_ignore_hosts,
            prev_kde_proxy_type: st.kde_proxy_type,
            prev_kde_http_proxy: st.kde_http_proxy,
            prev_kde_https_proxy: st.kde_https_proxy,
            prev_kde_noproxy: st.kde_noproxy,
            linux_exact_fields: true,
            ..Default::default()
        })
    }

    fn apply_kde_proxy(enable: u32, host: &str, port: &str) -> bool {
        if enable == 0 {
            return run_kde_kwrite(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "ProxyType", "0"]);
        }
        let ep = format!("http://{host}:{port}");
        let ok1 = run_kde_kwrite(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "ProxyType", "1"]);
        let ok2 = run_kde_kwrite(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "httpProxy", &ep]);
        let ok3 = run_kde_kwrite(&["--file", "kioslaverc", "--group", "Proxy Settings", "--key", "httpsProxy", &ep]);
        let _ = run_kde_kwrite(&[
            "--file", "kioslaverc", "--group", "Proxy Settings", "--key", "NoProxyFor",
            "localhost,127.0.0.0/8,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16",
        ]);
        ok1 && ok2 && ok3
    }

    fn apply_gnome_manual(host: &str, port: &str) -> Result<(), String> {
        set_gsettings(&["set", "org.gnome.system.proxy", "mode", "manual"])?;
        set_gsettings(&["set", "org.gnome.system.proxy.http", "host", host])?;
        set_gsettings(&["set", "org.gnome.system.proxy.http", "port", port])?;
        set_gsettings(&["set", "org.gnome.system.proxy.https", "host", host])?;
        set_gsettings(&["set", "org.gnome.system.proxy.https", "port", port])?;
        set_gsettings(&[
            "set",
            "org.gnome.system.proxy",
            "ignore-hosts",
            "['localhost', '127.0.0.0/8', '::1', '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16']",
        ])?;
        Ok(())
    }

    pub fn apply_manual_proxy(endpoint: &str) -> Result<(), String> {
        let (host, port) = endpoint.rsplit_once(':').unwrap_or(("127.0.0.1", "10809"));
        let backup = with_state(|s| s.proxy_backup.clone());
        let mut gnome_ok = false;
        let mut gnome_err: Option<String> = None;
        if has_gnome_proxy_schema() {
            match apply_gnome_manual(host, port) {
                Ok(()) => {
                    gnome_ok = true;
                    mutate_state(|s| s.proxy_backup.gnome_applied = true);
                }
                Err(e) => {
                    // Undo any partial GNOME writes. If that also fails, keep the dirty flag
                    // so the outer rollback / next launch retries the restore.
                    if restore_gnome(&backup, false) != Some(true) {
                        mutate_state(|s| s.proxy_backup.gnome_applied = true);
                    }
                    gnome_err = Some(e);
                }
            }
        }
        let kde_ok = if kde_tool_available() {
            let ok = apply_kde_proxy(1, host, port);
            if ok {
                mutate_state(|s| s.proxy_backup.kde_applied = true);
            } else if restore_kde(&backup, false) != Some(true) {
                mutate_state(|s| s.proxy_backup.kde_applied = true);
            }
            ok
        } else {
            false
        };
        if gnome_ok || kde_ok {
            Ok(())
        } else {
            Err(format!(
                "Desktop system proxy requires working gsettings (GNOME) or kwriteconfig (KDE): {}. Use No Proxy mode instead",
                gnome_err.unwrap_or_else(|| "no supported desktop proxy tool responded".to_string())
            ))
        }
    }

    fn restore_gnome(backup: &ProxyBackup, legacy: bool) -> Option<bool> {
        if !has_gnome_proxy_schema() {
            return None;
        }
        let Some(mode) = backup.prev_gnome_mode.as_deref() else {
            if legacy {
                // Legacy backup (captured before Linux fields existed): the previous state
                // was not manual GNOME, so disable the proxy that HotaruNet installed.
                return Some(
                    set_gsettings(&["set", "org.gnome.system.proxy", "mode", "none"]).is_ok(),
                );
            }
            return None;
        };
        let mut ok = set_gsettings(&["set", "org.gnome.system.proxy", "mode", mode]).is_ok();
        if legacy && mode != "manual" {
            return Some(ok);
        }
        // Always write every field, using empty/0/[] when that slot was empty before,
        // so no HotaruNet host/port survives a restore of a partial manual proxy.
        let http_host = backup.prev_gnome_http_host.as_deref().unwrap_or("");
        let http_port = backup.prev_gnome_http_port.as_deref().unwrap_or("0");
        let https_host = backup.prev_gnome_https_host.as_deref().unwrap_or("");
        let https_port = backup.prev_gnome_https_port.as_deref().unwrap_or("0");
        let ignore_hosts = backup
            .prev_gnome_ignore_hosts
            .as_deref()
            .unwrap_or("[]");
        ok &= set_gsettings(&["set", "org.gnome.system.proxy.http", "host", http_host]).is_ok();
        ok &= set_gsettings(&["set", "org.gnome.system.proxy.http", "port", http_port]).is_ok();
        ok &= set_gsettings(&["set", "org.gnome.system.proxy.https", "host", https_host]).is_ok();
        ok &= set_gsettings(&["set", "org.gnome.system.proxy.https", "port", https_port]).is_ok();
        ok &= set_gsettings(&["set", "org.gnome.system.proxy", "ignore-hosts", ignore_hosts]).is_ok();
        Some(ok)
    }

    fn restore_kde(backup: &ProxyBackup, legacy: bool) -> Option<bool> {
        let had_capture = backup.prev_kde_proxy_type.is_some()
            || backup.prev_kde_http_proxy.is_some()
            || backup.prev_kde_https_proxy.is_some()
            || backup.prev_kde_noproxy.is_some();
        if legacy && !had_capture {
            // Legacy backup: only disable KDE proxy if kwriteconfig is actually available.
            let ok = apply_kde_proxy(0, "", "");
            return if ok { Some(true) } else { None };
        }
        if !kde_tool_available() {
            return None;
        }
        let proxy_type = backup.prev_kde_proxy_type.as_deref().unwrap_or("0");
        let mut ok = run_kde_set_key("ProxyType", Some(proxy_type));
        // Rewrite every key exactly; keys that did not exist before HotaruNet are deleted
        // so no HotaruNet proxy/no-proxy values remain in kioslaverc.
        ok &= run_kde_set_key("httpProxy", backup.prev_kde_http_proxy.as_deref());
        ok &= run_kde_set_key("httpsProxy", backup.prev_kde_https_proxy.as_deref());
        ok &= run_kde_set_key("NoProxyFor", backup.prev_kde_noproxy.as_deref());
        Some(ok)
    }

    pub fn restore_backup(backup: &ProxyBackup) -> Result<(), String> {
        if !backup.linux_exact_fields {
            let gnome = restore_gnome(backup, true);
            let kde = restore_kde(backup, true);
            if gnome == Some(true) || kde == Some(true) || (gnome.is_none() && kde.is_none()) {
                return Ok(());
            }
            return Err("Failed to restore previous desktop system proxy settings".to_string());
        }
        let mut ok = true;
        if backup.gnome_applied {
            ok &= restore_gnome(backup, false) == Some(true);
        }
        if backup.kde_applied {
            ok &= restore_kde(backup, false) == Some(true);
        }
        if ok {
            Ok(())
        } else {
            Err("Failed to restore previous desktop system proxy settings".to_string())
        }
    }
}

pub fn enable_system_proxy(http_port: u16) -> Result<(), String> {
    let already_active = with_state(|s| s.proxy_backup.active);
    if !already_active {
        // Capture the user's real prior configuration *before* touching anything. There is
        // no "stale local proxy" special case: a crash-recovery backup is already persisted
        // before apply, so any pre-existing 127.0.0.1 proxy belongs to the user.
        let backup = win_proxy::capture_backup()?;
        mutate_state(|s| s.proxy_backup = backup);
    }

    let endpoint = format!("127.0.0.1:{http_port}");
    let result = win_proxy::apply_manual_proxy(&endpoint);
    if let Err(e) = result {
        // Roll back immediately so a failed connect never leaves a half-applied proxy.
        let backup = with_state(|s| s.proxy_backup.clone());
        if backup.active && win_proxy::restore_backup(&backup).is_ok() {
            mutate_state(|s| s.proxy_backup = ProxyBackup::default());
        }
        return Err(e);
    }
    Ok(())
}

pub fn disable_system_proxy() -> Result<(), String> {
    let backup = with_state(|s| s.proxy_backup.clone());
    if backup.active {
        let res = win_proxy::restore_backup(&backup);
        if res.is_ok() {
            mutate_state(|s| s.proxy_backup = ProxyBackup::default());
        }
        res
    } else {
        // Never touch a proxy that HotaruNet did not install.
        Ok(())
    }
}

pub fn current_system_proxy() -> Result<(u32, Option<String>, Option<String>), String> {
    win_proxy::read_current_proxy()
}

pub fn recover_if_dirty() {
    let was_active = with_state(|s| s.proxy_backup.active);
    if was_active {
        let _ = disable_system_proxy();
    }
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    struct RegistryRestore {
        enable: u32,
        server: Option<String>,
        override_: Option<String>,
        autoconfig: Option<String>,
    }

    impl Drop for RegistryRestore {
        fn drop(&mut self) {
            let _ = win_proxy::apply_proxy(
                self.enable,
                self.server.as_deref(),
                self.override_.as_deref(),
            );
            let _ = win_proxy::set_autoconfig_url(self.autoconfig.as_deref());
            if with_state(|s| s.proxy_backup.active) {
                mutate_state(|s| s.proxy_backup = ProxyBackup::default());
            }
        }
    }

    #[test]
    fn system_proxy_roundtrip_clears_pac_and_preserves_existing_local_proxy() {
        let (enable, server, override_) = win_proxy::read_current_proxy().expect("read proxy");
        let _restore = RegistryRestore {
            enable,
            server,
            override_,
            autoconfig: win_proxy::read_autoconfig_url(),
        };
        // Make sure no leftover backup state interferes with this test.
        if with_state(|s| s.proxy_backup.active) {
            let _ = disable_system_proxy();
        }

        // 1. A PAC URL takes precedence over the manual proxy in WinINET; enable must clear it.
        win_proxy::apply_proxy(0, None, None).expect("clear proxy");
        win_proxy::set_autoconfig_url(Some("http://127.0.0.1:9/proxy.pac")).expect("set pac");
        enable_system_proxy(10999).expect("enable system proxy with pac");
        let (enabled, srv, _) = current_system_proxy().expect("read enabled");
        assert_eq!(enabled, 1);
        assert_eq!(srv.as_deref(), Some("127.0.0.1:10999"));
        assert_eq!(win_proxy::read_autoconfig_url(), None);
        disable_system_proxy().expect("disable system proxy");
        let (enabled, _, _) = current_system_proxy().expect("read restored");
        assert_eq!(enabled, 0);
        assert_eq!(
            win_proxy::read_autoconfig_url().as_deref(),
            Some("http://127.0.0.1:9/proxy.pac")
        );

        // 2. A pre-existing local proxy on 127.0.0.1 belongs to the user and must be restored.
        win_proxy::set_autoconfig_url(None).expect("clear pac");
        win_proxy::apply_proxy(1, Some("127.0.0.1:7890"), Some("localhost"))
            .expect("set user local proxy");
        enable_system_proxy(10809).expect("enable over user local proxy");
        let (enabled, srv, _) = current_system_proxy().expect("read during");
        assert_eq!(enabled, 1);
        assert_eq!(srv.as_deref(), Some("127.0.0.1:10809"));
        disable_system_proxy().expect("restore user local proxy");
        let (enabled, srv, bypass) = current_system_proxy().expect("read after");
        assert_eq!(enabled, 1);
        assert_eq!(srv.as_deref(), Some("127.0.0.1:7890"));
        assert_eq!(bypass.as_deref(), Some("localhost"));
    }
}
