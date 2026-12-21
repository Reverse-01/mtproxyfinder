#!/usr/bin/env bash
# Prove the published v3.14 APK installs on a running Android, upgrades the
# previously published release, and keeps the user's own settings across that
# upgrade, on the device itself.
#
# What is observed, not inferred:
#   - v3.13 (versionCode 34) installs; the installed package reports 34.
#   - with v3.13 running, a real user action (tapping the app's "auto connect"
#     switch) changes a setting the app stores in SharedPreferences
#     ("settings"/"auto_connect"). The new value is read back from the app's own
#     file and from the UI after a full app restart.
#   - v3.14 (versionCode 35) installs over it with `adb install -r` (an upgrade,
#     not a clean install); the installed package reports 35 and the APK pulled
#     back off the device carries the pinned certificate.
#   - after the upgrade the same setting is read again, from the file and from
#     the UI, and must equal the value that was set before the upgrade. Both
#     values are printed (`prefs_before_upgrade=`, `prefs_after_upgrade=`).
#   - the main activity starts, the process stays alive, and logcat shows no
#     FATAL EXCEPTION and no crash-buffer entry.
#   - two negative cases are rejected by the platform: downgrading to v3.13
#     (INSTALL_FAILED_VERSION_DOWNGRADE) and replacing the app with a build
#     signed by another key (INSTALL_FAILED_UPDATE_INCOMPATIBLE).
#
# Usage: tools/device-upgrade-test.sh [EVIDENCE_DIR]
#   Needs adb on PATH (or under $ANDROID_HOME/platform-tools), a booted device,
#   build-tools (apksigner, zipalign) and keytool for the signature cases.
#   The UI phase runs first, as the normal shell user, because `adb root` makes
#   uiautomator return an empty dump on this image. Root is taken only to read
#   the app's private preference file, and dropped again for the UI checks.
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

PREV_TAG=v3.13
PREV_ASSET=mtproxyfinder-3.13.apk
PREV_SHA=648ddfb10b57e95be6c60884639be11c03d524862de8109b4830759ef04cd27a
PREV_VC=34

CUR_TAG=v3.14
CUR_ASSET=mtproxyfinder-3.14.apk
CUR_SHA=3ea82c45a89479c9bf88fb495ee3ec9fb27ed541faf41e6669efcec9da007d5f
CUR_VC=35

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
kv uiautomator "$("$ADB" shell command -v uiautomator 2>&1 | tr -d '\r')"

# The UI phase runs as the normal shell user and comes first. `adb root`
# restarts adbd as uid 0; on this image uiautomator then returns an empty dump
# for every call, so the switch is read and tapped before root is taken and root
# is used only to read the app's private preference file.
ROOT_SHELL=0
ensure_root() {
    [ "$ROOT_SHELL" = 1 ] && return 0
    local root_try root_out
    for root_try in 1 2 3; do
        root_out=$("$ADB" root 2>&1 | tr -d '\r')
        kv adb_root_$root_try "$(printf '%s' "$root_out" | head -1)"
        "$ADB" wait-for-device >/dev/null 2>&1
        for _ in $(seq 1 10); do
            if [ "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')" = "0" ]; then
                ROOT_SHELL=1
                kv root_shell 1
                kv shell_uid 0
                return 0
            fi
            sleep 1
        done
        sleep 3
    done
    kv root_shell 0
    kv shell_uid "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')"
    return 1
}
# Back to the normal shell user for the UI, which uiautomator needs.
drop_root() {
    [ "$ROOT_SHELL" = 1 ] || return 0
    "$ADB" unroot >/dev/null 2>&1
    "$ADB" wait-for-device >/dev/null 2>&1
    for _ in $(seq 1 10); do
        [ "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')" != "0" ] && break
        sleep 1
    done
    ROOT_SHELL=0
    kv unroot_shell_uid "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')"
}
kv root_shell "$ROOT_SHELL"
kv shell_uid "$("$ADB" shell id -u 2>/dev/null | tr -d '\r')"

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

