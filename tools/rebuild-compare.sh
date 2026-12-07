#!/usr/bin/env bash
# Rebuild the release APK from a pinned source revision and compare it, byte for
# byte, with the asset published on the release.
#
# The build runs in a copy of the source with its own Gradle home and
# --no-build-cache, so nothing from the developer's build directory or cache can
# leak in. The APK that comes out must have the same sha256 as the downloaded
# asset; with --expect-sha the asset download can be skipped for an offline check.
#
# Usage:
#   tools/rebuild-compare.sh --tag v3.7 [--repo OWNER/REPO] [--asset NAME]
#                            [--ref REV] [--source-dir DIR] [--asset-file PATH]
#                            [--build-script PATH] [--expect-sha SHA256]
#                            [--workdir DIR] [--keep]
#
#   --ref          git revision inside the current repository (default HEAD).
#   --source-dir   use this tree instead of `git archive --ref`.
#   --asset-file   compare against a local file instead of downloading the asset.
#   --build-script run this script inside the source instead of the Gradle build
#                  (the self-test uses it to avoid a multi-minute Android build).
#   --keep         keep the work directory and print its path.
#
# Exit status is 0 only when the rebuilt APK and the published asset are the same
# bytes; every check prints PASS or FAIL with the values it compared.
set -uo pipefail

REPO="${REPO:-Reverse-01/mtproxyfinder}"
TAG=""
ASSET=""
REF="HEAD"
SOURCE_DIR=""
ASSET_FILE=""
EXPECT_SHA=""
WORKDIR=""
BUILD_SCRIPT=""
KEEP=0
APK_REL="app/build/outputs/apk/release/app-release.apk"
failures=0

say() { printf '%s\n' "$*"; }
pass() { say "PASS  $1"; }
fail() {
    say "FAIL  $1"
    failures=$((failures + 1))
}

usage() {
    sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
}

while [ $# -gt 0 ]; do
    case "$1" in
        --repo) REPO="${2:-}"; shift 2 ;;
        --tag) TAG="${2:-}"; shift 2 ;;
        --asset) ASSET="${2:-}"; shift 2 ;;
        --ref) REF="${2:-}"; shift 2 ;;
        --source-dir) SOURCE_DIR="${2:-}"; shift 2 ;;
        --asset-file) ASSET_FILE="${2:-}"; shift 2 ;;
        --expect-sha) EXPECT_SHA="${2:-}"; shift 2 ;;
        --workdir) WORKDIR="${2:-}"; shift 2 ;;
        --build-script) BUILD_SCRIPT="${2:-}"; shift 2 ;;
        --keep) KEEP=1; shift ;;
        -h|--help) usage ;;
        *) say "unknown argument: $1"; usage ;;
    esac
done

if [ -z "$TAG" ]; then
    say "REBUILD_COMPARE_FAILED=--tag is required"
    exit 2
fi
[ -n "$ASSET" ] || ASSET="mtproxyfinder-${TAG#v}.apk"
[ -n "$EXPECT_SHA" ] || [ -n "$ASSET_FILE" ] || [ -n "$TAG" ] || {
    say "REBUILD_COMPARE_FAILED=need --tag, --asset-file or --expect-sha"
    exit 2
}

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

# --- the toolchain that produced the build ------------------------------------
fingerprint() {
    local java gradle agp
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        java=$("$JAVA_HOME/bin/java" -version 2>&1 | head -1)
    else
        java="JAVA_HOME not set"
    fi
    gradle=$(grep -h 'distributionUrl' "$SRC"/gradle/wrapper/gradle-wrapper.properties 2>/dev/null \
        | sed 's/.*gradle-\(.*\)-bin.zip/\1/;s/.*gradle-\(.*\)-all.zip/\1/')
    agp=$(grep -hoE 'com\.android\.(application|tools\.build)[^"]*"\)? *version *"?[0-9.]+' \
        "$SRC"/build.gradle.kts "$SRC"/build.gradle "$SRC"/settings.gradle.kts 2>/dev/null | head -1)
    [ -n "$agp" ] || agp=$(grep -hoE 'version *"?[0-9]+\.[0-9]+\.[0-9]+"?' "$SRC"/build.gradle.kts 2>/dev/null | head -1)
    say "toolchain_java=${java}"
    say "toolchain_gradle=${gradle:-unknown}"
    say "toolchain_agp=${agp:-unknown}"
    say "toolchain_android_home=${ANDROID_HOME:-unset}"
    say "toolchain_build_tools=$(ls "${ANDROID_HOME:-/nonexistent}"/build-tools 2>/dev/null | tail -1)"
    say "toolchain_compile_sdk=$(grep -hoE 'compileSdk *= *[0-9]+' "$SRC"/app/build.gradle.kts 2>/dev/null | head -1)"
}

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
fingerprint

# --- build ---------------------------------------------------------------------
if [ -n "$BUILD_SCRIPT" ]; then
    say "build=$BUILD_SCRIPT"
    ( cd "$SRC" && bash "$BUILD_SCRIPT" ) > "$WORKDIR/build.log" 2>&1
    built=$?
else
    say "build=./gradlew :app:assembleRelease (isolated GRADLE_USER_HOME, --no-build-cache)"
    if [ ! -x "$SRC/gradlew" ]; then
        say "REBUILD_COMPARE_FAILED=no gradlew in the source"
        exit 1
    fi
    ( cd "$SRC" && GRADLE_USER_HOME="$GRADLE_HOME" ./gradlew --no-daemon -q \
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
