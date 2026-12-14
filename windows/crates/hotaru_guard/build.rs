use rand::Rng;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};

fn resolve_secret(manifest_dir: &Path, env_key: &str, secret_file: &str) -> String {
    println!("cargo:rerun-if-env-changed={env_key}");
    if let Ok(val) = env::var(env_key) {
        if !val.trim().is_empty() {
            return val.trim().to_string();
        }
    }
    let candidate = manifest_dir.join("../../../.secrets").join(secret_file);
    println!("cargo:rerun-if-changed={}", candidate.display());
    if let Ok(val) = fs::read_to_string(&candidate) {
        if !val.trim().is_empty() {
            return val.trim().to_string();
        }
    }
    panic!("{env_key} is required via environment variable or .secrets/{secret_file}");
}

fn decode_base64_strict(input: &str) -> Vec<u8> {
    let clean: String = input.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    assert!(clean.len() % 4 == 0 && !clean.is_empty(), "Invalid base64 AES key length");
    let val = |c: u8| -> Option<u8> {
        match c {
            b'A'..=b'Z' => Some(c - b'A'),
            b'a'..=b'z' => Some(c - b'a' + 26),
            b'0'..=b'9' => Some(c - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    };
    let bytes = clean.as_bytes();
    let mut out = Vec::with_capacity((bytes.len() / 4) * 3);
    for chunk in bytes.chunks_exact(4) {
        let a = val(chunk[0]).expect("Invalid base64 character");
        let b = val(chunk[1]).expect("Invalid base64 character");
        let c = if chunk[2] == b'=' { 0 } else { val(chunk[2]).expect("Invalid base64 character") };
        let d = if chunk[3] == b'=' { 0 } else { val(chunk[3]).expect("Invalid base64 character") };
        let triple = ((a as u32) << 18) | ((b as u32) << 12) | ((c as u32) << 6) | (d as u32);
        out.push((triple >> 16) as u8);
        if chunk[2] != b'=' {
            out.push((triple >> 8) as u8);
        }
        if chunk[3] != b'=' {
            out.push(triple as u8);
        }
    }
    out
}

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());

    let aes_key_b64 = resolve_secret(&manifest_dir, "HOTARU_AES_KEY", "aes_key.txt");
    let aes_key_bytes = decode_base64_strict(&aes_key_b64);
    assert_eq!(aes_key_bytes.len(), 32, "HOTARU_AES_KEY must decode to 32 bytes");

    let sub_url = resolve_secret(&manifest_dir, "HOTARU_SUB_URL", "sub_url.txt");
    let mirror_raw = resolve_secret(&manifest_dir, "HOTARU_MIRROR_RAW", "mirror_raw.txt");
    let mirror_cdn = resolve_secret(&manifest_dir, "HOTARU_MIRROR_CDN", "mirror_cdn.txt");
    let mirror_cdn_main = resolve_secret(&manifest_dir, "HOTARU_MIRROR_CDN_MAIN", "mirror_cdn_main.txt");
    let telemetry_url = resolve_secret(&manifest_dir, "HOTARU_TELEMETRY_URL", "telemetry_url.txt");
    let telemetry_secret = resolve_secret(&manifest_dir, "HOTARU_TELEMETRY_SECRET", "telemetry_secret.txt");

    let entries: Vec<Vec<u8>> = vec![
        aes_key_bytes,                                                                // 0: AES_KEY
        sub_url.into_bytes(),                                                         // 1: SUB_URL
        b"public-cdn".to_vec(),                                                       // 2: unused legacy slot
        mirror_raw.into_bytes(),                                                      // 3: MIRROR_RAW
        mirror_cdn.into_bytes(),                                                      // 4: MIRROR_CDN
        mirror_cdn_main.into_bytes(),                                                 // 5: MIRROR_CDN_MAIN
        b"https://github.com/OneForAllHub/HotaruNet".to_vec(),                        // 6: APP_REPO
        b"https://api.github.com/repos/OneForAllHub/HotaruNet/releases".to_vec(),     // 7: APP_API
        b"https://github.com/OneForAllHub/HotaruNet/issues".to_vec(),                 // 8: APP_ISSUES
        b"https://raw.githubusercontent.com/OneForAllHub/HotaruNet/main/PRIVACY.md".to_vec(), // 9: APP_PRIVACY
        telemetry_url.into_bytes(),                                                   // 10: TELEMETRY_URL
        telemetry_secret.into_bytes(),                                                // 11: TELEMETRY_SECRET
    ];

    let mut rng = rand::thread_rng();
    let mut out = String::new();
    out.push_str("pub struct HotaruVaultEntry {\n");
    out.push_str("    pub len: usize,\n");
    out.push_str("    pub rot: u8,\n");
    out.push_str("    pub mult: u8,\n");
    out.push_str("    pub seed: u64,\n");
    out.push_str("    pub data: &'static [u8],\n");
    out.push_str("}\n\n");

    let mut meta = Vec::new();
    for (id, plain) in entries.iter().enumerate() {
        let seed: u64 = rng.gen();
        let rot: u8 = rng.gen();
        let mult: u8 = ((rng.gen_range(0u8..127)) * 2) | 1;
        let enc: Vec<u8> = plain
            .iter()
            .enumerate()
            .map(|(i, &p)| {
                let r = ((rot as u32) + (i as u32)) % 7 + 1;
                let rot_byte = p.rotate_left(r);
                let s = seed.wrapping_add((i as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15));
                let k = (((s ^ (s >> 27)).wrapping_mul(mult as u64))
                    .wrapping_add((i as u64).wrapping_mul(17))) as u8;
                rot_byte ^ k
            })
            .collect();

        out.push_str(&format!("static VAULT_DATA_{id}: [u8; {}] = [", enc.len()));
        for (idx, b) in enc.iter().enumerate() {
            if idx > 0 {
                out.push(',');
            }
            out.push_str(&format!("0x{b:02x}"));
        }
        out.push_str("];\n");
        meta.push(format!(
            "HotaruVaultEntry {{ len: {}, rot: {rot}, mult: {mult}, seed: 0x{seed:016x}, data: &VAULT_DATA_{id} }}",
            plain.len()
        ));
    }

    out.push_str(&format!(
        "\npub static HOTARU_VAULT: [HotaruVaultEntry; {}] = [\n    {}\n];\n",
        entries.len(),
        meta.join(",\n    ")
    ));

    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    fs::write(out_dir.join("vault_gen.rs"), out).expect("write vault_gen.rs");

    let sub_candidates = [
        manifest_dir.join("../../../v2rayNG/V2rayNG/app/src/main/assets/subscription.dat"),
        manifest_dir.join("../../../V2rayNG/app/src/main/assets/subscription.dat"),
        manifest_dir.join("../../assets/subscription.dat"),
    ];
    let sub_src = sub_candidates
        .iter()
        .find(|p| p.exists())
        .expect("bundled subscription.dat not found in v2rayNG or V2rayNG assets");
    println!("cargo:rerun-if-changed={}", sub_src.display());
    fs::copy(sub_src, out_dir.join("bundled_subscription.dat"))
        .expect("copy bundled_subscription.dat into OUT_DIR");
}
