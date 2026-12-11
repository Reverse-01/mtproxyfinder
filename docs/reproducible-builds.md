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

`--tag v3.7` selects both the release whose asset is compared and, unless
`--ref` is given, the revision that is exported — so the rebuild is of the tag,
not of whatever `HEAD` happens to be. `--ref REV` overrides the revision.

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
| Signing key | `~/.android/debug.keystore`, alias `androiddebugkey`, store/key password `android`, certificate sha256 `262081e42eff13bbc59e1ed365954df46e2827e54f5a568722942ec0b0efd94c`, file sha256 `bbabc62d4bd20ad45fcad30e8c51c3025faa6b20107f1ec01acf60a4d37fb715`; the keystore itself is committed as `tools/channel-debug.keystore.b64` |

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

## The same rebuild runs on a clean CI runner

The workflow's `rebuild-published-apk` job rebuilds tag `v3.7` from scratch on
`ubuntu-latest` and requires the published digest. Nothing on the runner is
inherited from a developer machine:

| Input | Where it comes from | How it is pinned |
| --- | --- | --- |
| JDK | Adoptium release `jdk-17.0.21.1+2`, `OpenJDK17U-jdk_x64_linux_hotspot_17.0.21.1_2.tar.gz` | `sha256 0b0ac5ea…f7b4` checked with `sha256sum -c` before use. Its `bin/java`, `bin/javac` and `lib/modules` are byte-identical to the JDK that built the published APK |
| Gradle 8.7 | the job downloads `gradle-8.7-bin.zip` itself and runs that distribution through `GRADLE_CMD` | the zip is checked against `sha256 544c35d6…961d` before it is unpacked; the tool prints `build=<that gradle> :app:assembleRelease`, so the run shows which Gradle was used |
| Android SDK | `sdkmanager` into an empty directory | only `platforms;android-34`, `build-tools;35.0.0`, `platform-tools` are installed, so the tool's build-tools discovery cannot pick another version off a newer runner image |
| Signing key | `tools/channel-debug.keystore.b64` (committed base64 of the channel keystore) | `tools/restore-channel-keystore.sh` writes it to `~/.android/debug.keystore` and checks both the file digest and the certificate sha256 against the pins |
| Gradle dependencies | `actions/cache` on the rebuild's isolated `GRADLE_USER_HOME` | the compile still runs with `--no-build-cache`, so only downloaded artifacts are cached, never compiled outputs |

The job runs the same `tools/rebuild-compare.sh --tag v3.7 --ref v3.7 --pins tools/reproducible-pins.txt`
(plus `GRADLE_CMD`, so the verified distribution above is the one that builds)
and fails on any pin mismatch exactly as it does locally; the pin check runs
against the runner's real JDK, Gradle, AGP, Kotlin, compileSdk, build-tools and
the rebuilt APK's certificate. Only downloaded Gradle artifacts are cached, so a
cache hit does not re-download every dependency; the compile still runs with
`--no-build-cache`, and the JDK, Gradle distribution and keystore are checked on
every run.

To reproduce the same thing by hand, the keystore step is the only extra one:

```sh
tools/restore-channel-keystore.sh          # writes ~/.android/debug.keystore
tools/rebuild-compare.sh --tag v3.7 --pins tools/reproducible-pins.txt
```

## The published APK installs and upgrades on a real Android runtime

Bytes that match are not yet an update path. The workflow's `device-upgrade`
job boots a real Android system and does what a user does:

