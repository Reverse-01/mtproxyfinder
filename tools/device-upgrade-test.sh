#!/usr/bin/env bash
# Prove the published v3.7 APK installs on a running Android and upgrades the
# previously published release, on the device itself.
#
# What is observed, not inferred:
#   - v3.6 (versionCode 27) installs; the installed package reports 27.
#   - v3.7 (versionCode 28) installs over it with `adb install -r` (an upgrade,
#     not a clean install); the installed package reports 28 and the APK pulled
#     back off the device carries the pinned certificate.
#   - the main activity starts, the process stays alive, and logcat shows no
#     FATAL EXCEPTION and no crash-buffer entry.
#   - two negative cases are rejected by the platform: downgrading to v3.6
#     (INSTALL_FAILED_VERSION_DOWNGRADE) and replacing the app with a build
#     signed by another key (INSTALL_FAILED_UPDATE_INCOMPATIBLE).
#   - the app is still v3.7 and still starts after those attempts.
#
# Usage: tools/device-upgrade-test.sh [EVIDENCE_DIR]
#   Needs adb on PATH (or under $ANDROID_HOME/platform-tools), a booted device,
#   build-tools (apksigner, zipalign) and keytool for the signature cases.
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

section "published APKs"
fetch "$PREV_TAG" "$PREV_ASSET" "$PREV_SHA" "$WORK/prev.apk" "$PREV_TAG"
fetch "$CUR_TAG" "$CUR_ASSET" "$CUR_SHA" "$WORK/cur.apk" "$CUR_TAG"
[ "$fail" -eq 0 ] || { say ""; say "DEVICE_UPGRADE_FAILURES=$fail"; exit 1; }

section "install previous release $PREV_TAG"
if install_apk "$WORK/prev.apk" "$PREV_TAG"; then
    got=$(VC)
    kv installed_version_after_previous "${got:-none}"
    [ "$got" = "$PREV_VC" ] && pass "installed versionCode is $PREV_VC" \
        || bad "installed versionCode expected=$PREV_VC actual=${got:-none}"
else
    bad "$PREV_TAG install failed"
fi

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

section "launch after upgrade"
"$ADB" logcat -c >/dev/null 2>&1
start=$("$ADB" shell am start -W -n "$ACT" 2>&1 | tr -d '\r')
printf '%s\n' "$start" | sed 's/^/    | /' | tee -a "$OUT"
if printf '%s\n' "$start" | grep -q 'Status: ok'; then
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
"$ADB" shell am force-stop "$PKG" >/dev/null 2>&1
"$ADB" logcat -c >/dev/null 2>&1
"$ADB" shell am start -W -n "$ACT" >/dev/null 2>&1
sleep 3
fatal=$("$ADB" logcat -d 2>/dev/null | grep -c 'FATAL EXCEPTION')
kv fatal_exceptions_after_second_launch "$fatal"
[ "$fatal" = 0 ] && pass "second launch is clean" || bad "second launch logged $fatal FATAL EXCEPTION lines"

kv finished_at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
say ""
if [ "$fail" -ne 0 ]; then
    say "DEVICE_UPGRADE_FAILURES=$fail"
    exit 1
fi
say "DEVICE_UPGRADE_OK package=$PKG versionCode=$CUR_VC signer=$SIGNER"
