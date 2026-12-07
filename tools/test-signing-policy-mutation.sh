#!/usr/bin/env bash
# Mutation proof for the v3.6 signing-scheme policy.
#
# With the policy check removed, the fixtures whose v2 signature and content
# digest are still valid must sail through the gate: the self-test then fails on
# them. That proves the new cases exercise the new rule instead of passing for
# an unrelated reason. The file is restored and the suite must be green again.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

VERIFY=tools/verify-release.py
BACKUP=$(mktemp)
OUT=$(mktemp)
cleanup() { cp "$BACKUP" "$VERIFY"; rm -f "$BACKUP" "$OUT"; }
trap cleanup EXIT

cp "$VERIFY" "$BACKUP"
python3 - "$VERIFY" <<'PY'
import sys

path = sys.argv[1]
lines = open(path).read().splitlines(keepends=True)
drop = {
    "                ok, detail = verify_signature_policy(path, expected_cert)\n",
    '                report.add(ok, "signature scheme policy is the pinned one", detail)\n',
}
kept = [line for line in lines if line not in drop]
if len(kept) != len(lines) - 2:
    raise SystemExit("could not remove the policy check")
open(path, "w").write("".join(kept))
PY
if [ $? -ne 0 ]; then
    echo "MUTATION_PROOF_FAILED=could not remove the rule"
    exit 1
fi

JAVA_HOME=${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}
PATH=$JAVA_HOME/bin:$PATH ./tools/test-release-verifier.sh > "$OUT" 2>&1
mutated=$?
echo "--- with the rule removed (exit $mutated) ---"
grep -E '^FAIL|RELEASE_VERIFIER' "$OUT" | sed 's/^/    /'

failures=0
if [ "$mutated" -eq 0 ]; then
    echo "MUTATION_PROOF_FAILED=the suite still passed without the new rule"
    failures=$((failures + 1))
fi
for label in "two signers" "lists an ECDSA signature" "unexpected signing-block entry"; do
    if grep -q "^FAIL  an APK .*$label" "$OUT"; then
        echo "PASS  without the rule, \"$label\" false-passes the gate"
    else
        echo "FAIL  without the rule, \"$label\" did not false-pass (the case is not proving the rule)"
        failures=$((failures + 1))
    fi
done

cp "$BACKUP" "$VERIFY"
if ! diff -q "$BACKUP" "$VERIFY" > /dev/null; then
    echo "FAIL  restore left the verifier changed"
    failures=$((failures + 1))
else
    echo "PASS  verifier restored byte-for-byte (diff empty)"
fi

JAVA_HOME=$JAVA_HOME PATH=$JAVA_HOME/bin:$PATH ./tools/test-release-verifier.sh > "$OUT" 2>&1
restored=$?
if [ "$restored" -eq 0 ] && grep -q '^RELEASE_VERIFIER_OK$' "$OUT"; then
    echo "PASS  the full self-test is green again after restore"
else
    echo "FAIL  the self-test is not green after restore (exit $restored)"
    sed 's/^/    | /' "$OUT"
    failures=$((failures + 1))
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "SIGNING_POLICY_MUTATION_PROOF_OK"
    exit 0
fi
echo "SIGNING_POLICY_MUTATION_PROOF_FAILURES=$failures"
exit 1
