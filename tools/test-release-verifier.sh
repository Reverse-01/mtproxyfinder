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

# The fixture bytes are not a real APK, so the format/metadata cases below pass no
# --version-code/--signer; the real-APK cases further down cover those two.
base=(--repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk
      --size "$SIZE" --sha256 "$SHA" --local-file "$TMP/asset.apk")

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

# --- the publishing runner has no Android SDK ---------------------------------
# These cases run with ANDROID_HOME unset, like ubuntu-latest in the workflow. The
# versionCode and signer checks used to be SKIPped there, so an asset with the
# wrong versionCode or another signature could pass the publish gate.
run_nosdk() { # run_nosdk <label> <expected-status> <args...>
    local label="$1" want="$2"
    shift 2
    env -u ANDROID_HOME -u ANDROID_SDK_ROOT python3 "$VERIFY" "$@" > "$TMP/out.txt" 2>&1
    local got=$?
    local skipped
    skipped=$(grep -c '^SKIP  APK' "$TMP/out.txt" || true)
    if [ "$got" = "$want" ] && [ "$skipped" = "0" ]; then
        echo "PASS  $label (exit $got, no APK check skipped)"
    else
        echo "FAIL  $label: expected exit $want and no skipped APK check, got exit $got with $skipped skip(s)"
        sed 's/^/      | /' "$TMP/out.txt"
        failures=$((failures + 1))
    fi
}

REAL_APK=apk/mtproxyfinder-3.2.apk
if [ -f "$REAL_APK" ]; then
    REAL_SIZE=$(stat -c%s "$REAL_APK")
    REAL_SHA=$(sha256sum "$REAL_APK" | cut -d' ' -f1)
    python3 - "$TMP/real.json" "$REAL_SIZE" "$REAL_SHA" <<'PY'
import json, sys
path, size, sha = sys.argv[1], int(sys.argv[2]), sys.argv[3]
open(path, "w").write(json.dumps({
    "tag_name": "v9.9",
    "assets": [{"name": "mtproxyfinder-9.9.apk", "size": size, "state": "uploaded",
                "digest": "sha256:" + sha,
                "browser_download_url": "https://example.test/asset.apk"}],
}))
PY
    real=(--repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk
          --size "$REAL_SIZE" --sha256 "$REAL_SHA" --metadata "$TMP/real.json"
          --local-file "$REAL_APK")
    run_nosdk "a real APK is inspected with no Android SDK at all" 0 \
        "${real[@]}" --version-code 23 --signer "$CERT"
    run_nosdk "a wrong versionCode is caught without aapt2" 1 \
        "${real[@]}" --version-code 24 --signer "$CERT"
    run_nosdk "another certificate is caught without apksigner" 1 \
        "${real[@]}" --version-code 23 --signer "$(printf '0%.0s' {1..64})"

    # The certificate can be genuine while the signed data is not: flip one byte
    # inside the v2 signed-data blob and keep the certificate intact. Before 3.4
    # the no-SDK path only matched certificate bytes, so this passed.
    python3 - "$REAL_APK" "$TMP/tampered.apk" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("vr", "tools/verify-release.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
with open(sys.argv[1], "rb") as handle:
    data = bytearray(handle.read())
location = module.v2_signed_data_location(bytes(data))
if location is None:
    raise SystemExit("no v2 signed data to tamper with")
start, end = location
data[end - 1] ^= 0xFF
with open(sys.argv[2], "wb") as handle:
    handle.write(data)
print(f"tampered signed-data byte at {end - 1} (certificate untouched)")
PY
    T_SIZE=$(stat -c%s "$TMP/tampered.apk")
    T_SHA=$(sha256sum "$TMP/tampered.apk" | cut -d' ' -f1)
    python3 - "$TMP/tampered.json" "$T_SIZE" "$T_SHA" <<'PY'
import json, sys
path, size, sha = sys.argv[1], int(sys.argv[2]), sys.argv[3]
open(path, "w").write(json.dumps({
    "tag_name": "v9.9",
    "assets": [{"name": "mtproxyfinder-9.9.apk", "size": size, "state": "uploaded",
                "digest": "sha256:" + sha,
                "browser_download_url": "https://example.test/asset.apk"}],
}))
PY
    run_nosdk "an APK whose v2 signed data was tampered with is rejected" 1 \
        --repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk \
        --size "$T_SIZE" --sha256 "$T_SHA" --metadata "$TMP/tampered.json" \
        --local-file "$TMP/tampered.apk" --version-code 23 --signer "$CERT"

    # The signed data can be genuine while the ZIP entries are not: flip one byte
    # of entry data just before the signing block, leaving the certificate and the
    # v2 signed data untouched. The signature still verifies, so before 3.5 only
    # the recomputed content digest caught this.
    python3 - "$REAL_APK" "$TMP/tampered_zip.apk" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("vr", "tools/verify-release.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
with open(sys.argv[1], "rb") as handle:
    data = bytearray(handle.read())
block_start = module._signing_block_start(bytes(data))
if block_start is None:
    raise SystemExit("no APK Signing Block to work around")
offset = block_start - 4
data[offset] ^= 0xFF
with open(sys.argv[2], "wb") as handle:
    handle.write(data)
print(f"tampered ZIP entry byte at {offset} (signing block untouched)")
PY
    Z_SIZE=$(stat -c%s "$TMP/tampered_zip.apk")
    Z_SHA=$(sha256sum "$TMP/tampered_zip.apk" | cut -d' ' -f1)
    python3 - "$TMP/tampered_zip.json" "$Z_SIZE" "$Z_SHA" <<'PY'
import json, sys
path, size, sha = sys.argv[1], int(sys.argv[2]), sys.argv[3]
open(path, "w").write(json.dumps({
    "tag_name": "v9.9",
    "assets": [{"name": "mtproxyfinder-9.9.apk", "size": size, "state": "uploaded",
                "digest": "sha256:" + sha,
                "browser_download_url": "https://example.test/asset.apk"}],
}))
PY
    env -u ANDROID_HOME -u ANDROID_SDK_ROOT python3 "$VERIFY" \
        --repo Reverse-01/mtproxyfinder --tag v9.9 --asset mtproxyfinder-9.9.apk \
        --size "$Z_SIZE" --sha256 "$Z_SHA" --metadata "$TMP/tampered_zip.json" \
        --local-file "$TMP/tampered_zip.apk" --version-code 23 --signer "$CERT" \
        > "$TMP/out.txt" 2>&1
    got=$?
    if [ "$got" = "1" ] && grep -q '^FAIL  APK contents match the signed digest' "$TMP/out.txt" \
        && grep -q '^PASS  APK v2 signature verifies' "$TMP/out.txt"; then
        echo "PASS  an APK with altered ZIP entry bytes is rejected by the content digest (exit 1)"
    else
        echo "FAIL  an APK with altered ZIP entry bytes: expected exit 1 with the content-digest FAIL, got exit $got"
        sed 's/^/      | /' "$TMP/out.txt"
        failures=$((failures + 1))
    fi
else
    echo "SKIP  real-APK cases (apk/mtproxyfinder-3.2.apk not present)"
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "RELEASE_VERIFIER_OK"
    exit 0
fi
echo "RELEASE_VERIFIER_FAILURES=$failures"
exit 1
