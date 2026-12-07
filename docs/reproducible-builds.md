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
checks the toolchain it finds against `tools/reproducible-pins.txt` (in the
tag's tree, or the one named with `--pins`), builds `:app:assembleRelease` with
its own `GRADLE_USER_HOME` and `--no-build-cache`, downloads
`https://github.com/Reverse-01/mtproxyfinder/releases/download/v3.7/mtproxyfinder-3.7.apk`,
and compares the two files with `cmp`. It exits 0 only when the pins match and
the bytes are equal, and prints `REBUILD_COMPARE_OK sha256=…`; any mismatch
prints `FAIL` and a non-zero status.

Useful flags: `--ref REV` (another revision), `--source-dir DIR` (a tree instead
of a git export), `--pins FILE` (another pin table), `--asset-file PATH` (an
already downloaded asset), `--expect-sha SHA256` (offline check), `--print-pins`
(print the pins this machine resolves to and exit), `--keep` (keep the work
directory).

Tags published before the pin table existed (all of them up to `v3.7`) have no
`tools/reproducible-pins.txt` of their own; rebuild them with the table from the
branch that documents them:

```sh
tools/rebuild-compare.sh --tag v3.7 --pins tools/reproducible-pins.txt
```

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

The same values live in `tools/reproducible-pins.txt` (one `key=value` per line:
`jdk`, `gradle`, `agp`, `kotlin`, `compile_sdk`, `build_tools`, `signer`), and
the tool is not allowed to ignore them.

## The pins are enforced, not just printed

`tools/rebuild-compare.sh` reads the pin table, discovers the toolchain it is
actually running on, and stops before building when they differ:

| Exit | Meaning |
| --- | --- |
| 0 | pins matched and the rebuilt bytes equal the published asset |
| 1 | the build failed, or the bytes/digest/certificate did not match |
| 2 | usage error |
| 3 | toolchain drift: `PIN_MISMATCH <pin> pinned=… actual=…`, plus `REBUILD_PIN_DRIFT=1` |

The signer pin is checked against the rebuilt APK's v2 certificate; an APK with
no v2 signature cannot satisfy it, so a differently signed rebuild is a failure
rather than a silent pass. `--allow-drift` builds anyway, but only as an
explicit opt-in: every drifted pin prints `PIN_DRIFT_ALLOWED …` and the run is
visibly not a normal comparison. `--print-pins` prints what this machine
resolves to, which is how the pin table is regenerated after an intentional
toolchain bump.

The behaviour itself is tested:

- `tools/test-rebuild-compare.sh` — the comparison failures (one-byte change,
  wrong digest, broken build, missing asset) and a matching run;
- `tools/test-rebuild-compare-drift.sh` — each pin in turn is drifted and must
  produce exit 3 with `PIN_MISMATCH`, a missing pin file is exit 3, `--allow-drift`
  must build and say `PIN_DRIFT_ALLOWED`, and an unsigned rebuild must fail the
  signer pin with exit 1;
- `tools/test-rebuild-compare-drift-mutation.sh` — with the drift counter turned
  into a no-op the drift test must fail on exactly that case, which proves the
  drift test is not passing vacuously;
- `tools/test-rebuild-compare-mutation.sh` — the older mutation proof for the
  byte comparison.

The `reproducible-tools` workflow (`.github/workflows/reproducible-tools.yml`)
runs all of the above on every push, on pull requests and weekly, and first
checks that `gradle`, `agp`, `kotlin` and `compile_sdk` in the pin table still
describe the committed wrapper and build files — so a Gradle or AGP bump that
forgets the pin table turns the job red.

## Scope of the guarantee

Proven in this pass, with logs in `artifacts/scan-evidence/`:

- three builds of v3.7 from the same source (two copies in `/tmp`, one in the
  workspace) with separate Gradle homes and `--no-build-cache` are byte-identical;
- a fresh `git clone` at tag `v3.7`, rebuilt by `tools/rebuild-compare.sh`,
  matches the published asset exactly;
- three more rebuilds of that clone with deliberately different environments
  each reproduce the published asset byte for byte (`b04516e9…03f5`), including
  the enforced pin check in every run:

  | run | environment | toolchain |
  | --- | --- | --- |
  | A | short path in `/tmp`, `TZ=UTC`, `LANG=C`, `umask 022` | Temurin 17.0.21.1+2 |
  | B | long nested path, `TZ=Asia/Tokyo`, `LANG=C.UTF-8`, `umask 077` | Temurin 17.0.21.1+2 |
  | C | third tree, default locale/TZ/umask | Microsoft build of OpenJDK 17.0.21.1+2 |

  Run C is the same upstream JDK version from a different vendor build, which
  shows javac/aapt2 output does not depend on the JDK distributor at this pin;
  the tool still reports the exact JDK and build-tools it used.

Not guaranteed:

- a different JDK version, Gradle, AGP or build-tools, or a different signing
  key, will produce different bytes — and now the tool refuses to compare at all
  (exit 3) instead of calling that "not reproducible";
- the signing key: `~/.android/debug.keystore` is the channel's key, and its
  certificate is pinned. A machine without that file cannot reproduce the
  published bytes, and CI cannot re-run the end-to-end rebuild without it,
  which is why the shipped job enforces pins, drift and the tests rather than
  pretending a different key would match;
- the zip is not normalised against tools outside this toolchain (for example a
  different aapt2 PNG cruncher);
- the APK is signed with the shared debug keystore: reproducibility here means
  "the same inputs give the same bytes", not that the key is secret.
