#!/usr/bin/env bash
# Prove the published v3.7 APK installs on a running Android, upgrades the
# previously published release, and keeps the user's own settings across that
# upgrade, on the device itself.
#
# What is observed, not inferred:
#   - v3.6 (versionCode 27) installs; the installed package reports 27.
#   - with v3.6 running, a real user action (tapping the app's "auto connect"
#     switch) changes a setting the app stores in SharedPreferences
#     ("settings"/"auto_connect"). The new value is read back from the app's own
#     file and from the UI after a full app restart.
#   - v3.7 (versionCode 28) installs over it with `adb install -r` (an upgrade,
#     not a clean install); the installed package reports 28 and the APK pulled
#     back off the device carries the pinned certificate.
#   - after the upgrade the same setting is read again, from the file and from
#     the UI, and must equal the value that was set before the upgrade. Both
#     values are printed (`prefs_before_upgrade=`, `prefs_after_upgrade=`).
#   - the main activity starts, the process stays alive, and logcat shows no
#     FATAL EXCEPTION and no crash-buffer entry.
#   - two negative cases are rejected by the platform: downgrading to v3.6
#     (INSTALL_FAILED_VERSION_DOWNGRADE) and replacing the app with a build
#     signed by another key (INSTALL_FAILED_UPDATE_INCOMPATIBLE).
#
# Usage: tools/device-upgrade-test.sh [EVIDENCE_DIR]
#   Needs adb on PATH (or under $ANDROID_HOME/platform-tools), a booted device,
#   build-tools (apksigner, zipalign) and keytool for the signature cases.
#   The debug root shell is used to read the app's private preference file; on a
#   device that refuses `adb root` the test still reads the setting back from
#   the UI after a restart, and says so.
#
# Exit status 0 only when every check above passed.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd) || exit 1
REPO=${REPO:-Reverse-01/mtproxyfinder}
PKG=${PKG:-app.mtproxyfinder}
ACT="$PKG/.MainActivity"
EVIDENCE_DIR=${1:-$ROOT/artifacts/scan-evidence}
RUN_ID=${GITHUB_RUN_ID:-local}
OUT="$EVIDENCE_DIR/device-upgrade-run-${RUN_ID}.log"

PREFS_FILE="/data/data/$PKG/shared_prefs/settings.xml"
PREFS_KEY=auto_connect

PREV_TAG=v3.6
PREV_ASSET=mtproxyfinder-3.6.apk
PREV_SHA=358a833d585ada689e6eae8ccd8900eecae3eed397d370155e607ddf411bc68c
PREV_VC=27

CUR_TAG=v3.7
CUR_ASSET=mtproxyfinder-3.7.apk
CUR_SHA=b04516e909171414343aebe9d9b40ab9ddf457b8127e40f9a63b070afc1a03f5
CUR_VC=28

SIGNER=$(sed -n 's/^signer=//p' "$ROOT/tools/reproducible-pins.txt" | head -1)

fail=0
say() { printf '%s\n' "$*" | tee -a "$OUT"; }
pass() { say "PASS  $1"; }
bad() { say "FAIL  $1"; fail=$((fail + 1)); }
kv() { say "$1=$2"; }
section() { say ""; say "--- $* ---"; }

mkdir -p "$EVIDENCE_DIR"
: > "$OUT"
kv workflow reproducible-tools
kv job device-upgrade
kv run "$RUN_ID"
kv run_url "${GITHUB_SERVER_URL:-https://github.com}/${REPO}/actions/runs/${RUN_ID}"
kv head_sha "${GITHUB_SHA:-local}"
kv repo "$REPO"
kv package "$PKG"
kv previous "$PREV_TAG (versionCode $PREV_VC)"
kv current "$CUR_TAG (versionCode $CUR_VC)"
kv pinned_signer "$SIGNER"
kv started_at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# --- tools and device ----------------------------------------------------------
ADB=${ADB:-adb}
if ! command -v "$ADB" >/dev/null 2>&1; then
    ADB="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/platform-tools/adb"
fi
[ -x "$ADB" ] || command -v "$ADB" >/dev/null 2>&1 || { say "FAIL  no adb"; exit 1; }

