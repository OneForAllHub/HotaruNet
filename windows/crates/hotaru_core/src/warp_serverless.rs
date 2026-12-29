//! Built-in Serverless Cloudflare WARP (`AmneziaWG` obfuscated UDP, `MASQUE` HTTP/3 QUIC,
//! `MASQUE` HTTP/2-over-TCP, and `WARP-in-WARP` dialerProxy chaining) with real WireGuard
//! Handshake / QUIC Version Negotiation / TCP RTT endpoint scanning and rate-limit-safe caching.

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use rand::{Rng, RngCore};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::{TcpStream, UdpSocket};

use crate::config::{
    ConfigType, ProfileItem, DEFAULT_TCP_FRAGMENT_FINAL_MASK, DEFAULT_UDP_NOISE_FINAL_MASK,
};

/// Official Cloudflare WARP WireGuard server public key.
pub const CLOUDFLARE_WARP_PUBLIC_KEY: &str = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=";
const WARP_REG_URL: &str = "https://api.cloudflareclient.com/v0a2158/reg";
const WARP_CRED_TTL_MS: i64 = 30 * 24 * 60 * 60 * 1000;
const WARP_RATE_LIMIT_COOLDOWN_MS: i64 = 10 * 60 * 1000;

/// Pre-provisioned fallback WARP WireGuard credentials used when `api.cloudflareclient.com`
/// is DNS-poisoned, blocked, or rate-limited (HTTP 429).
const FALLBACK_WARP_PRIV_KEY: &str = "QLRIGCkOEK9cjH8rnKgzy3Mrz0DA0X5CM+4TU9FizHg=";
const FALLBACK_WARP_PUB_KEY: &str = "5fdt0ewe9+qnrIaw8P1NAjBUFGkVc+xIYkcNKUwsLSA=";
const FALLBACK_WARP_CLIENT_ID: &str = "aMjr";
const FALLBACK_WARP_IPV4: &str = "172.16.0.2/32";

/// Pre-provisioned ECDSA P-256 Cloudflare MASQUE (HTTP/3 & HTTP/2) fallback credentials.
const FALLBACK_MASQUE_PRIV_KEY: &str =
    "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgwFTHK6DYigD7pw1sE9SoVnslb4M20XfBxwMNoAol/26hRANCAAQtWfe10MgaoSIAXy+GSf5P3ifdQkjNFJ8TyJ9VVNIygK5O8FZaUmksh0XHDy6aEX1DVSBxjhpecmz5GGjQjiqv";
const FALLBACK_MASQUE_PEER_PUB_KEY: &str =
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIaU7MToJm9NKp8YfGxR6r+/h4mcG7SxI8tsW8OR1A5tv/zCzVbCRRh2t87/kxnP6lAy0lkr7qYwu+ox+k3dr6w==";
const FALLBACK_MASQUE_IPV4: &str = "172.16.0.2/32";

/// Curated Cloudflare WARP anycast endpoints across multiple /24 blocks and DPI-resilient UDP ports.
pub const WARP_AWG_ENDPOINTS: &[(&str, u16)] = &[
    ("162.159.192.1", 2408),
    ("162.159.192.7", 854),
    ("162.159.193.5", 4500),
    ("162.159.193.10", 859),
    ("162.159.195.8", 8854),
    ("162.159.195.12", 1701),
    ("188.114.96.3", 2408),
    ("188.114.97.4", 894),
    ("188.114.98.6", 908),
    ("188.114.99.7", 3138),
];

/// Curated Cloudflare MASQUE (HTTP/3 QUIC UDP) anycast endpoints.
pub const WARP_MASQUE_ENDPOINTS: &[(&str, u16)] = &[
    ("162.159.198.1", 443),
    ("162.159.198.2", 500),
    ("162.159.198.1", 4500),
    ("162.159.198.2", 1701),
    ("162.159.197.1", 443),
    ("162.159.198.2", 443),
];

/// Curated Cloudflare MASQUE (HTTP/2 over TCP 443) anycast endpoints for UDP-blocked networks.
pub const WARP_MASQUE_H2_ENDPOINTS: &[(&str, u16)] = &[
    ("162.159.198.1", 443),
    ("162.159.198.2", 443),
    ("162.159.197.1", 443),
];

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WarpCredentials {
    pub private_key_b64: String,
    pub public_key_b64: String,
    pub peer_public_key_b64: String,
    pub local_v4: String,
    pub reserved: [u8; 3],
    pub created_at_ms: i64,
}

#[derive(Default)]
struct WarpCacheState {
    creds: Option<WarpCredentials>,
    cooldown_until_ms: i64,
}

static WARP_CACHE: OnceLock<Mutex<WarpCacheState>> = OnceLock::new();

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

// --- Pure-Rust RFC 7748 Curve25519 (TweetNaCl Montgomery ladder) ---
type Fe = [i64; 16];

fn fe_carry(o: &mut Fe) {
    for i in 0..16 {
        o[i] += 1 << 16;
        let c = o[i] >> 16;
        let next = if i < 15 { i + 1 } else { 0 };
        o[next] += (c - 1) * if i == 15 { 38 } else { 1 };
        o[i] -= c << 16;
    }
}

fn fe_sel25519(p: &mut Fe, q: &mut Fe, b: i64) {
    let c = !(b - 1);
    for i in 0..16 {
        let t = c & (p[i] ^ q[i]);
        p[i] ^= t;
        q[i] ^= t;
    }
}

fn fe_pack(o: &mut [u8; 32], n: &Fe) {
    let mut t = *n;
    fe_carry(&mut t);
    fe_carry(&mut t);
    fe_carry(&mut t);
    let mut m: Fe = [0; 16];
    for _ in 0..2 {
        m[0] = t[0] - 0xffed;
        for i in 1..15 {
            m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1);
            m[i - 1] &= 0xffff;
        }
        m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
        let b = (m[15] >> 16) & 1;
        m[14] &= 0xffff;
        fe_sel25519(&mut t, &mut m, 1 - b);
    }
    for i in 0..16 {
        o[2 * i] = (t[i] & 0xff) as u8;
        o[2 * i + 1] = ((t[i] >> 8) & 0xff) as u8;
    }
}

fn fe_unpack(n: &[u8; 32]) -> Fe {
    let mut o: Fe = [0; 16];
    for i in 0..16 {
        o[i] = (n[2 * i] as i64) + ((n[2 * i + 1] as i64) << 8);
    }
    o[15] &= 0x7fff;
    o
}

fn fe_add(a: &Fe, b: &Fe) -> Fe {
    let mut o = [0i64; 16];
    for i in 0..16 {
        o[i] = a[i] + b[i];
    }
    o
}

fn fe_sub(a: &Fe, b: &Fe) -> Fe {
    let mut o = [0i64; 16];
    for i in 0..16 {
        o[i] = a[i] - b[i];
    }
    o
}

fn fe_mul(a: &Fe, b: &Fe) -> Fe {
    let mut t = [0i64; 31];
    for i in 0..16 {
        for j in 0..16 {
            t[i + j] += a[i] * b[j];
        }
    }
    for i in 0..15 {
        t[i] += 38 * t[i + 16];
    }
    let mut o = [0i64; 16];
    o.copy_from_slice(&t[..16]);
    fe_carry(&mut o);
    fe_carry(&mut o);
    o
}

fn fe_sq(a: &Fe) -> Fe {
    fe_mul(a, a)
}

fn fe_inv(i: &Fe) -> Fe {
    let mut c = *i;
    for a in (0..=253).rev() {
        c = fe_sq(&c);
        if a != 2 && a != 4 {
            c = fe_mul(&c, i);
        }
    }
    c
}

