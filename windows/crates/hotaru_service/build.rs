use std::env;
use std::fs;
use std::path::PathBuf;
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR"));
    let version = env::var("CARGO_PKG_VERSION").unwrap_or_else(|_| "2.3.48".to_string());
    let nums: Vec<u16> = version
        .split('.')
        .filter_map(|p| p.parse::<u16>().ok())
        .collect();
    let v0 = *nums.first().unwrap_or(&2);
    let v1 = *nums.get(1).unwrap_or(&3);
    let v2 = *nums.get(2).unwrap_or(&48);

    let rc_content = format!(
        r#"#pragma code_page(65001)
1 VERSIONINFO
FILEVERSION {v0},{v1},{v2},0
PRODUCTVERSION {v0},{v1},{v2},0
FILEOS 0x40004
FILETYPE 0x1
FILESUBTYPE 0x0
{{
  BLOCK "StringFileInfo"
  {{
    BLOCK "040904b0"
    {{
      VALUE "CompanyName", "OneForAllHub"
      VALUE "FileDescription", "HotaruNet Local Tunnel Service"
      VALUE "FileVersion", "{version}"
      VALUE "InternalName", "hotaru_service.exe"
      VALUE "LegalCopyright", "Copyright (C) OneForAllHub (GPL-3.0)"
      VALUE "OriginalFilename", "hotaru_service.exe"
      VALUE "ProductName", "HotaruNet"
      VALUE "ProductVersion", "{version}"
    }}
  }}
  BLOCK "VarFileInfo"
  {{
    VALUE "Translation", 0x0409, 0x04b0
  }}
}}
"#
    );

    let rc_path = out_dir.join("service_version.rc");
    fs::write(&rc_path, rc_content).expect("write service_version.rc");
    let obj_path = out_dir.join("service_version.o");

    if let Ok(status) = Command::new("windres")
        .args([
            rc_path.to_str().unwrap(),
            "-O",
            "coff",
            "-o",
            obj_path.to_str().unwrap(),
        ])
        .status()
    {
        if status.success() && obj_path.is_file() {
            println!("cargo:rustc-link-arg-bin=hotaru_service={}", obj_path.display());
        }
    }
}
