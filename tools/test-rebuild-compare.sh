#!/usr/bin/env bash
# Self-test for tools/rebuild-compare.sh.
#
# The comparison is what makes a "reproducible build" claim mean something, so
# the failure cases matter as much as the success case: a rebuilt APK that
# differs by one byte, a wrong expected digest, a broken build and a missing
# asset must all make the tool exit non-zero.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

TOOL=tools/rebuild-compare.sh
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
failures=0

SRC="$TMP/source"
mkdir -p "$SRC/gradle/wrapper" "$SRC/app"
cat > "$SRC/gradle/wrapper/gradle-wrapper.properties" <<'EOF'
distributionUrl=https\://services.gradle.org/distributions/gradle-8.7-bin.zip
EOF
cat > "$SRC/app/build.gradle.kts" <<'EOF'
android { compileSdk = 34 }
EOF

# The "APK" the fake build produces: any fixed bytes.
printf 'PK\003\004deterministic-fixture' > "$TMP/fixture.apk"
mkdir -p "$SRC/app/build/outputs/apk/release"

cat > "$SRC/build-ok.sh" <<'EOF'
cp fixture.apk app/build/outputs/apk/release/app-release.apk
EOF
cp "$TMP/fixture.apk" "$SRC/fixture.apk"

cat > "$SRC/build-altered.sh" <<'EOF'
cp fixture.apk app/build/outputs/apk/release/app-release.apk
printf 'x' >> app/build/outputs/apk/release/app-release.apk
EOF

cat > "$SRC/build-fails.sh" <<'EOF'
echo "simulated compiler failure" >&2
exit 3
EOF

run() { # run <label> <expected-status> <args...>
    local label="$1" want="$2"
    shift 2
    bash "$TOOL" "$@" > "$TMP/out.txt" 2>&1
    local got=$?
    if [ "$got" = "$want" ]; then
        echo "PASS  $label (exit $got)"
    else
        echo "FAIL  $label: expected exit $want, got $got"
        sed 's/^/      | /' "$TMP/out.txt"
        failures=$((failures + 1))
    fi
}

SHA=$(sha256sum "$TMP/fixture.apk" | cut -d' ' -f1)
PINS="$TMP/pins.txt"
bash "$TOOL" --source-dir "$SRC" --print-pins > "$PINS"

run "a rebuild that matches the published asset passes" 0 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-ok.sh"

run "a rebuild that matches the expected sha256 passes" 0 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-ok.sh" --expect-sha "$SHA"

run "a rebuilt APK that differs by one byte fails" 1 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-altered.sh"

run "a rebuilt APK with another sha256 than expected fails" 1 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-ok.sh" --expect-sha "$(printf '0%.0s' {1..64})"

run "a build that fails stops the comparison" 1 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-fails.sh"

run "a missing asset file fails" 1 \
    --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/missing.apk" --pins "$PINS" \
    --build-script "$SRC/build-ok.sh"

run "a missing --tag is a usage error" 2 \
    --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS"

if grep -q '^REBUILD_COMPARE_OK tag=v9.9' "$TMP/out.txt"; then
    :
fi
# The successful case must actually print the digest it proved.
bash "$TOOL" --tag v9.9 --source-dir "$SRC" --asset-file "$TMP/fixture.apk" --pins "$PINS" \
    --build-script "$SRC/build-ok.sh" > "$TMP/ok.txt" 2>&1
if grep -q "^rebuilt_sha256=$SHA" "$TMP/ok.txt" \
    && grep -q '^PASS  rebuilt bytes are the published bytes' "$TMP/ok.txt" \
    && grep -q '^toolchain_gradle=8.7' "$TMP/ok.txt"; then
    echo "PASS  the passing run prints the digest, the byte PASS and the toolchain"
else
    echo "FAIL  the passing run did not print the digest/PASS/toolchain lines"
    sed 's/^/      | /' "$TMP/ok.txt"
    failures=$((failures + 1))
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "REBUILD_COMPARE_TEST_OK"
    exit 0
fi
echo "REBUILD_COMPARE_TEST_FAILURES=$failures"
exit 1
