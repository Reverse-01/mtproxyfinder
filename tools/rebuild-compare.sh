#!/usr/bin/env bash
# Rebuild the release APK from a pinned source revision, check the toolchain
# against the pins committed in tools/reproducible-pins.txt, and compare the
# result byte for byte with the asset published on the release.
#
# The build runs in a copy of the source with its own Gradle home and
# --no-build-cache, so nothing from the developer's build directory or cache can
# leak in. A toolchain that differs from the pins is a hard failure: an APK built
# with another JDK, Gradle, AGP, Kotlin plugin or build-tools is a different
# artefact, and the tool says so instead of reporting a mismatch as "not
# reproducible".
#
# Usage:
#   tools/rebuild-compare.sh --tag v3.7 [--repo OWNER/REPO] [--asset NAME]
#                            [--ref REV] [--source-dir DIR] [--asset-file PATH]
#                            [--build-script PATH] [--expect-sha SHA256]
#                            [--pins FILE] [--allow-drift]
#                            [--workdir DIR] [--keep] [--print-pins]
#
#   --ref          git revision inside the current repository (default HEAD).
#   --source-dir   use this tree instead of `git archive --ref`.
#   --asset-file   compare against a local file instead of downloading the asset.
#   --build-script run this script inside the source instead of the Gradle build
#                  (the self-test uses it to avoid a multi-minute Android build).
#   --pins         pin file (default: the source's tools/reproducible-pins.txt).
#   --allow-drift  build anyway when the toolchain drifts, printing
#                  PIN_DRIFT_ALLOWED for every drifted pin (explicit opt-in).
#   --print-pins   print the pins this environment resolves to and exit.
#   --keep         keep the work directory and print its path.
#
# Environment: GRADLE_CMD=/path/to/gradle runs that Gradle instead of the
# source's ./gradlew (the CI job passes a checksum-verified 8.7 distribution).
#
# Exit status: 0 only when the pins match and the rebuilt bytes equal the
# published asset; 1 for a build or comparison failure; 2 for a usage error;
# 3 when the toolchain drifts from the pins.
set -uo pipefail

REPO="${REPO:-Reverse-01/mtproxyfinder}"
TAG=""
ASSET=""
REF="HEAD"
REF_GIVEN=0
SOURCE_DIR=""
ASSET_FILE=""
EXPECT_SHA=""
WORKDIR=""
BUILD_SCRIPT=""
PINS=""
ALLOW_DRIFT=0
PRINT_PINS=0
KEEP=0
APK_REL="app/build/outputs/apk/release/app-release.apk"
failures=0
drift=0

say() { printf '%s\n' "$*"; }
pass() { say "PASS  $1"; }
fail() {
    say "FAIL  $1"
    failures=$((failures + 1))
}
drifted() {
    say "PIN_MISMATCH $1 pinned=$2 actual=$3"
    drift=$((drift + 1))
}

usage() {
    sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
}

while [ $# -gt 0 ]; do
    case "$1" in
        --repo) REPO="${2:-}"; shift 2 ;;
        --tag) TAG="${2:-}"; shift 2 ;;
        --asset) ASSET="${2:-}"; shift 2 ;;
        --ref) REF="${2:-}"; REF_GIVEN=1; shift 2 ;;
        --source-dir) SOURCE_DIR="${2:-}"; shift 2 ;;
        --asset-file) ASSET_FILE="${2:-}"; shift 2 ;;
        --expect-sha) EXPECT_SHA="${2:-}"; shift 2 ;;
        --workdir) WORKDIR="${2:-}"; shift 2 ;;
        --build-script) BUILD_SCRIPT="${2:-}"; shift 2 ;;
        --pins) PINS="${2:-}"; shift 2 ;;
        --allow-drift) ALLOW_DRIFT=1; shift ;;
        --print-pins) PRINT_PINS=1; shift ;;
        --keep) KEEP=1; shift ;;
        -h|--help) usage ;;
        *) say "unknown argument: $1"; usage ;;
    esac
done

# --tag names the release to compare against and, unless --ref says otherwise,
# the revision to export: building HEAD while the asset comes from a tag would
# compare two different things and still call it a rebuild of the tag.
if [ -n "$TAG" ] && [ "$REF_GIVEN" -eq 0 ]; then
    REF="$TAG"
fi