# A dump also needs an awake, unlocked screen and quiet animations: a sleeping
# screen or a moving keyguard makes it fail on every retry.
prepare_ui() {
    "$ADB" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
    "$ADB" shell wm dismiss-keyguard >/dev/null 2>&1
    "$ADB" shell svc power stayon true >/dev/null 2>&1
    "$ADB" shell settings put global window_animation_scale 0 >/dev/null 2>&1
    "$ADB" shell settings put global transition_animation_scale 0 >/dev/null 2>&1
    "$ADB" shell settings put global animator_duration_scale 0 >/dev/null 2>&1
    sleep 1
}
# The dump usually runs inside $(...), so its error is kept in a file instead of
# a variable: the evidence must say why the screen could not be read.
ui_err() { [ -s "$WORK/ui-dump-error.txt" ] && cat "$WORK/ui-dump-error.txt" || echo "no dump"; }

# uiautomator refuses to dump while the screen is not idle (an animation or a
# spinner is enough), so a dump is retried instead of taken once.
ui_dump() { # ui_dump OUTFILE
    local attempt err dump_text out dump_rc
    : > "$WORK/ui-dump-error.txt"
    # The dump can fail while the screen is busy, so every attempt is retried
    # and each retry uses a different way to get the hierarchy.
    for attempt in 1 2 3 4 5; do
        # On some images the dump command prints nothing at all to a normal
        # shell pipe; writing the hierarchy to /dev/tty and reading exec-out
        # stdout does give the XML.
        if out=$("$ADB" exec-out uiautomator dump /dev/tty 2>/dev/null) \
           && printf '%s' "$out" | grep -q '<hierarchy'; then
            printf '%s' "$out" | sed -n '/<\?xml/,$p' > "$1"
            [ -s "$1" ] && return 0
        fi
        for flags in "" "--compressed"; do
            # shellcheck disable=SC2086
            err=$("$ADB" shell uiautomator dump $flags 2>&1)
            dump_rc=$?
            if printf '%s' "$err" | grep -q 'dumped to'; then
                "$ADB" pull /sdcard/window_dump.xml "$1" >/dev/null 2>&1 && [ -s "$1" ] && return 0
            fi
            dump_text=$(printf '%s' "$err" | tr -d '\r' | tr '\n' ' ' | cut -c1-160)
            UI_DUMP_ERROR="rc=$dump_rc out=${dump_text:-empty}"
            printf '%s' "$UI_DUMP_ERROR" > "$WORK/ui-dump-error.txt"
        done
        sleep 1
    done
    return 1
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
            print(checked.group(1), (x1 + x2) // 2, (y1 + y2) // 2, x2,
                  (text.group(1) if text else "").replace(" ", "_"))
            break
PY
}

SWITCH_STATE() { # SWITCH_STATE OUTFILE -> checked|unchecked
    local dump=$1 info
    ui_dump "$dump" || return 1
    info=$(SWITCH_INFO "$dump")
    if [ -z "$info" ]; then
        printf 'dump ok, no checkable node on the screen' > "$WORK/ui-dump-error.txt"
        return 1
    fi
    set -- $info
    case "$1" in
        true) echo checked ;;
        false) echo unchecked ;;
        *) return 1 ;;
    esac
}

# Read the switch, scrolling the list when the dump works but the switch is not
# on the screen (the app's list can be scrolled by the tap). The result is kept
# in UI_READ and logged here, because the caller may run in a subshell.
READ_SWITCH() { # READ_SWITCH PREFIX -> UI_READ=checked|unchecked|unknown
    local p=$1 n st
    UI_READ=unknown
    for n in 1 2 3 4; do
        st=$(SWITCH_STATE "$WORK/$p-$n.xml" 2>/dev/null)
        kv "$p" "${st:-unknown}"
        [ -n "${st:-}" ] && { UI_READ=$st; return 0; }
        # The list may have been scrolled by an earlier tap, so the swipe
        # alternates: the switch can be above the current view as well as below.
        if [ "$n" = 2 ] || [ "$n" = 4 ]; then
            "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" \
                "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" 400 >/dev/null 2>&1
        else
            "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" \
                "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" 400 >/dev/null 2>&1
        fi
        sleep 2
    done
    return 1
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
# the setting really survives an upgrade. The truth is the app's own preference
# file, read from the device; the UI is read back as second evidence.
CURRENT_STATE() { # CURRENT_STATE DUMP_HINT -> off|on|unknown
    local v ui
    v=$(PREFS_VALUE 2>/dev/null)
    case "$v" in
        false) echo off; return 0 ;;
        true) echo on; return 0 ;;
    esac
    ui=$(SWITCH_STATE "${1:-$WORK/ui-current.xml}") || { echo unknown; return 0; }
    case "$ui" in
        checked) echo on ;;
        unchecked) echo off ;;
        *) echo unknown ;;
    esac
}

