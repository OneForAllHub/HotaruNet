"""URI parsing, deduplication identity, Xray-core throughput probing, and Iran check-tcp verification."""
import asyncio
import base64
import concurrent.futures as cf
import hashlib
import html
import http.client
import ipaddress
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

UA_BROWSER = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
)
PROTOS = ("vless", "vmess", "trojan", "ss", "hysteria2", "hy2")
CFG_RE = re.compile(r"(?:%s)://[^\s<>\"'`\\]+" % "|".join(PROTOS), re.I)
SSCONF_RE = re.compile(r"ssconf://[^\s<>\"'`\\]+", re.I)
UDP_PROTOS = ("hysteria2",)
DEFAULT_UDP_NOISE_FINALMASK = {
    "udp": [{
        "type": "noise",
        "settings": {"noise": [{"rand": "10-20", "delay": "10-16"}]},
    }]
}
DEFAULT_OUTLINE_TCP_FRAGMENT_FINALMASK = {
    "tcp": [{
        "type": "fragment",
        "settings": {"packets": "1-1", "length": "16-32", "delay": "5-12", "maxSplit": "4"},
    }]
}

IS_WINDOWS = os.name == "nt"
TCP_TIMEOUT = 1.4
PAYLOAD_DEADLINE_SEC = 8.0
MIN_PAYLOAD_BYTES = 256 * 1024
MAX_PAYLOAD_BYTES = 512 * 1024
FINAL_PAYLOAD_BYTES = 1024 * 1024
FAST_BYTES_PER_SEC = int(os.environ.get("HOTARU_FAST_BYTES_PER_SEC", "1000000"))
MIN_IR_OK = int(os.environ.get("HOTARU_MIN_IR_OK", "1"))

PAYLOAD_HOSTS = (
    ("speed.cloudflare.com", "/__down?bytes=1048576"),
    ("cdn.jsdelivr.net", "/npm/typescript@5.7.3/lib/typescript.js"),
)

BAD_SNI_TOKENS = (
    "fuck.rkn", "v2raynplus", "localhost", "127.0.0.1", "0.0.0.0", "example.com",
    "youtube.com", "googlevideo.com", "ytimg.com", "telegram.org", "t.me",
    "instagram.com", "facebook.com", "twitter.com", "x.com", "tiktok.com",
    "reddit.com", "openai.com", "chatgpt.com", "bbc.com", "voanews.com",
    "workers.dev", "pages.dev", "pornhub.com", "xvideos.com",
)
ALLOWED_CDN_TLS_PORTS = {443, 2053, 2083, 2087, 2096, 8443}
PLAIN_HTTP_PORTS = {80, 8080, 8880, 2052, 2082, 2086, 2095}
PEYVANHDA_BLOCK_IPS = {"10.10.34.34", "10.10.34.35", "10.10.34.36"}
EXCLUDED_SELF_HOSTS = {"31.56.7.237"}
EXCLUDED_SELF_SUBNET24 = {"31.56.7.0/24"}
CHECK_HOST_UA = {"User-Agent": "HotaruNet-Hub/2.0", "Accept": "application/json"}
_GLOBALPING_LOCK = threading.Lock()
_GLOBALPING_COOLDOWN_UNTIL = 0.0
ALLOWED_SS_METHODS = (
    "aes-128-gcm",
    "aes-256-gcm",
    "chacha20-ietf-poly1305",
    "xchacha20-ietf-poly1305",
    "2022-blake3-aes-128-gcm",
    "2022-blake3-aes-256-gcm",
    "2022-blake3-chacha20-poly1305",
)


def _extract_ss_credentials(parsed_url):
    raw_user = urllib.parse.unquote(parsed_url.username or "")
    if ":" not in raw_user:
        pad = raw_user + "=" * (-len(raw_user) % 4)
        try:
            raw_user = base64.urlsafe_b64decode(pad).decode("utf-8", errors="ignore")
        except Exception:
            return None
    if ":" not in raw_user:
        return None
    method, password = raw_user.split(":", 1)
    method_l = method.strip().lower()
    if method_l not in ALLOWED_SS_METHODS or not password:
        return None
    return method_l, password


def is_ip_literal(host: str) -> bool:
    try:
        ipaddress.ip_address(host.strip("[]"))
        return True
    except Exception:
        return False


def is_bad_sni(sni: str, security: str) -> bool:
    s = (sni or "").strip().lower().rstrip(".")
    for tok in BAD_SNI_TOKENS:
        if "." in tok:
            if s == tok or s.endswith("." + tok):
                return True
        elif tok in s:
            return True
    if security in ("reality", "tls"):
        if not s or "." not in s or is_ip_literal(s):
            return True
    return False


def extract_sni(uri: str) -> str:
    """Extract normalized TLS/REALITY SNI hostname from a proxy URI, or empty string if absent/IP."""
    try:
        raw_proto = uri.split("://", 1)[0].lower()
        if raw_proto == "vmess":
            body = uri[8:].split("#", 1)[0].strip()
            body += "=" * (-len(body) % 4)
            j = json.loads(base64.b64decode(body).decode("utf-8", errors="ignore"))
            sni = str(j.get("sni") or j.get("host") or "").strip().lower().rstrip(".")
        else:
            u = _safe_urlsplit_proxy(uri)
            q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}
            sni = str(q.get("sni") or q.get("peer") or q.get("host") or "").strip().lower().rstrip(".")
        if not sni or "." not in sni or is_ip_literal(sni):
            return ""
        return sni
    except Exception:
        return ""


def subnet24(host: str) -> str:
    try:
        ip = ipaddress.ip_address(host.strip("[]"))
        if ip.version == 4:
            parts = str(ip).split(".")
            return ".".join(parts[:3]) + ".0/24"
        return str(ip)[:16]
    except Exception:
        return host.lower()


def is_self_server(host: str) -> bool:
    h = (host or "").strip().lower()
    return h in EXCLUDED_SELF_HOSTS or subnet24(h) in EXCLUDED_SELF_SUBNET24


def _safe_urlsplit_proxy(uri: str):
    """Split proxy URI safely even when Base64 userinfo contains raw '/' or '+' before '@'."""
    if "://" in uri:
        scheme, rest = uri.split("://", 1)
        cut_candidates = [i for i in (rest.find("?"), rest.find("#")) if i >= 0]
        head_end = min(cut_candidates) if cut_candidates else len(rest)
        head = rest[:head_end]
        tail = rest[head_end:]
        at_idx = head.rfind("@")
        if at_idx > 0:
            userinfo = head[:at_idx].replace("+", "%2B").replace("/", "%2F")
            uri = f"{scheme}://{userinfo}@{head[at_idx + 1 :]}{tail}"
    return urllib.parse.urlsplit(uri)


def extract_ssconf_urls(text: str):
    """Extract Outline dynamic ssconf:// access-key URLs from raw text or HTML."""
    if not text:
        return []
    seen = set()
    out = []
    for m in SSCONF_RE.findall(html.unescape(text)):
        u = m.rstrip(".,;)]}")
        key = u.split("#", 1)[0]
        if key not in seen:
            seen.add(key)
            out.append(u)
    return out


