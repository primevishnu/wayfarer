import os
import sys
import json
import stat
import tempfile
import urllib.request
import subprocess
from pathlib import Path

REPO = "primevishnu/wayfarer"
TAG = "v1.0.0"
RELEASE_NAME = "Wayfarer 1.0.0"
DIST_DIR = Path(__file__).resolve().parent.parent / "dist"
APK_NAME = "Wayfarer-1.0.0.apk"
SHA_NAME = "Wayfarer-1.0.0.apk.sha256"

RELEASE_BODY_TEMPLATE = """## {release_name}

A private atlas for two: an Android app for exactly two people who choose to share their location with each other.

### Highlights
- **Two people only:** One creates the pair, the other joins with a one-use invitation. Nobody else can be added.
- **Each person decides:** Joining shares nothing. You tap **Begin sharing** and agree before any location leaves your phone; stop anytime.
- **Always visible:** An ongoing notification with a **Stop sharing** button ensures sharing is never hidden.
- **Background sharing & restart survival:** Continues about once a minute in the background. Optional **Resume after restart** keeps watch after phone restarts.
- **End-to-end encrypted:** Positions are encrypted on the phone using Android Keystore. The server holds only the latest position, cannot read it, and keeps zero history.
- **Ultra-lightweight:** Plain Java with zero external dependencies (~46 KB APK).

### Installation
1. Download `{apk_name}` below.
2. Install on both Android devices (Android 8.0+ required).
3. Follow the setup guide in [README.md](https://github.com/primevishnu/wayfarer#readme) to deploy the tiny private relay (Cloudflare Worker or Docker) and pair your devices.

**SHA-256 Checksum:** `{sha256}`
"""


def read_apk_sha256():
    apk_file = DIST_DIR / APK_NAME
    sha_file = DIST_DIR / SHA_NAME
    if not apk_file.is_file():
        raise SystemExit(f"Error: {apk_file} not found. Run scripts/build-apk.py first.")
    if not sha_file.is_file():
        raise SystemExit(f"Error: {sha_file} not found. Run scripts/build-apk.py first.")
    parts = sha_file.read_text(encoding="ascii").strip().split()
    if not parts or len(parts[0]) != 64:
        raise SystemExit(f"Error: Invalid checksum format in {sha_file}.")
    return parts[0]


def git_push_with_askpass(token):
    remote_url = f"https://github.com/{REPO}.git"
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        if os.name == "nt":
            askpass = tmp / "askpass.cmd"
            askpass.write_text(
                "@echo off\r\n"
                "echo %* | findstr /I \"Username\" >nul && (echo x-access-token) || (echo %WAYFARER_GH_TOKEN%)\r\n",
                encoding="ascii",
            )
        else:
            askpass = tmp / "askpass.sh"
            askpass.write_text(
                "#!/bin/sh\n"
                "case \"$1\" in *Username*) printf 'x-access-token\\n' ;; *) printf '%s\\n' \"$WAYFARER_GH_TOKEN\" ;; esac\n",
                encoding="ascii",
            )
            askpass.chmod(stat.S_IRUSR | stat.S_IXUSR)

        env = os.environ.copy()
        env["GIT_ASKPASS"] = str(askpass)
        env["GIT_TERMINAL_PROMPT"] = "0"
        env["WAYFARER_GH_TOKEN"] = token
        res = subprocess.run(["git", "push", remote_url, "main", "--tags"], capture_output=True, text=True, env=env)
        if res.returncode != 0:
            err = res.stderr.replace(token, "***")
            print("Git push error:", err)
            sys.exit(res.returncode)