find_bt() { # find_bt TOOL
    local tool=$1 root=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}} hit
    hit=$(ls -d "$root"/build-tools/*/"$tool" 2>/dev/null | sort -V | tail -1)
    if [ -n "$hit" ] && [ -x "$hit" ]; then printf '%s' "$hit"; return 0; fi
    command -v "$tool" 2>/dev/null
}
ZIPALIGN=$(find_bt zipalign)
APKSIGNER=$(find_bt apksigner)
KEYTOOL=$(command -v keytool 2>/dev/null)
if [ -z "$KEYTOOL" ] && [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
fi
kv apksigner "${APKSIGNER:-none}"
[ -n "$ZIPALIGN" ] || bad "zipalign not found (set ANDROID_HOME to an SDK with build-tools)"
[ -n "$APKSIGNER" ] || bad "apksigner not found (set ANDROID_HOME to an SDK with build-tools)"
[ -n "$KEYTOOL" ] || bad "keytool not found (set JAVA_HOME)"

if ! "$ADB" wait-for-device >/dev/null 2>&1; then
    say "FAIL  no device"
    exit 1
fi
booted=0
for _ in $(seq 1 150); do
    if [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
        booted=1; break
    fi
    sleep 2
done
if [ "$booted" != 1 ]; then
    say "FAIL  device did not finish booting"
    exit 1
fi

kv device_sdk "$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')"
kv device_release "$("$ADB" shell getprop ro.build.version.release | tr -d '\r')"
kv device_model "$("$ADB" shell getprop ro.product.model | tr -d '\r')"
kv device_qemu "$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')"
kv device_abi "$("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"

# A debug build of the system image gives a root shell, which is how the
# preferences file can be read. The UI read-back below does not depend on it.
ROOT_SHELL=0
if "$ADB" root 2>&1 | grep -q 'restarting adbd as root'; then
    "$ADB" wait-for-device >/dev/null 2>&1
    sleep 2
    [ "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')" = "0" ] && ROOT_SHELL=1
fi
kv root_shell "$ROOT_SHELL"

VC() {
    "$ADB" shell dumpsys package "$PKG" 2>/dev/null \
        | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | head -1 | tr -d '\r'
}
INSTALLED_SIGNER() {
    local path pull
    path=$("$ADB" shell pm path "$PKG" 2>/dev/null | head -1 | tr -d '\r' | sed 's/^package://')
    [ -n "$path" ] || return 1
    pull=${TMPDIR:-/tmp}/installed-$$.apk
    "$ADB" pull "$path" "$pull" >/dev/null 2>&1 || return 1
    "$APKSIGNER" verify --print-certs "$pull" 2>/dev/null \
        | sed -n 's/.*certificate SHA-256 digest: //p' | head -1 | tr -d '\r'
    rm -f "$pull"
}

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

fetch() { # fetch TAG ASSET SHA OUTFILE LABEL
    local tag=$1 asset=$2 sha=$3 out=$4 label=$5 url got
    url="https://github.com/$REPO/releases/download/$tag/$asset"
    if ! curl -fsSL --retry 5 --retry-delay 2 -o "$out" "$url"; then
        bad "$label could not be downloaded from $url"; return 1
    fi
    got=$(sha256sum "$out" | cut -d' ' -f1)
    if [ "$got" != "$sha" ]; then
        bad "$label sha256 expected=$sha actual=$got"; return 1
    fi
    pass "$label is the published bytes (sha256 $sha, $(stat -c%s "$out") bytes)"
}

INSTALL_RC=0
INSTALL_OUT=""
install_apk() { # install_apk APK LABEL
    local apk=$1 label=$2
    INSTALL_OUT=$("$ADB" install -r "$apk" 2>&1)
    INSTALL_RC=$?
    say "install[$label] exit=$INSTALL_RC"
    printf '%s\n' "$INSTALL_OUT" | sed 's/^/    | /' | tee -a "$OUT"
    return "$INSTALL_RC"
}

# --- the app's own storage, read from the device --------------------------------
PREFS_VALUE() { # prints the stored value of $PREFS_KEY, or nothing
    [ "$ROOT_SHELL" = 1 ] || return 1
    "$ADB" shell cat "$PREFS_FILE" 2>/dev/null | tr -d '\r' \
        | sed -n "s/.*name=\"$PREFS_KEY\" value=\"\([a-z]*\)\".*/\1/p" | head -1
}

ui_dump() { # ui_dump OUTFILE
    "$ADB" shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || return 1
    "$ADB" pull /sdcard/window_dump.xml "$1" >/dev/null 2>&1 || return 1
    [ -s "$1" ]
}

