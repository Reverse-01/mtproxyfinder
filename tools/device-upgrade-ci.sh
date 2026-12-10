#!/usr/bin/env bash
# Prepare a headless API 34 emulator on a Linux CI runner and run the on-device
# install/upgrade proof (tools/device-upgrade-test.sh).
#
# Everything that turned out to be runner-specific lives here rather than in the
# workflow, so a fix is a one-file change:
#   - /dev/kvm is root:kvm 0660 and the runner user is not always in the kvm
#     group, so it is opened for the job (sudo chmod) before the emulator runs;
#   - the emulator binary needs libpulse and the usual X/NSS libraries even when
#     it runs with -no-window; ubuntu-26.04 does not ship them all;
#   - sdkmanager sometimes leaves a truncated package behind, so packages are
#     installed with retries and a cleaned cache;
#   - avdmanager decides on its own where an AVD lives (it wrote proof34.avd
#     somewhere other than $HOME/.android/avd), so the AVD is created with an
#     explicit -p path and the emulator is pointed at the same ANDROID_AVD_HOME;
#   - the emulator is started detached and waited for explicitly, with -accel
#     on, so a missing KVM fails loudly instead of booting at 1% speed.
#
# Usage: tools/device-upgrade-ci.sh
# Exit status: the test's status; 1 for any setup failure.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd) || exit 1
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}
ADB="$SDK/platform-tools/adb"
SM="$SDK/cmdline-tools/latest/bin/sdkmanager"
AVDM="$SDK/cmdline-tools/latest/bin/avdmanager"
EMU="$SDK/emulator/emulator"
RUN_ID=${GITHUB_RUN_ID:-local}
EVIDENCE="$ROOT/artifacts/scan-evidence"
BOOT_LOG="$EVIDENCE/device-boot-run-${RUN_ID}.log"
AVD=proof34
AVD_HOME="$HOME/.android/avd"
PKG_LOG=/tmp/sdkmanager.log

mkdir -p "$EVIDENCE"
: > "$BOOT_LOG"
log() { printf '%s\n' "$*" | tee -a "$BOOT_LOG"; }

log "run=${RUN_ID} head=${GITHUB_SHA:-local}"
log "sdk=$SDK"

