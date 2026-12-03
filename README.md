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
- The app also compares the downloaded package's signing certificate with the
  installed app, because Android only installs an update signed by the same key.
- Every APK is signed with the same certificate as the earlier releases, so it
  installs as an in-place update.

## Release notes format (required)

Each release body must state the package version, because the updater refuses a
package whose `versionCode` does not strictly increase over the installed build:

```
- versionName: 2.6
- versionCode: 17
- asset: mtproxyfinder-2.6.apk
- size: 6106842 bytes
- sha256: <64 hex chars>
```

## Releases

| release | versionCode | APK |
| --- | --- | --- |
| v2.6 | 17 | `mtproxyfinder-2.6.apk` |
| v2.5 | 16 | `mtproxyfinder-2.5.apk` |
