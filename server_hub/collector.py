"""Fast incremental deduplicated collector, real Xray throughput qualifier, and live Telegram reporter."""
import argparse
import asyncio
import base64
from collections import Counter, defaultdict
import concurrent.futures as cf
import gzip
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from server_hub.npv_pkg import decode_npv_payload
from server_hub.npv_scraper import extract_npv_doc_refs_from_html, fetch_and_decode_npv_refs
from server_hub.state_db import StateDB
from server_hub.tg_reporter import TelegramStatusReporter
from server_hub.traffic import TrafficTracker
from server_hub.xray_probe import (
    FAST_BYTES_PER_SEC,
    FINAL_PAYLOAD_BYTES,
    IS_WINDOWS,
    MAX_PAYLOAD_BYTES,
    MIN_PAYLOAD_BYTES,
    PAYLOAD_DEADLINE_SEC,
    PAYLOAD_HOSTS,
    UDP_PROTOS,
    check_host_verify_ping,
    check_host_verify_tcp,
    check_tcp_async,
    extract_sni,
    extract_ssconf_urls,
    extract_uris,
    find_xray_binary,
    full_identity,
    globalping_verify_iran,
    maybe_b64,
    parse_uri,
    probe_finalist_details_sync,
    probe_finalist_sync,
    probe_google_204_sync,
    probe_throughput_sync,
    probe_youtube_204_sync,
    resolve_ssconf_url,
    run_xray_batch_probe,
    subnet24,
)

def resolve_aes_key_b64(key_b64: str = "") -> str:
    val = (key_b64 or os.environ.get("HUB_KEY") or os.environ.get("HOTARU_AES_KEY") or "").strip()
    if val:
        return val
    sec = Path(__file__).resolve().parent.parent / ".secrets" / "aes_key.txt"
    if sec.is_file():
        file_val = sec.read_text(encoding="utf-8").strip()
        if file_val:
            return file_val
    raise RuntimeError("HUB_KEY / HOTARU_AES_KEY environment variable or .secrets/aes_key.txt is required")
UA_HTTP = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36",
    "Accept-Encoding": "gzip, deflate",
}
MOBILE_FEED_LIMIT = 400
XRAY_204_LIMIT = int(os.environ.get("HOTARU_204_LIMIT", "3200"))
XRAY_204_BATCH_SIZE = int(os.environ.get("HOTARU_204_BATCH_SIZE", "160"))
XRAY_204_TARGET_PASS = int(os.environ.get("HOTARU_204_TARGET_PASS", "650"))
SCREEN_TARGET_PASS = int(os.environ.get("HOTARU_SCREEN_TARGET_PASS", "320"))
MAX_FINALISTS = int(os.environ.get("HOTARU_MAX_FINALISTS", "350"))
IRAN_TARGET_PASS = int(os.environ.get("HOTARU_IRAN_TARGET_PASS", "260"))
SCREEN_DEADLINE_SEC = float(os.environ.get("HOTARU_SCREEN_DEADLINE_SEC", "4.2"))
SCREEN_MIN_BYTES_PER_SEC = int(
    os.environ.get("HOTARU_SCREEN_BYTES_PER_SEC", str(min(500000, max(100000, int(FAST_BYTES_PER_SEC * 0.8)))))
)
SLOW_RECHECK_TTL_SEC = int(os.environ.get("HOTARU_SLOW_TTL_SEC", str(2 * 3600)))
DEAD_RECHECK_TTL_SEC = int(os.environ.get("HOTARU_DEAD_TTL_SEC", str(48 * 3600)))
ACTIVE_SPEED_TTL_SEC = int(os.environ.get("HOTARU_ACTIVE_SPEED_TTL_SEC", str(90 * 60)))
MONITOR_204_TOP = int(os.environ.get("HOTARU_MONITOR_204_TOP", "80"))
MONITOR_204_TTL_SEC = int(os.environ.get("HOTARU_MONITOR_204_TTL_SEC", str(35 * 60)))
MAX_HY2_IN_FEED = int(os.environ.get("HOTARU_MAX_HY2_IN_FEED", "20"))
MAX_PER_ROOT_DOMAIN = int(os.environ.get("HOTARU_MAX_PER_ROOT_DOMAIN", "2"))
STANDARD_TLS_PORTS = frozenset({443, 8443, 2053, 2083, 2087, 2096})
MAX_PER_NON_STANDARD_PORT = int(os.environ.get("HOTARU_MAX_PER_NON_STD_PORT", "3"))
MAX_SCREEN_CANDIDATES_HEALTHY = int(os.environ.get("HOTARU_SCREEN_LIMIT_HEALTHY", "520"))
IS_CLOUD_RUNNER = os.environ.get("GITHUB_ACTIONS", "").lower() == "true" or (os.cpu_count() or 2) >= 4
FETCH_WORKERS = int(os.environ.get("HOTARU_FETCH_WORKERS", "8"))
TCP_SCAN_CONCURRENCY = int(
    os.environ.get("HOTARU_TCP_CONCURRENCY", str(96 if IS_WINDOWS else (64 if IS_CLOUD_RUNNER else 120)))
)
MAX_NEW_TCP_PROBES_PER_RUN = int(os.environ.get("HOTARU_MAX_NEW_TCP_PROBES", "3600"))
XRAY_204_WORKERS = int(os.environ.get("HOTARU_204_WORKERS", str(24 if IS_CLOUD_RUNNER else 24)))
SPEED_SCREEN_WORKERS = int(os.environ.get("HOTARU_SCREEN_WORKERS", str(8 if IS_CLOUD_RUNNER else 8)))
IRAN_CHECK_WORKERS = int(os.environ.get("HOTARU_IRAN_WORKERS", "2"))
FINALIST_WORKERS = int(os.environ.get("HOTARU_FINALIST_WORKERS", "4"))
ENABLE_GLOBALPING_FILTER = os.environ.get("HOTARU_ENABLE_GLOBALPING_FILTER", "0").strip().lower() in ("1", "true", "yes")


def normalize_raw_url(url: str) -> str:
    u = (url or "").strip()
    m = re.match(r"^https://github\.com/([^/]+)/([^/]+)/raw/(?:refs/heads/)?([^/]+)/(.*)$", u)
    if m:
        return f"https://raw.githubusercontent.com/{m.group(1)}/{m.group(2)}/{m.group(3)}/{m.group(4)}"
    u = re.sub(r"^(https://raw\.githubusercontent\.com/[^/]+/[^/]+)/refs/heads/([^/]+)/(.*)$", r"\1/\2/\3", u)
    return u


def raw_to_jsdelivr(url: str):
    norm = normalize_raw_url(url)
    if norm.startswith("https://raw.githubusercontent.com/"):
        parts = norm[len("https://raw.githubusercontent.com/") :].split("/", 3)
        if len(parts) == 4 and parts[0].lower() != "wiki":
            owner, repo, branch, path = parts
            return f"https://cdn.jsdelivr.net/gh/{owner}/{repo}@{branch}/{path}"
    return None


def http_get_text(url: str, timeout: int = 16, max_bytes: int = 8 * 1024 * 1024) -> str:
    norm = normalize_raw_url(url)
    candidates = [norm]
    jsd = raw_to_jsdelivr(norm)
    if jsd and jsd not in candidates:
        candidates.insert(0, jsd)
    last_err = None
    for target in candidates:
        try:
            req = urllib.request.Request(target, headers=UA_HTTP)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                raw = r.read(max_bytes)
                truncated = len(raw) >= max_bytes
                enc = (r.headers.get("Content-Encoding", "") if getattr(r, "headers", None) else "").lower()
                if "gzip" in enc:
                    try:
                        raw = gzip.decompress(raw)
                        truncated = False
                    except Exception:
                        pass
                elif "deflate" in enc:
                    try:
                        raw = zlib.decompress(raw)
                        truncated = False
                    except Exception:
                        try:
                            raw = zlib.decompress(raw, -zlib.MAX_WBITS)
                            truncated = False
                        except Exception:
                            pass
                decoded = raw[:max_bytes].decode("utf-8", errors="ignore")
                if truncated and "\n" in decoded:
                    decoded = decoded.rsplit("\n", 1)[0]
                return decoded
        except Exception as e:
            last_err = e
    if last_err:
        raise last_err
    return ""


