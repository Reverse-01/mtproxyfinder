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

## How the updater uses it

- The app reads `GET /repos/Reverse-01/mtproxyfinder/releases/latest`.
- The release tag is the app version (`v3.6`), so a newer tag means an update.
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
- versionName: 3.6
- versionCode: 27
- asset: mtproxyfinder-3.6.apk
- size: 4928271 bytes
- sha256: <64 hex chars>
```

## Releases

| release | versionCode | APK |
| --- | --- | --- |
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
