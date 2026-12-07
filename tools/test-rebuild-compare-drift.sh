#!/usr/bin/env bash
# Negative proof for the toolchain pins in tools/rebuild-compare.sh.
#
# A rebuild with another JDK, Gradle, AGP, Kotlin plugin or build-tools is a
# different artefact; the tool must say so with PIN_MISMATCH and exit 3 instead of
# building and reporting a byte mismatch. Each case below changes one pin and
# requires that failure, and the explicit --allow-drift opt-in must still build.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

TOOL=tools/rebuild-compare.sh
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
failures=0

SRC="$TMP/source"
mkdir -p "$SRC/gradle/wrapper" "$SRC/app" "$SRC/tools"
cp tools/verify-release.py "$SRC/tools/"
cat > "$SRC/gradle/wrapper/gradle-wrapper.properties" <<'EOF'
distributionUrl=https\://services.gradle.org/distributions/gradle-8.7-bin.zip
EOF
cat > "$SRC/build.gradle.kts" <<'EOF'
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
EOF
cat > "$SRC/app/build.gradle.kts" <<'EOF'
android { compileSdk = 34 }
EOF
printf 'PK\003\004deterministic-fixture' > "$SRC/fixture.apk"
cat > "$SRC/build-ok.sh" <<'EOF'
mkdir -p app/build/outputs/apk/release
cp fixture.apk app/build/outputs/apk/release/app-release.apk
EOF

PINS="$TMP/pins.txt"
bash "$TOOL" --source-dir "$SRC" --print-pins > "$PINS"
echo "environment pins:"; sed 's/^/    /' "$PINS"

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

base=(--tag v9.9 --source-dir "$SRC" --asset-file "$SRC/fixture.apk"
      --build-script "$SRC/build-ok.sh")

run "pins that match this environment build and compare" 0 "${base[@]}" --pins "$PINS"

mutate() { # mutate <key> <value> <output>
    sed "s/^$1=.*/$1=$2/" "$PINS" > "$3"
}
mutate gradle 9.9 "$TMP/pin-gradle.txt"
mutate agp 0.0.1 "$TMP/pin-agp.txt"
mutate kotlin 0.0.1 "$TMP/pin-kotlin.txt"
mutate build_tools 0.0.0 "$TMP/pin-tools.txt"
mutate jdk 99.0 "$TMP/pin-jdk.txt"

run "a drifted Gradle pin is refused" 3 "${base[@]}" --pins "$TMP/pin-gradle.txt"
grep -q '^PIN_MISMATCH gradle pinned=9.9' "$TMP/out.txt" \
    && echo "PASS  the Gradle drift names the pin and the actual value" \
    || { echo "FAIL  the Gradle drift message is missing"; sed 's/^/      | /' "$TMP/out.txt"; failures=$((failures + 1)); }

run "a drifted AGP pin is refused" 3 "${base[@]}" --pins "$TMP/pin-agp.txt"
run "a drifted Kotlin pin is refused" 3 "${base[@]}" --pins "$TMP/pin-kotlin.txt"
run "a drifted build-tools pin is refused" 3 "${base[@]}" --pins "$TMP/pin-tools.txt"
run "a drifted JDK pin is refused" 3 "${base[@]}" --pins "$TMP/pin-jdk.txt"
run "a missing pin file is a drift failure" 3 "${base[@]}" --pins "$TMP/absent.txt"

run "--allow-drift builds despite a drifted pin" 0 "${base[@]}" \
    --pins "$TMP/pin-gradle.txt" --allow-drift
if grep -q '^PIN_DRIFT_ALLOWED=1' "$TMP/out.txt"; then
    echo "PASS  --allow-drift says explicitly that it ignored the drift"
else
    echo "FAIL  --allow-drift did not report the drift it allowed"
    sed 's/^/      | /' "$TMP/out.txt"
    failures=$((failures + 1))
fi

# A signing-key pin cannot be satisfied by an unsigned APK, and the tool must not
# mistake "no signature" for "matches".
{ cat "$PINS"; echo "signer=0000000000000000000000000000000000000000000000000000000000000000"; } \
    > "$TMP/pin-signer.txt"
run "an unsigned rebuild cannot satisfy the signer pin" 1 "${base[@]}" \
    --pins "$TMP/pin-signer.txt"

echo
if [ "$failures" -eq 0 ]; then
    echo "REBUILD_PIN_DRIFT_TEST_OK"
    exit 0
fi
echo "REBUILD_PIN_DRIFT_TEST_FAILURES=$failures"
exit 1
