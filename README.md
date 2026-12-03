# MTProxyFinder releases

Release channel for the **MTProxyFinder** Android app (`app.mtproxyfinder`).
This repository holds only what the app's built-in updater needs: the signed APK
assets and this note.

## How the updater uses it

- The app reads `GET /repos/Reverse-01/mtproxyfinder/releases/latest`.
- The release tag is the app version (`v2.6`), so a newer tag means an update.
- The asset is named `mtproxyfinder-<version>.apk` and is the only file the app
  downloads.
- GitHub publishes the asset's `sha256:` digest, and the app verifies the
  downloaded bytes against it before offering the install.
- Every APK is signed with the same certificate as the earlier releases, so it
  installs as an in-place update.

## Releases

| release | versionCode | APK |
| --- | --- | --- |
| v2.6 | 17 | `mtproxyfinder-2.6.apk` |
| v2.5 | 16 | `mtproxyfinder-2.5.apk` |
