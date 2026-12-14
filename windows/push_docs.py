import os, sys, base64
sys.path.insert(0, os.path.dirname(__file__))
from gh_helper import REPO, api

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
files = [
    "README.md",
    "README.fa.md",
    "CHANGELOG_2.3.48.md",
    "distribution/scoop/hotarunet.json",
    "distribution/obtainium/com.hotarunet.client.json",
    "distribution/winget/OneForAllHub.HotaruNet.yaml",
    "distribution/winget/OneForAllHub.HotaruNet.locale.en-US.yaml",
    "distribution/winget/OneForAllHub.HotaruNet.installer.yaml",
    "assets/screenshots/windows-home-en.png",
]
for rel in files:
    full_path = os.path.join(root, rel)
    if not os.path.exists(full_path):
        continue
    path = f"/repos/{REPO}/contents/{rel}"
    sha = None
    try:
        sha = api(path + "?ref=main")["sha"]
    except Exception:
        pass
    content = open(full_path, "rb").read()
    payload = {"message": f"docs(release): v2.3.48 & SEO update ({rel})",
               "content": base64.b64encode(content).decode(), "branch": "main"}
    if sha:
        payload["sha"] = sha
    r = api(path, method="PUT", data=payload)
    print("pushed", rel, r["commit"]["sha"][:8])

desc = (
    "Autonomous zero-config Android & Windows VPN client (VLESS REALITY, XHTTP, Hysteria 2, Shadowsocks 2022, "
    "VMess, Trojan, Wintun TUN) with empirical speed shootout, instant hot-backup failover & Gaming Mode. "
    "فیلترشکن هوشمند، پرسرعت، گیمینگ و رایگان اندروید و ویندوز"
)
try:
    api(f"/repos/{REPO}", method="PATCH", data={"description": desc})
    topics = [
        "android", "android-vpn", "windows", "windows-vpn", "wintun", "tauri",
        "anticensorship", "auto-failover", "gaming-vpn", "free-vpn", "hysteria2",
        "iran-vpn", "vless-reality", "xhttp", "shadowsocks", "vmess", "trojan",
        "vpn", "xray-core", "zero-config"
    ]
    api(f"/repos/{REPO}/topics", method="PUT", data={"names": topics},
        headers={"Accept": "application/vnd.github+json"})
    print("description + topics updated")
except Exception as exc:
    print("Note: skipped repo description/topics update (needs Administration:write scope):", exc)
