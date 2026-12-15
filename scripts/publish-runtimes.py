#!/usr/bin/env python3
"""Publish LeoCode runtime tarballs to the runtimes-v1 GitHub release.

    python3 scripts/publish-runtimes.py [repo-root]

Uploads (or replaces) node/php/java tarballs from
runtime-packaging/out/runtimes/ to the `runtimes-v1` prerelease. The signed
manifests in android/app/src/main/assets/runtime/ pin these files by SHA-256,
so rebuild (scripts/build-runtime-package.py), re-sign
(scripts/sign-manifest.sh), copy the manifests, publish, and only then ship
an APK. See docs/reports/runtimes-packaging.md.

Token: $GITHUB_TOKEN / $GH_TOKEN if set, else the https remote in
.git/config (never printed). Stdlib only.
"""

import configparser
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

REPO = "souravrouth5/leocode-ide"
TAG = "runtimes-v1"
API = "https://api.github.com"


def token_from_git_config(root: Path) -> str:
    cfg = configparser.ConfigParser()
    cfg.read(root / ".git" / "config")
    for section in cfg.sections():
        if section.startswith("remote"):
            u = urllib.parse.urlparse(cfg.get(section, "url", fallback=""))
            if u.scheme == "https" and u.hostname == "github.com":
                token = u.password or u.username
                if token:
                    return token
    raise SystemExit("no token: set GITHUB_TOKEN or use an https git remote")


def api(token: str, method: str, path: str, data: bytes | None = None,
        ctype: str = "application/json"):
    url = path if path.startswith("https://") else API + path
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    if data is not None:
        req.add_header("Content-Type", ctype)
    try:
        with urllib.request.urlopen(req) as resp:
            body = resp.read()
            return resp.status, (json.loads(body) if body else {})
    except urllib.error.HTTPError as e:
        return e.code, {"raw": e.read().decode("utf-8", "replace")[:500]}


def main() -> int:
    root = Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()
    token = (os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
             or token_from_git_config(root))
    out = root / "runtime-packaging" / "out" / "runtimes"
    files = sorted(p.name for p in out.glob("*.tar.gz"))
    if not files:
        print("no tarballs found in runtime-packaging/out/runtimes/", file=sys.stderr)
        return 1

    status, rel = api(token, "GET", f"/repos/{REPO}/releases/tags/{TAG}")
    if status == 404:
        payload = json.dumps({
            "tag_name": TAG, "target_commitish": "main",
            "name": "LeoCode runtimes v1 (signed manifests)",
            "body": "Android arm64 runtime tarballs for LeoCode (Node.js, PHP, OpenJDK). "
                    "Manifests in the app's assets/runtime/*.json are Ed25519-signed and pin "
                    "these files by SHA-256. Installed in-app from the Runtimes tab.",
            "draft": False, "prerelease": True,
        }).encode()
        status, rel = api(token, "POST", f"/repos/{REPO}/releases", payload)
        print("create release:", status)
        if status not in (200, 201):
            print(rel)
            return 1
    elif status != 200:
        print("get release failed:", status, rel)
        return 1

    upload_url = rel["upload_url"].split("{")[0]
    existing = {a["name"]: a for a in rel.get("assets", [])}
    for name in files:
        path = out / name
        if name in existing:
            s, _ = api(token, "DELETE", f"/repos/{REPO}/releases/assets/{existing[name]['id']}")
            print(f"delete old {name}: {s}")
        s, r = api(token, "POST", f"{upload_url}?name={name}",
                   path.read_bytes(), "application/gzip")
        print(f"upload {name} ({path.stat().st_size} bytes): {s}")
        if s not in (200, 201):
            print(r)
            return 1
    print("PUBLISHED", TAG)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
