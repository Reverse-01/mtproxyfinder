#!/usr/bin/env bash
# Commit proof files produced by a CI job, so the evidence lives in the repo
# instead of only in a run log that needs admin rights to read.
#
# Usage: tools/ci-commit-evidence.sh MESSAGE FILE [FILE...]
#   MESSAGE  commit message
#   FILE     path (inside the repository) to commit; missing files are skipped
# Without GH_TOKEN the files are left uncommitted and the script still succeeds.
set -euo pipefail

MESSAGE="${1:?usage: ci-commit-evidence.sh MESSAGE FILE [FILE...]}"
shift

[ "$#" -gt 0 ] || { echo "EVIDENCE_FAILED=no file given"; exit 1; }

present=()
for f in "$@"; do
    if [ -f "$f" ]; then
        present+=("$f")
    else
        echo "no evidence at $f"
    fi
done
if [ "${#present[@]}" -eq 0 ]; then
    echo "EVIDENCE_FAILED=no evidence file exists"
    exit 1
fi

if [ -z "${GH_TOKEN:-}" ]; then
    echo "no GH_TOKEN: leaving ${present[*]} uncommitted"
    exit 0
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add "${present[@]}"
if git diff --cached --quiet; then
    echo "EVIDENCE_UNCHANGED=${present[*]}"
    exit 0
fi
git commit -m "$MESSAGE"
# Another job may have pushed evidence in the meantime; rebase rather than lose it.
git pull --rebase --autostash origin main
git push
echo "EVIDENCE_COMMITTED=${present[*]}"
