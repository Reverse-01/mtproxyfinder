#!/usr/bin/env bash
# Record the proof of a CI rebuild under artifacts/scan-evidence/ and commit it.
#
# The workflow runs this after tools/rebuild-compare.sh has compared the
# rebuilt v3.11 APK with the published asset. The job's stdout is convenient for
# a human reading the run page, but the run log is only reachable with admin
# rights, so the lines that carry the digest are also committed here.
#
# Usage: tools/ci-record-proof.sh REBUILD_LOG
#   REBUILD_LOG is the file tools/rebuild-compare.sh wrote its output to.
#   Without GH_TOKEN (e.g. a local run) the file is written but not committed.
set -euo pipefail

LOG="${1:?usage: ci-record-proof.sh REBUILD_LOG}"
RUN_ID="${GITHUB_RUN_ID:-local}"
REPO="${GITHUB_REPOSITORY:-Reverse-01/mtproxyfinder}"
OUT="artifacts/scan-evidence/ci-v3.11-rebuild-run-${RUN_ID}.log"

[ -f "$LOG" ] || { echo "PROOF_FAILED=no rebuild log at $LOG"; exit 1; }

mkdir -p artifacts/scan-evidence
{
    echo "workflow=reproducible-tools job=rebuild-published-apk run=${RUN_ID}"
    echo "run_url=${GITHUB_SERVER_URL:-https://github.com}/${REPO}/actions/runs/${RUN_ID}"
    echo "head_sha=${GITHUB_SHA:-unknown}"
    echo "recorded_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    grep -E '^(PASS|FAIL|PIN_MISMATCH|toolchain_|pinned_|pins=|source=|build=|rebuilt_|asset_|REBUILD)' "$LOG"
} > "$OUT"

cat "$OUT"

# The proof is only evidence if it carries the digest it claims to have checked.
grep -q '^REBUILD_COMPARE_OK tag=v3.11 sha256=cfbc11a08100925a043b1207584aa48a036e86dbbc92cd411333caab72244479$' "$OUT" \
    || { echo "PROOF_FAILED=no matching REBUILD_COMPARE_OK line in $LOG"; exit 1; }
grep -q '^rebuilt_size=4923942$' "$OUT" \
    || { echo "PROOF_FAILED=no rebuilt_size=4923942 line in $LOG"; exit 1; }

if [ -z "${GH_TOKEN:-}" ]; then
    echo "no GH_TOKEN: wrote $OUT without committing"
    exit 0
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add "$OUT"
if git diff --cached --quiet; then
    echo "proof already committed for run $RUN_ID"
    exit 0
fi
git commit -m "ci: record the v3.11 rebuild proof for run $RUN_ID"
# Two jobs may record evidence at nearly the same time; rebase instead of losing
# the other commit.
git pull --rebase --autostash origin main
git push
echo "PROOF_RECORDED=$OUT"
