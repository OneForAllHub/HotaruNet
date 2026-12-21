//! Windows HKCU System Proxy manager (`Internet Settings` + `InternetSetOptionW`).
//! Saves prior user proxy configuration into DPAPI storage and restores it cleanly
//! on disconnect, shutdown, or crash recovery.

use crate::storage::{mutate_state, with_state, ProxyBackup};

const DEFAULT_BYPASS: &str = "localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;192.168.*;<local>";

#[cfg(windows)]
mod win_proxy {
    use std::ffi::c_void;
    use std::ptr;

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

    pub fn apply_proxy(enable: u32, server: Option<&str>, bypass: Option<&str>) -> Result<(), String> {
        let sk = subkey();
        let mut hkey: Hkey = 0;
        let st = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, sk.as_ptr(), 0, KEY_WRITE, &mut hkey) };
        if st != ERROR_SUCCESS {
            return Err(format!("RegOpenKeyExW write failed: {st}"));
        }
        let ok = write_dword(hkey, "ProxyEnable", enable);
        if let Some(s) = server {
            write_sz(hkey, "ProxyServer", s);
        } else {
            delete_value(hkey, "ProxyServer");
        }
        if let Some(b) = bypass {
            write_sz(hkey, "ProxyOverride", b);
        } else {
            delete_value(hkey, "ProxyOverride");
        }
        unsafe {
            RegCloseKey(hkey);
        }
        notify_wininet();
        if ok {
            Ok(())
        } else {
            Err("Failed to set ProxyEnable".to_string())
        }
    }
}

#[cfg(not(windows))]
mod win_proxy {
    use std::process::Command;

    fn run_gsettings(args: &[&str]) -> Option<String> {
        let out = Command::new("gsettings").args(args).output().ok()?;
        if !out.status.success() {
            return None;
        }
        Some(String::from_utf8_lossy(&out.stdout).trim().trim_matches('\'').to_string())
    }

    pub fn read_current_proxy() -> Result<(u32, Option<String>, Option<String>), String> {
        let mode = match run_gsettings(&["get", "org.gnome.system.proxy", "mode"]) {
            Some(m) => m,
            None => return Ok((0, None, None)),
        };
        if mode != "manual" {
            return Ok((0, None, None));
        }
        let host = run_gsettings(&["get", "org.gnome.system.proxy.http", "host"]).unwrap_or_default();
        let port = run_gsettings(&["get", "org.gnome.system.proxy.http", "port"]).unwrap_or_default();
        let server = if !host.is_empty() && port != "0" && !port.is_empty() {
            Some(format!("{host}:{port}"))
        } else {
            None
        };
        Ok((1, server, None))
    }

    fn set_gsettings(args: &[&str]) -> Result<(), String> {
        let out = Command::new("gsettings")
            .args(args)
            .output()
            .map_err(|e| format!("Desktop system proxy requires gsettings (GNOME/GTK): {e}. Use No Proxy mode instead"))?;
        if !out.status.success() {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            return Err(format!(
                "gsettings failed ({}): {} — use No Proxy mode instead",
                args.join(" "),
                if err.is_empty() { "unknown error".to_string() } else { err }
            ));
        }
        Ok(())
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

    pub fn apply_proxy(enable: u32, server: Option<&str>, _bypass: Option<&str>) -> Result<(), String> {
        let has_gsettings = Command::new("gsettings").arg("--version").output().is_ok();
        let mut applied_any = false;
        if enable == 0 {
            if has_gsettings {
                let _ = set_gsettings(&["set", "org.gnome.system.proxy", "mode", "none"]);
                applied_any = true;
            }
            if apply_kde_proxy(0, "", "") {
                applied_any = true;
            }
            if !applied_any {
                return Err("Desktop system proxy requires gsettings (GNOME) or kwriteconfig (KDE); use No Proxy mode instead".to_string());
            }
            return Ok(());
        }
        let Some(ep) = server else {
            return Err("Missing proxy endpoint".to_string());
        };
        let (host, port) = ep.rsplit_once(':').unwrap_or(("127.0.0.1", "10809"));
        if has_gsettings {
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
            applied_any = true;
        }
        if apply_kde_proxy(1, host, port) {
            applied_any = true;
        }
        if !applied_any {
            return Err("Desktop system proxy requires gsettings (GNOME) or kwriteconfig (KDE); use No Proxy mode instead".to_string());
        }
        Ok(())
    }
}

pub fn enable_system_proxy(http_port: u16) -> Result<(), String> {
    let already_active = with_state(|s| s.proxy_backup.active);
    if !already_active {
        let (prev_enable, prev_server, prev_override) = win_proxy::read_current_proxy()?;
        // Avoid backing up our own loopback endpoint if a crash left it behind.
        let is_stale_hotaru = prev_server
            .as_deref()
            .map(|srv| srv.starts_with("127.0.0.1:"))
            .unwrap_or(false);
        let backup = if is_stale_hotaru {
            ProxyBackup {
                active: true,
                prev_enable: 0,
                prev_server: None,
                prev_override: None,
            }
        } else {
            ProxyBackup {
                active: true,
                prev_enable,
                prev_server,
                prev_override,
            }
        };
        mutate_state(|s| s.proxy_backup = backup);
    }

    let endpoint = format!("127.0.0.1:{http_port}");
    win_proxy::apply_proxy(1, Some(&endpoint), Some(DEFAULT_BYPASS))
}

pub fn disable_system_proxy() -> Result<(), String> {
    let backup = with_state(|s| s.proxy_backup.clone());
    if backup.active {
        let res = win_proxy::apply_proxy(
            backup.prev_enable,
            backup.prev_server.as_deref(),
            backup.prev_override.as_deref(),
        );
        mutate_state(|s| s.proxy_backup = ProxyBackup::default());
        res
    } else {
        // Still make sure no dangling Hotaru loopback proxy stays active.
        if let Ok((enable, server, _)) = win_proxy::read_current_proxy() {
            if enable == 1
                && server
                    .as_deref()
                    .map(|s| s.starts_with("127.0.0.1:"))
                    .unwrap_or(false)
            {
                return win_proxy::apply_proxy(0, None, None);
            }
        }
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
