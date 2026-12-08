#!/usr/bin/env bash
# Recreate the channel signing keystore from the committed material.
#
# The published APK is signed with one certificate, and a rebuild only matches
# the published bytes when it is signed with the same private key. That key
# cannot be derived, so the keystore itself is committed as base64 in
# tools/channel-debug.keystore.b64 (a JKS whose password, alias and certificate
# are already public: the certificate is pinned in tools/reproducible-pins.txt
# and in the updater). This script writes it to the path the build reads,
# checks the file digest and the certificate digest against the pins, and fails
# loudly instead of letting a different key sign a "reproduced" APK.
#
# Usage: tools/restore-channel-keystore.sh [DEST]
#   DEST defaults to "$HOME/.android/debug.keystore", which is what
#   app/build.gradle.kts uses when no channelStoreFile property is set.
#
# Exit status: 0 only when the written keystore matches the pinned digests.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd) || exit 1
ROOT=$(cd "$HERE/.." && pwd) || exit 1
B64="${KEYSTORE_B64:-$HERE/channel-debug.keystore.b64}"
PINS="${PINS:-$ROOT/tools/reproducible-pins.txt}"
DEST="${1:-$HOME/.android/debug.keystore}"

say() { printf '%s\n' "$*"; }
fail() {
    say "KEYSTORE_FAILED=$1"
    exit 1
}

# Digest of the keystore file itself. It is part of the committed material, so
# it is recorded here rather than in the toolchain pins.
WANT_FILE_SHA=bbabc62d4bd20ad45fcad30e8c51c3025faa6b20107f1ec01acf60a4d37fb715
WANT_CERT=$(sed -n 's/^signer=//p' "$PINS" 2>/dev/null | head -1)

[ -f "$B64" ] || fail "no committed keystore material at $B64"
[ -n "$WANT_CERT" ] || fail "no signer pin in $PINS"

mkdir -p "$(dirname "$DEST")" || fail "cannot create $(dirname "$DEST")"
base64 -d "$B64" > "$DEST" || fail "cannot decode $B64"
chmod 600 "$DEST"

GOT_FILE_SHA=$(sha256sum "$DEST" | cut -d' ' -f1)
if [ "$GOT_FILE_SHA" != "$WANT_FILE_SHA" ]; then
    fail "keystore digest expected=$WANT_FILE_SHA actual=$GOT_FILE_SHA"
fi

KEYTOOL=keytool
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
fi
[ -x "$KEYTOOL" ] || command -v keytool >/dev/null 2>&1 || fail "no keytool (set JAVA_HOME)"

GOT_CERT=$("$KEYTOOL" -list -v -keystore "$DEST" -storepass android -alias androiddebugkey 2>/dev/null \
    | sed -n 's/.*SHA256: //p' | head -1 | tr -d ': ' | tr 'A-Z' 'a-z')
if [ "$GOT_CERT" != "$WANT_CERT" ]; then
    fail "keystore certificate expected=$WANT_CERT actual=${GOT_CERT:-none}"
fi

say "KEYSTORE_RESTORED path=$DEST sha256=$GOT_FILE_SHA signer=$GOT_CERT"
