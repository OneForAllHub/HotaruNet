//! Compile-time scrambled secret vault, Windows anti-tamper guard, and AES-256-GCM decryptor.

mod anti_tamper;

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::engine::general_purpose::{STANDARD, URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine;
use zeroize::{Zeroize, Zeroizing};

mod vault_gen {
    include!(concat!(env!("OUT_DIR"), "/vault_gen.rs"));
}

pub static BUNDLED_SUBSCRIPTION: &[u8] =
    include_bytes!(concat!(env!("OUT_DIR"), "/bundled_subscription.dat"));

pub const ID_AES_KEY: usize = 0;
pub const ID_SUB_URL: usize = 1;
pub const ID_FEED_SECRET: usize = 2;
pub const ID_MIRROR_RAW: usize = 3;
pub const ID_MIRROR_CDN: usize = 4;
pub const ID_MIRROR_CDN_MAIN: usize = 5;
pub const ID_APP_REPO: usize = 6;
pub const ID_APP_API: usize = 7;
pub const ID_APP_ISSUES: usize = 8;
pub const ID_APP_PRIVACY: usize = 9;
pub const ID_TELEMETRY_URL: usize = 10;
pub const ID_TELEMETRY_SECRET: usize = 11;

const GCM_NONCE_LEN: usize = 12;
const GCM_TAG_LEN: usize = 16;

#[inline(never)]
pub fn is_environment_compromised() -> bool {
    anti_tamper::is_environment_compromised()
}

#[inline(never)]
pub fn resolve_vault_bytes(id: usize) -> Option<Zeroizing<Vec<u8>>> {
    if id >= vault_gen::HOTARU_VAULT.len() || is_environment_compromised() {
        return None;
    }
    let entry = &vault_gen::HOTARU_VAULT[id];
    if entry.len == 0 || entry.len > 512 {
        return None;
    }
    let mut plain = Zeroizing::new(Vec::with_capacity(entry.len));
    for i in 0..entry.len {
        let s = entry
            .seed
            .wrapping_add((i as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15));
        let k = (((s ^ (s >> 27)).wrapping_mul(entry.mult as u64))
            .wrapping_add((i as u64).wrapping_mul(17))) as u8;
        let r = ((entry.rot as u32) + (i as u32)) % 7 + 1;
        plain.push((entry.data[i] ^ k).rotate_right(r));
    }
    Some(plain)
}

#[inline(never)]
pub fn resolve_vault_string(id: usize) -> Option<Zeroizing<String>> {
    let bytes = resolve_vault_bytes(id)?;
    String::from_utf8(bytes.to_vec()).ok().map(Zeroizing::new)
}

pub fn get_sub_url() -> Option<Zeroizing<String>> {
    resolve_vault_string(ID_SUB_URL)
}

pub fn get_feed_secret() -> Option<Zeroizing<String>> {
    resolve_vault_string(ID_FEED_SECRET)
}

pub fn get_feed_mirrors() -> Vec<Zeroizing<String>> {
    [ID_MIRROR_RAW, ID_MIRROR_CDN, ID_MIRROR_CDN_MAIN]
        .into_iter()
        .filter_map(resolve_vault_string)
        .filter(|s| !s.is_empty())
        .collect()
}

pub fn get_app_repo_url() -> String {
    resolve_vault_string(ID_APP_REPO)
        .map(|s| s.to_string())
        .unwrap_or_else(|| "https://github.com/OneForAllHub/HotaruNet".to_string())
}

pub fn get_app_api_url() -> Option<Zeroizing<String>> {
    resolve_vault_string(ID_APP_API)
}

pub fn get_telemetry_url() -> Option<Zeroizing<String>> {
    resolve_vault_string(ID_TELEMETRY_URL)
}

pub fn get_telemetry_secret() -> Option<Zeroizing<String>> {
    resolve_vault_string(ID_TELEMETRY_SECRET)
}

fn decode_b64_flexible(raw: &str) -> Option<Vec<u8>> {
    let compact: String = raw.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    if compact.is_empty() {
        return None;
    }
    STANDARD
        .decode(&compact)
        .or_else(|_| URL_SAFE.decode(&compact))
        .or_else(|_| URL_SAFE_NO_PAD.decode(&compact))
        .ok()
}

/// Decrypts AES-256-GCM feed payload (`12-byte nonce || ciphertext || 16-byte tag`).
/// Matches `HotaruCrypto.decryptSubscriptionPayload` in the Android client.
pub fn decrypt_subscription_payload(raw_text: &str) -> Option<Zeroizing<String>> {
    let trimmed = raw_text.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.contains("://") {
        return Some(Zeroizing::new(trimmed.to_string()));
    }
    if is_environment_compromised() {
        return None;
    }

    let encrypted = decode_b64_flexible(trimmed)?;
    if encrypted.len() <= GCM_NONCE_LEN + GCM_TAG_LEN {
        return None;
    }

    let key_bytes = resolve_vault_bytes(ID_AES_KEY)?;
    if key_bytes.len() != 32 {
        return None;
    }

    let cipher = Aes256Gcm::new_from_slice(&key_bytes).ok()?;
    let nonce = Nonce::from_slice(&encrypted[..GCM_NONCE_LEN]);
    let mut plaintext = cipher.decrypt(nonce, &encrypted[GCM_NONCE_LEN..]).ok()?;
    let res = String::from_utf8(plaintext.clone()).ok().map(Zeroizing::new);
    plaintext.zeroize();
    res
}

pub fn decrypt_subscription_bytes(raw_bytes: &[u8]) -> Option<Zeroizing<String>> {
    if let Ok(text) = std::str::from_utf8(raw_bytes) {
        if let Some(dec) = decrypt_subscription_payload(text) {
            return Some(dec);
        }
        if let Some(inner_b64_bytes) = decode_b64_flexible(text) {
            if let Ok(inner_str) = std::str::from_utf8(&inner_b64_bytes) {
                if let Some(dec) = decrypt_subscription_payload(inner_str) {
                    return Some(dec);
                }
                if inner_str.contains("://") {
                    return Some(Zeroizing::new(inner_str.to_string()));
                }
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use aes_gcm::aead::rand_core::{OsRng, RngCore};

    #[test]
    fn vault_resolves_expected_entries() {
        assert!(!is_environment_compromised());
        let aes = resolve_vault_bytes(ID_AES_KEY).expect("AES key");
        assert_eq!(aes.len(), 32);

        let sub = get_sub_url().expect("sub URL");
        assert!(sub.contains("cdn.jsdelivr.net") || sub.contains("raw.githubusercontent.com"));

        let feed_secret = get_feed_secret().expect("legacy feed slot");
        assert_eq!(feed_secret.as_str(), "public-cdn");

        let mirrors = get_feed_mirrors();
        assert_eq!(mirrors.len(), 3);
        assert!(mirrors[0].contains("raw.githubusercontent.com"));

        let telem_url = get_telemetry_url().expect("telemetry URL");
        assert!(telem_url.contains("supabase.co"));

        let telem_sec = get_telemetry_secret().expect("telemetry secret");
        assert_eq!(telem_sec.len(), 64);
    }

    #[test]
    fn tamper_override_blocks_vault_and_decryption() {
        anti_tamper::set_test_tamper_override(true);
        assert!(is_environment_compromised());
        assert!(resolve_vault_bytes(ID_AES_KEY).is_none());
        assert!(decrypt_subscription_payload("vless://test@1.1.1.1:443").is_some());
        assert!(decrypt_subscription_payload("AAAA").is_none());
        anti_tamper::set_test_tamper_override(false);
    }

    #[test]
    fn bundled_subscription_dat_decrypts_cleanly() {
        if BUNDLED_SUBSCRIPTION.starts_with(b"# Encrypted server bundle") {
            assert!(decrypt_subscription_bytes(BUNDLED_SUBSCRIPTION).is_none());
            return;
        }
        let plain = decrypt_subscription_bytes(BUNDLED_SUBSCRIPTION)
            .expect("bundled subscription.dat should decrypt");
        assert!(plain.contains("://"), "decrypted feed should contain URIs");
    }

    #[test]
    fn aes_gcm_roundtrip_with_vault_key() {
        let key = resolve_vault_bytes(ID_AES_KEY).unwrap();
        let cipher = Aes256Gcm::new_from_slice(&key).unwrap();
        let mut nonce_bytes = [0u8; 12];
        OsRng.fill_bytes(&mut nonce_bytes);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let msg = b"vless://uuid@example.com:443?security=reality#Test";
        let ct = cipher.encrypt(nonce, msg.as_ref()).unwrap();
        let mut blob = Vec::with_capacity(12 + ct.len());
        blob.extend_from_slice(&nonce_bytes);
        blob.extend_from_slice(&ct);
        let b64 = STANDARD.encode(blob);
        let dec = decrypt_subscription_payload(&b64).expect("roundtrip");
        assert_eq!(dec.as_str(), std::str::from_utf8(msg).unwrap());
    }
}