def resolve_ssconf_url(ssconf_url: str, fetch_fn=None) -> str | None:
    """Resolve an Outline ssconf://host/path#tag dynamic key into a canonical ss://...?outline=1 URI."""
    if not ssconf_url or not ssconf_url.lower().startswith("ssconf://"):
        return None
    frag = ""
    base = ssconf_url.strip()
    if "#" in base:
        base, frag = base.split("#", 1)
    https_url = "https://" + base[len("ssconf://") :]
    try:
        if fetch_fn is not None:
            raw = fetch_fn(https_url)
        else:
            req = urllib.request.Request(https_url, headers={"User-Agent": UA_BROWSER, "Accept": "application/json, text/plain, */*"})
            with urllib.request.urlopen(req, timeout=6) as resp:
                raw = resp.read(65536).decode("utf-8", errors="ignore")
        body = (raw or "").strip()
        if not body:
            return None
        if body.lower().startswith("ss://"):
            u_base, _, u_frag = body.partition("#")
            sep = "&" if "?" in u_base else "/?"
            if "outline=" not in u_base.lower():
                u_base = f"{u_base}{sep}outline=1"
            final_frag = u_frag or frag
            return f"{u_base}#{final_frag}" if final_frag else u_base
        data = json.loads(body)
        if not isinstance(data, dict):
            return None
        server = str(data.get("server") or "").strip()
        port = int(data.get("server_port") or data.get("port") or 0)
        password = str(data.get("password") or "")
        method = str(data.get("method") or "chacha20-ietf-poly1305").strip().lower()
        if not server or not (1 <= port <= 65535) or not password or method not in ALLOWED_SS_METHODS:
            return None
        userinfo = base64.urlsafe_b64encode(f"{method}:{password}".encode("utf-8")).decode("ascii").rstrip("=")
        host_fmt = f"[{server}]" if ":" in server and not server.startswith("[") else server
        params = ["outline=1"]
        prefix = data.get("prefix")
        if isinstance(prefix, str) and prefix:
            params.append(f"prefix={urllib.parse.quote(prefix, safe='')}")
        uri = f"ss://{userinfo}@{host_fmt}:{port}/?{'&'.join(params)}"
        return f"{uri}#{frag}" if frag else uri
    except Exception:
        return None


def extract_wireguard_confs(text: str):
    """Extract standard WireGuard / AmneziaWG [Interface] + [Peer] blocks and convert to wireguard:// or awg:// URIs."""
    if not text:
        return []
    low_probe = text.lower()
    if "[interface]" not in low_probe or "[peer]" not in low_probe:
        return []
    cleaned = re.sub(r"(?i)<br\s*/?>", "\n", html.unescape(text))
    if "<" in cleaned and ">" in cleaned:
        cleaned = re.sub(r"<[^>]+>", "", cleaned)
    blocks = re.split(r"(?i)(?=\[interface\])", cleaned)
    uris = []
    for blk in blocks:
        if "[interface]" not in blk.lower() or "[peer]" not in blk.lower():
            continue
        section = ""
        iface = {}
        peer = {}
        is_awg = False
        for raw_line in blk.splitlines():
            line = raw_line.split("#", 1)[0].strip()
            if not line:
                continue
            if line.startswith("[") and line.endswith("]"):
                sec_name = line[1:-1].strip().lower()
                if sec_name in ("interface", "peer"):
                    section = sec_name
                else:
                    break
                continue
            if "=" not in line or not section:
                continue
            k, v = line.split("=", 1)
            k_l = k.strip().lower()
            v_s = v.strip()
            if not v_s or " " in v_s and k_l in ("privatekey", "publickey", "endpoint"):
                v_s = v_s.split()[0]
            if section == "interface":
                iface[k_l] = v_s
                if k_l in ("jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4"):
                    is_awg = True
            elif section == "peer":
                peer[k_l] = v_s
        priv = iface.get("privatekey", "")
        pub = peer.get("publickey", "")
        ep = peer.get("endpoint", "")
        if not priv or not pub or not ep or ":" not in ep:
            continue
        if ep.startswith("[") and "]:" in ep:
            host, port_s = ep[1:].split("]:", 1)
        else:
            host, port_s = ep.rsplit(":", 1)
        try:
            port = int(port_s.strip())
        except ValueError:
            continue
        host = host.strip()
        if not host or not (1 <= port <= 65535):
            continue
        addr = ",".join(x.strip() for x in iface.get("address", "172.16.0.2/32").split(",") if x.strip()) or "172.16.0.2/32"
        mtu_raw = iface.get("mtu", "1280")
        mtu = int(mtu_raw) if mtu_raw.isdigit() and 1200 <= int(mtu_raw) <= 1500 else 1280
        scheme = "awg" if is_awg else "wireguard"
        host_fmt = f"[{host}]" if ":" in host and not host.startswith("[") else host
        q_parts = [
            f"publickey={urllib.parse.quote(pub, safe='')}",
            f"address={urllib.parse.quote(addr, safe='')}",
            f"mtu={mtu}",
        ]
        psk = peer.get("presharedkey", "")
        if psk:
            q_parts.append(f"presharedkey={urllib.parse.quote(psk, safe='')}")
        uris.append(f"{scheme}://{urllib.parse.quote(priv, safe='')}@{host_fmt}:{port}?{'&'.join(q_parts)}")
    return uris


def extract_uris(text: str):
    if not text:
        return []
    return [m.rstrip(".,;)]}") for m in CFG_RE.findall(html.unescape(text))]


def maybe_b64(text: str) -> str:
    s = "".join(text.split())
    if not s or "://" in text[:250]:
        return text
    try:
        s += "=" * (-len(s) % 4)
        dec = base64.b64decode(s, validate=False).decode("utf-8", errors="ignore")
        return dec if "://" in dec else text
    except Exception:
        return text


def classify_bucket(proto: str, net: str, sec: str) -> str:
    net = (net or "tcp").lower()
    sec = (sec or "none").lower()
    if net in ("xhttp", "splithttp"):
        return "xhttp"
    if net == "httpupgrade":
        return "multi_proto"
    if net == "ws" and sec == "tls":
        return "ws_tls"
    if net == "grpc":
        return "grpc"
    if proto in ("trojan", "vmess", "ss", "hysteria2", "hy2", "wireguard", "wg", "awg", "masque"):
        return "multi_proto"
    if sec == "reality":
        return "reality_tcp"
    if sec == "tls":
        return "ws_tls"
    return "other"