def main():
    token = os.environ.get("GITHUB_TOKEN")
    if not token and len(sys.argv) > 1:
        print("Warning: passing tokens on the command line is discouraged; prefer GITHUB_TOKEN.")
        token = sys.argv[1]
    if not token:
        print("Error: GITHUB_TOKEN environment variable required.")
        sys.exit(1)

    sha256 = read_apk_sha256()
    release_notes = RELEASE_BODY_TEMPLATE.format(
        release_name=RELEASE_NAME,
        apk_name=APK_NAME,
        sha256=sha256,
    )

    # 1. Push code and tag
    print("Pushing main branch and tags to GitHub...")
    git_push_with_askpass(token)
    print("Code and tags pushed successfully.")

    # 2. Update repository metadata (topics and description)
    print("Updating repository metadata...")
    req_meta = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}",
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "Wayfarer-Release-Script"
        },
        data=json.dumps({
            "description": "A private atlas for two - encrypted, peer-to-peer location sharing Android app and private server.",
            "homepage": f"https://github.com/{REPO}#readme"
        }).encode("utf-8"),
        method="PATCH"
    )
    try:
        with urllib.request.urlopen(req_meta) as resp:
            print("Repository details updated.")
    except Exception as e:
        print("Warning updating repo info:", e)

    req_topics = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/topics",
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "Wayfarer-Release-Script"
        },
        data=json.dumps({
            "names": ["android", "location-sharing", "privacy", "peer-to-peer", "end-to-end-encryption", "gps", "open-source"]
        }).encode("utf-8"),
        method="PUT"
    )
    try:
        with urllib.request.urlopen(req_topics) as resp:
            print("Topics updated.")
    except Exception as e:
        print("Warning updating topics:", e)

    # 3. Create GitHub Release
    print(f"Creating release {TAG}...")
    req_rel = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases",
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "Wayfarer-Release-Script"
        },
        data=json.dumps({
            "tag_name": TAG,
            "target_commitish": "main",
            "name": RELEASE_NAME,
            "body": release_notes,
            "draft": False,
            "prerelease": False
        }).encode("utf-8"),
        method="POST"
    )
    try:
        with urllib.request.urlopen(req_rel) as resp:
            release_data = json.loads(resp.read().decode("utf-8"))
            release_id = release_data["id"]
            upload_url_template = release_data["upload_url"]
            print(f"Release created successfully (ID: {release_id}).")
    except urllib.error.HTTPError as e:
        if e.code == 422:
            print(f"Release for {TAG} may already exist, fetching existing release...")
            req_get = urllib.request.Request(
                f"https://api.github.com/repos/{REPO}/releases/tags/{TAG}",
                headers={"Authorization": f"Bearer {token}", "User-Agent": "Wayfarer-Release-Script"}
            )
            with urllib.request.urlopen(req_get) as resp:
                release_data = json.loads(resp.read().decode("utf-8"))
                upload_url_template = release_data["upload_url"]
        else:
            print("Error creating release:", e.read().decode())
            sys.exit(1)

    # 4. Upload assets
    base_upload_url = upload_url_template.split("{")[0]

    for asset_name, content_type in [
        (APK_NAME, "application/vnd.android.package-archive"),
        (SHA_NAME, "text/plain")
    ]:
        asset_file = DIST_DIR / asset_name
        if not asset_file.exists():
            print(f"Warning: {asset_file} not found, skipping.")
            continue
        print(f"Uploading {asset_name} ({asset_file.stat().st_size} bytes)...")
        with open(asset_file, "rb") as f:
            data = f.read()

        req_upload = urllib.request.Request(
            f"{base_upload_url}?name={asset_name}",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": content_type,
                "Content-Length": str(len(data)),
                "User-Agent": "Wayfarer-Release-Script"
            },
            data=data,
            method="POST"
        )
        try:
            with urllib.request.urlopen(req_upload) as resp:
                print(f"Successfully uploaded {asset_name} to release!")
        except Exception as e:
            print(f"Error uploading {asset_name}:", e)

    print("\nRelease publish completed successfully!")
    print(f"View release at: https://github.com/{REPO}/releases/tag/{TAG}")

if __name__ == "__main__":
    main()
