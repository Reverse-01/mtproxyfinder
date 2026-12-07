#!/usr/bin/env bash
# Mutation proof for the toolchain pins in tools/rebuild-compare.sh.
#
# With `drifted` turned into a no-op the tool stops counting a mismatched pin, so
# a build with another Gradle runs and compares instead of exiting 3. The drift
# self-test must fail on exactly that case; restore it and the suite is green.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

TOOL=tools/rebuild-compare.sh
BACKUP=$(mktemp)
OUT=$(mktemp)
cleanup() { cp "$BACKUP" "$TOOL"; rm -f "$BACKUP" "$OUT"; }
trap cleanup EXIT

cp "$TOOL" "$BACKUP"
python3 - "$TOOL" <<'PY'
import sys

path = sys.argv[1]
text = open(path).read()
needle = '''drifted() {
    say "PIN_MISMATCH $1 pinned=$2 actual=$3"
    drift=$((drift + 1))
}'''
if text.count(needle) != 1:
    raise SystemExit("could not find the drift counter")
replacement = '''drifted() {
    say "PIN_MISMATCH $1 pinned=$2 actual=$3"
}'''
open(path, "w").write(text.replace(needle, replacement))
PY
if [ $? -ne 0 ]; then
    echo "PIN_MUTATION_PROOF_FAILED=could not weaken the drift counter"
    exit 1
fi

./tools/test-rebuild-compare-drift.sh > "$OUT" 2>&1
mutated=$?
echo "--- with the drift counter removed (exit $mutated) ---"
grep -E '^FAIL|REBUILD_PIN_DRIFT_TEST' "$OUT" | sed 's/^/    /'

failures=0
if [ "$mutated" -eq 0 ]; then
    echo "PIN_MUTATION_PROOF_FAILED=the drift test still passed without the counter"
    failures=$((failures + 1))
fi
if grep -q '^FAIL  a drifted Gradle pin is refused: expected exit 3, got 0' "$OUT"; then
    echo "PASS  without the counter, a drifted Gradle pin is silently accepted"
else
    echo "FAIL  the drifted-Gradle case did not false-pass; it is not proving the pin check"
    failures=$((failures + 1))
fi

cp "$BACKUP" "$TOOL"
if ! diff -q "$BACKUP" "$TOOL" > /dev/null; then
    echo "FAIL  restore left the tool changed"
    failures=$((failures + 1))
else
    echo "PASS  tool restored byte-for-byte (diff empty)"
fi

./tools/test-rebuild-compare-drift.sh > "$OUT" 2>&1
restored=$?
if [ "$restored" -eq 0 ] && grep -q '^REBUILD_PIN_DRIFT_TEST_OK$' "$OUT"; then
    echo "PASS  the drift test is green again after restore"
else
    echo "FAIL  the drift test is not green after restore (exit $restored)"
    sed 's/^/    | /' "$OUT"
    failures=$((failures + 1))
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "REBUILD_PIN_MUTATION_PROOF_OK"
    exit 0
fi
echo "REBUILD_PIN_MUTATION_PROOF_FAILURES=$failures"
exit 1
