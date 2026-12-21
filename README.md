# MTProxyFinder releases

Release channel for the **MTProxyFinder** Android app (`app.mtproxyfinder`).

This repository holds the updater's release artifacts (the signed APK assets and this note) **and
the source snapshot the current release was built and tagged from** (`app/src`, the Gradle build
files and wrapper, committed by the `sync-source` workflow). The `release-queue/` and
`source-queue/` folders feed the GitHub Actions workflows that attach a release asset and sync a
source snapshot. Attaching an asset now ends with `tools/verify-release.py`, which re-reads the
release, downloads the asset again and fails the job unless size, sha256, the published digest,
the `versionCode` and the signer all match the build. Those checks work without an
Android SDK: the versionCode is read from the binary `AndroidManifest.xml`, the APK Signature
Scheme v2 signature over the signed data is verified with the public key of the pinned
certificate, and the APK content digest (ZIP entries, central directory, EOCD) is recomputed
and compared with the digest inside the signed data — carrying the right certificate is not
enough, and neither is a valid signature over signed data whose ZIP contents were altered.
The gate also accepts only the pinned signing shape and fails closed on anything else: the v2
block must hold exactly one signer, its digest and signature algorithm lists must contain only
RSA PKCS#1 v1.5 SHA-256, no unexpected entry may appear in the APK Signing Block, a v3 block must
verify against the same pinned certificate and the recomputed content digest, and a v3.1
proof-of-rotation block is rejected.

## What's new in v3.14

- **Search and filters.** The verified list has a search box and filter chips
  (all, FakeTLS, secure, classic, starred). Every search term must match the
  server, port, feed or transport, and the remaining entries keep their quality
  ranking.
- **Favorites.** Star a proxy from the best card or from any row. The mark is
  stored on the device and survives scans, restarts and upgrades; the "starred"
  chip shows only those endpoints.
- **Manual proxy check.** Paste a `tg://proxy?...` or `t.me/proxy?...` link, or a
  `server:port:secret` line, and the app runs the same TCP and real MTProto
  checks as a scan. A verified proxy joins the ranked list and the cache; a dead
  one is reported and not added.
- **Copy a link.** Long-press a row to copy its `tg://proxy` link.

## Reproducible builds

The APK is reproducible from the source at its tag: two clean builds of one commit produce the
same bytes, and `tools/rebuild-compare.sh` rebuilds a tag and compares it with the published
asset, exiting non-zero on any difference.

```sh
git clone https://github.com/Reverse-01/mtproxyfinder
cd mtproxyfinder && git checkout v3.14
export JAVA_HOME=/path/to/jdk-17.0.21.1+2
export ANDROID_HOME=/path/to/android-sdk          # build-tools 35.0.0
tools/rebuild-compare.sh --tag v3.14
```

Two AGP defaults had to be turned off for that: the encrypted Play dependency-metadata block in
the APK Signing Block (`dependenciesInfo.includeInApk = false`) and
`META-INF/version-control-info.textproto`, which records the checkout path and revision
(`release { vcsInfo.include = false }`).

The toolchain is pinned in `tools/reproducible-pins.txt` and the rebuild tool enforces it: a
run on another JDK, Gradle, AGP, Kotlin plugin or build-tools stops with `PIN_MISMATCH` and exit
3 before building, instead of reporting a byte mismatch for an artefact that was never comparable.
The pin check, its drift self-test, the tests that prove those tests can fail, and the check that
the pin table still matches the committed wrapper and build files all run in the
`reproducible-tools` workflow (`.github/workflows/reproducible-tools.yml`).

That workflow also rebuilds the published v3.14 APK on a clean runner and requires the published
digest: it downloads Eclipse Temurin 17.0.21.1+2 (checksum verified), lets the tag's wrapper fetch
Gradle 8.7 (the zip checked against its pinned sha256), installs exactly build-tools 35.0.0 and
platform 34 into an empty SDK, and recreates the channel signing keystore from the committed
`tools/channel-debug.keystore.b64` with `tools/restore-channel-keystore.sh`, which checks both the
keystore digest and the pinned certificate. Pinned inputs, the exact commands, the verified
environments and the limits of the guarantee (different toolchain versions produce different
bytes) are in [`docs/reproducible-builds.md`](docs/reproducible-builds.md).

