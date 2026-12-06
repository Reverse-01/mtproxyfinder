#!/usr/bin/env bash
# Self-test for tools/verify-release.py.
#
# The verifier runs at publish time, so its own failure behaviour matters as much
# as its pass behaviour: a release that arrives with the wrong digest, a wrong
# size, a missing digest or under the wrong tag must make it exit non-zero.
# These cases are fixtures (no network): a metadata JSON plus a local APK file.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

VERIFY=tools/verify-release.py
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
failures=0

# A 4-byte-short fake "APK": the verifier only needs the ZIP magic for this.
printf 'PK\003\004payload' > "$TMP/asset.apk"
SIZE=$(stat -c%s "$TMP/asset.apk")
SHA=$(sha256sum "$TMP/asset.apk" | cut -d' ' -f1)
CERT=262081e42eff13bbc59e1ed365954df46e2827e54f5a568722942ec0b0efd94c

metadata() { # metadata <file> <digest-field>
    python3 - "$1" "$2" "$SIZE" <<'PY'
import json, sys
path, digest, size = sys.argv[1], sys.argv[2], int(sys.argv[3])
release = {
    "tag_name": "v9.9",
    "assets": [{
        "name": "mtproxyfinder-9.9.apk",
        "size": size,
        "state": "uploaded",
        "digest": digest,
        "browser_download_url": "https://example.test/asset.apk",
    }],
}
open(path, "w").write(json.dumps(release))
PY
}

run() { # run <label> <expected-status> <args...>
    local label="$1" want="$2"
    shift 2
    python3 "$VERIFY" "$@" > "$TMP/out.txt" 2>&1
    local got=$?
    if [ "$got" = "$want" ]; then
        echo "PASS  $label (exit $got)"
    else
        echo "FAIL  $label: expected exit $want, got $got"
        sed 's/^/      | /' "$TMP/out.txt"
        failures=$((failures + 1))
    fi
}

base=(--repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk
      --size "$SIZE" --sha256 "$SHA" --signer "$CERT" --version-code 99
      --local-file "$TMP/asset.apk")

metadata "$TMP/good.json" "sha256:$SHA"
run "an honest release passes" 0 "${base[@]}" --metadata "$TMP/good.json"

metadata "$TMP/nodigest.json" ""
run "a release published without a digest fails" 1 "${base[@]}" --metadata "$TMP/nodigest.json"

metadata "$TMP/otherdigest.json" "sha256:$(printf '0%.0s' {1..64})"
run "a release whose API digest is another file fails" 1 \
    "${base[@]}" --metadata "$TMP/otherdigest.json"

metadata "$TMP/good.json" "sha256:$SHA"
run "claiming another sha256 fails" 1 \
    "${base[@]}" --sha256 "$(printf '0%.0s' {1..64})" --metadata "$TMP/good.json"

run "claiming another size fails" 1 \
    --repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk \
    --size $((SIZE + 1)) --sha256 "$SHA" --local-file "$TMP/asset.apk" \
    --metadata "$TMP/good.json"

run "a release under another tag fails" 1 \
    --repo Reverse-01/mtproxyfinder --tag v1.0 --asset mtproxyfinder-9.9.apk \
    --size "$SIZE" --sha256 "$SHA" --local-file "$TMP/asset.apk" \
    --metadata "$TMP/good.json"

run "a missing asset fails" 1 \
    --repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-1.0.apk \
    --size "$SIZE" --sha256 "$SHA" --local-file "$TMP/asset.apk" \
    --metadata "$TMP/good.json"

printf 'not-a-zip' > "$TMP/notzip.apk"
NOTZIP_SIZE=$(stat -c%s "$TMP/notzip.apk")
NOTZIP_SHA=$(sha256sum "$TMP/notzip.apk" | cut -d' ' -f1)
metadata "$TMP/notzip.json" "sha256:$NOTZIP_SHA"
python3 - "$TMP/notzip.json" "$NOTZIP_SIZE" <<'PY'
import json, sys
path, size = sys.argv[1], int(sys.argv[2])
release = json.load(open(path))
release['assets'][0]['size'] = size
open(path, 'w').write(json.dumps(release))
PY
run "bytes that are not an APK fail" 1 \
    --repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk \
    --size "$NOTZIP_SIZE" --sha256 "$NOTZIP_SHA" \
    --local-file "$TMP/notzip.apk" --metadata "$TMP/notzip.json"

echo
if [ "$failures" -eq 0 ]; then
    echo "RELEASE_VERIFIER_OK"
    exit 0
fi
echo "RELEASE_VERIFIER_FAILURES=$failures"
exit 1