def _sample_bucket_stride(lst, cap):
    """Return evenly spaced items across a large bucket so trailing fresh configs aren't ignored."""
    if len(lst) <= cap or cap <= 0:
        return lst
    step = len(lst) / cap
    return [lst[int(i * step)] for i in range(cap)]


def sample_uris_from_feed(txt: str, limit: int = 2500):
    """Extract URIs with round-robin balancing across transports/schemes so large feeds surface REALITY, XHTTP, and Hy2."""
    raw = extract_uris(maybe_b64(txt))
    if not raw and txt and ("NPVO1" in txt or "NPVT" in txt or "TlBWUw" in txt):
        raw = decode_npv_payload(txt)
    if len(raw) <= limit:
        return raw
    buckets = defaultdict(list)
    seen = set()
    for u in raw:
        key = u.split("#", 1)[0]
        if key in seen:
            continue
        seen.add(key)
        scheme = u.split("://", 1)[0].lower()
        if scheme == "hy2":
            scheme = "hysteria2"
        elif scheme in ("wg", "awg", "wireguard", "masque"):
            continue
        elif scheme == "ss":
            low = key.lower()
            if "outline=1" in low or "prefix=" in low:
                continue
        elif scheme == "vless":
            low = key.lower()
            if "security=reality" in low:
                scheme = "vless_reality"
            elif "type=xhttp" in low or "type=splithttp" in low:
                scheme = "vless_xhttp"
            else:
                scheme = "vless_other"
        buckets[scheme].append(u)
    order = [
        s for s in (
            "vless_reality", "vless_xhttp", "hysteria2",
            "trojan", "vless_other", "ss", "vmess",
        )
        if buckets.get(s)
    ]
    for s in buckets:
        if s not in order:
            order.append(s)
    per_bucket_cap = max(64, limit // max(1, len(order)) * 2)
    strided = {s: _sample_bucket_stride(buckets[s], per_bucket_cap) for s in order}
    picked = []
    idx = 0
    while len(picked) < limit and order:
        progressed = False
        for s in order:
            lst = strided[s]
            if idx < len(lst):
                picked.append(lst[idx])
                progressed = True
                if len(picked) >= limit:
                    break
        if not progressed:
            break
        idx += 1
    return picked


def resolve_geoip_batch(hosts):
    results = {}
    host_to_ip = {}
    import socket

    for h in set(hosts):
        try:
            socket.inet_aton(h)
            host_to_ip[h] = h
        except Exception:
            try:
                host_to_ip[h] = socket.gethostbyname(h)
            except Exception:
                pass

    unique_ips = list(set(host_to_ip.values()))
    for i in range(0, len(unique_ips), 100):
        batch = unique_ips[i : i + 100]
        try:
            payload = json.dumps([{"query": ip} for ip in batch]).encode("utf-8")
            req = urllib.request.Request("http://ip-api.com/batch", data=payload, headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=8) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                for item in data:
                    ip = item.get("query")
                    if ip and item.get("status") == "success":
                        cc = item.get("countryCode", "")
                        cname = item.get("country", "")
                        results[ip] = (cc, cname)
        except Exception:
            pass

    flag_map = {}
    for h, ip in host_to_ip.items():
        if ip in results:
            cc, cname = results[ip]
            flag = "".join(chr(ord(c) - ord("A") + 0x1F1E6) for c in cc.upper()) if len(cc) == 2 else ""
            flag_map[h] = (flag, cc, cname)
    return flag_map


def rebrand_uri(uri: str, index: int, p_tuple, country_info=None, speed_bps: int = 0) -> str:
    proto, host, port, _, is_reality, net, sec, _ = p_tuple
    if net in ("xhttp", "splithttp"):
        tag = f"XHTTP{'+TLS' if sec == 'tls' else '+R'}"
    elif net == "ws":
        tag = "WS+TLS" if sec == "tls" else "WS"
    elif net == "grpc":
        tag = f"gRPC+{'R' if is_reality else sec.upper()}"
    elif is_reality:
        tag = "REALITY"
    elif proto == "hysteria2":
        tag = "HY2"
    elif proto == "wireguard":
        tag = "AWG" if net == "awg" else "WG"
    elif proto == "masque":
        tag = "MASQUE"
    elif proto == "ss" and net == "outline":
        tag = "OUTLINE"
    else:
        tag = f"{proto.upper()}{'+TLS' if sec == 'tls' else ''}"

    country_part = ""
    if country_info and country_info[0]:
        flag, _, cname = country_info
        country_part = f" | {flag} {cname}"
    speed_part = f" {int(speed_bps // 1024)}KB/s" if speed_bps > 0 else ""
    new_name = f"HotaruNet #{index:03d}{country_part} | {tag}{speed_part}"
    try:
        if proto == "vmess":
            body = uri[8:].split("#")[0].strip()
            body += "=" * (-len(body) % 4)
            j = json.loads(base64.b64decode(body).decode("utf-8", errors="ignore"))
            j["ps"] = new_name
            enc = base64.b64encode(json.dumps(j, separators=(",", ":"), ensure_ascii=False).encode("utf-8")).decode("utf-8")
            return f"vmess://{enc}"
        base = uri.split("#", 1)[0]
        return f"{base}#{urllib.parse.quote(new_name)}"
    except Exception:
        return uri


def encrypt_aes_gcm(plaintext_str: str, key_b64: str) -> str:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    key = base64.b64decode(key_b64)
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, plaintext_str.encode("utf-8"), None)
    return base64.b64encode(nonce + ct).decode("ascii")


def interleave_diverse_prefixes(tcp_alive_items, keep_order: bool = False):
    """Spread nodes round-robin across /16 IP prefixes so low-ping local regions never starve fast distant countries."""
    buckets = defaultdict(list)
    for item in tcp_alive_items:
        host = item[1][1]
        parts = host.split(".")
        prefix = f"{parts[0]}.{parts[1]}" if len(parts) == 4 and all(p.isdigit() for p in parts) else host.lower()
        buckets[prefix].append(item)

    if not keep_order:
        for lst in buckets.values():
            if len(lst) > 1 and len(lst[0]) >= 3 and isinstance(lst[0][2], (int, float)):
                lst.sort(key=lambda x: x[2])

    ordered = []
    keys = list(buckets.keys())
    cursors = {k: 0 for k in keys}
    while len(ordered) < len(tcp_alive_items):
        progressed = False
        for k in keys:
            lst = buckets[k]
            idx = cursors[k]
            if idx < len(lst):
                ordered.append(lst[idx])
                cursors[k] = idx + 1
                progressed = True
        if not progressed:
            break
    return ordered


def stratified_pick(items_by_bucket, limit):
    """Fair round-robin pick across transport buckets so all protocols compete."""
    if limit <= 0:
        return []
    picked, used = [], set()
    bucket_names = [b for b, lst in items_by_bucket.items() if lst]
    cursors = {b: 0 for b in bucket_names}
    while len(picked) < limit and bucket_names:
        progressed = False
        for b in bucket_names:
            lst = items_by_bucket[b]
            c = cursors[b]
            if c < len(lst):
                it = lst[c]
                cursors[b] = c + 1
                chash = full_identity(it[0])
                if chash not in used:
                    used.add(chash)
                    picked.append(it)
                    progressed = True
                if len(picked) >= limit:
                    break
        if not progressed:
            break
    return picked[:limit]


def _root_domain(host: str) -> str:
    """Return second-level root domain for hostnames (empty string for IP literals)."""
    h = (host or "").strip().strip("[]").lower().rstrip(".")
    if not h:
        return ""
    try:
        ipaddress.ip_address(h)
        return ""
    except ValueError:
        pass
    parts = [p for p in h.split(".") if p]
    if len(parts) < 2:
        return h
    if len(parts) >= 3 and len(parts[-1]) == 2 and parts[-2] in ("co", "com", "net", "org", "gov", "edu", "ac"):
        return ".".join(parts[-3:])
    return ".".join(parts[-2:])


def _is_public_feed_worthy(p_tuple) -> bool:
    """Keep censorship-resistant server transports and exclude noisy public WARP/panel spam."""
    if not p_tuple:
        return False
    proto, _host, port, _, _is_rel, net, sec, _ = p_tuple
    port_i = int(port or 0)
    if proto in ("wireguard", "masque"):
        return False
    if proto == "ss":
        return net != "outline"
    if proto == "vmess":
        return net in ("ws", "xhttp", "splithttp", "grpc") or port_i == 443
    return proto in ("vless", "trojan", "hysteria2")


