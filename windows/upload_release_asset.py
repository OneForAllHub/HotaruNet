import os, sys, hashlib, urllib.request, urllib.error
sys.path.insert(0, os.path.dirname(__file__))
from gh_helper import TOKEN, REPO, api

zip_path = os.path.join(os.path.dirname(__file__), "bin", "HotaruNet_v2.3.48_windows_x64.zip")
name = os.path.basename(zip_path)
rel = api(f"/repos/{REPO}/releases/tags/v2.3.48")
for a in rel["assets"]:
    if a["name"] == name:
        api(f"/repos/{REPO}/releases/assets/{a['id']}", method="DELETE")
        print("deleted old asset")

data = open(zip_path, "rb").read()
sha = hashlib.sha256(data).hexdigest().upper()
url = f"https://uploads.github.com/repos/{REPO}/releases/{rel['id']}/assets?name={name}"
req = urllib.request.Request(url, data=data, method="POST", headers={
    "Authorization": f"Bearer {TOKEN}", "User-Agent": "HotaruNet",
    "Content-Type": "application/zip", "Accept": "application/vnd.github+json"})
with urllib.request.urlopen(req, timeout=900) as r:
    res = __import__("json").loads(r.read())
print("uploaded:", res["name"], res["size"], res["browser_download_url"])
print("local sha256:", sha)
