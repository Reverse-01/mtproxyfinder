#!/usr/bin/env bash
# Regression test for the release channel's queue selector.
#
# The workflows in Reverse-01/mtproxyfinder pick the entry to act on with
# `ls <queue>/*.json | sort -V | tail -1`. With a plain `sort`, v2.10.json sorts
# BEFORE v2.9.json (text order), so a 2.10 queue entry made the workflows act on
# the older 2.9 entry -- that happened in run 47461797675, which failed on the
# expired 2.9 tarball link and shipped nothing. Version ordering fixes the cause
# instead of relying on the queue file name.
#
# Usage: tools/test-queue-selection.sh [--offline]
#   --offline  skip the live check of the workflow files on GitHub
set -uo pipefail

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
failures=0

check() { # check <label> <expected> <actual>
    if [ "$2" = "$3" ]; then
        echo "PASS  $1 (${3})"
    else
        echo "FAIL  $1: expected '${2}', got '${3}'"
        failures=$((failures + 1))
    fi
}

mkdir -p "$TMP/source-queue"
for v in v2.7 v2.8 v2.9 v2.10 v3.0 v3.1 v3.2 v3.3 v3.4 v3.5; do : > "$TMP/source-queue/$v.json"; done

sort_v() { (cd "$TMP" && ls source-queue/*.json | sort -V | tail -1); }
sort_plain() { (cd "$TMP" && ls source-queue/*.json | sort | tail -1); }

check "version sort selects the highest version" "source-queue/v3.5.json" "$(sort_v)"
check "plain sort also selects v3.5 (naming is safe too)" "source-queue/v3.5.json" "$(sort_plain)"

# The exact defect: without -V, v2.10 loses to v2.9.
mkdir -p "$TMP/old"
cp "$TMP/source-queue/v2.9.json" "$TMP/source-queue/v2.10.json" "$TMP/old/"
check "the defect is reproduced without -V" "old/v2.9.json" \
    "$( (cd "$TMP" && ls old/*.json | sort | tail -1) )"
check "and fixed by -V" "old/v2.10.json" \
    "$( (cd "$TMP" && ls old/*.json | sort -V | tail -1) )"

if [ "${1:-}" != "--offline" ]; then
    echo "-- live workflow check"
    for w in sync-source attach-release-apk; do
        body=$(curl -fsSL --max-time 20 \
            "https://raw.githubusercontent.com/Reverse-01/mtproxyfinder/main/.github/workflows/$w.yml" 2>/dev/null)
        case "$body" in
            *"| sort -V | tail -1"*)
                echo "PASS  $w.yml uses version-aware queue selection" ;;
            "")
                echo "SKIP  $w.yml could not be fetched (network unavailable)" ;;
            *)
                echo "FAIL  $w.yml does not use '| sort -V | tail -1'"
                failures=$((failures + 1)) ;;
        esac
    done

    # Publishing must prove what it published, not just upload it.
    body=$(curl -fsSL --max-time 20 \
        "https://raw.githubusercontent.com/Reverse-01/mtproxyfinder/main/.github/workflows/attach-release-apk.yml" 2>/dev/null)
    case "$body" in
        *"tools/verify-release.py"*"--require-latest"*)
            echo "PASS  attach-release-apk.yml verifies the release it publishes" ;;
        "")
            echo "SKIP  attach-release-apk.yml could not be fetched (network unavailable)" ;;
        *)
            echo "FAIL  attach-release-apk.yml publishes without running tools/verify-release.py"
            failures=$((failures + 1)) ;;
    esac
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "QUEUE_SELECTION_OK"
    exit 0
fi
echo "QUEUE_SELECTION_FAILURES=$failures"
exit 1