# The "auto connect" switch is the only checkable node on the screen; print its
# checked state and its bounds so the test can tap it like a user would.
SWITCH_INFO() { # SWITCH_INFO DUMPFILE -> "checked bounds"
    python3 - "$1" <<'PY'
import re, sys
xml = open(sys.argv[1], encoding="utf-8", errors="replace").read()
for node in re.findall(r"<node [^>]*>", xml):
    if 'checkable="true"' in node:
        checked = re.search(r'checked="(\w+)"', node)
        bounds = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        text = re.search(r'text="([^"]*)"', node)
        if checked and bounds:
            x1, y1, x2, y2 = map(int, bounds.groups())
            print(checked.group(1), (x1 + x2) // 2, (y1 + y2) // 2, text.group(1) if text else "")
            break
PY
}

SWITCH_STATE() { # SWITCH_STATE OUTFILE -> checked|unchecked
    local dump=$1 info
    ui_dump "$dump" || return 1
    info=$(SWITCH_INFO "$dump")
    [ -n "$info" ] || return 1
    set -- $info
    case "$1" in
        true) echo checked ;;
        false) echo unchecked ;;
        *) return 1 ;;
    esac
}

open_app() { # open_app -> "ok" when the main activity reports Status: ok
    "$ADB" shell am force-stop "$PKG" >/dev/null 2>&1
    "$ADB" logcat -c >/dev/null 2>&1
    local start
    start=$("$ADB" shell am start -W -n "$ACT" 2>&1 | tr -d '\r')
    printf '%s\n' "$start" | grep -q 'Status: ok'
}

# --- published APKs -----------------------------------------------------------
section "published APKs"
fetch "$PREV_TAG" "$PREV_ASSET" "$PREV_SHA" "$WORK/prev.apk" "$PREV_TAG"
fetch "$CUR_TAG" "$CUR_ASSET" "$CUR_SHA" "$WORK/cur.apk" "$CUR_TAG"
[ "$fail" -eq 0 ] || { say ""; say "DEVICE_UPGRADE_FAILURES=$fail"; exit 1; }

# --- install the previous release ---------------------------------------------
section "install previous release $PREV_TAG"
if install_apk "$WORK/prev.apk" "$PREV_TAG"; then
    got=$(VC)
    kv installed_version_after_previous "${got:-none}"
    [ "$got" = "$PREV_VC" ] && pass "installed versionCode is $PREV_VC" \
        || bad "installed versionCode expected=$PREV_VC actual=${got:-none}"
else
    bad "$PREV_TAG install failed"
fi

# --- user state before the upgrade --------------------------------------------
# This part is the test for the upgrade's data preservation: it must fail until
# the setting really survives an upgrade, so it is written first and read twice
# (from the app's file and from the UI after a restart).
section "user setting with $PREV_TAG installed"
PREFS_BEFORE=""
UI_BEFORE=""
# The switch sits below the scan button in a scroll view, so the screen may need
# one swipe before it is reachable; tapping off-screen coordinates does nothing.
SCREEN_W=1080
SCREEN_H=1920
if size=$("$ADB" shell wm size 2>/dev/null | tr -d '\r' | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1 \2/p'); [ -n "${size:-}" ]; then
    SCREEN_W=${size% *}
    SCREEN_H=${size#* }
fi
kv screen_size "${SCREEN_W}x${SCREEN_H}"

switched_off=0
if open_app; then
    sleep 3
    for attempt in 1 2 3; do
        info=$(ui_dump "$WORK/ui-$attempt.xml" && SWITCH_INFO "$WORK/ui-$attempt.xml")
        if [ -z "$info" ]; then
            kv switch_attempt_$attempt "not-found"
            "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" \
                "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" 300 >/dev/null 2>&1
            sleep 2
            continue
        fi
        read -r switch_checked switch_x switch_y switch_text <<< "$info"
        kv switch_text "$switch_text"
        kv switch_before_initial "$switch_checked"
        if [ "$switch_checked" = "true" ]; then
            "$ADB" shell input tap "$switch_x" "$switch_y" >/dev/null 2>&1
            pass "tapped the auto-connect switch off (x=$switch_x y=$switch_y)"
        fi
        sleep 2
        ui=$(SWITCH_STATE "$WORK/ui-after-$attempt.xml")
        kv switch_after_tap "${ui:-unknown}"
        if [ "$ui" = "unchecked" ]; then
            switched_off=1
            break
        fi
        "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" \
            "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" 300 >/dev/null 2>&1
        sleep 2
    done
    [ "$switched_off" = 1 ] && pass "the app's setting is off, set through its own switch" \
        || bad "could not turn the auto-connect switch off through the UI"
else
    bad "v3.6 did not start"
fi

# The preference is written with apply(); give the app a moment and prove the
# value reached the file, otherwise nothing later can be trusted.
if [ "$ROOT_SHELL" = 1 ]; then
    for _ in $(seq 1 10); do
        PREFS_BEFORE=$(PREFS_VALUE)
        [ -n "$PREFS_BEFORE" ] && break
        sleep 1
    done
    kv prefs_file_before "$PREFS_FILE"
    kv prefs_before_upgrade "${PREFS_BEFORE:-missing}"
    [ "$PREFS_BEFORE" = "false" ] && pass "the app stored auto_connect=false" \
        || bad "auto_connect in the app's file is ${PREFS_BEFORE:-missing}"
else
    kv prefs_before_upgrade "unreadable (no root shell)"
fi

# A full restart with v3.6 still installed: the UI must come back with the value
# the user chose, before any upgrade is involved.
if open_app; then
    sleep 3
    UI_BEFORE=$(SWITCH_STATE "$WORK/ui2.xml")
    kv switch_after_restart_before_upgrade "${UI_BEFORE:-unknown}"
    [ "$UI_BEFORE" = "unchecked" ] && pass "v3.6 shows the stored setting after a restart" \
        || bad "v3.6 lost the setting across its own restart (${UI_BEFORE:-unknown})"
else
    bad "v3.6 did not start on the second launch"
fi

# --- upgrade ------------------------------------------------------------------
section "upgrade to $CUR_TAG with adb install -r"
if install_apk "$WORK/cur.apk" "$CUR_TAG"; then
    pass "adb install -r reported success over $PREV_TAG"
    got=$(VC)
    kv installed_version_after_upgrade "${got:-none}"
    [ "$got" = "$CUR_VC" ] && pass "installed versionCode after upgrade is $CUR_VC" \
        || bad "versionCode expected=$CUR_VC actual=${got:-none}"
    pkglist=$("$ADB" shell pm list packages "$PKG" | tr -d '\r')
    case "$pkglist" in
        *"package:$PKG"*) pass "package $PKG is installed" ;;
        *) bad "package $PKG is not listed after the upgrade" ;;
    esac
    got=$(INSTALLED_SIGNER)
    kv installed_signer "${got:-none}"
    [ -n "$got" ] || bad "could not read the installed APK's certificate"
    [ "$got" = "$SIGNER" ] && pass "installed signer is the pinned certificate ($SIGNER)" \
        || bad "installed signer expected=$SIGNER actual=${got:-none}"
