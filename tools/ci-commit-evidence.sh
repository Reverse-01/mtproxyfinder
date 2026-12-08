#!/usr/bin/env bash
# Commit a proof file produced by a CI job, so the evidence lives in the repo
# instead of only in a run log that needs admin rights to read.
#
# Usage: tools/ci-commit-evidence.sh FILE MESSAGE
#   FILE     path (inside the repository) to commit
#   MESSAGE  commit message
# Without GH_TOKEN the file is left uncommitted and the script still succeeds.
set -euo pipefail

FILE="${1:?usage: ci-commit-evidence.sh FILE MESSAGE}"
MESSAGE="${2:?usage: ci-commit-evidence.sh FILE MESSAGE}"

[ -f "$FILE" ] || { echo "EVIDENCE_FAILED=no file at $FILE"; exit 1; }

if [ -z "${GH_TOKEN:-}" ]; then
    echo "no GH_TOKEN: leaving $FILE uncommitted"
    exit 0
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add "$FILE"
if git diff --cached --quiet; then
    echo "EVIDENCE_UNCHANGED=$FILE"
    exit 0
fi
git commit -m "$MESSAGE"
# Another job may have pushed evidence in the meantime; rebase rather than lose it.
git pull --rebase --autostash origin main
git push
echo "EVIDENCE_COMMITTED=$FILE"