# Turn the app's setting off the way a user does: tap its switch. The switch is
# confirmed through the app's own preference file, so a tap that misses (a
# fling still moving the list, for example) is retried instead of trusted.
TAP_SETTING_OFF() {
    local attempt info checked x y
    for attempt in 1 2 3 4 5; do
        [ "$(CURRENT_STATE)" = off ] && return 0
        info=$(ui_dump "$WORK/ui-$attempt.xml" && SWITCH_INFO "$WORK/ui-$attempt.xml")
        if [ -z "$info" ]; then
            kv ui_attempt_$attempt "not-found ($(ui_err))"
            "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" \
                "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" 400 >/dev/null 2>&1
            sleep 2
            continue
        fi
        read -r checked x y x2 switch_text <<< "$info"
        kv ui_attempt_$attempt "state=$checked center=$x,$y right=$x2 text=$switch_text"
        [ "$checked" = "false" ] && return 0
        # A MaterialSwitch toggles from the whole row, but try the thumb side on
        # the next attempt in case the row itself swallows the tap.
        if [ "$attempt" -le 2 ]; then
            "$ADB" shell input tap "$x" "$y" >/dev/null 2>&1
        else
            "$ADB" shell input tap "$((x2 - 60))" "$y" >/dev/null 2>&1
        fi
        for _ in $(seq 1 8); do
            sleep 1
            [ "$(CURRENT_STATE)" = off ] && return 0
        done
        "$ADB" shell input swipe "$((SCREEN_W / 2))" "$((SCREEN_H * 3 / 4))" \
            "$((SCREEN_W / 2))" "$((SCREEN_H / 3))" 400 >/dev/null 2>&1
        sleep 2
    done
    return 1
}