/// Compute X25519 scalar multiplication `scalar * point` per RFC 7748.
pub fn x25519_scalarmult(scalar: &[u8; 32], point: &[u8; 32]) -> [u8; 32] {
    let mut z = *scalar;
    z[0] &= 248;
    z[31] = (z[31] & 127) | 64;

    let x = fe_unpack(point);
    let mut a: Fe = [0; 16];
    let mut b = x;
    let mut c: Fe = [0; 16];
    let mut d: Fe = [0; 16];
    a[0] = 1;
    d[0] = 1;
    let mut c121665: Fe = [0; 16];
    c121665[0] = 0xdb41;
    c121665[1] = 1;

    for i in (0..=254).rev() {
        let r = ((z[i >> 3] >> (i & 7)) & 1) as i64;
        fe_sel25519(&mut a, &mut b, r);
        fe_sel25519(&mut c, &mut d, r);
        let e = fe_add(&a, &c);
        a = fe_sub(&a, &c);
        c = fe_add(&b, &d);
        b = fe_sub(&b, &d);
        d = fe_sq(&e);
        let f = fe_sq(&a);
        a = fe_mul(&c, &a);
        c = fe_mul(&b, &e);
        let e2 = fe_add(&a, &c);
        a = fe_sub(&a, &c);
        b = fe_sq(&a);
        c = fe_sub(&d, &f);
        a = fe_mul(&c, &c121665);
        a = fe_add(&a, &d);
        c = fe_mul(&c, &a);
        a = fe_mul(&d, &f);
        d = fe_mul(&b, &x);
        b = fe_sq(&e2);
        fe_sel25519(&mut a, &mut b, r);
        fe_sel25519(&mut c, &mut d, r);
    }
    let inv_c = fe_inv(&c);
    let res = fe_mul(&a, &inv_c);
    let mut out = [0u8; 32];
    fe_pack(&mut out, &res);
    out
}

pub fn generate_x25519_keypair() -> (String, String) {
    let mut secret = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut secret);
    let mut base = [0u8; 32];
    base[0] = 9;
    let public = x25519_scalarmult(&secret, &base);
    (STANDARD.encode(secret), STANDARD.encode(public))
}

// --- Pure-Rust RFC 7693 BLAKE2s (used by WireGuard Noise_IKpsk2 & MAC1) ---
const BLAKE2S_IV: [u32; 8] = [
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
];

const BLAKE2S_SIGMA: [[usize; 16]; 10] = [
    [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15],
    [14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3],
    [11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4],
    [7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8],
    [9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13],
    [2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9],
    [12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11],
    [13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10],
    [6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5],
    [10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0],
];

fn blake2s_compress(h: &mut [u32; 8], block: &[u8; 64], t: u64, last: bool) {
    let mut m = [0u32; 16];
    for i in 0..16 {
        m[i] = u32::from_le_bytes([
            block[4 * i],
            block[4 * i + 1],
            block[4 * i + 2],
            block[4 * i + 3],
        ]);
    }
    let mut v = [0u32; 16];
    v[..8].copy_from_slice(h);
    v[8..16].copy_from_slice(&BLAKE2S_IV);
    v[12] ^= t as u32;
    v[13] ^= (t >> 32) as u32;
    if last {
        v[14] = !v[14];
    }

    #[inline(always)]
    fn g(v: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize, x: u32, y: u32) {
        v[a] = v[a].wrapping_add(v[b]).wrapping_add(x);
        v[d] = (v[d] ^ v[a]).rotate_right(16);
        v[c] = v[c].wrapping_add(v[d]);
        v[b] = (v[b] ^ v[c]).rotate_right(12);
        v[a] = v[a].wrapping_add(v[b]).wrapping_add(y);
        v[d] = (v[d] ^ v[a]).rotate_right(8);
        v[c] = v[c].wrapping_add(v[d]);
        v[b] = (v[b] ^ v[c]).rotate_right(7);
    }

    for s in &BLAKE2S_SIGMA {
        g(&mut v, 0, 4, 8, 12, m[s[0]], m[s[1]]);
        g(&mut v, 1, 5, 9, 13, m[s[2]], m[s[3]]);
        g(&mut v, 2, 6, 10, 14, m[s[4]], m[s[5]]);
        g(&mut v, 3, 7, 11, 15, m[s[6]], m[s[7]]);
        g(&mut v, 0, 5, 10, 15, m[s[8]], m[s[9]]);
        g(&mut v, 1, 6, 11, 12, m[s[10]], m[s[11]]);
        g(&mut v, 2, 7, 8, 13, m[s[12]], m[s[13]]);
        g(&mut v, 3, 4, 9, 14, m[s[14]], m[s[15]]);
    }
    for i in 0..8 {
        h[i] ^= v[i] ^ v[i + 8];
    }
}

pub fn blake2s(key: &[u8], data: &[u8], out_len: usize) -> Vec<u8> {
    let mut h = BLAKE2S_IV;
    h[0] ^= 0x01010000 ^ ((key.len() as u32) << 8) ^ (out_len as u32);
    let mut buf = [0u8; 64];
    let mut buflen = 0usize;
    let mut t = 0u64;

    if !key.is_empty() {
        let klen = key.len().min(32);
        buf[..klen].copy_from_slice(&key[..klen]);
        buflen = 64;
    }

    for &b in data {
        if buflen == 64 {
            t += 64;
            blake2s_compress(&mut h, &buf, t, false);
            buflen = 0;
        }
        buf[buflen] = b;
        buflen += 1;
    }
    t += buflen as u64;
    for byte in &mut buf[buflen..64] {
        *byte = 0;
    }
    blake2s_compress(&mut h, &buf, t, true);

    let mut out = vec![0u8; out_len];
    for (i, chunk) in out.chunks_mut(4).enumerate() {
        let le = h[i].to_le_bytes();
        chunk.copy_from_slice(&le[..chunk.len()]);
    }
    out
}

fn blake2s_256(data: &[u8]) -> [u8; 32] {
    let v = blake2s(&[], data, 32);
    let mut out = [0u8; 32];
    out.copy_from_slice(&v);
    out
}

fn blake2s_256_2(a: &[u8], b: &[u8]) -> [u8; 32] {
    let mut combined = Vec::with_capacity(a.len() + b.len());
    combined.extend_from_slice(a);
    combined.extend_from_slice(b);
    blake2s_256(&combined)
}

fn hmac_blake2s(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut k_pad = [0u8; 64];
    if key.len() > 64 {
        let h = blake2s_256(key);
        k_pad[..32].copy_from_slice(&h);
    } else {
        k_pad[..key.len()].copy_from_slice(key);
    }
    let mut ipad = [0x36u8; 64];
    let mut opad = [0x5cu8; 64];
    for i in 0..64 {
        ipad[i] ^= k_pad[i];
        opad[i] ^= k_pad[i];
    }
    let inner = blake2s_256_2(&ipad, data);
    blake2s_256_2(&opad, &inner)
}

fn wg_kdf1(key: &[u8; 32], input: &[u8]) -> [u8; 32] {
    let t0 = hmac_blake2s(key, input);
    hmac_blake2s(&t0, &[0x01])
}

fn wg_kdf2(key: &[u8; 32], input: &[u8]) -> ([u8; 32], [u8; 32]) {
    let t0 = hmac_blake2s(key, input);
    let t1 = hmac_blake2s(&t0, &[0x01]);
    let mut m2 = [0u8; 33];
    m2[..32].copy_from_slice(&t1);
    m2[32] = 0x02;
    let t2 = hmac_blake2s(&t0, &m2);
    (t1, t2)
}