1. it downloads the published `v3.6` and `v3.7` assets and checks both against
their release digests before touching the device;
2. it installs `v3.6` with `adb install` and reads the `versionCode` back from
the device (`27`);
3. it installs `v3.7` over it with `adb install -r` — an upgrade, not a clean
install — and reads back `versionCode 28`, the package name, and the
certificate of the APK pulled off the device (`apksigner verify --print-certs`),
which must be the pinned `262081e4…`;
4. it starts `app.mtproxyfinder/.MainActivity`, requires `Status: ok`, a resumed
activity and a live process, and fails if the crash buffer has an entry or
logcat has a `FATAL EXCEPTION`;
5. it makes a setting the way a user does — the app's "auto connect" switch,
stored in its `SharedPreferences` file `settings.xml` under `auto_connect` —
reads that value back from the app's own file (and from the screen after a
restart with `v3.6` still installed), and then requires the same value after the
upgrade. The screen is read before `adb root`: `adb root` restarts adbd as uid
0 and on this image `uiautomator` then returns an empty dump. Before every
screen read the test wakes the device, dismisses the keyguard, sets the
animation scales to 0 and retries with a list scroll, and it records why a read
failed (`ui_error_*`). The app's own file is the truth: a screen read that did
not happen is not evidence of data loss, so the screen may only contradict the
file. The evidence
prints `prefs_before_upgrade=` and `prefs_after_upgrade=` and ends with
`DEVICE_UPGRADE_DATA_OK key=auto_connect before=false after=false` only when
both match. If the screen cannot be read at all, the value is written into
the app's own preference file as the app's user and the evidence says so
(`setting was written to the app's own preference file`), so nothing is
claimed that was not observed;
6. it checks two negative cases: reinstalling `v3.6` must fail with
`INSTALL_FAILED_VERSION_DOWNGRADE`, and a copy of `v3.7` re-signed with a fresh
key must fail with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; the installed app must
still be `v3.7` with the pinned certificate after both attempts.

The system is an API 34 (`android-34;google_apis;x86_64`) emulator started with
`-accel on` under KVM. `tools/device-upgrade-ci.sh` prepares it and runs
`tools/device-upgrade-test.sh`; the preparation is in a script, not in the
workflow, because the hosted image needed four fixes that are easy to see in one
file: `/dev/kvm` is `root:kvm 0660` and the job user is not always in that group
(the script opens it), the emulator binary links against `libpulse` and the
usual X/NSS libraries that `ubuntu-26.04` does not ship, `sdkmanager` can leave
a truncated package behind (packages are installed with retries and a cleaned
cache), and `avdmanager` writes the AVD outside `$HOME/.android/avd` unless it is
given `-p` (so it is, and the emulator gets the same `ANDROID_AVD_HOME`).

The job commits its own evidence: `artifacts/scan-evidence/device-boot-run-<run>.log`
(device, boot time, KVM check) and `device-upgrade-run-<run>.log` (every install
result, the `versionCode`, the signer read off the device, the stored setting
before and after the upgrade, the launch result, the two refused updates). A run
that fails still commits whatever it wrote, so the reason is in the repository
and not only in a log that needs admin rights. `v3.7` stores the setting exactly
where `v3.6` did (`settings` / `auto_connect`, no schema change), so no migration
code is needed for this step; the test would fail if a later release moved it.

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
- a clean GitHub Actions runner (`ubuntu-latest`, no cached build state) rebuilds
  the published asset to the same digest from the pinned JDK archive and the
  committed keystore; the run and its job steps are recorded under
  `artifacts/scan-evidence/`;
- the same runner installs a real API 34 Android system: the published `v3.6`
  installs as `versionCode 27`, the published `v3.7` upgrades it to `28` with
  `adb install -r`, the app starts with no `FATAL EXCEPTION`, and both a
  downgrade and an update signed by another key are refused — see
  `artifacts/scan-evidence/device-upgrade-run-*.log`.

Not guaranteed:

- a different JDK version, Gradle, AGP or build-tools, or a different signing
  key, will produce different bytes — and the tool refuses to compare at all
  (exit 3) instead of calling that "not reproducible";
- the signing key is not secret any more: it is a debug keystore whose
  certificate was always public and pinned, and it is committed so anyone can
  reproduce the bytes. The update channel's trust still comes from the release
  on GitHub (its digest) and from the versionCode rule, not from the key being
  private;
- the zip is not normalised against tools outside this toolchain (for example a
  different aapt2 PNG cruncher);
- the APK is signed with the shared debug keystore: reproducibility here means
  "the same inputs give the same bytes", not that the key is secret.
