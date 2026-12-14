import os, json, urllib.request

TOKEN = os.environ["GH_TOKEN"]
REPO = "OneForAllHub/HotaruNet"

def api(path, method="GET", data=None, headers=None, raw=False):
    h = {"Authorization": f"Bearer {TOKEN}", "User-Agent": "HotaruNet",
         "Accept": "application/vnd.github+json"}
    if headers:
        h.update(headers)
    body = data if isinstance(data, (bytes, type(None))) else json.dumps(data).encode()
    if isinstance(data, dict):
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(path if path.startswith("http") else f"https://api.github.com{path}",
                                 data=body, method=method, headers=h)
    with urllib.request.urlopen(req) as r:
        txt = r.read()
        return json.loads(txt) if txt else {}

if __name__ == "__main__":
    print("user:", api("/user")["login"])
    repo = api(f"/repos/{REPO}")
    print("permissions:", repo["permissions"])
    try:
        rel = api(f"/repos/{REPO}/releases/latest")
        print("latest:", rel["tag_name"], rel["id"], [a["name"] for a in rel["assets"]])
    except Exception as e:
        print("latest release error:", e)