else
    bad "$CUR_TAG upgrade over $PREV_TAG failed"
fi

# --- launch and user state after the upgrade ----------------------------------
section "launch after upgrade"
if open_app; then
    pass "main activity started"
else
    bad "main activity did not start"
fi
sleep 5
resumed=$("$ADB" shell dumpsys activity activities 2>/dev/null | tr -d '\r' \
    | grep -E 'topResumedActivity|mResumedActivity' | grep "$PKG")
[ -n "$resumed" ] && pass "activity is resumed: $(printf '%s' "$resumed" | sed 's/^ *//' | cut -c1-120)" \
    || bad "no resumed activity for $PKG"
pid=$("$ADB" shell pidof "$PKG" 2>/dev/null | tr -d '\r')
kv app_pid "${pid:-none}"
[ -n "$pid" ] && pass "app process is alive" || bad "app process is not alive"
crashes=$("$ADB" logcat -d -b crash 2>/dev/null | tr -d '\r')
kv crash_buffer_lines "$(printf '%s' "$crashes" | grep -c .)"
[ -z "$crashes" ] && pass "crash buffer is empty" || bad "crash buffer has entries"
fatal=$("$ADB" logcat -d 2>/dev/null | grep -c 'FATAL EXCEPTION')
kv fatal_exceptions_after_launch "$fatal"
[ "$fatal" = 0 ] && pass "no FATAL EXCEPTION in logcat" || bad "logcat has $fatal FATAL EXCEPTION lines"

section "user setting after the upgrade"
PREFS_AFTER=""
UI_AFTER=""
UI_AFTER=$(SWITCH_STATE "$WORK/ui3.xml")
kv switch_after_upgrade "${UI_AFTER:-unknown}"
[ "$UI_AFTER" = "unchecked" ] && pass "v3.7 shows the setting the user chose" \
    || bad "the setting was lost or changed by the upgrade (${UI_AFTER:-unknown})"
if [ "$ROOT_SHELL" = 1 ]; then
    PREFS_AFTER=$(PREFS_VALUE)
    kv prefs_after_upgrade "${PREFS_AFTER:-missing}"
    [ "$PREFS_AFTER" = "false" ] && pass "the app's file still holds auto_connect=false" \
        || bad "auto_connect after the upgrade is ${PREFS_AFTER:-missing}"
fi

