#!/usr/bin/env python3
"""Prove a published release asset is the one that was built.

Run right after an asset is attached to a release (the attach-release-apk
workflow does this) and by anyone who wants to check a release afterwards.

Why this exists: two channel defects shipped silently in the last two rounds --
the sync workflow picked its queue entry with a textual `sort`, and the updater
picked an APK by guessing at the asset name. In both cases nothing in the
publish path proved what had actually been published; the mistake was only found
by an independent check after the fact. This script is that check, made part of
publishing: it re-reads the release from the public API and downloads the asset
again, then compares size, sha256, the API's own digest field, the versionCode
in the APK and its signing certificate against the values the publisher claims.
Any mismatch exits non-zero, so the publishing job fails instead of reporting a
successful upload of something that is not the build.

Usage:
  verify-release.py --repo owner/name --tag vX --asset name.apk \
      --size BYTES --sha256 HEX [--signer HEX] [--version-code N] \
      [--require-latest] [--metadata FILE] [--local-file PATH]

  --metadata    read the release JSON from a file instead of GitHub (tests)
  --local-file  use these bytes instead of downloading the asset (tests)
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import urllib.request

PASS, FAIL, SKIP = "PASS", "FAIL", "SKIP"


class Report:
    def __init__(self):
        self.rows = []

    def add(self, ok, name, detail=""):
        self.rows.append((PASS if ok else FAIL, name, detail))
        return ok

    def skip(self, name, detail):
        self.rows.append((SKIP, name, detail))

    def finish(self):
        for state, name, detail in self.rows:
            print(f"{state}  {name}" + (f"  ({detail})" if detail else ""))
        failed = [n for s, n, _ in self.rows if s == FAIL]
        print()
        print("VERIFY_RELEASE_FAILURES =", len(failed))
        if failed:
            print("failed checks:", ", ".join(failed))
            return 1
        print("VERIFY_RELEASE_OK")
        return 0


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_release(repo, tag):
    url = f"https://api.github.com/repos/{repo}/releases/tags/{tag}"
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def fetch_latest(repo):
    url = f"https://api.github.com/repos/{repo}/releases/latest"
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def download(url, destination):
    request = urllib.request.Request(url, headers={"Accept": "application/octet-stream"})
    with urllib.request.urlopen(request, timeout=120) as response, open(destination, "wb") as out:
        for chunk in iter(lambda: response.read(1 << 20), b""):
            out.write(chunk)


def android_tool(name):
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    build_tools = os.path.join(home, "build-tools")
    if os.path.isdir(build_tools):
        for version in sorted(os.listdir(build_tools), reverse=True):
            candidate = os.path.join(build_tools, version, name)
            if os.path.isfile(candidate):
                return candidate
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--asset", required=True)
    parser.add_argument("--size", required=True, type=int)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--signer", default="")
    parser.add_argument("--version-code", type=int, default=None)
    parser.add_argument("--require-latest", action="store_true")
    parser.add_argument("--metadata", default="")
    parser.add_argument("--local-file", default="")
    args = parser.parse_args()

    expected_sha = args.sha256.strip().lower()
    expected_cert = args.signer.strip().lower()
    report = Report()

    if args.metadata:
        with open(args.metadata, encoding="utf-8") as handle:
            release = json.load(handle)
    else:
        release = fetch_release(args.repo, args.tag)

    report.add(release.get("tag_name") == args.tag, "release tag matches",
               f"{release.get('tag_name')} vs {args.tag}")

    if args.require_latest and not args.metadata:
        latest = fetch_latest(args.repo)
        report.add(latest.get("tag_name") == args.tag, "release is the latest",
                   str(latest.get("tag_name")))

    assets = {a.get("name"): a for a in release.get("assets", [])}
    asset = assets.get(args.asset)
    if not report.add(asset is not None, "asset is attached", args.asset):
        return report.finish()

    report.add(asset.get("state") == "uploaded", "asset state is uploaded",
               str(asset.get("state")))
    report.add(asset.get("size") == args.size, "API size matches the build",
               f"{asset.get('size')} vs {args.size}")
    # A release with no digest cannot be checked by any client; the channel has
    # published one for every release, so a missing digest is a publishing error.
    digest = (asset.get("digest") or "").strip().lower()
    report.add(digest == "sha256:" + expected_sha, "API digest matches the build",
               digest or "no digest published")

    with tempfile.TemporaryDirectory() as work:
        path = os.path.join(work, args.asset)
        if args.local_file:
            with open(args.local_file, "rb") as source, open(path, "wb") as out:
                out.write(source.read())
        else:
            download(asset.get("browser_download_url", ""), path)

        size = os.path.getsize(path)
        report.add(size == args.size, "downloaded bytes match the size", f"{size} vs {args.size}")
        report.add(sha256_of(path) == expected_sha, "downloaded bytes match the sha256",
                   sha256_of(path))
        with open(path, "rb") as handle:
            magic = handle.read(4)
        report.add(magic == b"PK\x03\x04", "downloaded bytes are an APK archive", magic.hex())

        aapt2 = android_tool("aapt2")
        if aapt2 and args.version_code is not None:
            output = subprocess.run([aapt2, "dump", "badging", path],
                                    capture_output=True, text=True).stdout
            first = output.splitlines()[0] if output else ""
            report.add(f"versionCode='{args.version_code}'" in first,
                       "APK versionCode matches", first[:120])
        else:
            report.skip("APK versionCode matches", "aapt2 or --version-code unavailable")

        apksigner = android_tool("apksigner")
        if apksigner and expected_cert:
            output = subprocess.run([apksigner, "verify", "--print-certs", path],
                                    capture_output=True, text=True).stdout
            report.add(expected_cert in output.lower(), "APK signer is the pinned certificate",
                       expected_cert[:16] + "...")
        else:
            report.skip("APK signer is the pinned certificate",
                        "apksigner or --signer unavailable")

    return report.finish()


if __name__ == "__main__":
    sys.exit(main())