def full_identity(uri: str) -> str:
    """Canonical SHA-256 hash ignoring remarks/labels and query key order."""
    low = uri.lower()
    if low.startswith("vmess://"):
        try:
            body = uri[8:].split("#", 1)[0].strip()
            body += "=" * (-len(body) % 4)
            cfg = json.loads(base64.b64decode(body).decode("utf-8", errors="ignore"))
            cfg.pop("ps", None)
            canon = json.dumps(cfg, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
            return hashlib.sha256(f"vmess:{canon}".encode("utf-8")).hexdigest()
        except Exception:
            pass
    base = uri.split("#", 1)[0].strip()
    if base.lower().startswith("wg://"):
        base = "wireguard://" + base[5:]
    elif base.lower().startswith("hy2://"):
        base = "hysteria2://" + base[6:]
    if "?" in base:
        left, q_str = base.split("?", 1)
        pairs = sorted(urllib.parse.parse_qsl(q_str, keep_blank_values=True))
        base = f"{left}?{urllib.parse.urlencode(pairs)}"
    return hashlib.sha256(base.encode("utf-8")).hexdigest()


def parse_uri(uri: str):
    """Return (proto, host, port, dedup_key, is_reality, net, sec, bucket) or None."""
    try:
        raw_proto = uri.split("://", 1)[0].lower()
        proto = raw_proto
        if proto == "hy2":
            proto = "hysteria2"
        elif proto in ("wg", "awg"):
            proto = "wireguard"
        if proto not in ("vless", "vmess", "trojan", "ss", "hysteria2"):
            return None

        if proto == "vmess":
            body = uri[8:].split("#")[0].strip()
            body += "=" * (-len(body) % 4)
            j = json.loads(base64.b64decode(body).decode("utf-8", errors="ignore"))
            host, port = str(j["add"]).strip(), int(j["port"])
            if not host or is_self_server(host) or not (1 <= port <= 65535):
                return None
            net = (j.get("net") or "tcp").lower()
            sec = "tls" if (j.get("tls") or "").lower() == "tls" else "none"
            if sec == "none":
                return None
            if port in PLAIN_HTTP_PORTS:
                return None
            sni = str(j.get("sni") or j.get("host") or host)
            if is_bad_sni(sni, sec):
                return None
            if net in ("ws", "xhttp", "splithttp", "grpc") and ("cloudflare" in sni.lower() or "cdn" in sni.lower()) and port not in ALLOWED_CDN_TLS_PORTS:
                return None
            dedup_key = f"vmess|{host.lower()}|{port}|{net}|{j.get('path', '')}"
            bucket = classify_bucket(proto, net, sec)
            return proto, host, port, dedup_key, False, net, sec, bucket

        u = _safe_urlsplit_proxy(uri)
        host, port = u.hostname, u.port
        if proto in ("hysteria2", "masque") and not port:
            port = 443
        if not host or is_self_server(host) or not port or not (1 <= port <= 65535):
            return None
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}

        if proto == "wireguard":
            secret_key = urllib.parse.unquote(u.username or "").strip().replace(" ", "+")
            pub_key = (q.get("publickey") or q.get("pbk") or q.get("public_key") or "").strip().replace(" ", "+")
            if not secret_key or not pub_key:
                return None
            is_awg = raw_proto == "awg" or bool(q.get("fm") or q.get("finalmask") or q.get("awn"))
            net = "awg" if is_awg else "wg"
            dedup_key = f"wireguard|{host.lower()}|{port}|{pub_key[:16]}"
            bucket = classify_bucket(proto, net, "none")
            return proto, host, port, dedup_key, False, net, "none", bucket

        if proto == "masque":
            secret_key = urllib.parse.unquote(u.username or "").strip().replace(" ", "+")
            pub_key = (q.get("pbk") or q.get("publickey") or q.get("public_key") or "").strip().replace(" ", "+")
            sni = (q.get("sni") or q.get("host") or "consumer-masque.cloudflareclient.com").strip()
            if not (secret_key and pub_key) and not q.get("path"):
                return None
            if any(tok in sni.lower() for tok in BAD_SNI_TOKENS):
                return None
            dedup_key = f"masque|{host.lower()}|{port}|{sni.lower()}"
            bucket = classify_bucket(proto, "masque", "tls")
            return proto, host, port, dedup_key, False, "masque", "tls", bucket

        net = q.get("type", "tcp").lower()
        if net == "raw":
            net = "tcp"
        sec = q.get("security", "none").lower()
        if proto in ("trojan", "hysteria2") and sec == "none":
            sec = "tls"
        if proto != "ss" and sec == "none":
            return None
        if sec in ("tls", "reality") and port in PLAIN_HTTP_PORTS:
            return None
        sni = q.get("sni") or q.get("host") or ""
        if net in ("ws", "xhttp", "splithttp", "grpc") and sec == "tls" and ("cloudflare" in sni.lower() or "cdn" in sni.lower()) and port not in ALLOWED_CDN_TLS_PORTS:
            return None
        has_pin = bool((q.get("pcs") or q.get("pinSHA256") or "").strip())
        if (q.get("allowInsecure") in ("1", "true") or q.get("insecure") in ("1", "true")) and not has_pin:
            return None
        if proto == "ss":
            if q.get("security") in ("reality", "tls") or _extract_ss_credentials(u) is None:
                return None
            if q.get("outline") in ("1", "true") or q.get("prefix"):
                return None
        if is_bad_sni(sni, sec):
            return None
        reality = sec == "reality" and bool(q.get("pbk"))
        if sec == "reality" and not q.get("pbk"):
            return None
        path = q.get("path") or q.get("serviceName") or ""
        dedup_key = f"{proto}|{host.lower()}|{port}|{net}|{sni.lower()}|{path}"
        bucket = classify_bucket(proto, net, sec)
        return proto, host, port, dedup_key, reality, net, sec, bucket
    except Exception:
        return None


def _parse_custom_finalmask(q: dict):
    raw_fm = (q.get("fm") or q.get("finalmask") or "").strip()
    if not raw_fm:
        return None
    try:
        obj = json.loads(raw_fm)
        return obj if isinstance(obj, dict) else None
    except Exception:
        return None