if [ -z "$TAG" ] && [ "$PRINT_PINS" -eq 0 ]; then
    say "REBUILD_COMPARE_FAILED=--tag is required"
    exit 2
fi
[ -n "$ASSET" ] || ASSET="mtproxyfinder-${TAG#v}.apk"

if [ -z "$WORKDIR" ]; then
    WORKDIR=$(mktemp -d)
    CLEAN_WORKDIR=1
else
    mkdir -p "$WORKDIR" || exit 1
    CLEAN_WORKDIR=0
fi
SRC="$WORKDIR/source"
GRADLE_HOME="$WORKDIR/gradle-home"
cleanup() {
    if [ "$KEEP" -eq 0 ] && [ "$CLEAN_WORKDIR" -eq 1 ]; then
        rm -rf "$WORKDIR"
    fi
}
trap cleanup EXIT

# --- prepare the source --------------------------------------------------------
rm -rf "$SRC"
mkdir -p "$SRC"
if [ -n "$SOURCE_DIR" ]; then
    if ! tar -C "$SOURCE_DIR" -cf - . 2>/dev/null | tar -C "$SRC" -xf -; then
        say "REBUILD_COMPARE_FAILED=could not copy $SOURCE_DIR"
        exit 1
    fi
    say "source=copy of $SOURCE_DIR"
else
    if ! git archive --format=tar "$REF" 2>/dev/null | tar -C "$SRC" -xf -; then
        say "REBUILD_COMPARE_FAILED=could not export git revision $REF"
        exit 1
    fi
    say "source=git archive $REF ($(git rev-parse --short "$REF" 2>/dev/null || echo unknown))"
fi

# --- what this environment actually provides ----------------------------------
discover() {
    D_JDK=""
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        D_JDK=$("$JAVA_HOME/bin/java" -version 2>&1 \
            | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -1)
    elif command -v java >/dev/null 2>&1; then
        D_JDK=$(java -version 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -1)
    fi
    D_GRADLE=$(grep -h '^distributionUrl' "$SRC"/gradle/wrapper/gradle-wrapper.properties 2>/dev/null \
        | sed 's/.*gradle-\(.*\)-\(bin\|all\).zip/\1/' | head -1)
    D_AGP=$(grep -hoE 'com\.android\.application"\) +version +"[0-9.]+"' "$SRC"/build.gradle.kts 2>/dev/null \
        | sed -E 's/.*"([0-9.]+)"/\1/' | head -1)
    [ -n "$D_AGP" ] || D_AGP=$(grep -hoE "com\.android\.application['\"]?\)? *version *['\"][0-9.]+" \
        "$SRC"/build.gradle "$SRC"/build.gradle.kts 2>/dev/null | sed -E "s/.*['\"]([0-9.]+)/\1/" | head -1)
    D_KOTLIN=$(grep -hoE 'org\.jetbrains\.kotlin\.android"\) +version +"[0-9.]+"' "$SRC"/build.gradle.kts 2>/dev/null \
        | sed -E 's/.*"([0-9.]+)"/\1/' | head -1)
    D_COMPILE_SDK=$(grep -hoE 'compileSdk *= *[0-9]+' "$SRC"/app/build.gradle.kts 2>/dev/null \
        | grep -oE '[0-9]+' | head -1)
    D_BUILD_TOOLS=$(ls "${ANDROID_HOME:-/nonexistent}"/build-tools 2>/dev/null | sort -V | tail -1)
}

discover
if [ "$PRINT_PINS" -eq 1 ]; then
    say "jdk=${D_JDK}"
    say "gradle=${D_GRADLE}"
    say "agp=${D_AGP}"
    say "kotlin=${D_KOTLIN}"
    say "compile_sdk=${D_COMPILE_SDK}"
    say "build_tools=${D_BUILD_TOOLS}"
    say "android_home=${ANDROID_HOME:-unset}"
    say "build_tools_installed=$(ls "${ANDROID_HOME:-/nonexistent}"/build-tools 2>/dev/null | tr '\n' ' ')"
    exit 0
fi

say "toolchain_java=${D_JDK:-unset}"
say "toolchain_gradle=${D_GRADLE:-unknown}"
say "toolchain_agp=${D_AGP:-unknown}"
say "toolchain_kotlin=${D_KOTLIN:-unknown}"
say "toolchain_compile_sdk=${D_COMPILE_SDK:-unknown}"
say "toolchain_build_tools=${D_BUILD_TOOLS:-unknown}"
say "toolchain_android_home=${ANDROID_HOME:-unset}"

