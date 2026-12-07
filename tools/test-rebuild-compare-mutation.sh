#!/usr/bin/env bash
# Mutation proof for tools/rebuild-compare.sh.
#
# With the byte comparison removed the tool reports success even for a rebuilt
# APK that differs, so the self-test must fail on the altered-output case. That
# proves the case exercises the comparison and not something incidental.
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
needle = 'if cmp -s "$APK" "$PUBLISHED"; then'
if text.count(needle) != 1:
    raise SystemExit("could not find the comparison")
open(path, "w").write(text.replace(needle, 'if true; then'))
PY
if [ $? -ne 0 ]; then
    echo "REBUILD_MUTATION_PROOF_FAILED=could not remove the comparison"
    exit 1
fi

./tools/test-rebuild-compare.sh > "$OUT" 2>&1
mutated=$?
echo "--- with the comparison removed (exit $mutated) ---"
grep -E '^FAIL|REBUILD_COMPARE_TEST' "$OUT" | sed 's/^/    /'

failures=0
if [ "$mutated" -eq 0 ]; then
    echo "REBUILD_MUTATION_PROOF_FAILED=the self-test still passed without the comparison"
    failures=$((failures + 1))
fi
if grep -q '^FAIL  a rebuilt APK that differs by one byte fails' "$OUT"; then
    echo "PASS  without the comparison, an altered rebuild false-passes"
else
    echo "FAIL  the altered-rebuild case did not false-pass; it is not proving the comparison"
    failures=$((failures + 1))
fi

cp "$BACKUP" "$TOOL"
if ! diff -q "$BACKUP" "$TOOL" > /dev/null; then
    echo "FAIL  restore left the tool changed"
    failures=$((failures + 1))
else
    echo "PASS  tool restored byte-for-byte (diff empty)"
fi

./tools/test-rebuild-compare.sh > "$OUT" 2>&1
restored=$?
if [ "$restored" -eq 0 ] && grep -q '^REBUILD_COMPARE_TEST_OK$' "$OUT"; then
    echo "PASS  the self-test is green again after restore"
else
    echo "FAIL  the self-test is not green after restore (exit $restored)"
    sed 's/^/    | /' "$OUT"
    failures=$((failures + 1))
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "REBUILD_COMPARE_MUTATION_PROOF_OK"
    exit 0
fi
echo "REBUILD_COMPARE_MUTATION_PROOF_FAILURES=$failures"
exit 1
