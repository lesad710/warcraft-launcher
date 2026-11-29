#!/usr/bin/env python3
"""Publish Blizz4A.apk as a GitHub release; installed launchers pick it up.

    GITHUB_TOKEN=... python3 release.py [--bump] [--create-repo]

  --bump         raise VERSION's code by one (and the name's last number) and rebuild first
  --create-repo  create the public releases repository (Updater.REPO) if it is missing
  --offline-sql  only publish AzerothCore's SQL for the offline server (release offline-db-1,
                 not marked latest, so the launcher's updater never offers it)

The release is tagged v<versionCode> from VERSION, titled "Версия <versionName>", and its
notes are PATCHNOTES.md. The token is read from the environment only and never written.
"""
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = re.search(r'REPO = "([^"]+)"', (HERE / "java/com/wowee/launcher/Updater.java").read_text()).group(1)
APK = HERE / "Blizz4A.apk"


def api(method, url, token, body=None, data=None, ctype="application/json"):
    if body is not None:
        data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={
        "Authorization": "Bearer " + token, "Accept": "application/vnd.github+json",
        "Content-Type": ctype, "User-Agent": "blizz4a-release"})
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def verify_apk_version(code, name):
    if not APK.is_file():
        sys.exit("Blizz4A.apk is missing; build it before releasing")
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
    aapt2 = sdk / "build-tools/35.0.0/aapt2"
    badging = subprocess.check_output([str(aapt2), "dump", "badging", str(APK)], text=True)
    found_code = re.search(r"versionCode='([^']+)'", badging)
    found_name = re.search(r"versionName='([^']+)'", badging)
    if not found_code or not found_name or found_code.group(1) != code or found_name.group(1) != name:
        sys.exit(f"APK version does not match VERSION: expected {code}/{name}, "
                 f"found {found_code.group(1) if found_code else '?'}/"
                 f"{found_name.group(1) if found_name else '?'}")


def main():
    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        sys.exit("GITHUB_TOKEN is not set")
    if "--bump" in sys.argv:
        old = (HERE / "VERSION").read_text()
        code, name = old.split()[:2]
        parts = name.split(".")
        parts[-1] = str(int(parts[-1]) + 1)
        (HERE / "VERSION").write_text(f"{int(code) + 1} {'.'.join(parts)}\n")
        try:
            subprocess.check_call([sys.executable, str(HERE / "build_combo.py")])
        except BaseException:
            (HERE / "VERSION").write_text(old)
            raise
    code, name = (HERE / "VERSION").read_text().split()[:2]
    verify_apk_version(code, name)

    st, _ = api("GET", f"https://api.github.com/repos/{REPO}", token)
    if st == 404:
        if "--create-repo" not in sys.argv:
            sys.exit(f"{REPO} does not exist; rerun with --create-repo")
        st, r = api("POST", "https://api.github.com/user/repos", token, {
            "name": REPO.split("/")[1], "private": False, "auto_init": True, "has_wiki": False,
            "description": "Warcraft Launcher for Android: WoW 3.3.5a (full and light) and Warcraft III. "
                           "The launcher updates itself from these releases."})
        if st >= 300:
            sys.exit(f"could not create {REPO}: {r}")
        print("created", r["html_url"])

    if "--offline-sql" in sys.argv:
        publish_offline_sql(token)
        return

    tag = f"v{code}"
    st, r = api("GET", f"https://api.github.com/repos/{REPO}/releases/tags/{tag}", token)
    if st == 200:
        sys.exit(f"{tag} is already released ({r['html_url']}); use --bump")
    notes = (HERE / "PATCHNOTES.md").read_text()
    st, r = api("POST", f"https://api.github.com/repos/{REPO}/releases", token, {
        "tag_name": tag, "name": f"Версия {name}", "body": notes, "draft": True, "make_latest": "false"})
    if st >= 300:
        sys.exit(f"could not create the release: {r}")
    upload = r["upload_url"].split("{")[0] + "?name=Blizz4A.apk"
    print(f"uploading {APK.stat().st_size / 1048576:.1f} MB…")
    st, a = api("POST", upload, token, data=APK.read_bytes(), ctype="application/vnd.android.package-archive")
    if st >= 300:
        sys.exit(f"upload failed: {a}; draft left at {r['html_url']}")
    st, published = api("PATCH", r["url"], token, {"draft": False, "make_latest": "true"})
    if st >= 300:
        sys.exit(f"could not publish draft: {published}")
    print("released", published["html_url"])


def publish_offline_sql(token):
    """data/sql/base + updates of the AzerothCore the APK's server was built from, zipped as the
    launcher downloads it (OfflineServer.SQL_URL)."""
    import zipfile
    ac = HERE.parent / "offline/src/ac"
    out = HERE / "out/acore-sql.zip"
    out.parent.mkdir(exist_ok=True)
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for sub in ("data/sql/base", "data/sql/updates"):
            for f in sorted((ac / sub).rglob("*")):
                if f.is_file():
                    z.write(f, f.relative_to(ac).as_posix())
    tag = "offline-db-1"
    st, r = api("GET", f"https://api.github.com/repos/{REPO}/releases/tags/{tag}", token)
    if st != 200:
        st, r = api("POST", f"https://api.github.com/repos/{REPO}/releases", token, {
            "tag_name": tag, "name": "Офлайн-сервер: база мира", "prerelease": True, "make_latest": "false",
            "body": "AzerothCore SQL (data/sql) для офлайн-сервера лаунчера. Скачивается лаунчером сам."})
        if st >= 300:
            sys.exit(f"could not create {tag}: {r}")
    for a in r.get("assets", []):
        if a["name"] == "acore-sql.zip":
            api("DELETE", a["url"], token)
    upload = r["upload_url"].split("{")[0] + "?name=acore-sql.zip"
    print(f"uploading {out.stat().st_size / 1048576:.1f} MB…")
    st, a = api("POST", upload, token, data=out.read_bytes(), ctype="application/zip")
    if st >= 300:
        sys.exit(f"upload failed: {a}")
    print("published", a.get("browser_download_url"))


if __name__ == "__main__":
    main()