def _protocol_rank_multiplier(p_tuple) -> float:
    """Bias final ranking toward anti-DPI TCP/HTTP transports so congested UDP/plain nodes don't crowd Wave 1."""
    proto, _host, _port, _, is_rel, net, sec, _ = p_tuple
    if proto == "vless" and is_rel:
        return 1.35
    if net in ("xhttp", "splithttp", "ws") and sec in ("tls", "reality"):
        return 1.15
    if proto == "trojan" or proto == "ss":
        return 1.00
    if proto == "vless":
        return 0.95
    if proto == "hysteria2":
        return 0.65
    return 0.60


def select_diverse_final_nodes(combined, limit: int = MOBILE_FEED_LIMIT):
    """Select top diverse nodes enforcing identity dedup, /24 IP dedup, per-root-domain caps, and protocol quotas."""
    ranked = sorted(combined, key=lambda x: (x[4], x[3], -x[2]), reverse=True)
    final_nodes = []
    seen_identities = set()
    used_sub24 = set()
    root_counts = Counter()
    proto_counts = Counter()
    non_std_port_counts = Counter()
    for it in ranked:
        p = it[1]
        if not _is_public_feed_worthy(p):
            continue
        ident = full_identity(it[0])
        if ident in seen_identities:
            continue
        proto, host, port, _, _rel, net, _sec, _ = p
        port_i = int(port or 0)
        if port_i not in STANDARD_TLS_PORTS and non_std_port_counts[port_i] >= MAX_PER_NON_STANDARD_PORT:
            continue
        s24 = subnet24(host)
        if s24 in used_sub24:
            continue
        rdom = _root_domain(host)
        if rdom and root_counts[rdom] >= MAX_PER_ROOT_DOMAIN:
            continue
        if proto == "hysteria2" and proto_counts["hysteria2"] >= MAX_HY2_IN_FEED:
            continue
        if proto == "ss" and net != "outline" and proto_counts["ss_plain"] >= 15:
            continue
        if proto == "vmess" and proto_counts["vmess"] >= 15:
            continue
        seen_identities.add(ident)
        used_sub24.add(s24)
        if port_i not in STANDARD_TLS_PORTS:
            non_std_port_counts[port_i] += 1
        if rdom:
            root_counts[rdom] += 1
        if proto == "hysteria2":
            proto_counts["hysteria2"] += 1
        elif proto == "ss" and net != "outline":
            proto_counts["ss_plain"] += 1
        elif proto == "vmess":
            proto_counts["vmess"] += 1
        final_nodes.append(it)
        if len(final_nodes) >= limit:
            break
    return final_nodes


def deduplicate_and_filter_incremental(raw_uris, state_db: StateDB, now=None):
    """Strictly deduplicate scraped URIs and skip known active or unexpired DEAD/SLOW nodes."""
    seen_hashes_batch = set()
    parsed_candidates = []

    for uri in raw_uris:
        p = parse_uri(uri)
        if not p or not _is_public_feed_worthy(p):
            continue
        chash = full_identity(uri)
        if chash in seen_hashes_batch:
            continue
        seen_hashes_batch.add(chash)
        parsed_candidates.append((uri, p, chash))

    now_ts = int(now or time.time())
    existing_map = state_db.lookup_hash_states(c[2] for c in parsed_candidates)
    dead_endpoints = state_db.dead_endpoint_set(min_fails=2, max_age_sec=DEAD_RECHECK_TTL_SEC, now=now_ts)
    iran_blocked_keys = state_db.blocked_iran_host_keys(now=now_ts)

    new_candidates = []
    skipped_known = 0
    skipped_dead = 0
    seen_keys_batch = set()
    sub24_cap = Counter()
    rdom_cap = Counter()

    for uri, p, chash in parsed_candidates:
        entry = existing_map.get(chash)
        if entry:
            prev_status, last_seen = entry
            age = max(0, now_ts - int(last_seen or 0))
            if prev_status == "active":
                skipped_known += 1
                seen_keys_batch.add(p[3])
                continue
            if prev_status == "slow" and age < SLOW_RECHECK_TTL_SEC:
                skipped_dead += 1
                continue
            if prev_status == "dead" and age < DEAD_RECHECK_TTL_SEC:
                skipped_dead += 1
                continue
        host_l = p[1].lower()
        port_i = int(p[2])
        ep = (host_l, port_i)
        sni_l = extract_sni(uri) if (p[0] not in UDP_PROTOS and p[6] in ("tls", "reality")) else ""
        ir_tls_key = f"ir_tls:{host_l}:{port_i}:{sni_l}" if sni_l else ""
        if (
            ep in dead_endpoints
            or f"tcp:{host_l}:{port_i}" in iran_blocked_keys
            or (ir_tls_key and ir_tls_key in iran_blocked_keys)
            or (p[0] in UDP_PROTOS and f"ping:{host_l}" in iran_blocked_keys)
        ):
            skipped_dead += 1
            continue
        dedup_key = p[3]
        if dedup_key in seen_keys_batch:
            continue
        s24 = subnet24(p[1])
        if sub24_cap[s24] >= 5:
            continue
        rdom = _root_domain(p[1])
        if rdom and rdom_cap[rdom] >= 3:
            continue
        seen_keys_batch.add(dedup_key)
        sub24_cap[s24] += 1
        if rdom:
            rdom_cap[rdom] += 1
        new_candidates.append((uri, p, chash))

    return {
        "dedup_total": len(parsed_candidates),
        "skipped_known": skipped_known,
        "skipped_dead": skipped_dead,
        "new_candidates": new_candidates,
    }


def _to_outcome(uri, p, status, reason, speed_bps=0, rtt_ms=0, speed_measured=None):
    measured = (status == "active") if speed_measured is None else bool(speed_measured)
    return (
        full_identity(uri), p[1].lower(), int(p[2]), p[0], subnet24(p[1]),
        status, reason, int(speed_bps), int(rtt_ms), uri, measured,
    )


def _iran_cache_key(p, uri: str = "") -> str:
    host_l = p[1].lower()
    if p[0] in UDP_PROTOS:
        return f"ping:{host_l}"
    sni = extract_sni(uri) if (uri and p[6] in ("tls", "reality")) else ""
    if sni:
        return f"ir_tls:{host_l}:{int(p[2])}:{sni}"
    return f"tcp:{host_l}:{int(p[2])}"


def _probe_iran_with_retry(p, state_db: StateDB, return_score: bool = False,
                           prefer_globalping: bool = False, uri: str = ""):
    """Verify Iran reachability via dual providers (Globalping IR eyeball HTTPS/SNI + check-host.net) with fallback."""
    ckey = _iran_cache_key(p, uri)
    sni = extract_sni(uri) if (uri and p[0] not in UDP_PROTOS and p[6] in ("tls", "reality")) else None
    if state_db is not None:
        if return_score:
            cached_sc = state_db.get_host_check_score(ckey)
            if cached_sc is not None:
                return (cached_sc > 0.0, cached_sc)
        else:
            cached = state_db.get_host_check(ckey)
            if cached is not None:
                return cached

    probe_checkhost = (
        (lambda: check_host_verify_ping(p[1], state_db=state_db, return_score=return_score))
        if p[0] in UDP_PROTOS
        else (lambda: check_host_verify_tcp(p[1], p[2], state_db=state_db, return_score=return_score))
    )

    def probe_globalping():
        gp_res = globalping_verify_iran(p[1], p[2], proto=p[0], return_score=return_score, sni=sni) if sni else globalping_verify_iran(p[1], p[2], proto=p[0], return_score=return_score)
        gp_ok = gp_res[0] if return_score else gp_res
        if gp_ok is not None and state_db is not None:
            gp_sc = gp_res[1] if return_score else (1.0 if gp_ok else 0.0)
            state_db.set_host_check(ckey, gp_ok, score_pct=int(round(float(gp_sc) * 100)))
        return gp_res

    primary, fallback = (probe_globalping, probe_checkhost) if prefer_globalping else (probe_checkhost, probe_globalping)
    res = primary()
    ok = res[0] if return_score else res
    if ok is None:
        res = fallback()
    return res