def uri_to_xray_outbound(uri: str, tag: str, use_tls_fragment: bool = True):
    """Convert proxy URI into an Xray outbound dict, or None if unsupported."""
    try:
        raw_proto = uri.split("://", 1)[0].lower()
        proto = raw_proto
        if proto == "hy2":
            proto = "hysteria2"
        elif proto in ("wg", "awg"):
            proto = "wireguard"
        if proto not in ("vless", "vmess", "trojan", "ss", "hysteria2"):
            return None
        if proto == "vmess":
            body = uri[8:].split("#")[0].strip()
            body += "=" * (-len(body) % 4)
            j = json.loads(base64.b64decode(body).decode("utf-8", errors="ignore"))
            host, port = str(j["add"]).strip(), int(j["port"])
            uid = str(j["id"]).strip()
            net = (j.get("net") or "tcp").lower()
            tls = (j.get("tls") or "none").lower()
            sni = j.get("sni") or j.get("host") or host
            stream = {"network": "tcp" if net in ("tcp", "raw", "") else net, "security": "tls" if tls == "tls" else "none"}
            if stream["security"] == "tls":
                stream["tlsSettings"] = {"serverName": sni}
                if use_tls_fragment:
                    stream["finalmask"] = {
                        "tcp": [{
                            "type": "fragment",
                            "settings": {"packets": "tlshello", "length": "100-200", "delay": "10-20", "maxSplit": "10"},
                        }]
                    }
            if net == "ws":
                ws_cfg = {"path": j.get("path") or "/"}
                ws_host = j.get("host") or sni or host
                if ws_host:
                    ws_cfg["host"] = ws_host
                stream["wsSettings"] = ws_cfg
            elif net == "grpc":
                stream["grpcSettings"] = {"serviceName": j.get("path") or ""}
            elif net in ("xhttp", "splithttp"):
                stream["network"] = "xhttp"
                stream["xhttpSettings"] = {"path": j.get("path") or "/", "host": j.get("host") or host, "mode": "auto"}
            elif net == "httpupgrade":
                stream["httpupgradeSettings"] = {"path": j.get("path") or "/", "host": j.get("host") or host}
            elif net not in ("tcp", "raw", ""):
                return None
            return {
                "tag": tag,
                "protocol": "vmess",
                "settings": {"vnext": [{"address": host, "port": port, "users": [{"id": uid, "alterId": int(j.get("aid") or 0), "security": j.get("scy") or "auto"}]}]},
                "streamSettings": stream,
            }

        if proto == "hysteria2":
            u = _safe_urlsplit_proxy(uri)
            host, port = u.hostname, u.port or 443
            if not host or not (1 <= port <= 65535):
                return None
            auth_pw = urllib.parse.unquote(u.username or "")
            if u.password:
                auth_pw = f"{auth_pw}:{urllib.parse.unquote(u.password)}"
            if not auth_pw:
                return None
            q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}
            sni = q.get("sni") or q.get("peer") or host
            pin = (q.get("pinSHA256") or q.get("pcs") or "").strip().replace(":", "").lower()
            tls_cfg = {"serverName": sni, "alpn": ["h3"]}
            if pin:
                tls_cfg["pinnedPeerCertSha256"] = pin
            return {
                "tag": tag,
                "protocol": "hysteria",
                "settings": {"address": host, "port": port, "version": 2},
                "streamSettings": {
                    "network": "hysteria",
                    "security": "tls",
                    "tlsSettings": tls_cfg,
                    "hysteriaSettings": {"version": 2, "auth": auth_pw},
                },
            }

        if proto == "wireguard":
            u = _safe_urlsplit_proxy(uri)
            host, port = u.hostname, u.port
            if not host or not port or not (1 <= port <= 65535):
                return None
            q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}
            secret_key = urllib.parse.unquote(u.username or "").strip().replace(" ", "+")
            pub_key = (q.get("publickey") or q.get("pbk") or q.get("public_key") or "").strip().replace(" ", "+")
            if not secret_key or not pub_key:
                return None
            raw_addrs = [x.strip() for x in (q.get("address") or "172.16.0.2/32").split(",") if x.strip()]
            v4_addrs = [a for a in raw_addrs if ":" not in a] or ["172.16.0.2/32"]
            mtu_raw = q.get("mtu", "1280")
            mtu = max(1200, min(1500, int(mtu_raw))) if str(mtu_raw).isdigit() else 1280
            ep_host = f"[{host}]" if ":" in host and not host.startswith("[") else host
            peer = {"endpoint": f"{ep_host}:{port}", "publicKey": pub_key}
            psk = (q.get("presharedkey") or q.get("psk") or "").strip().replace(" ", "+")
            if psk:
                peer["preSharedKey"] = psk
            wg_settings = {
                "secretKey": secret_key,
                "address": v4_addrs,
                "peers": [peer],
                "mtu": mtu,
                "remoteDNS": ["1.1.1.1", "1.0.0.1"],
            }
            if "reserved" in q:
                res_bytes = [int(x.strip()) for x in q["reserved"].split(",") if x.strip().isdigit()]
                if len(res_bytes) == 3:
                    wg_settings["reserved"] = res_bytes
            out = {"tag": tag, "protocol": "wireguard", "settings": wg_settings}
            custom_fm = _parse_custom_finalmask(q)
            if custom_fm:
                out["streamSettings"] = {"finalmask": custom_fm}
            elif use_tls_fragment or raw_proto == "awg":
                out["streamSettings"] = {"finalmask": DEFAULT_UDP_NOISE_FINALMASK}
            return out

        if proto == "masque":
            u = _safe_urlsplit_proxy(uri)
            host, port = u.hostname, u.port or 443
            if not host or not (1 <= port <= 65535):
                return None
            q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}
            secret_key = urllib.parse.unquote(u.username or "").strip().replace(" ", "+")
            pub_key = (q.get("pbk") or q.get("publickey") or q.get("public_key") or "").strip().replace(" ", "+")
            sni = (q.get("sni") or q.get("host") or "consumer-masque.cloudflareclient.com").strip()
            alpn_list = [x.strip() for x in (q.get("alpn") or "h3").split(",") if x.strip()] or ["h3"]
            raw_addrs = [x.strip() for x in (q.get("address") or "172.16.0.2/32").split(",") if x.strip()]
            v4_addrs = [a for a in raw_addrs if ":" not in a] or ["172.16.0.2/32"]
            masque_cfg = {}
            if q.get("host"):
                masque_cfg["host"] = q["host"]
            if q.get("path"):
                masque_cfg["path"] = q["path"]
            if secret_key and pub_key:
                masque_cfg["warp"] = {
                    "privateKey": secret_key,
                    "publicKey": pub_key,
                    "address": v4_addrs,
                }
            elif not masque_cfg.get("path"):
                return None
            stream = {
                "network": "masque",
                "security": "tls",
                "tlsSettings": {"serverName": sni, "alpn": alpn_list},
                "masqueSettings": masque_cfg,
            }
            custom_fm = _parse_custom_finalmask(q)
            if custom_fm:
                stream["finalmask"] = custom_fm
            elif use_tls_fragment:
                stream["finalmask"] = DEFAULT_UDP_NOISE_FINALMASK
            return {
                "tag": tag,
                "protocol": "masque",
                "settings": {"address": host, "port": port, "remoteDNS": ["1.1.1.1", "1.0.0.1"]},
                "streamSettings": stream,
            }

        if proto not in ("vless", "trojan", "ss"):
            return None

        u = _safe_urlsplit_proxy(uri)
        host, port = u.hostname, u.port
        if not host or not port or not (1 <= port <= 65535):
            return None
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items() if v}
        net = q.get("type", "tcp").lower()
        if net == "raw":
            net = "tcp"
        if net not in ("tcp", "ws", "grpc", "httpupgrade", "xhttp", "splithttp"):
            return None

        sec = q.get("security", "none").lower()
        stream = {"network": "xhttp" if net == "splithttp" else net, "security": sec if sec in ("tls", "reality") else "none"}
        sni = q.get("sni") or q.get("host") or host
        fp = q.get("fp") or "chrome"

        if sec == "reality":
            pbk = q.get("pbk", "")
            if not pbk:
                return None
            stream["realitySettings"] = {
                "serverName": sni,
                "fingerprint": fp,
                "publicKey": pbk,
                "shortId": q.get("sid", ""),
                "spiderX": q.get("spx", "/"),
            }
        elif sec == "tls" or proto == "trojan":
            stream["security"] = "tls"
            tls_cfg = {"serverName": sni, "fingerprint": fp}
            if "alpn" in q:
                alpn_list = [x.strip() for x in q["alpn"].split(",") if x.strip()]
                if alpn_list:
                    tls_cfg["alpn"] = alpn_list
            pcs = q.get("pcs", "").strip()
            if pcs:
                tls_cfg["pinnedPeerCertSha256"] = pcs
            vcn = q.get("vcn", "").strip()
            if vcn:
                tls_cfg["verifyPeerCertByName"] = vcn
            stream["tlsSettings"] = tls_cfg
            if use_tls_fragment:
                stream["finalmask"] = {
                    "tcp": [{
                        "type": "fragment",
                        "settings": {"packets": "tlshello", "length": "100-200", "delay": "10-20", "maxSplit": "10"},
                    }]
                }

        if net == "ws":
            ws_cfg = {"path": q.get("path", "/")}
            ws_host = q.get("host") or sni or host
            if ws_host:
                ws_cfg["host"] = ws_host
            stream["wsSettings"] = ws_cfg
        elif net == "grpc":
            stream["grpcSettings"] = {"serviceName": q.get("serviceName", q.get("path", ""))}
        elif net == "httpupgrade":
            stream["httpupgradeSettings"] = {"path": q.get("path", "/"), "host": q.get("host", host)}
        elif net in ("xhttp", "splithttp"):
            stream["xhttpSettings"] = {"path": q.get("path", "/"), "host": q.get("host", host), "mode": q.get("mode", "auto")}
        elif net == "tcp" and q.get("headerType") == "http":
            stream["tcpSettings"] = {
                "header": {
                    "type": "http",
                    "request": {"path": [q.get("path", "/")], "headers": {"Host": [q.get("host", host)]}},
                }
            }

        if proto == "vless":
            uid = urllib.parse.unquote(u.username or "")
            if not uid:
                return None
            enc = (q.get("encryption") or "none").strip()
            if stream["security"] == "none" and enc.lower() in ("", "none"):
                return None
            user = {"id": uid, "encryption": enc}
            flow = q.get("flow", "").strip()
            if net == "tcp" and flow in ("xtls-rprx-vision", "xtls-rprx-vision-udp443"):
                user["flow"] = flow
            return {
                "tag": tag,
                "protocol": "vless",
                "settings": {"vnext": [{"address": host, "port": port, "users": [user]}]},
                "streamSettings": stream,
            }

        if proto == "trojan":
            pwd = urllib.parse.unquote(u.username or "")
            if not pwd:
                return None
            return {
                "tag": tag,
                "protocol": "trojan",
                "settings": {"servers": [{"address": host, "port": port, "password": pwd}]},
                "streamSettings": stream,
            }

        if proto == "ss":
            creds = _extract_ss_credentials(u)
            if not creds:
                return None
            method_l, password = creds
            ss_stream = {"network": "tcp", "security": "none"}
            if use_tls_fragment or q.get("outline") in ("1", "true") or q.get("prefix"):
                ss_stream["finalmask"] = DEFAULT_OUTLINE_TCP_FRAGMENT_FINALMASK
            return {
                "tag": tag,
                "protocol": "shadowsocks",
                "settings": {"servers": [{"address": host, "port": port, "method": method_l, "password": password}]},
                "streamSettings": ss_stream,
            }
        return None
    except Exception:
        return None


