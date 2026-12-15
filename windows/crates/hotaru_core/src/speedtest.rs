//! In-app live tunnel speedtest (Ping -> Download -> Upload).
//! Routes 100% of traffic through the active core's local HTTP CONNECT proxy
//! (`127.0.0.1:{http_port}`) so DNS and payloads never bypass the VPN tunnel.

use serde::Serialize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

const DOWNLOAD_TARGET_BYTES: usize = 8 * 1024 * 1024;
const DOWNLOAD_DURATION_CAP_MS: u64 = 7_500;
const UPLOAD_DURATION_CAP_MS: u64 = 7_500;

#[derive(Debug, Clone, Serialize)]
pub struct SpeedtestProgress {
    pub phase: String,
    pub progress: f32,
    pub live_mbps: f64,
    pub ping_ms: i64,
    pub download_mbps: f64,
    pub upload_mbps: f64,
    pub done: bool,
    pub error: Option<String>,
}

impl SpeedtestProgress {
    fn new(phase: &str) -> Self {
        Self {
            phase: phase.to_string(),
            progress: 0.0,
            live_mbps: 0.0,
            ping_ms: 0,
            download_mbps: 0.0,
            upload_mbps: 0.0,
            done: false,
            error: None,
        }
    }
}

pub fn calculate_mbps(bytes: u64, elapsed_ms: u64) -> f64 {
    if bytes == 0 || elapsed_ms == 0 {
        return 0.0;
    }
    (bytes as f64 * 8.0) / (elapsed_ms as f64 / 1000.0) / 1_000_000.0
}

pub fn median_ms(samples: &[i64]) -> i64 {
    if samples.is_empty() {
        return 0;
    }
    let mut sorted = samples.to_vec();
    sorted.sort_unstable();
    let mid = sorted.len() / 2;
    if sorted.len() % 2 == 1 {
        sorted[mid]
    } else {
        ((sorted[mid - 1] + sorted[mid]) as f64 / 2.0).round() as i64
    }
}

fn build_tunnel_http_client(http_port: u16, timeout_secs: u64) -> Result<reqwest::Client, String> {
    let proxy = reqwest::Proxy::all(format!("http://127.0.0.1:{http_port}"))
        .map_err(|e| format!("proxy config error: {e}"))?;
    reqwest::Client::builder()
        .proxy(proxy)
        .connect_timeout(Duration::from_millis(4_500))
        .timeout(Duration::from_secs(timeout_secs))
        .user_agent("HotaruNet-Speedtest/1.0")
        .build()
        .map_err(|e| format!("http client error: {e}"))
}