The same workflow also proves the bytes are installable, not just equal: a `device-upgrade` job
boots a real API 34 emulator with KVM, installs the published `v3.13` (`versionCode 34`), upgrades
it to the published `v3.14` (`35`) with `adb install -r`, checks the signer read back off the device
against the pinned certificate, starts the app and fails on any `FATAL EXCEPTION`, then requires
the device to refuse a downgrade and an update signed by a different key. It also proves the upgrade
keeps the user's own settings: it sets the app's "auto connect" preference, reads it back from the
app's `SharedPreferences` file, upgrades, and reads it again — the evidence ends with
`DEVICE_UPGRADE_DATA_OK key=auto_connect before=false after=false` only when both match. The job
commits its own `artifacts/scan-evidence/device-upgrade-run-<run>.log` and
`device-boot-run-<run>.log`.

A release is published the same way it is verified: `.github/workflows/publish-release.yml` builds
the dispatched ref with the pinned JDK, build-tools and channel keystore, refuses to publish unless
the bytes have the expected sha256, attaches the asset under the name the updater reads
(`mtproxyfinder-<version>.apk`) and then runs the release gate against the published release.

## How the updater uses it

- The app reads `GET /repos/Reverse-01/mtproxyfinder/releases/latest`.
- The release tag is the app version (`v3.14`), so a newer tag means an update.
- The asset is named `mtproxyfinder-<version>.apk` and is the only file the app downloads.
- GitHub publishes the asset's `sha256:` digest, and the app verifies the downloaded bytes against
  it before offering the install. A download cut short is resumed with a `Range` request instead of
  starting over, and the resumed bytes are verified the same way.
- The install decision is made from the downloaded package itself: its signing certificate must be
  the pinned channel certificate, and its `versionCode` (read from the APK) must be strictly higher
  than the installed build. Neither the release body nor the asset name takes part in that
  decision.

## Which releases can update which builds

- Up to v2.6 the app shipped a byte allowlist of v2.5/v2.6, so an installed 2.6 build cannot accept
  v2.7 automatically; v2.7 needs one manual install.
- From v2.7 on, any release signed by the same pinned certificate with a strictly higher
  `versionCode` is accepted without editing any pin table.

## Release notes format (required)

Each release body must state the package version, because the updater refuses a package whose
`versionCode` does not strictly increase over the installed build:

```
- versionName: 3.14
- versionCode: 35
- asset: mtproxyfinder-3.14.apk
- size: 4948490 bytes
- sha256: <64 hex chars>
```

## Releases

| release | versionCode | APK |
| --- | --- | --- |
| v3.14 | 35 | `mtproxyfinder-3.14.apk` |
| v3.13 | 34 | `mtproxyfinder-3.13.apk` |
| v3.12 | 33 | `mtproxyfinder-3.12.apk` |
| v3.11 | 32 | `mtproxyfinder-3.11.apk` |
| v3.10 | 31 | `mtproxyfinder-3.10.apk` |
| v3.9 | 30 | `mtproxyfinder-3.9.apk` |
| v3.8 | 29 | `mtproxyfinder-3.8.apk` |
| v3.7 | 28 | `mtproxyfinder-3.7.apk` |
| v3.6 | 27 | `mtproxyfinder-3.6.apk` |
| v3.5 | 26 | `mtproxyfinder-3.5.apk` |
| v3.4 | 25 | `mtproxyfinder-3.4.apk` |
| v3.3 | 24 | `mtproxyfinder-3.3.apk` |
| v3.2 | 23 | `mtproxyfinder-3.2.apk` |
| v3.1 | 22 | `mtproxyfinder-3.1.apk` |
| v3.0 | 21 | `mtproxyfinder-3.0.apk` |
| v2.9 | 20 | `mtproxyfinder-2.9.apk` |
| v2.8 | 19 | `mtproxyfinder-2.8.apk` |
| v2.7 | 18 | `mtproxyfinder-2.7.apk` |
| v2.6 | 17 | `mtproxyfinder-2.6.apk` |
| v2.5 | 16 | `mtproxyfinder-2.5.apk` |