# --- pins ----------------------------------------------------------------------
[ -n "$PINS" ] || PINS="$SRC/tools/reproducible-pins.txt"
say "pins=$PINS"
if [ ! -f "$PINS" ]; then
    say "REBUILD_COMPARE_FAILED=no pin file at $PINS (the toolchain cannot be checked)"
    exit 3
fi

check_pin() { # check_pin <name> <pinned> <actual>
    local name="$1" pinned="$2" actual="$3"
    [ -n "$pinned" ] || return 0
    if [ "$pinned" = "$actual" ]; then
        pass "pin $name is $pinned"
    else
        drifted "$name" "$pinned" "${actual:-missing}"
    fi
}

PIN_JDK=""; PIN_GRADLE=""; PIN_AGP=""; PIN_KOTLIN=""
PIN_COMPILE_SDK=""; PIN_BUILD_TOOLS=""; PIN_SIGNER=""
while IFS='=' read -r key value; do
    case "$key" in
        ''|\#*) continue ;;
    esac
    value=${value%$'\r'}
    case "$key" in
        jdk) PIN_JDK=$value ;;
        gradle) PIN_GRADLE=$value ;;
        agp) PIN_AGP=$value ;;
        kotlin) PIN_KOTLIN=$value ;;
        compile_sdk) PIN_COMPILE_SDK=$value ;;
        build_tools) PIN_BUILD_TOOLS=$value ;;
        signer) PIN_SIGNER=$value ;;
        *) say "PIN_UNKNOWN_KEY=$key" ;;
    esac
done < "$PINS"
say "pinned_java=$PIN_JDK gradle=$PIN_GRADLE agp=$PIN_AGP kotlin=$PIN_KOTLIN compile_sdk=$PIN_COMPILE_SDK build_tools=$PIN_BUILD_TOOLS"

check_pin jdk "$PIN_JDK" "${D_JDK:-}"
check_pin gradle "$PIN_GRADLE" "${D_GRADLE:-}"
check_pin agp "$PIN_AGP" "${D_AGP:-}"
check_pin kotlin "$PIN_KOTLIN" "${D_KOTLIN:-}"
check_pin compile_sdk "$PIN_COMPILE_SDK" "${D_COMPILE_SDK:-}"
check_pin build_tools "$PIN_BUILD_TOOLS" "${D_BUILD_TOOLS:-}"

if [ "$drift" -gt 0 ]; then
    if [ "$ALLOW_DRIFT" -eq 1 ]; then
        say "PIN_DRIFT_ALLOWED=$drift pin(s) differ; building anyway because --allow-drift was given"
    else
        say "REBUILD_COMPARE_FAILED=toolchain drift ($drift pin(s)); rebuild would not be comparable"
        say "REBUILD_PIN_DRIFT=$drift"
        exit 3
    fi
fi

# --- build ---------------------------------------------------------------------
if [ -n "$BUILD_SCRIPT" ]; then
    say "build=$BUILD_SCRIPT"
    ( cd "$SRC" && bash "$BUILD_SCRIPT" ) > "$WORKDIR/build.log" 2>&1
    built=$?
else
    # GRADLE_CMD runs instead of the wrapper when set, which is how the CI job
    # builds with a Gradle distribution it downloaded and checked itself
    # (same 8.7 release, so the bytes are the same).
    GRADLE=${GRADLE_CMD:-./gradlew}
    say "build=$GRADLE :app:assembleRelease (isolated GRADLE_USER_HOME, --no-build-cache)"
    if [ -z "$GRADLE_CMD" ] && [ ! -x "$SRC/gradlew" ]; then
        say "REBUILD_COMPARE_FAILED=no gradlew in the source"
        exit 1
    fi
    if [ -n "$GRADLE_CMD" ] && [ ! -x "$GRADLE_CMD" ]; then
        say "REBUILD_COMPARE_FAILED=GRADLE_CMD is not executable: $GRADLE_CMD"
        exit 1
    fi
    ( cd "$SRC" && GRADLE_USER_HOME="$GRADLE_HOME" "$GRADLE" --no-daemon -q \
        --no-build-cache :app:assembleRelease ) > "$WORKDIR/build.log" 2>&1
    built=$?