pub async fn run_tunnel_speedtest<F>(
    http_port: u16,
    cancel: Arc<AtomicBool>,
    mut on_progress: F,
) where
    F: FnMut(SpeedtestProgress) + Send,
{
    let client = match build_tunnel_http_client(http_port, 12) {
        Ok(c) => c,
        Err(e) => {
            let mut p = SpeedtestProgress::new("error");
            p.done = true;
            p.error = Some(e);
            on_progress(p);
            return;
        }
    };

    let mut current_ping_ms: i64 = 0;
    let mut current_download_mbps: f64 = 0.0;
    let mut current_upload_mbps: f64 = 0.0;

    // ==================== PHASE 1: PING ====================
    let mut init_p = SpeedtestProgress::new("ping");
    init_p.progress = 0.08;
    on_progress(init_p);

    let ping_urls = [
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
    ];
    let mut rtts: Vec<i64> = Vec::new();
    let mut chosen_ping_url = ping_urls[0];

    for (idx, url) in ping_urls.iter().enumerate() {
        if cancel.load(Ordering::Relaxed) {
            return;
        }
        let t0 = Instant::now();
        if let Ok(resp) = client.get(*url).send().await {
            if resp.status().is_success() {
                let rtt = (t0.elapsed().as_millis() as i64).max(1);
                rtts.push(rtt);
                chosen_ping_url = *url;
                current_ping_ms = rtt;
                let mut p = SpeedtestProgress::new("ping");
                p.progress = 0.25;
                p.ping_ms = current_ping_ms;
                on_progress(p);
                break;
            }
        }
        if idx == ping_urls.len() - 1 && rtts.is_empty() {
            let mut p = SpeedtestProgress::new("error");
            p.done = true;
            p.error = Some("Tunnel ping failed".to_string());
            on_progress(p);
            return;
        }
    }

    for i in 1..4 {
        if cancel.load(Ordering::Relaxed) {
            return;
        }
        let t0 = Instant::now();
        if let Ok(resp) = client.get(chosen_ping_url).send().await {
            if resp.status().is_success() {
                let rtt = (t0.elapsed().as_millis() as i64).max(1);
                rtts.push(rtt);
                current_ping_ms = if rtts.len() > 1 {
                    median_ms(&rtts[1..])
                } else {
                    rtts[0]
                };
                let mut p = SpeedtestProgress::new("ping");
                p.progress = ((i + 1) as f32 / 4.0).clamp(0.25, 1.0);
                p.ping_ms = current_ping_ms;
                on_progress(p);
            }
        }
    }

    if cancel.load(Ordering::Relaxed) {
        return;
    }

    // ==================== PHASE 2: DOWNLOAD ====================
    let mut dl_init = SpeedtestProgress::new("download");
    dl_init.progress = 0.03;
    dl_init.ping_ms = current_ping_ms;
    on_progress(dl_init);

    let dl_urls = [
        format!("https://speed.cloudflare.com/__down?bytes={DOWNLOAD_TARGET_BYTES}"),
        "https://cdn.jsdelivr.net/npm/echarts@5.5.0/dist/echarts.min.js".to_string(),
    ];

    let mut download_ok = false;
    for url in &dl_urls {
        if cancel.load(Ordering::Relaxed) {
            return;
        }
        let Ok(mut resp) = client
            .get(url)
            .header("Accept-Encoding", "identity")
            .send()
            .await
        else {
            continue;
        };
        if !resp.status().is_success() {
            continue;
        }
        let expected_bytes = resp
            .content_length()
            .unwrap_or(DOWNLOAD_TARGET_BYTES as u64)
            .max(1);
        let start = Instant::now();
        let mut last_emit = start;
        let mut total_bytes: u64 = 0;

        loop {
            if cancel.load(Ordering::Relaxed) {
                return;
            }
            let elapsed_ms = start.elapsed().as_millis() as u64;
            if elapsed_ms >= DOWNLOAD_DURATION_CAP_MS {
                break;
            }
            match resp.chunk().await {
                Ok(Some(chunk)) => {
                    total_bytes += chunk.len() as u64;
                    let now = Instant::now();
                    let now_ms = start.elapsed().as_millis() as u64;
                    if now.duration_since(last_emit).as_millis() >= 140 && now_ms >= 120 {
                        last_emit = now;
                        let mbps = calculate_mbps(total_bytes, now_ms);
                        current_download_mbps = mbps;
                        let time_prog = now_ms as f32 / DOWNLOAD_DURATION_CAP_MS as f32;
                        let byte_prog = total_bytes as f32 / expected_bytes as f32;
                        let mut p = SpeedtestProgress::new("download");
                        p.progress = time_prog.max(byte_prog).clamp(0.05, 0.98);
                        p.live_mbps = mbps;
                        p.ping_ms = current_ping_ms;
                        p.download_mbps = mbps;
                        on_progress(p);
                    }
                }
                Ok(None) => break,
                Err(_) => break,
            }
        }

        let final_ms = (start.elapsed().as_millis() as u64).max(1);
        if total_bytes > 0 {
            current_download_mbps = calculate_mbps(total_bytes, final_ms);
            download_ok = true;
            let mut p = SpeedtestProgress::new("download");
            p.progress = 1.0;
            p.live_mbps = current_download_mbps;
            p.ping_ms = current_ping_ms;
            p.download_mbps = current_download_mbps;
            on_progress(p);
            break;
        }
    }

    if !download_ok {
        let mut p = SpeedtestProgress::new("error");
        p.ping_ms = current_ping_ms;
        p.done = true;
        p.error = Some("Download test failed".to_string());
        on_progress(p);
        return;
    }

    if cancel.load(Ordering::Relaxed) {
        return;
    }

    // ==================== PHASE 3: UPLOAD ====================
    let mut up_init = SpeedtestProgress::new("upload");
    up_init.progress = 0.03;
    up_init.ping_ms = current_ping_ms;
    up_init.download_mbps = current_download_mbps;
    on_progress(up_init);

    let tiny_payload = vec![0x5Au8; 16 * 1024];
    let small_payload = vec![0x5Au8; 64 * 1024];
    let med_payload = vec![0x5Au8; 256 * 1024];
    let large_payload = vec![0x5Au8; 512 * 1024];
    let upload_start = Instant::now();
    let mut uploaded_bytes: u64 = 0;

    for chunk_idx in 0..12 {
        if cancel.load(Ordering::Relaxed) {
            return;
        }
        let elapsed_ms = upload_start.elapsed().as_millis() as u64;
        if chunk_idx > 0 && elapsed_ms >= UPLOAD_DURATION_CAP_MS {
            break;
        }
        let body = match chunk_idx {
            0 => tiny_payload.clone(),
            1 => small_payload.clone(),
            2 => med_payload.clone(),
            _ => large_payload.clone(),
        };
        let body_len = body.len() as u64;
        let chunk_start = Instant::now();

        match client
            .post("https://speed.cloudflare.com/__up")
            .header("Content-Type", "application/octet-stream")
            .body(body)
            .send()
            .await
        {
            Ok(resp) if resp.status().is_success() => {
                if cancel.load(Ordering::Relaxed) {
                    return;
                }
                uploaded_bytes += body_len;
                let total_ms = (upload_start.elapsed().as_millis() as u64).max(1);
                let chunk_ms = (chunk_start.elapsed().as_millis() as u64).max(1);
                let total_mbps = calculate_mbps(uploaded_bytes, total_ms);
                let instant_mbps = calculate_mbps(body_len, chunk_ms);
                current_upload_mbps = if chunk_idx == 0 {
                    instant_mbps
                } else {
                    total_mbps
                };
                let mut p = SpeedtestProgress::new("upload");
                p.progress = (total_ms as f32 / UPLOAD_DURATION_CAP_MS as f32).clamp(0.08, 0.98);
                p.live_mbps = current_upload_mbps;
                p.ping_ms = current_ping_ms;
                p.download_mbps = current_download_mbps;
                p.upload_mbps = current_upload_mbps;
                on_progress(p);
            }
            _ => {
                break;
            }
        }
    }

    if uploaded_bytes == 0 {
        let mut p = SpeedtestProgress::new("error");
        p.ping_ms = current_ping_ms;
        p.download_mbps = current_download_mbps;
        p.done = true;
        p.error = Some("Upload test failed".to_string());
        on_progress(p);
        return;
    }

    // ==================== PHASE 4: DONE ====================
    let mut done_p = SpeedtestProgress::new("done");
    done_p.progress = 1.0;
    done_p.live_mbps = current_download_mbps;
    done_p.ping_ms = current_ping_ms;
    done_p.download_mbps = current_download_mbps;
    done_p.upload_mbps = current_upload_mbps;
    done_p.done = true;
    on_progress(done_p);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn calculate_mbps_handles_normal_and_edge_cases() {
        assert!((calculate_mbps(1_000_000, 1_000) - 8.0).abs() < 1e-6);
        assert!((calculate_mbps(500_000, 500) - 8.0).abs() < 1e-6);
        assert_eq!(calculate_mbps(0, 1_000), 0.0);
        assert_eq!(calculate_mbps(1_000, 0), 0.0);
    }

    #[test]
    fn median_ms_handles_empty_odd_and_even() {
        assert_eq!(median_ms(&[]), 0);
        assert_eq!(median_ms(&[42]), 42);
        assert_eq!(median_ms(&[120, 25, 35]), 35);
        assert_eq!(median_ms(&[100, 30, 50, 20]), 40);
    }
}