def verify_iran_reachability_batch(
    iran_targets,
    state_db: StateDB,
    *,
    check_iran: bool = True,
    target_pass: int = IRAN_TARGET_PASS,
    max_workers: int = IRAN_CHECK_WORKERS,
    min_pace_sec: float = 0.85,
    on_progress=None,
):
    """Verify Iran reachability concurrently via Globalping IR + check-host.net, /24 fail-skip, and target early-stop."""
    iran_passed = []
    iran_fail_outcomes = []
    dead_added = 0
    if not iran_targets:
        return iran_passed, iran_fail_outcomes, dead_added

    if not check_iran:
        for uri, p, gms, spd, _ in iran_targets:
            iran_passed.append((uri, p, gms, spd, 1.0))
            if len(iran_passed) >= target_pass:
                break
        return iran_passed, iran_fail_outcomes, dead_added

    failed_hosts_by_s24 = defaultdict(set)
    memo_lock = threading.Lock()
    endpoint_memo = {}
    pace_lock = threading.Lock()
    last_gp_ts = [0.0]
    last_ch_ts = [0.0]
    total = len(iran_targets)
    done_cnt = 0

    def check_key(ckey, p, uri, use_gp):
        with memo_lock:
            if ckey in endpoint_memo:
                return ckey, endpoint_memo[ckey]
        cached_score = state_db.get_host_check_score(ckey) if state_db is not None else None
        if cached_score is None and min_pace_sec > 0:
            last_ref = last_gp_ts if use_gp else last_ch_ts
            provider_gap = min(min_pace_sec, 0.25) if use_gp else max(min_pace_sec, 0.75)
            with pace_lock:
                wait = provider_gap - (time.monotonic() - last_ref[0])
                if wait > 0:
                    time.sleep(wait)
                last_ref[0] = time.monotonic()
        res = _probe_iran_with_retry(p, state_db, return_score=True, prefer_globalping=use_gp, uri=uri)
        with memo_lock:
            endpoint_memo[ckey] = res
        return ckey, res

    chunk_size = max(max_workers * 4, 12)
    with cf.ThreadPoolExecutor(max_workers=max(1, max_workers)) as ex:
        for start in range(0, total, chunk_size):
            if len(iran_passed) >= target_pass:
                break
            by_ckey = defaultdict(list)
            rep_p = {}
            for it in iran_targets[start : start + chunk_size]:
                s24 = subnet24(it[1][1])
                if len(failed_hosts_by_s24[s24]) >= 2:
                    done_cnt += 1
                    continue
                ckey = _iran_cache_key(it[1], it[0])
                by_ckey[ckey].append(it)
                rep_p[ckey] = (it[1], it[0])
            if not by_ckey:
                if on_progress:
                    on_progress(done_cnt, total, len(iran_passed))
                continue
            futs = {
                ex.submit(check_key, ckey, p, u, (idx % 2 == 0)): ckey
                for idx, (ckey, (p, u)) in enumerate(rep_p.items())
            }
            for fut in cf.as_completed(futs):
                ckey = futs[fut]
                try:
                    _, (ok_iran, ir_score) = fut.result()
                except Exception:
                    done_cnt += len(by_ckey[ckey])
                    continue
                for it in by_ckey[ckey]:
                    done_cnt += 1
                    uri, p, gms, spd, _ = it
                    s24 = subnet24(p[1])
                    if ok_iran is True:
                        iran_passed.append((uri, p, gms, spd, float(ir_score)))
                    elif ok_iran is False:
                        failed_hosts_by_s24[s24].add(p[1].lower())
                        iran_fail_outcomes.append(_to_outcome(uri, p, "dead", "iran_blocked", spd, gms))
                        dead_added += 1
                if on_progress:
                    on_progress(done_cnt, total, len(iran_passed))
    return iran_passed, iran_fail_outcomes, dead_added