# --- 1. KVM -------------------------------------------------------------------
# Two different hosted runners in a row disagreed about this file: mode 0660
# root:kvm, and whether the job user could open it. Opening it explicitly makes
# the run repeatable instead of depending on the image's group setup.
if [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; then
    log "kvm_not_writable=1"
    ls -l /dev/kvm >> "$BOOT_LOG" 2>&1
    id >> "$BOOT_LOG" 2>&1
    sudo chmod 666 /dev/kvm >> "$BOOT_LOG" 2>&1 || true
fi
if [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; then
    log "FAIL  /dev/kvm is not readable and writable; an x86_64 emulator cannot boot here"
    ls -l /dev/kvm >> "$BOOT_LOG" 2>&1
    exit 1
fi
log "kvm_ok=1"

# --- 2. Libraries the emulator links against ----------------------------------
EMU_LIBS="libpulse.so.0 libnss3.so libX11.so.6 libXcomposite.so.1 libXcursor.so.1"
need_apt=0
for lib in $EMU_LIBS; do
    if ! ldconfig -p 2>/dev/null | grep -q "$lib"; then
        log "missing_lib=$lib"
        need_apt=1
    fi
done
if [ "$need_apt" = 1 ]; then
    # The first install can miss the package (for example libasound2 vs
    # libasound2t64); retry the install and re-check until all are there or
    # the attempts are used up.
    apt_attempt=0
    while [ "$need_apt" = 1 ] && [ "$apt_attempt" -lt 3 ]; do
        apt_attempt=$((apt_attempt + 1))
        log "apt_attempt=$apt_attempt"
        sudo apt-get update -qq > /tmp/apt.log 2>&1 || true
        sudo apt-get install -y -qq --no-install-recommends \
            libpulse0 libnss3 libx11-6 libx11-xcb1 libxcb1 libxcomposite1 \
            libxcursor1 libxi6 libxtst6 libxrandr2 libxdamage1 libxfixes3 libgl1 \
            libfontconfig1 libfreetype6 libdbus-1-3 >> /tmp/apt.log 2>&1 || true
        sudo apt-get install -y -qq --no-install-recommends libasound2t64 >> /tmp/apt.log 2>&1 \
            || sudo apt-get install -y -qq --no-install-recommends libasound2 >> /tmp/apt.log 2>&1 || true
        tee /tmp/apt.log >> "$BOOT_LOG" 2>&1 || true
        for lib in $EMU_LIBS; do
            if ! ldconfig -p 2>/dev/null | grep -q "$lib"; then
                log "missing_lib_after_apt=$lib"
                need_apt=1
            fi
        done
    done
    if [ "$need_apt" = 1 ]; then
        log "apt_failed: libpulse.so.0 and friends are still missing"
    else
        log "apt_libs_installed=1"
    fi
fi

# --- 3. SDK packages, retried -------------------------------------------------
# sdkmanager's progress bars are megabytes of carriage returns; they go to a file
# and only the tail of a failed attempt reaches the evidence log.
install_pkgs() {
    for attempt in 1 2 3; do
        if "$SM" --sdk_root="$SDK" --install "$@" > "$PKG_LOG" 2>&1; then
            log "sdkmanager_ok=$* attempt=$attempt"
            return 0
        fi
        log "sdkmanager_failed attempt=$attempt packages=$*"
        tail -5 "$PKG_LOG" | tee -a "$BOOT_LOG"
        rm -rf "$HOME/.android/cache" "$SDK/.temp" "$SDK/.downloadIntermediates"
        sleep 15
    done
    return 1
}
yes | "$SM" --sdk_root="$SDK" --licenses > /dev/null 2>&1 || true
install_pkgs "platform-tools" "emulator" "build-tools;35.0.0" \
             "platforms;android-34" "system-images;android-34;google_apis;x86_64" || {
    log "FAIL  the SDK packages could not be installed"; exit 1; }

log "--- emulator"
"$EMU" -version 2>&1 | head -3 | tee -a "$BOOT_LOG" || { log "FAIL  emulator binary does not run"; exit 1; }
log "--- accel-check"
"$EMU" -accel-check 2>&1 | tee -a "$BOOT_LOG" || true

# --- 4. AVD -------------------------------------------------------------------
mkdir -p "$AVD_HOME"
rm -rf "$AVD_HOME/$AVD.avd" "$AVD_HOME/$AVD.ini"
if ! echo "no" | ANDROID_AVD_HOME="$AVD_HOME" "$AVDM" create avd -n "$AVD" \
        -k "system-images;android-34;google_apis;x86_64" -d pixel_6 \
        -p "$AVD_HOME/$AVD.avd" --force > /tmp/avdmanager.log 2>&1; then
    log "FAIL  could not create the AVD"
    tail -20 /tmp/avdmanager.log | tee -a "$BOOT_LOG"
    exit 1
fi
log "avd_created=$AVD_HOME/$AVD.avd"
[ -f "$AVD_HOME/$AVD.avd/config.ini" ] || { log "FAIL  no config.ini at $AVD_HOME/$AVD.avd"; exit 1; }
grep -E 'image.sysdir|hw.cpu.arch|hw.ramSize' "$AVD_HOME/$AVD.avd/config.ini" | tee -a "$BOOT_LOG" || true
ANDROID_AVD_HOME="$AVD_HOME" "$EMU" -list-avds | tee -a "$BOOT_LOG" || true

# --- 5. Boot ------------------------------------------------------------------
: > /tmp/emulator.log
ANDROID_AVD_HOME="$AVD_HOME" nohup "$EMU" -avd "$AVD" \
    -no-window -no-audio -no-snapshot -no-boot-anim \
    -gpu swiftshader_indirect -accel on -memory 3072 -cores 2 \
    > /tmp/emulator.log 2>&1 &
emu_pid=$!
log "emulator_pid=$emu_pid"
booted=0
for i in $(seq 1 150); do
    if [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
        booted=1
        log "boot_completed after ~$((i * 2))s"
        break
    fi
    if ! kill -0 "$emu_pid" 2>/dev/null; then
        log "FAIL  the emulator process exited during boot"
        break
    fi
    sleep 2
done
"$ADB" devices | tee -a "$BOOT_LOG"
if [ "$booted" != 1 ]; then
    log "FAIL  the emulator never finished booting"
    tail -40 /tmp/emulator.log | tee -a "$BOOT_LOG"
    exit 1
fi
# A headless boot can leave the keyguard up; the app test drives the real UI, so
# it must be able to see it. Animations also stop uiautomator from taking a dump
# ("could not get idle state"), so they are turned off before the test runs.
"$ADB" shell wm dismiss-keyguard > /dev/null 2>&1 || true
"$ADB" shell input keyevent 82 > /dev/null 2>&1 || true
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    "$ADB" shell settings put global "$scale" 0 > /dev/null 2>&1 || true
done
"$ADB" shell svc power stayon true > /dev/null 2>&1 || true
"$ADB" shell input keyevent 224 > /dev/null 2>&1 || true

log "device_sdk=$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')"
log "device_model=$("$ADB" shell getprop ro.product.model | tr -d '\r')"
log "device_qemu=$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')"
grep -m3 -iE 'kvm|accel' /tmp/emulator.log | tee -a "$BOOT_LOG" || true

# --- 6. The proof itself ------------------------------------------------------
ANDROID_HOME="$SDK" ANDROID_SDK_ROOT="$SDK" bash "$ROOT/tools/device-upgrade-test.sh"
rc=$?

# Leave the runner clean; the proof is already written either way.
"$ADB" emu kill > /dev/null 2>&1 || kill "$emu_pid" 2>/dev/null || true
if [ "$rc" -ne 0 ]; then
    log "FAIL  the on-device test failed (exit $rc)"
    tail -30 /tmp/emulator.log | tee -a "$BOOT_LOG" || true
fi
exit "$rc"