// --- Pure-Rust RFC 8439 ChaCha20-Poly1305 AEAD ---
fn chacha20_block(key: &[u8; 32], counter: u32, nonce: &[u8; 12]) -> [u8; 64] {
    let mut state = [0u32; 16];
    state[0] = 0x61707865;
    state[1] = 0x3320646e;
    state[2] = 0x79622d32;
    state[3] = 0x6b206574;
    for i in 0..8 {
        state[4 + i] = u32::from_le_bytes([
            key[4 * i],
            key[4 * i + 1],
            key[4 * i + 2],
            key[4 * i + 3],
        ]);
    }
    state[12] = counter;
    state[13] = u32::from_le_bytes([nonce[0], nonce[1], nonce[2], nonce[3]]);
    state[14] = u32::from_le_bytes([nonce[4], nonce[5], nonce[6], nonce[7]]);
    state[15] = u32::from_le_bytes([nonce[8], nonce[9], nonce[10], nonce[11]]);

    let mut w = state;
    #[inline(always)]
    fn qr(x: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
        x[a] = x[a].wrapping_add(x[b]);
        x[d] = (x[d] ^ x[a]).rotate_left(16);
        x[c] = x[c].wrapping_add(x[d]);
        x[b] = (x[b] ^ x[c]).rotate_left(12);
        x[a] = x[a].wrapping_add(x[b]);
        x[d] = (x[d] ^ x[a]).rotate_left(8);
        x[c] = x[c].wrapping_add(x[d]);
        x[b] = (x[b] ^ x[c]).rotate_left(7);
    }
    for _ in 0..10 {
        qr(&mut w, 0, 4, 8, 12);
        qr(&mut w, 1, 5, 9, 13);
        qr(&mut w, 2, 6, 10, 14);
        qr(&mut w, 3, 7, 11, 15);
        qr(&mut w, 0, 5, 10, 15);
        qr(&mut w, 1, 6, 11, 12);
        qr(&mut w, 2, 7, 8, 13);
        qr(&mut w, 3, 4, 9, 14);
    }
    let mut out = [0u8; 64];
    for i in 0..16 {
        let le = w[i].wrapping_add(state[i]).to_le_bytes();
        out[4 * i..4 * i + 4].copy_from_slice(&le);
    }
    out
}

fn poly1305_mac(key: &[u8; 32], msg: &[u8]) -> [u8; 16] {
    let mut r_bytes = [0u8; 16];
    r_bytes.copy_from_slice(&key[..16]);
    r_bytes[3] &= 15;
    r_bytes[7] &= 15;
    r_bytes[11] &= 15;
    r_bytes[15] &= 15;
    r_bytes[4] &= 252;
    r_bytes[8] &= 252;
    r_bytes[12] &= 252;

    let r0 = u32::from_le_bytes([r_bytes[0], r_bytes[1], r_bytes[2], r_bytes[3]]) as u64 & 0x03ff_ffff;
    let r1 = (u32::from_le_bytes([r_bytes[3], r_bytes[4], r_bytes[5], r_bytes[6]]) >> 2) as u64 & 0x03ff_ff03;
    let r2 = (u32::from_le_bytes([r_bytes[6], r_bytes[7], r_bytes[8], r_bytes[9]]) >> 4) as u64 & 0x03ff_c0ff;
    let r3 = (u32::from_le_bytes([r_bytes[9], r_bytes[10], r_bytes[11], r_bytes[12]]) >> 6) as u64 & 0x03f0_3fff;
    let r4 = (u32::from_le_bytes([r_bytes[12], r_bytes[13], r_bytes[14], r_bytes[15]]) >> 8) as u64 & 0x000f_ffff;

    let s1 = r1 * 5;
    let s2 = r2 * 5;
    let s3 = r3 * 5;
    let s4 = r4 * 5;

    let (mut h0, mut h1, mut h2, mut h3, mut h4) = (0u64, 0u64, 0u64, 0u64, 0u64);

    for chunk in msg.chunks(16) {
        let mut block = [0u8; 17];
        block[..chunk.len()].copy_from_slice(chunk);
        block[chunk.len()] = 1;

        h0 += u32::from_le_bytes([block[0], block[1], block[2], block[3]]) as u64 & 0x03ff_ffff;
        h1 += (u32::from_le_bytes([block[3], block[4], block[5], block[6]]) >> 2) as u64 & 0x03ff_ffff;
        h2 += (u32::from_le_bytes([block[6], block[7], block[8], block[9]]) >> 4) as u64 & 0x03ff_ffff;
        h3 += (u32::from_le_bytes([block[9], block[10], block[11], block[12]]) >> 6) as u64 & 0x03ff_ffff;
        h4 += ((u32::from_le_bytes([block[12], block[13], block[14], block[15]]) >> 8) as u64)
            | ((block[16] as u64) << 24);

        let d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1;
        let mut d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2;
        let mut d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3;
        let mut d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4;
        let mut d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0;

        let mut c = d0 >> 26;
        h0 = d0 & 0x03ff_ffff;
        d1 += c;
        c = d1 >> 26;
        h1 = d1 & 0x03ff_ffff;
        d2 += c;
        c = d2 >> 26;
        h2 = d2 & 0x03ff_ffff;
        d3 += c;
        c = d3 >> 26;
        h3 = d3 & 0x03ff_ffff;
        d4 += c;
        c = d4 >> 26;
        h4 = d4 & 0x03ff_ffff;
        h0 += c * 5;
        c = h0 >> 26;
        h0 &= 0x03ff_ffff;
        h1 += c;
    }

    let mut c = h1 >> 26;
    h1 &= 0x03ff_ffff;
    h2 += c;
    c = h2 >> 26;
    h2 &= 0x03ff_ffff;
    h3 += c;
    c = h3 >> 26;
    h3 &= 0x03ff_ffff;
    h4 += c;
    c = h4 >> 26;
    h4 &= 0x03ff_ffff;
    h0 += c * 5;
    c = h0 >> 26;
    h0 &= 0x03ff_ffff;
    h1 += c;

    let mut g0 = h0.wrapping_add(5);
    c = g0 >> 26;
    g0 &= 0x03ff_ffff;
    let mut g1 = h1.wrapping_add(c);
    c = g1 >> 26;
    g1 &= 0x03ff_ffff;
    let mut g2 = h2.wrapping_add(c);
    c = g2 >> 26;
    g2 &= 0x03ff_ffff;
    let mut g3 = h3.wrapping_add(c);
    c = g3 >> 26;
    g3 &= 0x03ff_ffff;
    let g4 = h4.wrapping_add(c).wrapping_sub(1 << 26);

    let mask = (g4 >> 63).wrapping_sub(1);
    g0 &= mask;
    g1 &= mask;
    g2 &= mask;
    g3 &= mask;
    let g4_m = g4 & mask;
    let nmask = !mask;
    h0 = (h0 & nmask) | g0;
    h1 = (h1 & nmask) | g1;
    h2 = (h2 & nmask) | g2;
    h3 = (h3 & nmask) | g3;
    h4 = (h4 & nmask) | g4_m;

    let f0 = (h0 | (h1 << 26)) & 0xffff_ffff;
    let f1 = ((h1 >> 6) | (h2 << 20)) & 0xffff_ffff;
    let f2 = ((h2 >> 12) | (h3 << 14)) & 0xffff_ffff;
    let f3 = ((h3 >> 18) | (h4 << 8)) & 0xffff_ffff;

    let s0 = u32::from_le_bytes([key[16], key[17], key[18], key[19]]) as u64;
    let s1_k = u32::from_le_bytes([key[20], key[21], key[22], key[23]]) as u64;
    let s2_k = u32::from_le_bytes([key[24], key[25], key[26], key[27]]) as u64;
    let s3_k = u32::from_le_bytes([key[28], key[29], key[30], key[31]]) as u64;

    let mut acc = f0 + s0;
    let out0 = acc as u32;
    acc = f1 + s1_k + (acc >> 32);
    let out1 = acc as u32;
    acc = f2 + s2_k + (acc >> 32);
    let out2 = acc as u32;
    acc = f3 + s3_k + (acc >> 32);
    let out3 = acc as u32;

    let mut tag = [0u8; 16];
    tag[0..4].copy_from_slice(&out0.to_le_bytes());
    tag[4..8].copy_from_slice(&out1.to_le_bytes());
    tag[8..12].copy_from_slice(&out2.to_le_bytes());
    tag[12..16].copy_from_slice(&out3.to_le_bytes());
    tag
}