fi
if [ "$built" -ne 0 ]; then
    say "REBUILD_COMPARE_FAILED=build exited $built (log: $WORKDIR/build.log)"
    tail -20 "$WORKDIR/build.log" | sed 's/^/    | /'
    KEEP=1
    exit 1
fi
pass "the build finished (exit 0)"

APK="$SRC/$APK_REL"
if [ ! -f "$APK" ]; then
    say "REBUILD_COMPARE_FAILED=no APK at $APK_REL"
    KEEP=1
    exit 1
fi
BUILT_SHA=$(sha256sum "$APK" | cut -d' ' -f1)
BUILT_SIZE=$(stat -c%s "$APK")
say "rebuilt_sha256=$BUILT_SHA"
say "rebuilt_size=$BUILT_SIZE"

# The signing key is an input too: a different key gives a different APK that
# can never update an installed one, and it would silently change the asset.
if [ -n "$PIN_SIGNER" ]; then
    ACTUAL_SIGNER=$(python3 - "$APK" "$SRC" <<'PY'
import hashlib, importlib.util, sys

apk, src = sys.argv[1], sys.argv[2]
spec = importlib.util.spec_from_file_location("vr", src + "/tools/verify-release.py")
vr = importlib.util.module_from_spec(spec)
spec.loader.exec_module(vr)
data = open(apk, "rb").read()
pairs = vr._signing_block_pairs(data) or []
for pair_id, value in pairs:
    if pair_id != vr.V2_BLOCK_ID:
        continue
    signers, _ = vr._take(value, 0)
    signer, _ = vr._take(signers, 0)
    signed, _ = vr._take(signer, 0)
    _, at = vr._take(signed, 0)
    certificates, _ = vr._take(signed, at)
    certificate, _ = vr._take(certificates, 0)
    print(hashlib.sha256(certificate).hexdigest())
    break
PY
)
    if [ -z "$ACTUAL_SIGNER" ]; then
        fail "the rebuilt APK has no v2 signature to compare with the pinned signer"
    elif [ "$ACTUAL_SIGNER" = "$PIN_SIGNER" ]; then
        pass "pin signer is $PIN_SIGNER"
    else
        drifted signer "$PIN_SIGNER" "$ACTUAL_SIGNER"
        say "REBUILD_COMPARE_FAILED=the rebuilt APK is signed by another key"
        say "REBUILD_PIN_DRIFT=$drift"
        exit 3
    fi
fi

# --- the published asset -------------------------------------------------------
PUBLISHED="$WORKDIR/published.apk"
if [ -n "$ASSET_FILE" ]; then
    cp "$ASSET_FILE" "$PUBLISHED" || exit 1
    say "asset=local file $ASSET_FILE"
else
    URL="https://github.com/$REPO/releases/download/$TAG/$ASSET"
    say "asset=$URL"
    if ! curl -fsSL --retry 3 -o "$PUBLISHED" "$URL"; then
        say "REBUILD_COMPARE_FAILED=could not download the release asset"
        exit 1
    fi
fi
ASSET_SHA=$(sha256sum "$PUBLISHED" | cut -d' ' -f1)
ASSET_SIZE=$(stat -c%s "$PUBLISHED")
say "asset_sha256=$ASSET_SHA"
say "asset_size=$ASSET_SIZE"

# --- compare -------------------------------------------------------------------
if [ -n "$EXPECT_SHA" ]; then
    if [ "$BUILT_SHA" = "$EXPECT_SHA" ]; then
        pass "rebuilt sha256 matches the expected sha256 ($EXPECT_SHA)"
    else
        fail "rebuilt sha256 $BUILT_SHA is not the expected $EXPECT_SHA"
    fi
fi
if cmp -s "$APK" "$PUBLISHED"; then
    pass "rebuilt bytes are the published bytes (sha256 $ASSET_SHA)"
else
    fail "rebuilt bytes differ from the published asset"
    say "      first differing byte: $(cmp "$APK" "$PUBLISHED" 2>&1 | head -1)"
fi

say
if [ "$failures" -eq 0 ]; then
    say "REBUILD_COMPARE_OK tag=$TAG sha256=$BUILT_SHA"
    exit 0
fi
say "REBUILD_COMPARE_FAILURES=$failures"
[ "$KEEP" -eq 1 ] && say "workdir=$WORKDIR"
exit 1