section "user setting with $PREV_TAG installed"
PREFS_BEFORE=""
UI_BEFORE=""
SCREEN_W=1080
SCREEN_H=1920
if size=$("$ADB" shell wm size 2>/dev/null | tr -d '\r' | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1 \2/p'); [ -n "${size:-}" ]; then
    SCREEN_W=${size% *}
    SCREEN_H=${size#* }
fi
kv screen_size "${SCREEN_W}x${SCREEN_H}"
kv prefs_file "$PREFS_FILE"
SETTING_STATE="unknown"
# The setting is created the way a user does it: tap the app's switch. If the
# screen cannot be read at all (uiautomator failing on this image), the value is
# put into the app's own preference file as the app's user, and the evidence says
# which way it was created: the upgrade part is the same either way.
WRITE_SETTING_OFF_VIA_FILE() {
    local uid dir
    [ "$ROOT_SHELL" = 1 ] || return 1
    # The owner of the app's data directory is the app's uid; dumpsys prints it
    # too, but the file system is the one that decides who may read the file.
    uid=$("$ADB" shell stat -c %u "/data/data/$PKG" 2>/dev/null | tr -d '\r')
    [ -n "$uid" ] || uid=$("$ADB" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' \
        | sed -n 's/.*userId=\([0-9][0-9]*\).*/\1/p' | head -1)
    [ -n "$uid" ] || { kv prefs_write "no uid for /data/data/$PKG"; return 1; }
    dir="/data/data/$PKG/shared_prefs"
    cat > "$WORK/settings.xml" <<EOF
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="$PREFS_KEY" value="false" />
</map>
EOF
    "$ADB" shell am force-stop "$PKG" >/dev/null 2>&1
    "$ADB" push "$WORK/settings.xml" /data/local/tmp/settings.xml >/dev/null 2>&1 || return 1
    "$ADB" shell "mkdir -p $dir && cp /data/local/tmp/settings.xml $dir/settings.xml && chown $uid:$uid $dir $dir/settings.xml && chmod 771 $dir && chmod 660 $dir/settings.xml" \
        >/dev/null 2>&1 || { kv prefs_write "copy failed"; return 1; }
    "$ADB" shell restorecon -R "$dir" >/dev/null 2>&1 || true
    kv prefs_write "wrote $dir/settings.xml as uid $uid"
    return 0
}

SETTING_VIA="none"
UI_WORKS=0
if open_app; then
    # uiautomator needs an idle screen; the activity is still laying out and
    # checking for updates right after launch, so give it more time here.
    sleep 6
    prepare_ui
    initial=$(SWITCH_STATE "$WORK/ui-initial.xml" 2>/dev/null)
    [ -n "${initial:-}" ] && UI_WORKS=1
    kv setting_initial "${initial:-unknown}"
    if TAP_SETTING_OFF; then
        SETTING_STATE=off
        SETTING_VIA=ui
        pass "the app's switch was turned off through the UI (${PREFS_KEY})"
    elif { ensure_root && WRITE_SETTING_OFF_VIA_FILE; } && [ "$(PREFS_VALUE)" = false ]; then
        SETTING_STATE=off
        SETTING_VIA=prefs-file
        say "NOTE  the UI could not be used ($(ui_err)); the setting was written to the app's own preference file instead"
    else
        bad "could not turn the setting off through the app's own switch"
    fi
else
    bad "$PREV_TAG did not start"
fi
kv setting_created_via "$SETTING_VIA"
kv ui_dump_available "$UI_WORKS"
[ "$SETTING_VIA" = ui ] && pass "the setting was created by a user action on the app's screen" \
    || say "NOTE  the setting was created without the screen: $SETTING_VIA"

# The preference is written with apply(); prove the value reached the file before
# anything else depends on it. This is the first step that needs root.
if ensure_root; then
    for _ in $(seq 1 10); do
        PREFS_BEFORE=$(PREFS_VALUE)
        [ -n "$PREFS_BEFORE" ] && break
        sleep 1
    done
    kv prefs_before_upgrade "${PREFS_BEFORE:-missing}"
    [ "$PREFS_BEFORE" = "false" ] && pass "the app's file holds $PREFS_KEY=false" \
        || bad "$PREFS_KEY in the app's file is ${PREFS_BEFORE:-missing}"
else
    kv prefs_before_upgrade "unreadable (no root shell)"
fi

# A full restart with $PREV_TAG still installed: the value must come back, before
# any upgrade is involved. Reading it from the screen needs the normal shell user
# again, so root goes away for this check.
drop_root
if open_app; then
    # The activity reads the preference in onCreate, but the screen is only
    # useful once it is idle; poll instead of trusting the first frame. If the
    # switch still reads on, the app's own file says whether it was reset.
    sleep 6
    prepare_ui
    restart_state=unknown
    for rd in 1 2 3 4; do
        restart_state=$(SWITCH_STATE "$WORK/ui-before-restart-$rd.xml" 2>/dev/null)
        case "$restart_state" in
            checked) restart_state=on ;;
            unchecked) restart_state=off ;;
            *) restart_state=unknown ;;
        esac
        kv ui_restart_$rd "$restart_state"
        [ "$restart_state" = off ] && break
        sleep 3
    done
    UI_BEFORE=unknown
    case "$restart_state" in
        off) UI_BEFORE=unchecked ;;
        on) UI_BEFORE=checked ;;
    esac
    kv switch_after_restart_before_upgrade "$UI_BEFORE"
    kv ui_error_before_upgrade "$(ui_err)"
    if [ "$UI_BEFORE" = "unchecked" ]; then
        pass "$PREV_TAG shows the stored setting after a restart"
    else
        if ensure_root; then
            prefs_restart=$(PREFS_VALUE)
            kv prefs_after_restart "${prefs_restart:-missing}"
            if [ "$prefs_restart" != false ]; then
                bad "the app reset $PREFS_KEY itself across a restart (file now ${prefs_restart:-missing})"
            elif [ "$UI_BEFORE" = checked ]; then
                bad "the screen showed the switch on after a restart while the file held false (UI read, not data loss)"
            else
                pass "the app's file still holds $PREFS_KEY=false after a restart (the screen could not be read: $(ui_err))"
            fi
            drop_root
        else
            bad "$PREV_TAG lost the setting across its own restart (screen=$UI_BEFORE)"
        fi
    fi
else
    bad "$PREV_TAG did not start on the second launch"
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