pub fn chacha20_poly1305_encrypt(
    key: &[u8; 32],
    nonce: &[u8; 12],
    plaintext: &[u8],
    aad: &[u8],
) -> Vec<u8> {
    let poly_block = chacha20_block(key, 0, nonce);
    let mut poly_key = [0u8; 32];
    poly_key.copy_from_slice(&poly_block[..32]);

    let mut ciphertext = Vec::with_capacity(plaintext.len() + 16);
    for (idx, chunk) in plaintext.chunks(64).enumerate() {
        let ks = chacha20_block(key, (idx as u32) + 1, nonce);
        for (i, &b) in chunk.iter().enumerate() {
            ciphertext.push(b ^ ks[i]);
        }
    }

    let mut mac_data = Vec::with_capacity(aad.len() + ciphertext.len() + 48);
    mac_data.extend_from_slice(aad);
    let aad_pad = (16 - (aad.len() % 16)) % 16;
    mac_data.extend(std::iter::repeat(0u8).take(aad_pad));
    mac_data.extend_from_slice(&ciphertext);
    let ct_pad = (16 - (ciphertext.len() % 16)) % 16;
    mac_data.extend(std::iter::repeat(0u8).take(ct_pad));
    mac_data.extend_from_slice(&(aad.len() as u64).to_le_bytes());
    mac_data.extend_from_slice(&(ciphertext.len() as u64).to_le_bytes());

    let tag = poly1305_mac(&poly_key, &mac_data);
    ciphertext.extend_from_slice(&tag);
    ciphertext
}

/// Build a real 148-byte WireGuard Noise_IKpsk2 Handshake Initiation packet with
/// Cloudflare `reserved` routing tag and valid `MAC1`, so any live Cloudflare WARP
/// endpoint replies with a 92-byte Type 2 Handshake Response (or 64-byte Cookie Reply).
pub fn build_wg_handshake_initiation(creds: &WarpCredentials) -> Option<[u8; 148]> {
    let priv_vec = STANDARD.decode(creds.private_key_b64.trim()).ok()?;
    let peer_vec = STANDARD.decode(creds.peer_public_key_b64.trim()).ok()?;
    if priv_vec.len() != 32 || peer_vec.len() != 32 {
        return None;
    }
    let mut client_priv = [0u8; 32];
    client_priv.copy_from_slice(&priv_vec);
    let mut peer_pub = [0u8; 32];
    peer_pub.copy_from_slice(&peer_vec);

    let mut base = [0u8; 32];
    base[0] = 9;
    let client_pub = x25519_scalarmult(&client_priv, &base);

    let mut eph_priv = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut eph_priv);
    let eph_pub = x25519_scalarmult(&eph_priv, &base);

    let construction = b"Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s";
    let identifier = b"WireGuard v1 zx2c4 Jason@zx2c4.com";
    let label_mac1 = b"mac1----";

    let c = blake2s_256(construction);
    let h = blake2s_256_2(&c, identifier);
    let h = blake2s_256_2(&h, &peer_pub);

    let c = wg_kdf1(&c, &eph_pub);
    let h = blake2s_256_2(&h, &eph_pub);

    let dh_es = x25519_scalarmult(&eph_priv, &peer_pub);
    let (c, k1) = wg_kdf2(&c, &dh_es);
    let zero_nonce = [0u8; 12];
    let enc_static = chacha20_poly1305_encrypt(&k1, &zero_nonce, &client_pub, &h);
    let h = blake2s_256_2(&h, &enc_static);

    let dh_ss = x25519_scalarmult(&client_priv, &peer_pub);
    let (_c, k2) = wg_kdf2(&c, &dh_ss);

    // TAI64N timestamp (12 bytes): 64-bit seconds since 1970 + 2^62, 32-bit nanoseconds
    let dur = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default();
    let tai_secs = dur.as_secs().wrapping_add(0x4000_0000_0000_000a);
    let tai_nanos = dur.subsec_nanos();
    let mut tai64n = [0u8; 12];
    tai64n[0..8].copy_from_slice(&tai_secs.to_be_bytes());
    tai64n[8..12].copy_from_slice(&tai_nanos.to_be_bytes());
    let enc_ts = chacha20_poly1305_encrypt(&k2, &zero_nonce, &tai64n, &h);

    let mut pkt = [0u8; 148];
    pkt[0] = 0x01; // Message Type 1: Handshake Initiation (reserved zeroed during MAC1)
    let sender_idx: u32 = rand::random();
    pkt[4..8].copy_from_slice(&sender_idx.to_le_bytes());
    pkt[8..40].copy_from_slice(&eph_pub);
    pkt[40..88].copy_from_slice(&enc_static);
    pkt[88..116].copy_from_slice(&enc_ts);

    let mac1_key = blake2s_256_2(label_mac1, &peer_pub);
    let mac1 = blake2s(&mac1_key, &pkt[0..116], 16);
    pkt[116..132].copy_from_slice(&mac1);
    // Stamp Cloudflare WARP 3-byte routing tag after MAC1 calculation (matches wireguard-go/xray).
    pkt[1] = creds.reserved[0];
    pkt[2] = creds.reserved[1];
    pkt[3] = creds.reserved[2];
    // pkt[132..148] = mac2 (zeros)
    Some(pkt)
}

/// Build a 1200-byte RFC 9000 QUIC GREASE Version Negotiation probe packet.
/// Any live QUIC / MASQUE HTTP/3 server immediately replies with a Version Negotiation packet
/// (`first_byte & 0x80 != 0`, version `0x00000000`).
pub fn build_quic_version_probe() -> [u8; 1200] {
    let mut pkt = [0u8; 1200];
    pkt[0] = 0xc0; // Long header, Initial
    pkt[1..5].copy_from_slice(&[0x0a, 0x0a, 0x0a, 0x0a]); // GREASE version
    pkt[5] = 8; // DCID len
    rand::thread_rng().fill_bytes(&mut pkt[6..14]);
    pkt[14] = 8; // SCID len
    rand::thread_rng().fill_bytes(&mut pkt[15..23]);
    pkt
}

pub fn is_valid_quic_vn_response(buf: &[u8]) -> bool {
    buf.len() >= 15 && (buf[0] & 0x80) != 0 && buf[1..5] == [0x00, 0x00, 0x00, 0x00]
}

/// Decode Cloudflare `client_id` base64 into the 3-byte WireGuard `reserved` routing tag.
pub fn decode_warp_reserved(client_id_b64: &str) -> [u8; 3] {
    if let Ok(bytes) = STANDARD.decode(client_id_b64.trim()) {
        if bytes.len() >= 3 {
            return [bytes[0], bytes[1], bytes[2]];
        }
    }
    [0, 0, 0]
}

const WARP_SCOUT_CIDR_PREFIXES: &[&str] = &[
    "162.159.192",
    "162.159.193",
    "162.159.195",
    "162.159.197",
    "162.159.198",
    "188.114.96",
    "188.114.97",
    "188.114.98",
    "188.114.99",
];

const WARP_SCOUT_PORTS: &[u16] = &[
    500, 854, 859, 864, 878, 880, 890, 891, 894, 903, 908, 928, 934, 939, 942, 943, 945, 946, 955,
    968, 987, 988, 1002, 1010, 1014, 1018, 1070, 1074, 1180, 1387, 1701, 1843, 2371, 2408, 2506,
    3138, 3476, 3581, 3854, 4177, 4198, 4233, 4500, 5279, 5956, 7103, 7152, 7156, 7281, 7559, 8319,
    8742, 8854, 8886,
];

/// Generate randomized Cloudflare WARP Scout Clean-IP + multi-port candidates across all
/// 9 WARP Anycast /24 prefixes and 54 official UDP ports, appended after proven `base` endpoints.
pub fn generate_warp_scout_candidates(
    base: &[(&str, u16)],
    extra_count: usize,
) -> Vec<(String, u16)> {
    let mut out: Vec<(String, u16)> = base.iter().map(|&(h, p)| (h.to_string(), p)).collect();
    let mut rng = rand::thread_rng();
    let target_len = out.len() + extra_count;
    let mut attempts = 0usize;
    while out.len() < target_len && attempts < extra_count.saturating_mul(4) {
        attempts += 1;
        let prefix = WARP_SCOUT_CIDR_PREFIXES[rng.gen_range(0..WARP_SCOUT_CIDR_PREFIXES.len())];
        let last_octet: u8 = rng.gen_range(1..=254);
        let port = WARP_SCOUT_PORTS[rng.gen_range(0..WARP_SCOUT_PORTS.len())];
        let cand = (format!("{prefix}.{last_octet}"), port);
        if !out.contains(&cand) {
            out.push(cand);
        }
    }
    out
}

