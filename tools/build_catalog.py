#!/usr/bin/env python3
"""Generate static catalog.json for store.itsash.in from GitHub releases."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

OWNER = "its-ash"
TOPIC = "ash-store"
HEX64 = re.compile(r"\b([0-9a-fA-F]{64})\b")


def resolve_token() -> str | None:
    for env in ("GITHUB_TOKEN", "GH_TOKEN"):
        val = os.environ.get(env, "").strip()
        if val:
            return val
    try:
        out = subprocess.check_output(
            ["gh", "auth", "token"], stderr=subprocess.DEVNULL, text=True, timeout=5
        ).strip()
        return out or None
    except Exception:
        return None


def http_get(url: str, token: str | None = None, api: bool = False, timeout: int = 20) -> bytes | None:
    headers = {"User-Agent": "ash-store-catalog-builder"}
    if api:
        headers["Accept"] = "application/vnd.github+json"
        headers["X-GitHub-Api-Version"] = "2022-11-28"
        if token:
            headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            return res.read()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def search_repos(owner: str, topic: str, token: str | None) -> list[dict]:
    items: list[dict] = []
    page = 1
    while True:
        q = urllib.parse.quote(f"topic:{topic} user:{owner} fork:true")
        url = f"https://api.github.com/search/repositories?q={q}&per_page=100&page={page}"
        raw = http_get(url, token=token, api=True)
        if not raw:
            break
        data = json.loads(raw)
        batch = data.get("items") or []
        items.extend(batch)
        if len(batch) < 100 or len(items) >= int(data.get("total_count", 0)):
            break
        page += 1
    return [r for r in items if not r.get("archived")]


def parse_sha256(url: str | None) -> str | None:
    if not url:
        return None
    try:
        raw = http_get(url, timeout=15)
        if not raw:
            return None
        m = HEX64.search(raw.decode("utf-8", errors="replace"))
        return m.group(1).lower() if m else None
    except Exception:
        return None


def fetch_app(repo: dict, owner: str, token: str | None) -> dict | None:
    name = repo["name"]
    branch = repo.get("default_branch") or "main"
    manifest_raw = http_get(f"https://raw.githubusercontent.com/{owner}/{name}/{branch}/store.json")
    if not manifest_raw:
        return None
    try:
        m = json.loads(manifest_raw)
    except Exception:
        return None
    if not isinstance(m, dict) or m.get("listed") is False:
        return None
    app_id = m.get("id")
    app_name = m.get("name")
    pkg = m.get("package")
    if not (isinstance(app_id, str) and isinstance(app_name, str) and isinstance(pkg, str)):
        return None

    manifest = {
        "id": app_id,
        "name": app_name,
        "package": pkg,
        "tagline": m.get("tagline") or "",
        "description": m.get("description") or "",
        "category": m.get("category") or "Apps",
        "icon": m.get("icon"),
        "homepage": m.get("homepage"),
        "screenshots": [str(s) for s in (m.get("screenshots") or [])],
        "listed": True,
    }

    release = None
    rel_raw = http_get(f"https://api.github.com/repos/{owner}/{name}/releases/latest", token=token, api=True)
    if rel_raw:
        j = json.loads(rel_raw)
        assets = j.get("assets") or []
        apks = [a for a in assets if str(a.get("name", "")).lower().endswith(".apk")]
        apk = next((a for a in apks if a.get("name") == f"{app_id}.apk"), None) or (apks[0] if apks else None)
        apk_name = apk.get("name") if apk else None
        sha_names = {f"{app_id}.apk.sha256"}
        if apk_name:
            sha_names.add(f"{apk_name}.sha256")
        sha_asset = next((a for a in assets if a.get("name") in sha_names), None)
        sha_url = sha_asset.get("browser_download_url") if sha_asset else None
        apk_sha256 = parse_sha256(sha_url)
        release = {
            "tag": j.get("tag_name") or "",
            "notes": (j.get("body") or "").strip(),
            "publishedAt": j.get("published_at") or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "htmlUrl": j.get("html_url") or "",
            "apkName": apk_name,
            "apkUrl": apk.get("browser_download_url") if apk else None,
            "apkSize": apk.get("size") if apk else None,
            "apkSha256": apk_sha256,
            "sha256Url": sha_url,
        }

    return {
        "repo": name,
        "branch": branch,
        "htmlUrl": repo.get("html_url") or f"https://github.com/{owner}/{name}",
        "stars": int(repo.get("stargazers_count") or 0),
        "manifest": manifest,
        "release": release,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Build static catalog.json for Ash Store.")
    parser.add_argument("--out", default="catalog.json", help="Output JSON path")
    parser.add_argument("--owner", default=OWNER)
    parser.add_argument("--topic", default=TOPIC)
    args = parser.parse_args()

    token = resolve_token()
    repos = search_repos(args.owner, args.topic, token)
    with ThreadPoolExecutor(max_workers=8) as pool:
        apps = [a for a in pool.map(lambda r: fetch_app(r, args.owner, token), repos) if a]
    apps.sort(key=lambda a: a["manifest"]["name"].lower())

    if os.path.exists(args.out):
        try:
            existing = json.loads(open(args.out, encoding="utf-8").read())
            if existing.get("apps") == apps and existing.get("schemaVersion") == 1:
                print(f"catalog unchanged ({len(apps)} apps)")
                return 0
        except Exception:
            pass

    payload = {
        "schemaVersion": 1,
        "fetchedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "apps": apps,
    }
    tmp = f"{args.out}.tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=2, ensure_ascii=False)
        f.write("\n")
    os.replace(tmp, args.out)
    with_sha = sum(1 for a in apps if (a.get("release") or {}).get("apkSha256"))
    print(f"wrote {args.out}: {len(apps)} apps ({with_sha} with sha256)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