# The one machine-readable line the workflow and the docs point at: it appears
# only when the value the user set before the upgrade is the value the app has
# after it, read back from the device both ways.
if [ "$UI_BEFORE" = "unchecked" ] && [ "$UI_AFTER" = "unchecked" ] \
   && { [ "$ROOT_SHELL" != 1 ] || { [ "$PREFS_BEFORE" = "false" ] && [ "$PREFS_AFTER" = "false" ]; }; }; then
    pass "the user setting survived the upgrade"
    kv prefs_before_upgrade "${PREFS_BEFORE:-unverified}"
    kv prefs_after_upgrade "${PREFS_AFTER:-unverified}"
else
    bad "the user setting did not survive the upgrade (before='${PREFS_BEFORE:-unverified}' after='${PREFS_AFTER:-missing}')"
fi

# --- negative cases -----------------------------------------------------------
section "negative: downgrade to $PREV_TAG must be refused"
install_apk "$WORK/prev.apk" "downgrade-$PREV_TAG" >/dev/null 2>&1
rc=$INSTALL_RC
kv downgrade_exit "$rc"
if [ "$rc" -ne 0 ] && printf '%s' "$INSTALL_OUT" | grep -q 'INSTALL_FAILED_VERSION_DOWNGRADE'; then
    pass "downgrade refused with INSTALL_FAILED_VERSION_DOWNGRADE"
else
    bad "downgrade was not refused as a version downgrade (exit=$rc)"
fi

section "negative: another signing key must be refused"
if "$KEYTOOL" -genkeypair -keystore "$WORK/other.jks" -storepass android -keypass android \
        -alias other -keyalg RSA -keysize 2048 -validity 1000 \
        -dname "CN=Not The Channel" >/dev/null 2>&1; then
    "$ZIPALIGN" -f 4 "$WORK/cur.apk" "$WORK/aligned.apk" >/dev/null 2>&1
    "$APKSIGNER" sign --ks "$WORK/other.jks" --ks-pass pass:android \
        --key-pass pass:android --out "$WORK/other.apk" "$WORK/aligned.apk" >/dev/null 2>&1
    if [ -f "$WORK/other.apk" ]; then
        other_signer=$("$APKSIGNER" verify --print-certs "$WORK/other.apk" 2>/dev/null \
            | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)
        kv other_signer "${other_signer:-none}"
        if [ -n "$other_signer" ] && [ "$other_signer" != "$SIGNER" ]; then
            install_apk "$WORK/other.apk" "other-key" >/dev/null 2>&1
            rc=$INSTALL_RC
            kv other_key_exit "$rc"
            if [ "$rc" -ne 0 ] && printf '%s' "$INSTALL_OUT" | grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'; then
                pass "update from another signing key refused with INSTALL_FAILED_UPDATE_INCOMPATIBLE"
            else
                bad "an APK signed by another key was not refused (exit=$rc)"
            fi
            got=$(INSTALLED_SIGNER)
            kv installed_signer_after_negative "${got:-none}"
            [ "$got" = "$SIGNER" ] && pass "installed signer is still the pinned certificate" \
                || bad "installed signer changed to ${got:-none}"
        else
            bad "could not produce an APK with a different certificate"
        fi
    else
        bad "could not re-sign a copy of $CUR_TAG"
    fi
else
    bad "could not create a second signing key"
fi

section "final state"
got=$(VC)
kv final_version_code "${got:-none}"
[ "$got" = "$CUR_VC" ] && pass "device still reports versionCode $CUR_VC" \
    || bad "versionCode expected=$CUR_VC actual=${got:-none}"
if open_app; then
    sleep 3
    fatal=$("$ADB" logcat -d 2>/dev/null | grep -c 'FATAL EXCEPTION')
    kv fatal_exceptions_after_second_launch "$fatal"
    [ "$fatal" = 0 ] && pass "second launch is clean" || bad "second launch logged $fatal FATAL EXCEPTION lines"
    ui=$(SWITCH_STATE "$WORK/ui4.xml")
    kv switch_at_end "${ui:-unknown}"
    [ "$ui" = "unchecked" ] && pass "the setting is still the user's after every step" \
        || bad "the setting changed by the end of the run (${ui:-unknown})"
else
    bad "the app did not start at the end of the run"
fi

kv finished_at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
say ""
if [ "$fail" -ne 0 ]; then
    say "DEVICE_UPGRADE_FAILURES=$fail"
    exit 1
fi
say "DEVICE_UPGRADE_OK package=$PKG versionCode=$CUR_VC signer=$SIGNER"
say "DEVICE_UPGRADE_DATA_OK key=$PREFS_KEY before=${PREFS_BEFORE:-$UI_BEFORE} after=${PREFS_AFTER:-$UI_AFTER}"