/// Real parallel WARP Scout (Clean-IP CIDR + Multi-Port WireGuard Handshake RTT scanner).
/// Sends genuine 148-byte Noise_IKpsk2 Handshake Initiations (with MAC1) across proven +
/// randomized Cloudflare Anycast CIDR/port pairs and ranks responders by real RTT.
pub async fn scan_best_warp_endpoints(
    candidates: &[(&str, u16)],
    limit: usize,
) -> Vec<(String, u16, u64)> {
    let creds = ensure_warp_credentials(false)
        .await
        .unwrap_or_else(fallback_warp_credentials);
    scan_best_warp_endpoints_with_creds(candidates, limit, &creds).await
}

pub async fn scan_best_warp_endpoints_with_creds(
    candidates: &[(&str, u16)],
    limit: usize,
    creds: &WarpCredentials,
) -> Vec<(String, u16, u64)> {
    let scout_pool = generate_warp_scout_candidates(candidates, 36);
    let mut handles = Vec::with_capacity(scout_pool.len());
    for (h, port) in scout_pool {
        let creds_clone = creds.clone();
        handles.push(tokio::spawn(async move {
            let Ok(ip) = h.parse::<Ipv4Addr>() else {
                return None;
            };
            let target = SocketAddr::new(IpAddr::V4(ip), port);
            let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
                return None;
            };
            if sock.connect(target).await.is_err() {
                return None;
            }
            let pkt = build_wg_handshake_initiation(&creds_clone)?;
            let t0 = Instant::now();
            if tokio::time::timeout(Duration::from_millis(600), sock.send(&pkt))
                .await
                .is_err()
            {
                return None;
            }
            let mut resp = [0u8; 256];
            match tokio::time::timeout(Duration::from_millis(1400), sock.recv(&mut resp)).await {
                Ok(Ok(n)) if (n >= 92 && resp[0] == 0x02) || (n >= 64 && resp[0] == 0x03) => {
                    let rtt = t0.elapsed().as_millis().max(1) as u64;
                    Some((h, port, rtt))
                }
                _ => None,
            }
        }));
    }

    let mut ranked = Vec::new();
    for h in handles {
        if let Ok(Some(entry)) = h.await {
            ranked.push(entry);
        }
    }
    ranked.sort_by_key(|e| e.2);
    if ranked.is_empty() {
        for &(host, port) in candidates.iter().take(limit) {
            ranked.push((host.to_string(), port, 999));
        }
    }
    ranked.truncate(limit.max(1));
    ranked
}

const MASQUE_SCOUT_PREFIXES: &[&str] = &["162.159.198", "162.159.197"];
const MASQUE_H3_SCOUT_PORTS: &[u16] = &[443, 500, 1701, 4500, 4443, 8095, 8443];
const MASQUE_CACHE_TTL: Duration = Duration::from_secs(600);

type MasqueNetCache = OnceLock<Mutex<std::collections::HashMap<String, (String, u16, Instant)>>>;

static MASQUE_H3_CACHE: MasqueNetCache = OnceLock::new();
static MASQUE_H2_CACHE: MasqueNetCache = OnceLock::new();

fn norm_net_key(network_key: &str) -> String {
    let clean = network_key.trim().to_ascii_lowercase();
    if clean.is_empty() {
        "default".to_string()
    } else {
        clean
    }
}

fn read_cached_masque(cache: &MasqueNetCache, network_key: &str) -> Option<(String, u16)> {
    let lock = cache.get_or_init(|| Mutex::new(std::collections::HashMap::new()));
    let guard = lock.lock().unwrap_or_else(|p| p.into_inner());
    let key = norm_net_key(network_key);
    if let Some((host, port, ts)) = guard.get(&key) {
        if ts.elapsed() < MASQUE_CACHE_TTL {
            return Some((host.clone(), *port));
        }
    }
    None
}

fn write_cached_masque(cache: &MasqueNetCache, network_key: &str, host: String, port: u16) {
    let lock = cache.get_or_init(|| Mutex::new(std::collections::HashMap::new()));
    let mut guard = lock.lock().unwrap_or_else(|p| p.into_inner());
    guard.insert(norm_net_key(network_key), (host, port, Instant::now()));
}