def _recheck_active_pool(active_items, xray_bin, state_db: StateDB, reporter: TelegramStatusReporter,
                         light_latency_only: bool = False, now: int | None = None,
                         check_iran: bool = False):
    """TCP-first pre-filter with zero-grace publishing, 1 MiB speed check, and Iran TTL re-verification."""
    if not active_items:
        return [], 0

    now_ts = int(now or time.time())
    dead_added = 0
    recheck_outcomes = []
    normalized = []
    for item in active_items:
        u, p = item[0], item[1]
        if not _is_public_feed_worthy(p):
            recheck_outcomes.append(_to_outcome(u, p, "slow", "feed_filter", 0, 0, speed_measured=False))
            continue
        if len(item) >= 7:
            normalized.append((u, p, item[2], item[3], int(item[4] or 0), int(item[5] or 0), int(item[6] or 0)))
        elif len(item) >= 6:
            normalized.append((u, p, item[2], item[3], int(item[4] or 0), int(item[5] or 0), 0))
        else:
            normalized.append((u, p, item[2], item[3], 0, 0, 0))

    if not normalized:
        if recheck_outcomes:
            state_db.record_outcomes(recheck_outcomes, now=now_ts)
        return [], 0

    grace_records = []
    surviving_active = []
    ir_rechecks_done = 0

    def _ir_mult(p_tuple, uri=""):
        nonlocal ir_rechecks_done
        cache_key = _iran_cache_key(p_tuple, uri)
        ir_score = state_db.get_host_check_score(cache_key, now=now_ts)
        if ir_score is None and check_iran and ir_rechecks_done < 40:
            ir_rechecks_done += 1
            ok_ir, sc_ir = _probe_iran_with_retry(p_tuple, state_db, return_score=True, prefer_globalping=True, uri=uri)
            if ok_ir is False:
                return 0.0
            ir_score = sc_ir if ok_ir is True else None
        if ir_score is not None and ir_score <= 0.0:
            return 0.0
        # Never treat missing/expired Iran check as a perfect 1.0 score.
        ir_weight = 0.78 + 0.22 * (ir_score if ir_score is not None else 0.70)
        return ir_weight * _protocol_rank_multiplier(p_tuple)

    # 1. Always TCP-probe 100% of active nodes first (retry transient TCP misses once in a low-contention batch)
    tcp_rtts = list(asyncio.run(check_tcp_async([(u, p) for u, p, _, _, _, _, _ in normalized], concurrency=TCP_SCAN_CONCURRENCY)))
    failed_tcp_indices = [idx for idx, rtt in enumerate(tcp_rtts) if rtt <= 0]
    if failed_tcp_indices:
        time.sleep(0.5)
        retry_pairs = [(normalized[idx][0], normalized[idx][1]) for idx in failed_tcp_indices]
        retry_rtts = asyncio.run(check_tcp_async(retry_pairs, concurrency=64, timeout=3.0))
        for idx, retry_rtt in zip(failed_tcp_indices, retry_rtts):
            if retry_rtt > 0:
                tcp_rtts[idx] = retry_rtt

    tcp_ok_items = []
    for (uri, p, prev_rtt, prev_spd, last_seen, spd_ts, prev_fails), tcp_rtt in zip(normalized, tcp_rtts):
        if tcp_rtt > 0:
            tcp_ok_items.append((uri, p, tcp_rtt, prev_rtt, prev_spd, last_seen, spd_ts, prev_fails))
        else:
            chash = full_identity(uri)
            if light_latency_only and prev_fails == 0:
                # Zero-Grace Publishing: grant 1 DB retry next cycle, do NOT publish failed node to configs.enc.
                grace_records.append((chash, "active_grace_tcp"))
            else:
                evict_status = "slow" if (prev_fails == 0 or (light_latency_only and prev_fails == 1)) else "dead"
                recheck_outcomes.append(_to_outcome(uri, p, evict_status, "active_tcp_fail", 0, 0, speed_measured=False))
                dead_added += 1

    # 2. Xray Real-Ping 204 probe: top MONITOR_204_TOP + stale (>=25m) + grace nodes in 10m monitor, 100% in hourly full
    ping_targets = []
    ping_target_hashes = set()
    for idx, entry in enumerate(tcp_ok_items):
        chash = full_identity(entry[0])
        last_seen = entry[5]
        prev_fails = entry[7]
        is_stale_ping = last_seen <= 0 or (now_ts - last_seen) >= MONITOR_204_TTL_SEC
        if not light_latency_only or idx < MONITOR_204_TOP or is_stale_ping or prev_fails > 0:
            ping_targets.append((entry[0], entry[1], entry[2], entry[4]))
            ping_target_hashes.add(chash)

    active_204 = {}
    for i in range(0, len(ping_targets), 80):
        batch = ping_targets[i : i + 80]
        for it, rtt in run_xray_batch_probe(batch, xray_bin, probe_google_204_sync, max_workers=32, base_port=24010):
            active_204[full_identity(it[0])] = (it, rtt)

    # Retry active nodes that failed the burst 204 probe once in a quiet low-concurrency batch
    missed_204_targets = [t for t in ping_targets if full_identity(t[0]) not in active_204]
    if missed_204_targets:
        for i in range(0, len(missed_204_targets), 40):
            batch = missed_204_targets[i : i + 40]
            for it, rtt in run_xray_batch_probe(
                batch,
                xray_bin,
                lambda port: probe_google_204_sync(port, timeout=7.0),
                max_workers=12,
                base_port=24010,
            ):
                active_204[full_identity(it[0])] = (it, rtt)

    # 3. Full-mode speed re-verification ONLY for stale active nodes (>= ACTIVE_SPEED_TTL_SEC), using 256 KiB
    active_fast_map = {}
    speed_target_hashes = set()
    if not light_latency_only:
        stale_speed = []
        for uri, p, _tcp_rtt, _prev_rtt, prev_spd, _last_seen, spd_ts, _prev_fails in tcp_ok_items:
            chash = full_identity(uri)
            if chash not in active_204:
                continue
            if spd_ts <= 0 or (now_ts - spd_ts) >= ACTIVE_SPEED_TTL_SEC:
                stale_speed.append((uri, p, active_204[chash][1], prev_spd))
                speed_target_hashes.add(chash)
        for i in range(0, len(stale_speed), 40):
            batch = stale_speed[i : i + 40]
            target_cdn = PAYLOAD_HOSTS[(i // 40) % len(PAYLOAD_HOSTS)]
            def _recheck_speed_and_yt(port, t=target_cdn):
                s = probe_throughput_sync(port, payload_bytes=FINAL_PAYLOAD_BYTES, target=t)
                if s >= FAST_BYTES_PER_SEC and not probe_youtube_204_sync(port):
                    return 0
                return s
            for it, spd in run_xray_batch_probe(
                batch,
                xray_bin,
                _recheck_speed_and_yt,
                max_workers=8,
                base_port=24060,
            ):
                active_fast_map[full_identity(it[0])] = spd

    for uri, p, tcp_rtt, prev_rtt, prev_spd, _last_seen, _spd_ts, prev_fails in tcp_ok_items:
        chash = full_identity(uri)
        ir_mult = _ir_mult(p, uri)
        if ir_mult <= 0.0:
            recheck_outcomes.append(_to_outcome(uri, p, "dead", "iran_blocked", 0, tcp_rtt, speed_measured=False))
            dead_added += 1
            continue
        if chash not in ping_target_hashes:
            # Fresh TCP + <25m Xray 204 cache: keep live in feed without rewriting last_seen so it rotates cleanly
            spd = max(FAST_BYTES_PER_SEC, int(prev_spd or FAST_BYTES_PER_SEC))
            surviving_active.append((uri, p, prev_rtt or tcp_rtt, spd, float(spd) * ir_mult))
            continue
        if chash not in active_204:
            if light_latency_only and prev_fails == 0:
                grace_records.append((chash, "active_grace_204"))
            else:
                evict_status = "slow" if (light_latency_only or prev_fails == 0) else "dead"
                recheck_outcomes.append(_to_outcome(uri, p, evict_status, "active_204_fail", 0, tcp_rtt, speed_measured=False))
                dead_added += 1
            continue
        new_rtt = active_204[chash][1]
        if light_latency_only or chash not in speed_target_hashes:
            spd = max(FAST_BYTES_PER_SEC, int(prev_spd or FAST_BYTES_PER_SEC))
            surviving_active.append((uri, p, new_rtt, spd, float(spd) * ir_mult))
            recheck_outcomes.append(_to_outcome(uri, p, "active", "ok", spd, new_rtt, speed_measured=False))
        else:
            spd = active_fast_map.get(chash, 0)
            if spd < FAST_BYTES_PER_SEC:
                if prev_fails == 0 and int(prev_spd or 0) >= FAST_BYTES_PER_SEC:
                    grace_records.append((chash, "active_grace_speed"))
                else:
                    recheck_outcomes.append(_to_outcome(uri, p, "slow", "active_slow", spd, new_rtt, speed_measured=False))
                    dead_added += 1
                continue
            surviving_active.append((uri, p, new_rtt, spd, float(spd) * ir_mult))
            recheck_outcomes.append(_to_outcome(uri, p, "active", "ok", spd, new_rtt, speed_measured=True))

    state_db.record_outcomes(recheck_outcomes, now=now_ts)
    for g_hash, g_reason in grace_records:
        state_db.record_active_grace(g_hash, g_reason, now=now_ts)
    reporter.update(activePool=len(surviving_active), tcpAlive=len(tcp_ok_items), xray204Passed=len(active_204))
    return surviving_active, dead_added


def run_collection(root_dir: Path, state_db_path: Path, output_dir: Path, sources_file: Path,
                   tg_sources_path: Path = None, check_iran: bool = True, mode: str = "full"):
    run_id = f"run-{int(time.time())}"
    t_start = time.monotonic()
    started_ts = int(time.time())
    state_db = StateDB(state_db_path)
    if state_db.get_host_check("meta:fair_rtt_v1", ok_ttl=30 * 86400, now=started_ts) is None:
        state_db.conn.execute("DELETE FROM seen_configs WHERE status = 'slow' OR reason = '204_fail'")
        state_db.conn.commit()
        state_db.set_host_check("meta:fair_rtt_v1", True, now=started_ts)
    traffic = TrafficTracker(root_dir / "traffic_persist.json")
    t_start_stats = traffic.sample(start_run=True)
    reporter = TelegramStatusReporter(sources_path=tg_sources_path, interval_sec=45.0)
    db_counts = state_db.counts()

    active_items = state_db.load_active_items(parse_uri, with_timestamps=True)
    effective_mode = mode
    if mode == "monitor" and len(active_items) < 50:
        if state_db.get_host_check("meta:monitor_full_cd", ok_ttl=2700, fail_ttl=2700, now=started_ts) is None:
            effective_mode = "full"
    if effective_mode == "full":
        state_db.set_host_check("meta:monitor_full_cd", True, now=started_ts)

    runner_label = (
        "GitHub Actions Cloud Hub (Serverless)"
        if os.environ.get("GITHUB_ACTIONS", "").lower() == "true"
        else os.environ.get("HOTARU_RUNNER_LABEL", "Cloud Hub (Serverless + GitHub Actions)")
    )
    reporter.start({
        "runId": run_id,
        "runnerLabel": runner_label,
        "stage": "active_recheck" if effective_mode == "monitor" else "scraping",
        "progressPct": 5,
        "startedAt": started_ts,
        "seenTotal": db_counts["seen_total"],
        "deadBlacklistTotal": db_counts["dead_total"],
        "activePool": len(active_items),
        "tcpAlive": 0,
        "xray204Passed": 0,
        "speedScreened": 0,
        "iranPassed": 0,
        "finalists": 0,
        "runTrafficMb": t_start_stats["runTrafficMb"],
        "todayTrafficMb": t_start_stats["todayTrafficMb"],
        "monthTrafficMb": t_start_stats["monthTrafficMb"],
        "totalTrafficMb": t_start_stats["totalTrafficMb"],
        "lastError": "",
        "note": (
            f"10m Xray Real-Ping check on {len(active_items)} active servers..."
            if effective_mode == "monitor"
            else "Starting parallel source scraping..."
        ),
    })

    dead_added = 0
    stage_timings = {}
    try:
        xray_bin = find_xray_binary()
        if not xray_bin:
            raise RuntimeError("Xray binary not found on server")

        if effective_mode == "monitor":
            t_st = time.monotonic()
            surviving_active, recheck_dead = _recheck_active_pool(
                active_items, xray_bin, state_db, reporter, light_latency_only=True, check_iran=check_iran
            )
            stage_timings["active_recheck"] = round(time.monotonic() - t_st, 2)
            dead_added += recheck_dead
            raw_uris = []
            filtered = {"dedup_total": 0, "skipped_known": len(active_items), "skipped_dead": 0, "new_candidates": []}
            new_cands = []
            tcp_alive = [(u, p, rtt) for u, p, rtt, _, _ in surviving_active]
            xray_204_ok = []
            screened_new = []
            iran_passed_new = []
            new_winners = []
        else:
            t_st = time.monotonic()
            src = json.loads(sources_file.read_text(encoding="utf-8"))
            cooled_sources = state_db.get_cooled_down_sources(now=started_ts)
            urls = [u.strip() for u in src.get("github_raw", []) + src.get("websites", []) if u.strip() and u.strip() not in cooled_sources]
            seen_tg = set()
            tg_channels = []
            for raw_ch in src.get("telegram_channels", []) + src.get("npv_telegram_channels", []):
                ch = raw_ch.strip().lstrip("@")
                if ch and ch.lower() not in seen_tg:
                    seen_tg.add(ch.lower())
                    tg_channels.append(ch)

            def fetch_one(target):
                kind, val = target
                if kind == "tg":
                    txt = http_get_text(f"https://t.me/s/{val}", timeout=11)
                    return (
                        list(reversed(extract_uris(txt)))[:60],
                        extract_npv_doc_refs_from_html(txt),
                        [],
                    )
                txt = http_get_text(val, timeout=12)
                dec_txt = maybe_b64(txt)
                return sample_uris_from_feed(txt, limit=2500), [], []

            jobs = [("tg", ch) for ch in tg_channels] + [("url", u) for u in urls]
            raw_uris = []
            npv_refs = []
            ssconf_refs = []
            done_jobs = 0
            with cf.ThreadPoolExecutor(max_workers=FETCH_WORKERS) as ex:
                futs = [ex.submit(fetch_one, j) for j in jobs]
                for fut in cf.as_completed(futs):
                    done_jobs += 1
                    try:
                        found, doc_refs, sc_refs = fut.result()
                        if found:
                            raw_uris.extend(found)
                        if doc_refs:
                            npv_refs.extend(doc_refs)
                        if sc_refs:
                            ssconf_refs.extend(sc_refs)
                    except Exception:
                        pass
                    if done_jobs % 20 == 0 or done_jobs == len(jobs):
                        pct = 5 + int(15 * done_jobs / max(1, len(jobs)))
                        reporter.update(
                            stage="scraping",
                            progressPct=pct,
                            rawTotal=len(raw_uris),
                            note=f"Scraping sources ({done_jobs}/{len(jobs)})",
                        )

            if ssconf_refs:
                seen_sc = set()
                unique_ssconfs = []
                for sc in ssconf_refs:
                    sc_key = sc.split("#", 1)[0].strip()
                    if sc_key and sc_key not in seen_sc:
                        seen_sc.add(sc_key)
                        unique_ssconfs.append(sc)
                        if len(unique_ssconfs) >= 64:
                            break
                if unique_ssconfs:
                    with cf.ThreadPoolExecutor(max_workers=12) as ex:
                        sc_futs = [
                            ex.submit(resolve_ssconf_url, sc, lambda u: http_get_text(u, timeout=6, max_bytes=65536))
                            for sc in unique_ssconfs
                        ]
                        for sf in cf.as_completed(sc_futs):
                            try:
                                resolved_ss = sf.result()
                                if resolved_ss:
                                    raw_uris.append(resolved_ss)
                            except Exception:
                                pass

            if npv_refs:
                npv_uris = fetch_and_decode_npv_refs(npv_refs, state_db, reporter=reporter)
                if npv_uris:
                    raw_uris.extend(npv_uris)

            # Deduplicate + skip known active + skip permanent DEAD blacklist
            reporter.update(stage="dedup", progressPct=22, rawTotal=len(raw_uris), note="Deduplicating & filtering DEAD blacklist...")
            filtered = deduplicate_and_filter_incremental(raw_uris, state_db)
            new_cands = filtered["new_candidates"]
            stage_timings["scrape_dedup"] = round(time.monotonic() - t_st, 2)

            # Stage 2: TCP-first across ALL new candidates AND active pool BEFORE Xray spin-up
            t_st = time.monotonic()
            new_pairs = [(uri, p) for uri, p, _ in new_cands]
            if len(new_pairs) > MAX_NEW_TCP_PROBES_PER_RUN:
                new_pairs = interleave_diverse_prefixes(new_pairs, keep_order=True)[:MAX_NEW_TCP_PROBES_PER_RUN]
            tcp_alive = []
            if new_pairs:
                reporter.update(
                    stage="tcp_scan",
                    progressPct=26,
                    dedupTotal=filtered["dedup_total"],
                    skippedKnown=filtered["skipped_known"],
                    skippedDead=filtered["skipped_dead"],
                    newCandidates=len(new_cands),
                    note=f"Fast TCP scan across {len(new_pairs)} new nodes...",
                )
                rtts = asyncio.run(check_tcp_async(new_pairs, concurrency=TCP_SCAN_CONCURRENCY))
                tcp_dead_outcomes = []
                for (uri, p), rtt in zip(new_pairs, rtts):
                    if rtt > 0:
                        tcp_alive.append((uri, p, rtt))
                    else:
                        tcp_dead_outcomes.append(_to_outcome(uri, p, "dead", "tcp_fail", 0, 0))
                        dead_added += 1
                state_db.record_outcomes(tcp_dead_outcomes)
            stage_timings["tcp_scan"] = round(time.monotonic() - t_st, 2)

            t_st = time.monotonic()
            reporter.update(
                stage="active_recheck",
                progressPct=34,
                tcpAlive=len(tcp_alive),
                note=f"Periodic TCP+204 & speed check on {len(active_items)} active servers...",
            )
            surviving_active, recheck_dead = _recheck_active_pool(
                active_items, xray_bin, state_db, reporter, now=started_ts, check_iran=check_iran
            )
            dead_added += recheck_dead
            stage_timings["active_recheck"] = round(time.monotonic() - t_st, 2)

            # Stage 3b: Fast Xray google_204 pre-filter across ALL regions/protocols without low-ping starvation
            t_st = time.monotonic()
            tcp_by_bucket = defaultdict(list)
            for item in interleave_diverse_prefixes(tcp_alive):
                tcp_by_bucket[item[1][7]].append(item)
            pre_204_pool = stratified_pick(tcp_by_bucket, XRAY_204_LIMIT)

            xray_204_ok = []
            if pre_204_pool:
                tested_204 = 0
                passed_204_count = 0
                reporter.update(stage="xray_204", progressPct=42, tcpAlive=len(tcp_alive), note=f"Fast Xray 204 pre-filter on {len(pre_204_pool)} nodes...")

                def on_204(_item, ok, _val):
                    nonlocal tested_204, passed_204_count
                    tested_204 += 1
                    if ok:
                        passed_204_count += 1
                    pct = 42 + int(16 * tested_204 / max(1, len(pre_204_pool)))
                    reporter.update(progressPct=pct, xray204Passed=passed_204_count, note=f"Xray 204: {tested_204}/{len(pre_204_pool)}")

                tested_204_candidates = []
                passed_hashes = set()
                for i in range(0, len(pre_204_pool), XRAY_204_BATCH_SIZE):
                    batch = pre_204_pool[i : i + XRAY_204_BATCH_SIZE]
                    tested_204_candidates.extend(batch)
                    res = run_xray_batch_probe(
                        batch,
                        xray_bin,
                        probe_google_204_sync,
                        max_workers=XRAY_204_WORKERS,
                        base_port=24120,
                        on_progress=on_204,
                    )
                    for (uri, p, _tcp_ms), google_ms in res:
                        xray_204_ok.append((uri, p, google_ms))
                        passed_hashes.add(full_identity(uri))
                    if len(xray_204_ok) >= XRAY_204_TARGET_PASS and i >= XRAY_204_BATCH_SIZE * 2:
                        break

                fail_204_outcomes = []
                for uri, p, _ in tested_204_candidates:
                    if full_identity(uri) not in passed_hashes:
                        fail_204_outcomes.append(_to_outcome(uri, p, "slow", "204_fail", 0, 0))
                        dead_added += 1
                state_db.record_outcomes(fail_204_outcomes)
            stage_timings["xray_204"] = round(time.monotonic() - t_st, 2)

        # Stage 3c: 256 KiB single-target payload screen on 204 survivors ONLY;
        # finalists are strictly qualified later over 2-3x 1 MiB payloads across distinct CDNs.
        t_st = time.monotonic()
        screened_new = []
        if xray_204_ok:
            fair_204 = interleave_diverse_prefixes(xray_204_ok)
            if len(fair_204) > MAX_SCREEN_CANDIDATES_HEALTHY:
                ok_by_bucket = defaultdict(list)
                for item in fair_204:
                    ok_by_bucket[item[1][7]].append(item)
                screen_pool = stratified_pick(ok_by_bucket, MAX_SCREEN_CANDIDATES_HEALTHY)
            else:
                screen_pool = fair_204
            tested_scr = 0
            passed_scr = 0
            reporter.update(stage="speed_screen", progressPct=60, xray204Passed=len(xray_204_ok), note=f"Running 256KiB speed screen on {len(screen_pool)} live nodes...")

            def on_scr(_item, ok, _val):
                nonlocal tested_scr, passed_scr
                tested_scr += 1
                if ok:
                    passed_scr += 1
                pct = 60 + int(15 * tested_scr / max(1, len(screen_pool)))
                reporter.update(progressPct=pct, speedScreened=passed_scr, note=f"Speed screen: {tested_scr}/{len(screen_pool)}")

            tested_screen_candidates = []
            fast_hashes = set()
            for i in range(0, len(screen_pool), 48):
                batch = screen_pool[i : i + 48]
                tested_screen_candidates.extend(batch)
                target_cdn = PAYLOAD_HOSTS[(i // 48) % len(PAYLOAD_HOSTS)]
                res = run_xray_batch_probe(
                    batch,
                    xray_bin,
                    lambda port, t=target_cdn: probe_throughput_sync(
                        port,
                        timeout=SCREEN_DEADLINE_SEC,
                        payload_bytes=MIN_PAYLOAD_BYTES,
                        target=t,
                        min_bytes_per_sec=SCREEN_MIN_BYTES_PER_SEC,
                    ),
                    max_workers=SPEED_SCREEN_WORKERS,
                    base_port=24220,
                    on_progress=on_scr,
                )
                for (uri, p, gms), spd in res:
                    if spd >= SCREEN_MIN_BYTES_PER_SEC:
                        screened_new.append((uri, p, gms, int(spd), float(spd)))
                        fast_hashes.add(full_identity(uri))
                if len(screened_new) >= SCREEN_TARGET_PASS:
                    break

            slow_outcomes = []
            for uri, p, gms in tested_screen_candidates:
                if full_identity(uri) not in fast_hashes:
                    slow_outcomes.append(_to_outcome(uri, p, "slow", "slow_screen", 0, gms))
                    dead_added += 1
            state_db.record_outcomes(slow_outcomes)
        stage_timings["speed_screen"] = round(time.monotonic() - t_st, 2)

        # Stage 3d: Optional Iran Globalping filter (disabled by default — replaced by 12x consecutive Real-Ping stability in Stage 3e)
        t_st = time.monotonic()
        screened_new.sort(key=lambda x: (x[3], -x[2]), reverse=True)
        iran_passed_new = []
        if screened_new:
            sub24_counts = Counter(subnet24(it[1][1]) for it in surviving_active)
            iran_targets = []
            for it in interleave_diverse_prefixes(screened_new, keep_order=True):
                s24 = subnet24(it[1][1])
                if sub24_counts[s24] >= 3:
                    continue
                sub24_counts[s24] += 1
                iran_targets.append(it)
                if len(iran_targets) >= MAX_FINALISTS:
                    break

            if ENABLE_GLOBALPING_FILTER:
                reporter.update(stage="iran_check", progressPct=77, speedScreened=len(screened_new), note="Checking Iran reachability (Globalping + check-host)...")

                def on_iran_prog(done, total, passed):
                    reporter.update(
                        progressPct=77 + int(8 * done / max(1, total)),
                        iranPassed=passed,
                    )

                iran_passed_new, iran_fail_outcomes, iran_dead = verify_iran_reachability_batch(
                    iran_targets,
                    state_db,
                    check_iran=check_iran,
                    target_pass=IRAN_TARGET_PASS,
                    max_workers=IRAN_CHECK_WORKERS,
                    on_progress=on_iran_prog,
                )
                dead_added += iran_dead
                state_db.record_outcomes(iran_fail_outcomes)
            else:
                # Globalping hard filter removed: pass all diverse 1+ MB/s candidates straight
                # into Stage 3e (dual 1 MiB + YouTube + 12x consecutive Real-Ping stability check).
                iran_passed_new = [(u, p, gms, spd, 1.0) for (u, p, gms, spd) in iran_targets]
                reporter.update(
                    stage="iran_check",
                    progressPct=85,
                    speedScreened=len(screened_new),
                    iranPassed=len(iran_passed_new),
                    note=f"Globalping filter disabled — running 12x Real-Ping stability on {len(iran_passed_new)} candidates...",
                )
        stage_timings["iran_check"] = round(time.monotonic() - t_st, 2)

        # Stage 3e: 2-3x 1MiB (early exit on 2/2 or 0/2) + YouTube 204 finalist qualification
        t_st = time.monotonic()
        new_winners = []
        if iran_passed_new:
            reporter.update(stage="finalist", progressPct=86, note=f"Dual 1MiB + YouTube finalist check on {len(iran_passed_new)} candidates...")
            final_fail_outcomes = []
            final_win_outcomes = []
            tested_fin = 0
            total_fin = len(iran_passed_new)
            ir_score_by_hash = {full_identity(u): float(ir_sc) for (u, _p, _g, _s, ir_sc) in iran_passed_new}

            def on_final(_item, ok, val):
                nonlocal tested_fin
                tested_fin += 1
                pct = 86 + int(9 * tested_fin / max(1, total_fin))
                reporter.update(progressPct=pct, finalists=len(new_winners), note=f"Finalist: {tested_fin}/{total_fin}")

            for i in range(0, total_fin, 24):
                batch = [(u, p, gms) for (u, p, gms, _spd, _ir) in iran_passed_new[i : i + 24]]
                res = run_xray_batch_probe(
                    batch, xray_bin, probe_finalist_details_sync, max_workers=FINALIST_WORKERS, base_port=24320, on_progress=on_final
                )
                passed_batch = {}
                for (uri, p, gms), detail in res:
                    final_spd, stability = detail if isinstance(detail, tuple) else (int(detail), 1.0)
                    if final_spd >= FAST_BYTES_PER_SEC:
                        passed_batch[full_identity(uri)] = (uri, p, gms, int(final_spd), float(stability))
                for uri, p, gms in batch:
                    ch = full_identity(uri)
                    if ch in passed_batch:
                        win = passed_batch[ch]
                        ir_sc = ir_score_by_hash.get(ch, 1.0)
                        stab_mult = max(0.35, win[4]) if win[4] > 0 else 1.0
                        rtt_factor = 1.0 / (1.0 + max(0.0, float(gms) - 80.0) / 1400.0)
                        rank_score = (
                            float(win[3])
                            * stab_mult
                            * rtt_factor
                            * (0.78 + 0.22 * max(0.0, min(1.0, ir_sc)))
                            * _protocol_rank_multiplier(win[1])
                        )
                        new_winners.append((win[0], win[1], win[2], win[3], rank_score))
                        final_win_outcomes.append(_to_outcome(win[0], win[1], "active", "ok", win[3], win[2]))
                    else:
                        final_fail_outcomes.append(_to_outcome(uri, p, "slow", "final_fail", 0, gms))
                        dead_added += 1
                reporter.update(
                    progressPct=86 + int(9 * min(total_fin, i + len(batch)) / max(1, total_fin)),
                    finalists=len(new_winners),
                )
            state_db.record_outcomes(final_win_outcomes + final_fail_outcomes)
        stage_timings["finalist_1mib"] = round(time.monotonic() - t_st, 2)

        # Stage 4: Merge active + new winners, strict /24 + root-domain + anti-DPI protocol ranking
        combined = surviving_active + new_winners
        final_nodes = select_diverse_final_nodes(combined, limit=MOBILE_FEED_LIMIT)

        duration_sec = int(time.monotonic() - t_start)
        db_after = state_db.counts()
        t_end_stats = traffic.sample(start_run=False)

        previous_feed_count = 0
        try:
            prev_meta = output_dir / "meta.json"
            if prev_meta.is_file():
                previous_feed_count = int(
                    json.loads(prev_meta.read_text(encoding="utf-8")).get("mobile_feed_count") or 0
                )
        except Exception:
            previous_feed_count = 0

        if (
            previous_feed_count >= 30
            and final_nodes
            and len(final_nodes) < int(previous_feed_count * 0.6)
        ):
            reporter.finish(
                stage="kept_existing",
                progressPct=100,
                deadBlacklistTotal=db_after["dead_total"],
                seenTotal=db_after["seen_total"],
                activePool=len(final_nodes),
                finalists=len(final_nodes),
                runTrafficMb=t_end_stats["runTrafficMb"],
                todayTrafficMb=t_end_stats["todayTrafficMb"],
                monthTrafficMb=t_end_stats["monthTrafficMb"],
                totalTrafficMb=t_end_stats["totalTrafficMb"],
                deadAdded=dead_added,
                durationSec=duration_sec,
                recordHistory=True,
                note=(
                    f"Only {len(final_nodes)} qualified nodes vs previous "
                    f"{previous_feed_count}; existing GitHub feed preserved."
                ),
            )
            return 2

        if not final_nodes:
            reporter.finish(
                stage="kept_existing",
                progressPct=100,
                deadBlacklistTotal=db_after["dead_total"],
                seenTotal=db_after["seen_total"],
                activePool=0,
                runTrafficMb=t_end_stats["runTrafficMb"],
                todayTrafficMb=t_end_stats["todayTrafficMb"],
                monthTrafficMb=t_end_stats["monthTrafficMb"],
                totalTrafficMb=t_end_stats["totalTrafficMb"],
                deadAdded=dead_added,
                durationSec=duration_sec,
                recordHistory=True,
                note="No qualified nodes found; existing GitHub feed preserved.",
            )
            return 2

        reporter.update(stage="publishing", progressPct=96, finalists=len(final_nodes), note="Resolving GeoIP & encrypting feed...")
        geo_map = resolve_geoip_batch([p[1] for _, p, _, _, _ in final_nodes])
        rebranded_lines = [
            rebrand_uri(u, idx + 1, p, geo_map.get(p[1]), spd)
            for idx, (u, p, ms, spd, _) in enumerate(final_nodes)
        ]
        text = "\n".join(rebranded_lines) + "\n"
        hub_key = resolve_aes_key_b64()
        enc_blob = encrypt_aes_gcm(text, hub_key)
        avg_bps = int(sum(x[3] for x in final_nodes) / len(final_nodes))
        max_bps = max(x[3] for x in final_nodes)
        protos_cnt = dict(Counter(p[0] for _, p, _, _, _ in final_nodes))
        countries_cnt = dict(Counter((geo_map.get(p[1]) or ("", "XX", ""))[1] or "XX" for _, p, _, _, _ in final_nodes))
        t_pub_stats = traffic.sample(start_run=False)

        meta = {
            "brand": "HotaruNet",
            "updated_at": int(time.time()),
            "mode": effective_mode,
            "raw_total": len(raw_uris),
            "unique": filtered["dedup_total"],
            "skipped_known": filtered["skipped_known"],
            "skipped_dead": filtered["skipped_dead"],
            "new_candidates": len(new_cands),
            "tcp_alive": len(tcp_alive),
            "xray_verified_working": len(final_nodes),
            "mobile_feed_count": len(rebranded_lines),
            "uris_sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(),
            "validation": "https-payload-fast",
            "min_payload_bytes": MIN_PAYLOAD_BYTES,
            "max_payload_bytes": MAX_PAYLOAD_BYTES,
            "fast_bytes_per_sec": FAST_BYTES_PER_SEC,
            "payload_deadline_sec": PAYLOAD_DEADLINE_SEC,
            "by_protocol": protos_cnt,
            "by_country": countries_cnt,
            "avg_bytes_per_sec": avg_bps,
            "max_bytes_per_sec": max_bps,
            "dead_blacklist_total": db_after["dead_total"],
            "seen_total": db_after["seen_total"],
            "stage_timings_sec": stage_timings,
            "traffic": t_pub_stats,
        }

        output_dir.mkdir(parents=True, exist_ok=True)
        outputs = {
            "configs.enc": enc_blob,
            "configs.txt": text,
            "configs.b64": base64.b64encode(text.encode("utf-8")).decode("ascii"),
            "meta.json": json.dumps(meta, indent=2, ensure_ascii=False),
        }
        with tempfile.TemporaryDirectory(prefix=".feed-", dir=output_dir) as staging:
            for name, content in outputs.items():
                (Path(staging) / name).write_text(content, encoding="utf-8")
            for name in outputs:
                os.replace(Path(staging) / name, output_dir / name)

        top_nodes_preview = []
        for u, p, ms, spd, _ in final_nodes[:250]:
            info = geo_map.get(p[1])
            flag = info[0] if info and info[0] else "🌐"
            top_nodes_preview.append(f"{flag} {p[0].upper()} ({p[5]}) {int(spd // 1024)}KB/s {ms}ms")

        reporter.finish(
            stage="done",
            progressPct=100,
            deadBlacklistTotal=db_after["dead_total"],
            seenTotal=db_after["seen_total"],
            activePool=len(final_nodes),
            publishedCount=len(final_nodes),
            avgSpeedKbps=int(avg_bps // 1024),
            maxSpeedKbps=int(max_bps // 1024),
            protocols=protos_cnt,
            countries=countries_cnt,
            topNodes=top_nodes_preview,
            lastPublishedAt=int(time.time()),
            runTrafficMb=t_pub_stats["runTrafficMb"],
            todayTrafficMb=t_pub_stats["todayTrafficMb"],
            monthTrafficMb=t_pub_stats["monthTrafficMb"],
            totalTrafficMb=t_pub_stats["totalTrafficMb"],
            deadAdded=dead_added,
            durationSec=duration_sec,
            recordHistory=True,
            note=(
                f"Xray Real-Ping check finished in {duration_sec}s ({len(final_nodes)} active servers)."
                if effective_mode == "monitor"
                else f"Full scan completed in {duration_sec}s, ready to publish to GitHub."
            ),
        )
        print(json.dumps({k: v for k, v in meta.items()}, indent=2, ensure_ascii=False))
        return 0
    except Exception as exc:
        t_err_stats = traffic.sample(start_run=False)
        reporter.finish(
            stage="error",
            progressPct=100,
            lastError=f"{type(exc).__name__}: {exc}",
            runTrafficMb=t_err_stats["runTrafficMb"],
            todayTrafficMb=t_err_stats["todayTrafficMb"],
            monthTrafficMb=t_err_stats["monthTrafficMb"],
            totalTrafficMb=t_err_stats["totalTrafficMb"],
            durationSec=int(time.monotonic() - t_start),
            recordHistory=True,
            note="Scanner execution error.",
        )
        raise
    finally:
        state_db.close()


def main(argv=None):
    root_dir = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="HotaruNet fast incremental server collector")
    parser.add_argument("--state-db", default=str(root_dir / ".cache" / "node_hub" / "state.db"))
    parser.add_argument("--output-dir", default=str(root_dir / ".cache" / "node_hub" / "data"))
    parser.add_argument("--sources", default=str(root_dir / "sources.json"))
    parser.add_argument("--tg-sources", default=str(root_dir / "tgcloud_sources.json"))
    parser.add_argument("--no-iran-check", action="store_true")
    parser.add_argument("--mode", choices=["full", "monitor"], default="full")
    args = parser.parse_args(argv)
    code = run_collection(
        root_dir=root_dir,
        state_db_path=Path(args.state_db),
        output_dir=Path(args.output_dir),
        sources_file=Path(args.sources),
        tg_sources_path=Path(args.tg_sources),
        check_iran=not args.no_iran_check,
        mode=args.mode,
    )
    sys.exit(code)


if __name__ == "__main__":
    main()