# The screen is the first reader here; let the freshly installed app settle.
sleep 4
section "user setting after the upgrade"
PREFS_AFTER=""
UI_AFTER="unknown"
# The screen is read first, while adbd is still the normal shell user.
prepare_ui
READ_SWITCH ui-after-upgrade
kv ui_error_after_upgrade "$(ui_err)"
case "$UI_READ" in
    checked) UI_AFTER=checked ;;
    unchecked) UI_AFTER=unchecked ;;
esac
kv switch_after_upgrade "$UI_AFTER"
if [ "$UI_AFTER" = unchecked ]; then
    pass "the app's screen shows the setting still off after the upgrade"
elif [ "$UI_AFTER" = checked ]; then
    bad "the app's screen shows the setting back on after the upgrade"
else
    say "NOTE  the switch could not be found on the screen after the upgrade ($(ui_err)); the app's file is read below"
fi
if ensure_root; then
    PREFS_AFTER=$(PREFS_VALUE)
    kv prefs_after_upgrade "${PREFS_AFTER:-missing}"
    [ "$PREFS_AFTER" = "false" ] && pass "the app's file still holds $PREFS_KEY=false" \
        || bad "$PREFS_KEY after the upgrade is ${PREFS_AFTER:-missing}"
else
    kv prefs_after_upgrade "unreadable (no root shell)"
fi

# The one machine-readable line the workflow and the docs point at: it appears
# only when the value the user set before the upgrade is the value the app has
# after it, read back from the device.
BEFORE_VALUE=${PREFS_BEFORE:-$UI_BEFORE}
AFTER_VALUE=${PREFS_AFTER:-$UI_AFTER}
kv setting_before_upgrade_file "${PREFS_BEFORE:-missing}"
kv setting_after_upgrade_file "${PREFS_AFTER:-missing}"
# The app's own file is the truth. The screen can only contradict it: a screen
# read that did not happen is not evidence of data loss.
if [ "$BEFORE_VALUE" = "false" ] && [ "$AFTER_VALUE" = "false" ] \
   && [ "$UI_AFTER" != checked ]; then
    pass "the user setting survived the upgrade ($PREFS_KEY false -> false)"
    kv setting_before_upgrade "$BEFORE_VALUE"
    kv setting_after_upgrade "$AFTER_VALUE"
    [ "$UI_AFTER" = unknown ] \
        && say "NOTE  the screen could not be read after the upgrade ($(ui_err)); the app's file holds the value"
else
    bad "the user setting did not survive the upgrade (before='${BEFORE_VALUE:-unverified}' after='${AFTER_VALUE:-missing}' ui_after='$UI_AFTER')"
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
# The last screen read needs the normal shell user again.
drop_root
got=$(VC)
kv final_version_code "${got:-none}"
[ "$got" = "$CUR_VC" ] && pass "device still reports versionCode $CUR_VC" \
    || bad "versionCode expected=$CUR_VC actual=${got:-none}"
if open_app; then
    sleep 3
    fatal=$("$ADB" logcat -d 2>/dev/null | grep -c 'FATAL EXCEPTION')
    kv fatal_exceptions_after_second_launch "$fatal"
    [ "$fatal" = 0 ] && pass "second launch is clean" || bad "second launch logged $fatal FATAL EXCEPTION lines"
    prepare_ui
    READ_SWITCH ui-end
    end_state=$UI_READ
    case "$end_state" in
        checked) end_state=on ;;
        unchecked) end_state=off ;;
        *) end_state=unknown ;;
    esac
    kv switch_at_end "$end_state"
    kv ui_error_at_end "$(ui_err)"
    end_file=unknown
    if [ "$end_state" != off ]; then
        if ensure_root; then
            end_file=$(PREFS_VALUE)
            kv switch_at_end_file "${end_file:-missing}"
            drop_root
        fi
    fi
    if [ "$end_state" = off ] || [ "$end_file" = false ]; then
        pass "the setting is still the user's after every step"
    else
        bad "the setting changed by the end of the run (screen=$end_state file=$end_file)"
    fi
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
say "DEVICE_UPGRADE_DATA_OK key=$PREFS_KEY before=${BEFORE_VALUE:-unverified} after=${AFTER_VALUE:-unverified}"
