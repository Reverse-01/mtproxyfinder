# Reproducible builds

The APK published on a release can be rebuilt, byte for byte, from the source
snapshot at that tag. This document states what is pinned, what the tool does,
and where the guarantee ends.

## Rebuild and compare

```sh
git clone https://github.com/Reverse-01/mtproxyfinder
cd mtproxyfinder
git checkout v3.7
export JAVA_HOME=/path/to/jdk-17.0.21.1+2
export ANDROID_HOME=/path/to/android-sdk        # build-tools 35.0.0 installed
tools/rebuild-compare.sh --tag v3.7
```

The tool exports the revision with `git archive` into a temporary directory,
builds `:app:assembleRelease` with its own `GRADLE_USER_HOME` and
`--no-build-cache`, prints the toolchain it used, downloads
`https://github.com/Reverse-01/mtproxyfinder/releases/download/v3.7/mtproxyfinder-3.7.apk`,
and compares the two files with `cmp`. It exits 0 only when the bytes are equal
and prints `REBUILD_COMPARE_OK sha256=…`; any mismatch prints `FAIL` and a
non-zero status.

Useful flags: `--ref REV` (another revision), `--source-dir DIR` (a tree instead
of a git export), `--asset-file PATH` (an already downloaded asset),
`--expect-sha SHA256` (offline check), `--keep` (keep the work directory).

## What had to be made deterministic

Two AGP defaults made the signed APK differ between builds of the same commit;
both are disabled in `app/build.gradle.kts`:

| Source of difference | Why it varied | Setting |
| --- | --- | --- |
| `0x504b4453` dependency-metadata block in the APK Signing Block | AGP encrypts it with a Google Play key, so the ciphertext is new on every build | `android.dependenciesInfo.includeInApk = false` |
| `META-INF/version-control-info.textproto` | records the git revision *and* the absolute checkout path, so a git worktree, a `git archive` export and another directory all differ | `release { vcsInfo.include = false }` |

With both off, `assembleRelease` is a pure function of the source tree, the
toolchain below and the debug keystore at `~/.android/debug.keystore` (the
channel's signing key; its certificate is pinned in the updater and in
`tools/verify-release.py`). ZIP entry order and timestamps, `resources.arsc`,
dex order and the v2 signature were already stable.

## Pinned toolchain (v3.7)

| Input | Value |
| --- | --- |
| JDK | 17.0.21.1+2 (Temurin build in this workspace) |
| Gradle | 8.7 (from `gradle/wrapper/gradle-wrapper.properties`) |
| Android Gradle Plugin | 8.5.2 |
| Kotlin plugin | see root `build.gradle.kts` |
| compileSdk / targetSdk | 34 |
| minSdk | 24 |
| Android SDK Build-Tools | 35.0.0 |
| Signing key | `~/.android/debug.keystore`, alias `androiddebugkey`, certificate sha256 `262081e42eff13bbc59e1ed365954df46e2827e54f5a568722942ec0b0efd94c` |

`tools/rebuild-compare.sh` prints the JDK, Gradle, AGP, compileSdk and
build-tools it actually used, so a comparison never silently relies on a
different toolchain.

## Scope of the guarantee

Proven in this pass, with logs in `artifacts/scan-evidence/`:

- three builds of v3.7 from the same source (two copies in `/tmp`, one in the
  workspace) with separate Gradle homes and `--no-build-cache` are byte-identical;
- a fresh `git clone` at tag `v3.7`, rebuilt by `tools/rebuild-compare.sh`,
  matches the published asset exactly.

Not guaranteed:

- a different JDK, Gradle, AGP or build-tools version, or a different signing
  key, will produce different bytes (that is what the pinned table is for);
- the zip is not normalised against tools outside this toolchain (for example a
  different aapt2 PNG cruncher);
- the APK is signed with the shared debug keystore: reproducibility here means
  "the same inputs give the same bytes", not that the key is secret.