def find_xray_binary():
    which_x = shutil.which("xray")
    if which_x:
        return which_x
    root = Path(__file__).resolve().parent.parent
    for cand in [
        Path("/usr/local/bin/xray"),
        root / ".cache" / "xray" / "xray.exe",
        root.parent / "xray" / "xray.exe",
        root / "windows" / "bin" / "xray.exe",
    ]:
        if cand.exists():
            return str(cand)
    return None


async def check_tcp_async(items, concurrency=800, timeout=TCP_TIMEOUT):
    """Measure TCP connect RTT for [(uri, parsed_tuple), ...]. UDP protocols get nominal 50ms RTT."""
    sem = asyncio.Semaphore(concurrency)

    async def probe(item):
        p = item[1]
        if p[0] in UDP_PROTOS:
            return 50
        host, port = p[1], p[2]
        async with sem:
            t0 = time.perf_counter()
            try:
                conn = asyncio.open_connection(host, port)
                _, writer = await asyncio.wait_for(conn, timeout=timeout)
                rtt = max(1, int((time.perf_counter() - t0) * 1000))
                writer.close()
                try:
                    await writer.wait_closed()
                except Exception:
                    pass
                return rtt
            except Exception:
                return -1

    return await asyncio.gather(*(probe(it) for it in items))


def probe_google_204_sync(port: int, timeout: float = 5.0) -> int:
    ctx = ssl.create_default_context()
    conn = None
    active_socket = None

    def abort():
        sock = active_socket or (conn.sock if conn is not None else None)
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
                sock.close()
            except OSError:
                pass

    watchdog = threading.Timer(timeout, abort)
    watchdog.daemon = True
    watchdog.start()
    try:
        t0 = time.perf_counter()
        conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=timeout, context=ctx)
        conn.set_tunnel("www.google.com", 443)
        connect_fn = getattr(conn, "connect", None)
        if callable(connect_fn):
            connect_fn()
            active_socket = conn.sock
        conn.request("GET", "/generate_204", headers={"User-Agent": UA_BROWSER, "Connection": "close"})
        if active_socket is None:
            active_socket = conn.sock
        resp = conn.getresponse()
        resp.read()
        if resp.status not in (200, 204):
            return -1
        return max(1, int((time.perf_counter() - t0) * 1000))
    except Exception:
        return -1
    finally:
        watchdog.cancel()
        watchdog.join()
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass


def probe_youtube_204_sync(port: int, timeout: float = 4.0) -> bool:
    """Verify both www.youtube.com and i.ytimg.com return HTTP 204 over the tunnel (parity with v2.3.50 clients)."""
    ctx = ssl.create_default_context()
    for yt_host in ("www.youtube.com", "i.ytimg.com"):
        conn = None
        try:
            conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=timeout, context=ctx)
            conn.set_tunnel(yt_host, 443)
            conn.request("GET", "/generate_204", headers={"User-Agent": UA_BROWSER, "Connection": "close"})
            resp = conn.getresponse()
            if resp.status != 204:
                return False
        except Exception:
            return False
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
    return True


