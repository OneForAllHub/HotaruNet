"""Publish the bilingual HotaruNet landing page (docs/) to GitHub Pages."""
import base64
import hashlib
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
from gh_helper import REPO, api  # noqa: E402


def git_blob_sha(data: bytes) -> str:
    header = f"blob {len(data)}\0".encode("utf-8")
    return hashlib.sha1(header + data).hexdigest()


def main() -> None:
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    docs_dir = os.path.join(root, "docs")
    if not os.path.isdir(docs_dir):
        raise SystemExit(f"docs directory not found: {docs_dir}")

    uploaded = 0
    skipped = 0
    for walk_root, _, filenames in os.walk(docs_dir):
        for fname in sorted(filenames):
            full_path = os.path.join(walk_root, fname)
            rel_path = os.path.relpath(full_path, root).replace("\\", "/")
            data = open(full_path, "rb").read()
            local_sha = git_blob_sha(data)

            api_path = f"/repos/{REPO}/contents/{rel_path}"
            remote_sha = None
            try:
                meta = api(api_path + "?ref=main")
                remote_sha = meta.get("sha")
            except Exception:
                pass

            if remote_sha == local_sha:
                skipped += 1
                continue

            payload = {
                "message": f"docs(site): publish {rel_path}",
                "content": base64.b64encode(data).decode("ascii"),
                "branch": "main",
            }
            if remote_sha:
                payload["sha"] = remote_sha
            res = api(api_path, method="PUT", data=payload)
            print("pushed", rel_path, res["commit"]["sha"][:8])
            uploaded += 1

    print(f"Sync summary: {uploaded} uploaded, {skipped} unchanged")

    try:
        api(
            f"/repos/{REPO}/pages",
            method="POST",
            data={"source": {"branch": "main", "path": "/docs"}},
            headers={"Accept": "application/vnd.github+json"},
        )
        print("GitHub Pages enabled from main:/docs -> https://oneforallhub.github.io/HotaruNet/")
    except Exception as exc:
        msg = str(exc)
        if "409" in msg:
            print("GitHub Pages is already enabled -> https://oneforallhub.github.io/HotaruNet/")
        else:
            print("Could not enable GitHub Pages via API automatically:", msg)
            print("Enable manually in GitHub -> Settings -> Pages -> Source: Deploy from branch (main /docs)")


if __name__ == "__main__":
    main()