/// Generate a broad-range randomized Cloudflare MASQUE HTTP/3 UDP scout pool across
/// `162.159.198.1..254` and `162.159.197.1..254` plus curated seeds and any cached winner.
pub fn generate_masque_h3_scout_pool(
    seeds: &[(&str, u16)],
    sample_count: usize,
    cached: Option<&(String, u16)>,
) -> Vec<(String, u16)> {
    let mut out: Vec<(String, u16)> = Vec::with_capacity(sample_count.max(seeds.len()));
    let mut seen = std::collections::HashSet::new();
    if let Some((h, p)) = cached {
        if seen.insert((h.clone(), *p)) {
            out.push((h.clone(), *p));
        }
    }
    for &(h, p) in seeds.iter().take(4) {
        let key = (h.to_string(), p);
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    let target = sample_count.max(out.len());
    let mut rng = rand::thread_rng();
    let mut attempts = 0usize;
    while out.len() < target && attempts < target * 4 {
        attempts += 1;
        let prefix = MASQUE_SCOUT_PREFIXES[rng.gen_range(0..MASQUE_SCOUT_PREFIXES.len())];
        let octet: u8 = rng.gen_range(1..=254);
        let port = MASQUE_H3_SCOUT_PORTS[rng.gen_range(0..MASQUE_H3_SCOUT_PORTS.len())];
        let key = (format!("{prefix}.{octet}"), port);
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    out
}

/// Generate a broad-range randomized Cloudflare MASQUE HTTP/2-over-TCP (443) scout pool across
/// `162.159.198.1..254` and `162.159.197.1..254`.
pub fn generate_masque_h2_scout_pool(
    seeds: &[(&str, u16)],
    sample_count: usize,
    cached: Option<&(String, u16)>,
) -> Vec<(String, u16)> {
    let mut out: Vec<(String, u16)> = Vec::with_capacity(sample_count.max(seeds.len()));
    let mut seen = std::collections::HashSet::new();
    if let Some((h, p)) = cached {
        if seen.insert((h.clone(), *p)) {
            out.push((h.clone(), *p));
        }
    }
    for &(h, p) in seeds {
        let key = (h.to_string(), p);
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    let target = sample_count.max(out.len());
    let mut rng = rand::thread_rng();
    let mut attempts = 0usize;
    while out.len() < target && attempts < target * 4 {
        attempts += 1;
        let prefix = MASQUE_SCOUT_PREFIXES[rng.gen_range(0..MASQUE_SCOUT_PREFIXES.len())];
        let octet: u8 = rng.gen_range(1..=254);
        let key = (format!("{prefix}.{octet}"), 443);
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    out
}

/// Real parallel QUIC Version Negotiation RTT scanner for Cloudflare MASQUE HTTP/3 UDP endpoints.
/// Fast-verifies any fresh cached clean IP first; otherwise sweeps a broad randomized pool across
/// `162.159.198.1..254` and `162.159.197.1..254`.
pub async fn scan_best_masque_h3_endpoints(
    candidates: &[(&str, u16)],
    limit: usize,
) -> Vec<(String, u16, u64)> {
    scan_best_masque_h3_endpoints_for_network(candidates, limit, "default").await
}

pub async fn scan_best_masque_h3_endpoints_for_network(
    candidates: &[(&str, u16)],
    limit: usize,
    network_key: &str,
) -> Vec<(String, u16, u64)> {
    let cached = read_cached_masque(&MASQUE_H3_CACHE, network_key);
    if let Some((ref chost, cport)) = cached {
        if let Ok(ip) = chost.parse::<Ipv4Addr>() {
            let target = SocketAddr::new(IpAddr::V4(ip), cport);
            if let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await {
                if sock.connect(target).await.is_ok() {
                    let pkt = build_quic_version_probe();
                    let t0 = Instant::now();
                    if tokio::time::timeout(Duration::from_millis(500), sock.send(&pkt))
                        .await
                        .is_ok()
                    {
                        let mut resp = [0u8; 512];
                        if let Ok(Ok(n)) =
                            tokio::time::timeout(Duration::from_millis(650), sock.recv(&mut resp))
                                .await
                        {
                            if is_valid_quic_vn_response(&resp[..n]) {
                                let rtt = t0.elapsed().as_millis().max(1) as u64;
                                return vec![(chost.clone(), cport, rtt)];
                            }
                        }
                    }
                }
            }
        }
    }

    let pool = generate_masque_h3_scout_pool(candidates, 24, cached.as_ref());
    let mut handles = Vec::with_capacity(pool.len());
    for (host, port) in pool {
        handles.push(tokio::spawn(async move {
            let Ok(ip) = host.parse::<Ipv4Addr>() else {
                return None;
            };
            let target = SocketAddr::new(IpAddr::V4(ip), port);
            let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
                return None;
            };
            if sock.connect(target).await.is_err() {
                return None;
            }
            let pkt = build_quic_version_probe();
            let t0 = Instant::now();
            if tokio::time::timeout(Duration::from_millis(600), sock.send(&pkt))
                .await
                .is_err()
            {
                return None;
            }
            let mut resp = [0u8; 512];
            match tokio::time::timeout(Duration::from_millis(1400), sock.recv(&mut resp)).await {
                Ok(Ok(n)) if is_valid_quic_vn_response(&resp[..n]) => {
                    let rtt = t0.elapsed().as_millis().max(1) as u64;
                    Some((host, port, rtt))
                }
                _ => None,
            }
        }));
    }

    let mut ranked = Vec::new();
    for h in handles {
        if let Ok(Some(entry)) = h.await {
            ranked.push(entry);
        }
    }
    ranked.sort_by_key(|e| e.2);
    if let Some(best) = ranked.first() {
        write_cached_masque(&MASQUE_H3_CACHE, network_key, best.0.clone(), best.1);
    }
    if ranked.is_empty() {
        for &(host, port) in candidates.iter().take(limit) {
            ranked.push((host.to_string(), port, 999));
        }
    }
    ranked.truncate(limit.max(1));
    ranked
}

/// Real parallel TCP RTT scanner for Cloudflare MASQUE HTTP/2-over-TCP (443) endpoints.
/// Fast-verifies any fresh cached clean IP first; otherwise sweeps a broad randomized pool across
/// `162.159.198.1..254` and `162.159.197.1..254`.
pub async fn scan_best_masque_h2_endpoints(
    candidates: &[(&str, u16)],
    limit: usize,
) -> Vec<(String, u16, u64)> {
    scan_best_masque_h2_endpoints_for_network(candidates, limit, "default").await
}

pub async fn scan_best_masque_h2_endpoints_for_network(
    candidates: &[(&str, u16)],
    limit: usize,
    network_key: &str,
) -> Vec<(String, u16, u64)> {
    let cached = read_cached_masque(&MASQUE_H2_CACHE, network_key);
    if let Some((ref chost, cport)) = cached {
        if let Ok(ip) = chost.parse::<Ipv4Addr>() {
            let target = SocketAddr::new(IpAddr::V4(ip), cport);
            let t0 = Instant::now();
            if matches!(
                tokio::time::timeout(Duration::from_millis(650), TcpStream::connect(target)).await,
                Ok(Ok(_))
            ) {
                let rtt = t0.elapsed().as_millis().max(1) as u64;
                return vec![(chost.clone(), cport, rtt)];
            }
        }
    }

    let pool = generate_masque_h2_scout_pool(candidates, 16, cached.as_ref());
    let mut handles = Vec::with_capacity(pool.len());
    for (host, port) in pool {
        handles.push(tokio::spawn(async move {
            let Ok(ip) = host.parse::<Ipv4Addr>() else {
                return None;
            };
            let target = SocketAddr::new(IpAddr::V4(ip), port);
            let t0 = Instant::now();
            match tokio::time::timeout(Duration::from_millis(1400), TcpStream::connect(target))
                .await
            {
                Ok(Ok(_stream)) => {
                    let rtt = t0.elapsed().as_millis().max(1) as u64;
                    Some((host, port, rtt))
                }
                _ => None,
            }
        }));
    }

    let mut ranked = Vec::new();
    for h in handles {
        if let Ok(Some(entry)) = h.await {
            ranked.push(entry);
        }
    }
    ranked.sort_by_key(|e| e.2);
    if let Some(best) = ranked.first() {
        write_cached_masque(&MASQUE_H2_CACHE, network_key, best.0.clone(), best.1);
    }
    if ranked.is_empty() {
        for &(host, port) in candidates.iter().take(limit) {
            ranked.push((host.to_string(), port, 999));
        }
    }
    ranked.truncate(limit.max(1));
    ranked
}

/// Pre-provisioned fallback credentials so serverless WARP works even when
/// `api.cloudflareclient.com` is blocked or returns HTTP 429.
pub fn fallback_warp_credentials() -> WarpCredentials {
    WarpCredentials {
        private_key_b64: FALLBACK_WARP_PRIV_KEY.to_string(),
        public_key_b64: FALLBACK_WARP_PUB_KEY.to_string(),
        peer_public_key_b64: CLOUDFLARE_WARP_PUBLIC_KEY.to_string(),
        local_v4: FALLBACK_WARP_IPV4.to_string(),
        reserved: decode_warp_reserved(FALLBACK_WARP_CLIENT_ID),
        created_at_ms: now_ms(),
    }
}

/// Rate-limit-safe Cloudflare WARP credential registration with 30-day memory cache,
/// 10-minute 429 cooldown, and pre-provisioned fallback when registration is unreachable.
pub async fn ensure_warp_credentials(allow_network_reg: bool) -> Option<WarpCredentials> {
    let now = now_ms();
    {
        let cache = WARP_CACHE
            .get_or_init(|| Mutex::new(WarpCacheState::default()))
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        if let Some(ref c) = cache.creds {
            if now.saturating_sub(c.created_at_ms) < WARP_CRED_TTL_MS {
                return Some(c.clone());
            }
        }
        if !allow_network_reg || now < cache.cooldown_until_ms {
            return Some(cache.creds.clone().unwrap_or_else(fallback_warp_credentials));
        }
    }

    let (priv_b64, pub_b64) = generate_x25519_keypair();
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(6))
        .user_agent("okhttp/3.12.1")
        .build()
        .ok()?;
    let payload = serde_json::json!({
        "key": pub_b64,
        "install_id": "",
        "fcm_token": "",
        "warp_enabled": true,
        "tos": "2024-01-01T00:00:00.000+00:00",
        "type": "Android",
        "locale": "en_US"
    });

    let resp = match client
        .post(WARP_REG_URL)
        .header("CF-Client-Version", "a-6.11-2223")
        .json(&payload)
        .send()
        .await
    {
        Ok(r) => r,
        Err(_) => {
            let mut cache = WARP_CACHE
                .get_or_init(|| Mutex::new(WarpCacheState::default()))
                .lock()
                .unwrap_or_else(|p| p.into_inner());
            cache.cooldown_until_ms = now + WARP_RATE_LIMIT_COOLDOWN_MS;
            return Some(cache.creds.clone().unwrap_or_else(fallback_warp_credentials));
        }
    };

    if !resp.status().is_success() {
        let mut cache = WARP_CACHE
            .get_or_init(|| Mutex::new(WarpCacheState::default()))
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        cache.cooldown_until_ms = now + WARP_RATE_LIMIT_COOLDOWN_MS;
        return Some(cache.creds.clone().unwrap_or_else(fallback_warp_credentials));
    }

    let json_val: serde_json::Value = match resp.json().await {
        Ok(v) => v,
        Err(_) => return None,
    };

    let client_id = json_val
        .pointer("/config/client_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let local_v4 = json_val
        .pointer("/config/interface/addresses/v4")
        .and_then(|v| v.as_str())
        .unwrap_or("172.16.0.2");
    let peer_pub = json_val
        .pointer("/config/peers/0/public_key")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(CLOUDFLARE_WARP_PUBLIC_KEY);

    let creds = WarpCredentials {
        private_key_b64: priv_b64,
        public_key_b64: pub_b64,
        peer_public_key_b64: peer_pub.to_string(),
        local_v4: format!("{local_v4}/32"),
        reserved: decode_warp_reserved(client_id),
        created_at_ms: now,
    };

    let mut cache = WARP_CACHE
        .get_or_init(|| Mutex::new(WarpCacheState::default()))
        .lock()
        .unwrap_or_else(|p| p.into_inner());
    cache.creds = Some(creds.clone());
    cache.cooldown_until_ms = 0;
    Some(creds)
}

/// Build ready-to-probe serverless Cloudflare WARP AmneziaWG profiles from credentials and scanned endpoints.
pub fn build_serverless_warp_profiles(
    creds: &WarpCredentials,
    endpoints: &[(String, u16, u64)],
) -> Vec<ProfileItem> {
    let mut out = Vec::new();
    let res_str = format!(
        "{},{},{}",
        creds.reserved[0], creds.reserved[1], creds.reserved[2]
    );
    for (idx, (host, port, _rtt)) in endpoints.iter().take(4).enumerate() {
        let mut p = ProfileItem::new(ConfigType::Wireguard);
        p.remarks = format!("HotaruNet WARP #{} | ☁️ Cloudflare | AWG", idx + 1);
        p.server = host.clone();
        p.server_port = *port;
        p.secret_key = Some(creds.private_key_b64.clone());
        p.public_key = Some(creds.peer_public_key_b64.clone());
        p.local_address = Some(creds.local_v4.clone());
        p.reserved = Some(res_str.clone());
        p.mtu = Some(1280);
        p.network = "awg".to_string();
        p.final_mask = Some(DEFAULT_UDP_NOISE_FINAL_MASK.to_string());
        p.guid = p.identity_hash();
        out.push(p);
    }
    out
}

/// Build ready-to-probe serverless Cloudflare MASQUE (HTTP/3 QUIC) profiles
/// from scanned MASQUE anycast endpoints with `I1` CPS UDP noise obfuscation.
pub fn build_serverless_masque_profiles(endpoints: &[(String, u16, u64)]) -> Vec<ProfileItem> {
    let mut out = Vec::new();
    for (idx, (host, port, _rtt)) in endpoints.iter().take(2).enumerate() {
        let mut p = ProfileItem::new(ConfigType::Masque);
        p.remarks = format!("HotaruNet MASQUE #{} | ☁️ Cloudflare | H3", idx + 1);
        p.server = host.clone();
        p.server_port = *port;
        p.secret_key = Some(FALLBACK_MASQUE_PRIV_KEY.to_string());
        p.public_key = Some(FALLBACK_MASQUE_PEER_PUB_KEY.to_string());
        p.local_address = Some(FALLBACK_MASQUE_IPV4.to_string());
        p.sni = Some("consumer-masque.cloudflareclient.com".to_string());
        p.alpn = Some("h3".to_string());
        p.network = "masque".to_string();
        p.security = Some("tls".to_string());
        p.final_mask = Some(DEFAULT_UDP_NOISE_FINAL_MASK.to_string());
        p.guid = p.identity_hash();
        out.push(p);
    }
    out
}

/// Build ready-to-probe serverless Cloudflare MASQUE HTTP/2-over-TCP (443) fallback profiles
/// for networks where UDP/QUIC is heavily throttled or blocked.
pub fn build_serverless_masque_h2_profiles(endpoints: &[(String, u16, u64)]) -> Vec<ProfileItem> {
    let mut out = Vec::new();
    for (idx, (host, port, _rtt)) in endpoints.iter().take(2).enumerate() {
        let mut p = ProfileItem::new(ConfigType::Masque);
        p.remarks = format!("HotaruNet MASQUE-H2 #{} | ☁️ Cloudflare | TCP443", idx + 1);
        p.server = host.clone();
        p.server_port = *port;
        p.secret_key = Some(FALLBACK_MASQUE_PRIV_KEY.to_string());
        p.public_key = Some(FALLBACK_MASQUE_PEER_PUB_KEY.to_string());
        p.local_address = Some(FALLBACK_MASQUE_IPV4.to_string());
        p.sni = Some("consumer-masque.cloudflareclient.com".to_string());
        p.alpn = Some("h2".to_string());
        p.network = "masque".to_string();
        p.security = Some("tls".to_string());
        p.final_mask = Some(DEFAULT_TCP_FRAGMENT_FINAL_MASK.to_string());
        p.guid = p.identity_hash();
        out.push(p);
    }
    out
}

/// Build a serverless WARP-in-WARP (`WoW`) chained profile using Xray `dialerProxy`:
/// outer `"warp-entry"` (scanned endpoint 0 with I1 CPS noise) -> inner `"proxy"` (endpoint 1).
pub fn build_serverless_warp_in_warp_profiles(
    creds: &WarpCredentials,
    endpoints: &[(String, u16, u64)],
) -> Vec<ProfileItem> {
    if endpoints.is_empty() {
        return Vec::new();
    }
    let (entry_host, entry_port, _) = &endpoints[0];
    let (exit_host, exit_port, _) = endpoints.get(1).unwrap_or(&endpoints[0]);
    let fm_val: serde_json::Value =
        serde_json::from_str(DEFAULT_UDP_NOISE_FINAL_MASK).unwrap_or_else(|_| json!({}));

    let outer = json!({
        "tag": "warp-entry",
        "protocol": "wireguard",
        "settings": {
            "secretKey": creds.private_key_b64,
            "address": [creds.local_v4],
            "peers": [{
                "publicKey": creds.peer_public_key_b64,
                "endpoint": format!("{entry_host}:{entry_port}")
            }],
            "mtu": 1280,
            "reserved": creds.reserved.to_vec(),
            "remoteDNS": ["1.1.1.1", "1.0.0.1"]
        },
        "streamSettings": {
            "finalmask": fm_val
        }
    });

    let inner = json!({
        "tag": "proxy",
        "protocol": "wireguard",
        "settings": {
            "secretKey": creds.private_key_b64,
            "address": [creds.local_v4],
            "peers": [{
                "publicKey": creds.peer_public_key_b64,
                "endpoint": format!("{exit_host}:{exit_port}")
            }],
            "mtu": 1240,
            "reserved": creds.reserved.to_vec(),
            "remoteDNS": ["1.1.1.1", "1.0.0.1"]
        },
        "streamSettings": {
            "sockopt": {
                "dialerProxy": "warp-entry"
            }
        }
    });

    let mut p = ProfileItem::new(ConfigType::CustomOutbound);
    p.guid = format!("hotaru_warp_in_warp_{}_{}", entry_host, exit_host);
    p.remarks = format!(
        "HotaruNet WARP-in-WARP | ☁️ Cloudflare | WoW ({entry_host}->{exit_host})"
    );
    p.server = entry_host.clone();
    p.server_port = *entry_port;
    p.network = "awg".to_string();
    p.custom_outbound_json = Some(json!([inner, outer]).to_string());
    vec![p]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn x25519_matches_rfc7748_test_vector() {
        let alice_priv: [u8; 32] = [
            0x77, 0x07, 0x6d, 0x0a, 0x73, 0x18, 0xa5, 0x7d, 0x3c, 0x16, 0xc1, 0x72, 0x51, 0xb2,
            0x66, 0x45, 0xdf, 0x4c, 0x2f, 0x87, 0xeb, 0xc0, 0x99, 0x2a, 0xb1, 0x77, 0xfb, 0xa5,
            0x1d, 0xb9, 0x2c, 0x2a,
        ];
        let mut base = [0u8; 32];
        base[0] = 9;
        let expected_pub: [u8; 32] = [
            0x85, 0x20, 0xf0, 0x09, 0x89, 0x30, 0xa7, 0x54, 0x74, 0x8b, 0x7d, 0xdc, 0xb4, 0x3e,
            0xf7, 0x5a, 0x0d, 0xbf, 0x3a, 0x0d, 0x26, 0x38, 0x1a, 0xf4, 0xeb, 0xa4, 0xa9, 0x8e,
            0xaa, 0x9b, 0x4e, 0x6a,
        ];
        let got = x25519_scalarmult(&alice_priv, &base);
        assert_eq!(got, expected_pub);
    }

    #[test]
    fn blake2s_256_matches_rfc7693_abc_vector() {
        let digest = blake2s_256(b"abc");
        let got_hex = hex::encode(digest);
        assert_eq!(
            got_hex,
            "508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982"
        );
    }

    #[test]
    fn chacha20_poly1305_matches_rfc8439_vector() {
        let key: [u8; 32] = [
            0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8a, 0x8b, 0x8c, 0x8d,
            0x8e, 0x8f, 0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0x9b,
            0x9c, 0x9d, 0x9e, 0x9f,
        ];
        let nonce: [u8; 12] = [
            0x07, 0x00, 0x00, 0x00, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47,
        ];
        let aad: [u8; 12] = [
            0x50, 0x51, 0x52, 0x53, 0xc0, 0xc1, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7,
        ];
        let pt = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
        let ct_and_tag = chacha20_poly1305_encrypt(&key, &nonce, pt, &aad);
        let tag_hex = hex::encode(&ct_and_tag[ct_and_tag.len() - 16..]);
        assert_eq!(tag_hex, "1ae10b594f09e26a7e902ecbd0600691");
    }

    #[test]
    fn wg_handshake_initiation_builds_valid_148_byte_packet_with_reserved() {
        let creds = fallback_warp_credentials();
        let pkt = build_wg_handshake_initiation(&creds).expect("handshake pkt");
        assert_eq!(pkt.len(), 148);
        assert_eq!(pkt[0], 0x01);
        assert_eq!(&pkt[1..4], &creds.reserved);
        assert!(pkt[116..132].iter().any(|&b| b != 0), "MAC1 must be non-zero");
        assert_eq!(&pkt[132..148], &[0u8; 16], "MAC2 must be zero");
    }

    #[test]
    fn quic_version_probe_is_1200_bytes_and_validator_works() {
        let pkt = build_quic_version_probe();
        assert_eq!(pkt.len(), 1200);
        assert_eq!(pkt[0], 0xc0);
        assert_eq!(&pkt[1..5], &[0x0a, 0x0a, 0x0a, 0x0a]);
        let mut vn = [0u8; 27];
        vn[0] = 0x90;
        assert!(is_valid_quic_vn_response(&vn));
        vn[1] = 0x01;
        assert!(!is_valid_quic_vn_response(&vn));
    }

    #[test]
    fn build_serverless_warp_profiles_sets_awg_i1_cps_noise_and_reserved() {
        let creds = WarpCredentials {
            private_key_b64: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=".to_string(),
            public_key_b64: "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=".to_string(),
            peer_public_key_b64: CLOUDFLARE_WARP_PUBLIC_KEY.to_string(),
            local_v4: "172.16.0.2/32".to_string(),
            reserved: [12, 34, 56],
            created_at_ms: 1000,
        };
        let eps = vec![("162.159.192.1".to_string(), 2408, 25)];
        let profiles = build_serverless_warp_profiles(&creds, &eps);
        assert_eq!(profiles.len(), 1);
        assert_eq!(profiles[0].config_type, ConfigType::Wireguard);
        assert_eq!(profiles[0].network, "awg");
        assert_eq!(profiles[0].reserved.as_deref(), Some("12,34,56"));
        let fm = profiles[0].final_mask.as_deref().unwrap();
        assert!(fm.contains(r#""type":"exp""#));
        assert!(fm.contains("c00000000108"));
    }

    #[test]
    fn build_serverless_masque_h3_and_h2_profiles_build_valid_probe_configs() {
        let eps_h3 = vec![("162.159.198.1".to_string(), 443, 20)];
        let h3 = build_serverless_masque_profiles(&eps_h3);
        assert_eq!(h3.len(), 1);
        assert_eq!(h3[0].alpn.as_deref(), Some("h3"));
        let h3_cfg = crate::config::build_probe_config_json(&h3[0], None).unwrap();
        assert!(h3_cfg.contains(r#""h3""#));
        assert!(h3_cfg.contains(r#""udp""#));

        let eps_h2 = vec![("162.159.198.1".to_string(), 443, 12)];
        let h2 = build_serverless_masque_h2_profiles(&eps_h2);
        assert_eq!(h2.len(), 1);
        assert_eq!(h2[0].alpn.as_deref(), Some("h2"));
        let h2_cfg = crate::config::build_probe_config_json(&h2[0], None).unwrap();
        assert!(h2_cfg.contains(r#""h2""#));
        assert!(h2_cfg.contains(r#""tcp""#));
        assert!(!h2_cfg.contains(r#""udp""#));
    }

    #[test]
    fn build_serverless_warp_in_warp_builds_dialer_proxy_chain() {
        let creds = fallback_warp_credentials();
        let eps = vec![
            ("162.159.192.1".to_string(), 2408, 20),
            ("162.159.195.8".to_string(), 8854, 28),
        ];
        let wow = build_serverless_warp_in_warp_profiles(&creds, &eps);
        assert_eq!(wow.len(), 1);
        let cfg_str = crate::config::build_probe_config_json(&wow[0], None).unwrap();
        let cfg: serde_json::Value = serde_json::from_str(&cfg_str).unwrap();
        let obs = cfg["outbounds"].as_array().unwrap();
        assert_eq!(obs.len(), 2);
        assert_eq!(obs[0]["tag"], "proxy");
        assert_eq!(obs[0]["streamSettings"]["sockopt"]["dialerProxy"], "warp-entry");
        assert_eq!(obs[1]["tag"], "warp-entry");
        assert!(wow[0].is_warp_in_warp());
        assert!(wow[0].is_udp_or_complex());
        assert_eq!(wow[0].transport_tier(), crate::config::TransportTier::WarpDedicated);
        assert_eq!(crate::smart_engine::classify_protocol_family(&wow[0]), "warp_masque");
        assert!(wow[0].describe_method().contains("WARP-in-WARP"));
    }

    #[test]
    fn masque_h3_and_h2_scout_pools_cover_broad_cloudflare_ranges_and_preserve_cached_winner() {
        let cached = ("162.159.198.77".to_string(), 8095u16);
        let h3_pool = generate_masque_h3_scout_pool(WARP_MASQUE_ENDPOINTS, 24, Some(&cached));
        assert_eq!(h3_pool.len(), 24);
        assert_eq!(h3_pool[0], cached);
        assert!(h3_pool
            .iter()
            .all(|(h, p)| (h.starts_with("162.159.198.") || h.starts_with("162.159.197.")) && *p > 0));

        let cached_h2 = ("162.159.197.42".to_string(), 443u16);
        let h2_pool = generate_masque_h2_scout_pool(WARP_MASQUE_H2_ENDPOINTS, 16, Some(&cached_h2));
        assert_eq!(h2_pool.len(), 16);
        assert_eq!(h2_pool[0], cached_h2);
        assert!(h2_pool
            .iter()
            .all(|(h, p)| (h.starts_with("162.159.198.") || h.starts_with("162.159.197.")) && *p == 443));
    }

    #[test]
    fn masque_cache_isolates_winners_per_network() {
        write_cached_masque(&MASQUE_H3_CACHE, "wifi_isp_a", "162.159.198.11".to_string(), 443);
        write_cached_masque(&MASQUE_H3_CACHE, "cell_isp_b", "162.159.197.22".to_string(), 8095);
        assert_eq!(
            read_cached_masque(&MASQUE_H3_CACHE, "wifi_isp_a"),
            Some(("162.159.198.11".to_string(), 443))
        );
        assert_eq!(
            read_cached_masque(&MASQUE_H3_CACHE, "cell_isp_b"),
            Some(("162.159.197.22".to_string(), 8095))
        );
    }
}