def probe_throughput_sync(port: int, timeout: float = PAYLOAD_DEADLINE_SEC, *,
                          payload_bytes: int = MIN_PAYLOAD_BYTES, target=None,
                          min_bytes_per_sec: int = FAST_BYTES_PER_SEC) -> int:
    """Measure completed payload transfer speed in bytes/sec including CONNECT+TLS+headers."""
    overall_started = time.perf_counter()
    deadline = overall_started + min(timeout, PAYLOAD_DEADLINE_SEC)
    ctx = ssl.create_default_context()
    targets = (target,) if target else PAYLOAD_HOSTS
    for host, path in targets:
        target_started = time.perf_counter()
        budget_left = deadline - target_started
        if budget_left <= 0:
            break
        conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=budget_left, context=ctx)
        response = None
        active_socket = None

        def abort():
            sock = active_socket or conn.sock
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                    sock.close()
                except OSError:
                    pass

        watchdog = threading.Timer(budget_left, abort)
        watchdog.daemon = True
        watchdog.start()
        try:
            conn.set_tunnel(host, 443)
            # Complete SOCKS/HTTP CONNECT + TLS handshake + HTTP TTFB/initial window before timing sustained throughput
            connect_fn = getattr(conn, "connect", None)
            if callable(connect_fn):
                connect_fn()
                active_socket = conn.sock
            req_started = time.perf_counter()
            conn.request("GET", path, headers={
                "User-Agent": UA_BROWSER,
                "Connection": "close",
                "Accept-Encoding": "identity",
            })
            if active_socket is None:
                active_socket = conn.sock
            response = conn.getresponse()
            ctype = response.getheader("Content-Type", "").split(";", 1)[0].strip().lower()
            if (response.status != 200
                    or ctype not in ("application/octet-stream", "application/javascript", "text/javascript")
                    or response.getheader("Content-Encoding", "identity").lower() != "identity"):
                continue
            total = 0
            warmup_bytes = 0
            transfer_started = None
            mid_bytes = 0
            mid_time = None
            half_target = max(1, payload_bytes // 2)
            while total < payload_bytes:
                budget_left = deadline - time.perf_counter()
                if budget_left <= 0:
                    return 0
                active_socket.settimeout(min(3.5, budget_left))
                chunk = response.read1(min(16384, payload_bytes - total))
                if not chunk:
                    break
                total += len(chunk)
                if transfer_started is None:
                    if payload_bytes >= 65536 and total < payload_bytes:
                        warmup_bytes = total
                        transfer_started = time.perf_counter()
                    else:
                        transfer_started = req_started
                if mid_time is None and total >= warmup_bytes + half_target and total < payload_bytes:
                    mid_bytes = total
                    mid_time = time.perf_counter()
            finished = time.perf_counter()
            if transfer_started is None:
                transfer_started = req_started
            measured_bytes = max(1, total - warmup_bytes) if warmup_bytes > 0 else total
            elapsed = max(0.000001, finished - transfer_started)
            if finished <= deadline and total == payload_bytes:
                # Dual-window anti-burst check for sustained payloads (>= 256 KiB):
                # reject nodes that burst into TCP buffers in the first half and collapse on the tail.
                if payload_bytes >= 262144 and mid_time is not None and mid_bytes > warmup_bytes:
                    w1_bytes = mid_bytes - warmup_bytes
                    w2_bytes = total - mid_bytes
                    w1_elapsed = max(0.000001, mid_time - transfer_started)
                    w2_elapsed = max(0.000001, finished - mid_time)
                    if w1_bytes >= 32768 and w2_bytes >= 32768 and w2_elapsed >= 0.15:
                        w1_bps = w1_bytes / w1_elapsed
                        w2_bps = w2_bytes / w2_elapsed
                        if w2_bps < (min_bytes_per_sec * 0.55) or w2_bps < (w1_bps * 0.22):
                            continue
                speed = measured_bytes / elapsed
                if measured_bytes >= min_bytes_per_sec * elapsed:
                    return max(min_bytes_per_sec, int(speed))
        except Exception:
            pass
        finally:
            watchdog.cancel()
            watchdog.join()
            if response is not None:
                response.close()
            conn.close()
    return 0


def compute_sample_stability(samples) -> float:
    """Return a multiplier reflecting speed consistency across distinct CDN sample transfers."""
    fast = [s for _, s in samples if s >= FAST_BYTES_PER_SEC]
    if len(fast) < 2:
        return 0.0
    ratio = min(fast) / max(1, max(fast))
    if len(samples) == 2 and len(fast) == 2 and ratio >= 0.65:
        return 1.0 + 0.05 * ratio
    return 0.88 + 0.12 * ratio


def qualify_samples(samples):
    fast = [(host, speed) for host, speed in samples if speed >= FAST_BYTES_PER_SEC]
    if len(fast) < 2 or len({host for host, _ in fast}) < 2:
        return 0
    return sorted(speed for _, speed in fast)[-2]


STABILITY_PROBES = int(os.environ.get("HOTARU_STABILITY_PROBES", "12"))
STABILITY_MIN_PASS_RATIO = float(os.environ.get("HOTARU_STABILITY_MIN_PASS_RATIO", "0.80"))
STABILITY_PROBE_TIMEOUT_SEC = float(os.environ.get("HOTARU_STABILITY_PROBE_TIMEOUT_SEC", "2.5"))


def compute_ping_stability_multiplier(ok_count: int, total: int, avg_ms: float, jitter_ms: float) -> float:
    """Score a node from 10-20 consecutive real-ping 204 checks (success rate + low delay + low jitter)."""
    if total <= 0 or ok_count <= 0:
        return 0.0
    ratio = ok_count / float(total)
    if ratio < STABILITY_MIN_PASS_RATIO:
        return 0.0
    rtt_factor = 1.0 / (1.0 + max(0.0, avg_ms - 80.0) / 1000.0)
    jitter_factor = 1.0 / (1.0 + max(0.0, jitter_ms) / 800.0)
    return round(ratio * (0.65 + 0.35 * rtt_factor) * (0.75 + 0.25 * jitter_factor), 4)


def probe_real_ping_stability_sync(
    port: int,
    count: int = STABILITY_PROBES,
    timeout: float = STABILITY_PROBE_TIMEOUT_SEC,
) -> tuple[int, int, int, int]:
    """Run consecutive real-ping HTTPS 204 checks through Xray.

    Returns (ok_count, total, avg_rtt_ms, jitter_ms).
    """
    n = max(1, int(count))
    rtts: list[int] = []
    for _ in range(n):
        ms = probe_google_204_sync(port, timeout=timeout)
        if ms > 0:
            rtts.append(int(ms))
    if not rtts:
        return 0, n, 0, 0
    avg_ms = int(sum(rtts) / len(rtts))
    jitter_ms = int(max(rtts) - min(rtts)) if len(rtts) > 1 else 0
    return len(rtts), n, avg_ms, jitter_ms


def probe_finalist_details_sync(port: int) -> tuple[int, float]:
    """Probe two distinct CDNs (1 MiB each), YouTube 204, and 12x consecutive real-ping stability."""
    s0_target = PAYLOAD_HOSTS[0]
    s0_speed = probe_throughput_sync(port, payload_bytes=FINAL_PAYLOAD_BYTES, target=s0_target)
    s1_target = PAYLOAD_HOSTS[1]
    s1_speed = probe_throughput_sync(port, payload_bytes=FINAL_PAYLOAD_BYTES, target=s1_target)
    samples = [(s0_target[0], s0_speed), (s1_target[0], s1_speed)]
    fast_so_far = sum(1 for _, s in samples if s >= FAST_BYTES_PER_SEC)
    if fast_so_far == 1:
        retry_target = s0_target if s0_speed < FAST_BYTES_PER_SEC else s1_target
        retry_speed = probe_throughput_sync(port, payload_bytes=FINAL_PAYLOAD_BYTES, target=retry_target)
        samples.append((retry_target[0], retry_speed))
    speed = qualify_samples(samples)
    if speed <= 0:
        return 0, 0.0
    if not probe_youtube_204_sync(port):
        return 0, 0.0
    ok_cnt, total_cnt, avg_ping_ms, jitter_ms = probe_real_ping_stability_sync(port)
    ping_stab = compute_ping_stability_multiplier(ok_cnt, total_cnt, float(avg_ping_ms), float(jitter_ms))
    if ping_stab <= 0.0:
        return 0, 0.0
    return speed, compute_sample_stability(samples) * ping_stab


def probe_finalist_sync(port: int) -> int:
    return probe_finalist_details_sync(port)[0]


def run_xray_batch_probe(items_with_meta, xray_bin, probe_fn, max_workers=20, base_port=24100,
                         on_progress=None, depth=0):
    """Run local Xray HTTP CONNECT inbounds for items and return list of (item, val)."""
    if not xray_bin or not items_with_meta or depth > 7:
        return []

    inbounds, outbounds, rules, valid_map = [], [], [], {}
    for idx, item in enumerate(items_with_meta):
        out_cfg = uri_to_xray_outbound(item[0], f"out_{idx}", use_tls_fragment=True)
        if not out_cfg:
            continue
        port = base_port + idx
        inbounds.append({
            "tag": f"in_{idx}",
            "port": port,
            "listen": "127.0.0.1",
            "protocol": "http",
            "settings": {"timeout": 8},
        })
        outbounds.append(out_cfg)
        rules.append({"type": "field", "inboundTag": [f"in_{idx}"], "outboundTag": f"out_{idx}"})
        valid_map[idx] = (port, item)

    if not inbounds:
        return []

    cfg = {
        "log": {"loglevel": "none"},
        "inbounds": inbounds,
        "outbounds": outbounds,
        "routing": {"domainStrategy": "AsIs", "rules": rules},
    }
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8") as tf:
        json.dump(cfg, tf)
        cfg_path = tf.name

    proc = None
    results = []
    try:
        proc = subprocess.Popen([xray_bin, "run", "-c", cfg_path], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(0.45)
        if proc.poll() is not None:
            if len(items_with_meta) > 1:
                mid = len(items_with_meta) // 2
                return (
                    run_xray_batch_probe(items_with_meta[:mid], xray_bin, probe_fn, max_workers, base_port, on_progress, depth + 1)
                    + run_xray_batch_probe(items_with_meta[mid:], xray_bin, probe_fn, max_workers, base_port + mid, on_progress, depth + 1)
                )
            return []

        with cf.ThreadPoolExecutor(max_workers=min(max_workers, len(valid_map))) as ex:
            futs = {ex.submit(probe_fn, valid_map[idx][0]): idx for idx in valid_map}
            for fut in cf.as_completed(futs):
                idx = futs[fut]
                try:
                    val = fut.result()
                except Exception:
                    val = -1
                metric = val[0] if isinstance(val, (tuple, list)) and val else val
                ok = bool(isinstance(metric, (int, float)) and metric > 0)
                if ok:
                    results.append((valid_map[idx][1], val))
                if on_progress:
                    on_progress(valid_map[idx][1], ok, val)
    finally:
        if proc and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=2)
        try:
            os.remove(cfg_path)
        except Exception:
            pass
    return results


def is_iranian_node(node_name: str, node_info=None) -> bool:
    if node_info and isinstance(node_info, (list, tuple)) and node_info:
        cc = node_info[0].lower() if isinstance(node_info[0], str) else ""
        if cc == "ir":
            return True
        if cc:
            return False
    if node_name:
        first = node_name.lower().split(".")[0]
        return first == "ir" or (first.startswith("ir") and first[2:].isdigit())
    return False


def _is_tcp_probe_ok(node_result) -> bool:
    if not node_result:
        return False
    if isinstance(node_result, list):
        return any(_is_tcp_probe_ok(x) for x in node_result)
    if isinstance(node_result, dict):
        if "error" in node_result:
            return False
        return "time" in node_result or "address" in node_result
    return False


def _is_ping_probe_ok(node_result) -> bool:
    """Return True when check-ping returned at least one 'OK' ICMP reply from this probe."""
    if not isinstance(node_result, list) or not node_result:
        return False
    outer = node_result[0]
    if not isinstance(outer, list):
        return False
    return any(isinstance(pkt, list) and pkt and pkt[0] == "OK" for pkt in outer)


def _required_ir_passes(target_count: int, min_ok: int) -> int:
    if target_count <= 2:
        return 1
    if target_count <= 4:
        return min(2, min_ok)
    return min(min_ok, target_count)


def _check_host_verify(endpoint: str, target_str: str, cache_key: str, predicate,
                       state_db=None, timeout: int = 10, min_ir_ok: int = MIN_IR_OK,
                       return_score: bool = False):
    """Verify reachability from Iranian check-host probes; fail-indeterminate (None) on API/node outage."""
    if state_db is not None:
        if return_score:
            cached_score = state_db.get_host_check_score(cache_key)
            if cached_score is not None:
                return (cached_score > 0.0, cached_score)
        else:
            cached = state_db.get_host_check(cache_key)
            if cached is not None:
                return cached

    iran_params = "&".join(f"node=ir{i}.node.check-host.net" for i in range(1, 9))
    target = urllib.parse.quote(target_str)
    init_url = f"https://check-host.net/{endpoint}?host={target}&{iran_params}&max_nodes=8"

    init_data = None
    for _attempt in range(2):
        try:
            req = urllib.request.Request(init_url, headers=CHECK_HOST_UA)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                if data.get("error") == "limit_exceeded":
                    time.sleep(1.2)
                    continue
                if data.get("ok") == 1 and data.get("request_id"):
                    init_data = data
                    break
                return (None, 0.0) if return_score else None
        except urllib.error.HTTPError as exc:
            if exc.code == 429:
                time.sleep(1.2)
                continue
            return (None, 0.0) if return_score else None
        except Exception:
            return (None, 0.0) if return_score else None

    if not init_data:
        return (None, 0.0) if return_score else None

    nodes_info = init_data.get("nodes") or {}
    iran_nodes = [k for k in nodes_info if is_iranian_node(k, nodes_info.get(k))]
    if not iran_nodes:
        return (None, 0.0) if return_score else None

    req_id = init_data["request_id"]
    poll_url = f"https://check-host.net/check-result/{req_id}"
    needed = _required_ir_passes(len(iran_nodes), min_ir_ok)
    last_data = {}
    for poll_idx in range(4):
        time.sleep(0.85 if poll_idx == 0 else 1.1)
        try:
            req = urllib.request.Request(poll_url, headers=CHECK_HOST_UA)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                if isinstance(data, dict) and data:
                    last_data = data
                    ok_cnt = 0
                    failed_cnt = 0
                    responded_cnt = 0
                    for n in iran_nodes:
                        val = data.get(n)
                        if val is not None:
                            responded_cnt += 1
                            if predicate(val):
                                ok_cnt += 1
                            else:
                                failed_cnt += 1
                    all_responded = responded_cnt == len(iran_nodes)
                    if ok_cnt >= needed:
                        score_pct = max(1, min(100, int(round(100.0 * ok_cnt / max(1, responded_cnt)))))
                        if state_db is not None:
                            state_db.set_host_check(cache_key, True, score_pct=score_pct)
                        return (True, score_pct / 100.0) if return_score else True
                    if all_responded or (len(iran_nodes) - failed_cnt) < needed:
                        break
        except Exception:
            pass

    if not last_data:
        return (None, 0.0) if return_score else None
    responded = sum(1 for n in iran_nodes if last_data.get(n) is not None)
    if responded < needed:
        return (None, 0.0) if return_score else None
    if state_db is not None:
        state_db.set_host_check(cache_key, False, score_pct=0)
    return (False, 0.0) if return_score else False


def check_host_verify_tcp(host: str, port: int, state_db=None, timeout: int = 10,
                          min_ir_ok: int = MIN_IR_OK, return_score: bool = False):
    """Return True if TCP-reachable from >=min_ir_ok Iranian probes on check-host.net, False if blocked, None if indeterminate."""
    h = host.lower()
    p = int(port)
    return _check_host_verify(
        "check-tcp",
        f"{h}:{p}",
        f"tcp:{h}:{p}",
        _is_tcp_probe_ok,
        state_db=state_db,
        timeout=timeout,
        min_ir_ok=min_ir_ok,
        return_score=return_score,
    )


def check_host_verify_ping(host: str, state_db=None, timeout: int = 10,
                           min_ir_ok: int = MIN_IR_OK, return_score: bool = False):
    """Return True if ICMP-reachable from >=min_ir_ok Iranian probes (used for UDP/QUIC protocols like Hysteria2)."""
    h = host.lower()
    return _check_host_verify(
        "check-ping",
        h,
        f"ping:{h}",
        _is_ping_probe_ok,
        state_db=state_db,
        timeout=timeout,
        min_ir_ok=min_ir_ok,
        return_score=return_score,
    )


def globalping_verify_iran(host: str, port: int | None, proto: str = "tcp", timeout: int = 8,
                           return_score: bool = False, sni: str | None = None):
    """Verify reachability from real Iranian residential/eyeball probes on Globalping API.

    Uses Layer-7 HTTPS (TLS handshake with real SNI) for TCP TLS/REALITY protocols when SNI is provided,
    and requires an eyeball quorum (>= 2 of 3 probes or >= 67%) to reject datacenter-only false passes.
    """
    global _GLOBALPING_COOLDOWN_UNTIL
    now_mono = time.monotonic()
    with _GLOBALPING_LOCK:
        if now_mono < _GLOBALPING_COOLDOWN_UNTIL:
            return (None, 0.0) if return_score else None

    use_icmp = proto in UDP_PROTOS or not port
    use_https_sni = bool(not use_icmp and sni and "." in sni and not is_ip_literal(sni))
    if use_https_sni:
        payload = {
            "type": "http",
            "target": str(host).lower(),
            "measurementOptions": {
                "protocol": "HTTPS",
                "port": int(port),
                "request": {
                    "host": str(sni).strip().lower(),
                    "path": "/",
                    "method": "HEAD",
                },
            },
            "locations": [
                {"magic": "IR+eyeball-network", "limit": 3},
            ],
        }
    else:
        payload = {
            "type": "ping",
            "target": str(host).lower(),
            "measurementOptions": (
                {"protocol": "icmp", "packets": 2}
                if use_icmp
                else {"protocol": "tcp", "port": int(port), "packets": 1}
            ),
            "locations": [
                {"magic": "IR+eyeball-network", "limit": 3},
            ],
        }
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json",
        "User-Agent": "HotaruNet-Hub/2.0",
    }
    meas_id = None
    try:
        req = urllib.request.Request(
            "https://api.globalping.io/v1/measurements",
            data=json.dumps(payload).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            rheaders = getattr(resp, "headers", None)
            if rheaders:
                rem = rheaders.get("X-RateLimit-Remaining")
                reset_s = rheaders.get("X-RateLimit-Reset")
                if rem is not None and int(rem) <= 3:
                    cd = min(600.0, float(reset_s or 300.0))
                    with _GLOBALPING_LOCK:
                        _GLOBALPING_COOLDOWN_UNTIL = time.monotonic() + cd
            data = json.loads(resp.read().decode("utf-8"))
            meas_id = data.get("id")
    except urllib.error.HTTPError as exc:
        if exc.code == 429:
            rheaders = getattr(exc, "headers", None)
            cd = 300.0
            if rheaders:
                ra = rheaders.get("Retry-After") or rheaders.get("X-RateLimit-Reset")
                if ra:
                    try:
                        cd = min(600.0, max(30.0, float(ra)))
                    except ValueError:
                        pass
            with _GLOBALPING_LOCK:
                _GLOBALPING_COOLDOWN_UNTIL = time.monotonic() + cd
        return (None, 0.0) if return_score else None
    except Exception:
        return (None, 0.0) if return_score else None

    if not meas_id:
        return (None, 0.0) if return_score else None

    poll_url = f"https://api.globalping.io/v1/measurements/{urllib.parse.quote(str(meas_id))}"
    finished_cnt = 0
    ok_cnt = 0
    for poll_idx in range(4 if use_https_sni else 3):
        time.sleep((1.0 if poll_idx == 0 else 1.2) if use_https_sni else (0.9 if poll_idx == 0 else 1.0))
        try:
            req = urllib.request.Request(poll_url, headers=CHECK_HOST_UA)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                poll_data = json.loads(resp.read().decode("utf-8"))
            if not isinstance(poll_data, dict):
                continue
            results = poll_data.get("results") or []
            finished_cnt = 0
            ok_cnt = 0
            for item in results:
                res_obj = item.get("result") or {}
                stats = res_obj.get("stats") or {}
                timings = res_obj.get("timings") or {}
                raw_status = res_obj.get("status")
                is_fin = raw_status in ("finished", "failed") or (isinstance(stats, dict) and stats.get("rcv", 0) > 0)
                if is_fin:
                    finished_cnt += 1
                    if use_https_sni:
                        status_code = res_obj.get("statusCode")
                        resolved_addr = str(res_obj.get("resolvedAddress") or "").strip()
                        raw_out = str(res_obj.get("rawOutput") or "").lower()
                        is_spoofed = (
                            resolved_addr in PEYVANHDA_BLOCK_IPS
                            or "peyvandha" in raw_out
                            or "10.10.34." in raw_out
                        )
                        if (
                            raw_status == "finished"
                            and not is_spoofed
                            and isinstance(status_code, int)
                            and 100 <= status_code <= 599
                        ):
                            ok_cnt += 1
                    else:
                        if isinstance(stats, dict) and (
                            stats.get("rcv", 0) > 0
                            or (isinstance(timings, list) and any(isinstance(t, dict) and t.get("rtt") is not None for t in timings))
                        ):
                            ok_cnt += 1
            needed = 1
            if ok_cnt >= needed:
                score_pct = max(1, min(100, int(round(100.0 * ok_cnt / max(1, finished_cnt)))))
                return (True, score_pct / 100.0) if return_score else True
            if poll_data.get("status") != "in-progress" or (results and finished_cnt == len(results)):
                break
        except Exception:
            pass

    if finished_cnt >= 1:
        return (False, 0.0) if return_score else False
    return (None, 0.0) if return_score else None
