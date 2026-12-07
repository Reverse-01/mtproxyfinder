#!/usr/bin/env python3
"""Prove a published release asset is the one that was built.

Run right after an asset is attached to a release (the attach-release-apk
workflow does this) and by anyone who wants to check a release afterwards.

Why this exists: two channel defects shipped silently in the last two rounds --
the sync workflow picked its queue entry with a textual `sort`, and the updater
picked an APK by guessing at the asset name. In both cases nothing in the
publish path proved what had actually been published; the mistake was only found
by an independent check after the fact. This script is that check, made part of
publishing: it re-reads the release from the public API and downloads the asset
again, then compares size, sha256, the API's own digest field, the versionCode
in the APK and its signing certificate against the values the publisher claims.
Any mismatch exits non-zero, so the publishing job fails instead of reporting a
successful upload of something that is not the build.

Usage:
  verify-release.py --repo owner/name --tag vX --asset name.apk \
      --size BYTES --sha256 HEX [--signer HEX] [--version-code N] \
      [--require-latest] [--metadata FILE] [--local-file PATH]

  --metadata    read the release JSON from a file instead of GitHub (tests)
  --local-file  use these bytes instead of downloading the asset (tests)
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import urllib.request

PASS, FAIL, SKIP = "PASS", "FAIL", "SKIP"


class Report:
    def __init__(self):
        self.rows = []

    def add(self, ok, name, detail=""):
        self.rows.append((PASS if ok else FAIL, name, detail))
        return ok

    def skip(self, name, detail):
        self.rows.append((SKIP, name, detail))

    def finish(self):
        for state, name, detail in self.rows:
            print(f"{state}  {name}" + (f"  ({detail})" if detail else ""))
        failed = [n for s, n, _ in self.rows if s == FAIL]
        print()
        print("VERIFY_RELEASE_FAILURES =", len(failed))
        if failed:
            print("failed checks:", ", ".join(failed))
            return 1
        print("VERIFY_RELEASE_OK")
        return 0


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_release(repo, tag):
    url = f"https://api.github.com/repos/{repo}/releases/tags/{tag}"
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def fetch_latest(repo):
    url = f"https://api.github.com/repos/{repo}/releases/latest"
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def download(url, destination):
    request = urllib.request.Request(url, headers={"Accept": "application/octet-stream"})
    with urllib.request.urlopen(request, timeout=120) as response, open(destination, "wb") as out:
        for chunk in iter(lambda: response.read(1 << 20), b""):
            out.write(chunk)


def android_tool(name):
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    build_tools = os.path.join(home, "build-tools")
    if os.path.isdir(build_tools):
        for version in sorted(os.listdir(build_tools), reverse=True):
            candidate = os.path.join(build_tools, version, name)
            if os.path.isfile(candidate):
                return candidate
    return None


def _axml_strings(chunk):
    """Decode a binary-XML string pool."""
    header_size = int.from_bytes(chunk[2:4], "little")
    count = int.from_bytes(chunk[8:12], "little")
    flags = int.from_bytes(chunk[16:20], "little")
    strings_start = int.from_bytes(chunk[20:24], "little")
    utf8 = bool(flags & 0x100)
    values = []
    for index in range(count):
        at = header_size + 4 * index
        offset = int.from_bytes(chunk[at:at + 4], "little")
        pos = strings_start + offset
        if pos >= len(chunk):
            values.append("")
            continue
        if utf8:
            # UTF-8 pool: a 1-or-2 byte utf16 length, then a 1-or-2 byte byte length.
            first = chunk[pos]
            pos += 2 if first & 0x80 else 1
            length = chunk[pos]
            pos += 1
            if length & 0x80:
                length = ((length & 0x7F) << 8) | chunk[pos]
                pos += 1
            values.append(chunk[pos:pos + length].decode("utf-8", "replace"))
        else:
            length = int.from_bytes(chunk[pos:pos + 2], "little")
            pos += 2
            if length & 0x8000:
                length = ((length & 0x7FFF) << 16) | int.from_bytes(chunk[pos:pos + 2], "little")
                pos += 2
            values.append(chunk[pos:pos + 2 * length].decode("utf-16-le", "replace"))
    return values


def apk_version_code(path):
    """android:versionCode from the binary manifest, with no Android SDK present.

    The publishing runner has no aapt2, which is why this check used to be
    skipped there and an asset with the wrong versionCode could pass the gate.
    """
    import zipfile
    try:
        with zipfile.ZipFile(path) as archive:
            xml = archive.read("AndroidManifest.xml")
    except Exception:
        return None
    if len(xml) < 8 or int.from_bytes(xml[0:2], "little") != 0x0003:
        return None
    strings = []
    pos = 8
    while pos + 8 <= len(xml):
        chunk_type = int.from_bytes(xml[pos:pos + 2], "little")
        chunk_size = int.from_bytes(xml[pos + 4:pos + 8], "little")
        if chunk_size < 8 or pos + chunk_size > len(xml):
            break
        chunk = xml[pos:pos + chunk_size]
        if chunk_type == 0x0001:
            strings = _axml_strings(chunk)
        elif chunk_type == 0x0102 and len(chunk) >= 30:
            name_index = int.from_bytes(chunk[20:24], "little")
            attribute_start = int.from_bytes(chunk[24:26], "little")
            attribute_size = int.from_bytes(chunk[26:28], "little")
            attribute_count = int.from_bytes(chunk[28:30], "little")
            name = strings[name_index] if name_index < len(strings) else ""
            if name == "manifest":
                base = 16 + attribute_start
                for index in range(attribute_count):
                    at = base + index * attribute_size
                    if at + 20 > len(chunk):
                        break
                    key_index = int.from_bytes(chunk[at + 4:at + 8], "little")
                    key = strings[key_index] if key_index < len(strings) else ""
                    if key == "versionCode":
                        return int.from_bytes(chunk[at + 16:at + 20], "little")
        pos += chunk_size
    return None


APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A
ALG_RSA_PKCS1_SHA256 = 0x0103
SHA256_DIGEST_INFO = bytes.fromhex("3031300d060960864801650304020105000420")


def _signing_block_value(data, block_id):
    """(absolute offset, bytes) of one APK Signing Block entry, or None.

    The signing block sits between the ZIP entries and the central directory, so
    it is located by its magic, not by the end of the file.
    """
    magic = data.rfind(APK_SIG_BLOCK_MAGIC)
    if magic < 24:
        return None
    size_pos = magic - 8
    size = int.from_bytes(data[size_pos:magic], "little")
    # `size` counts the pairs, the trailing size field and the magic. The block
    # starts 8 bytes before that, at its own leading size field.
    start = magic + 8 - size
    if start < 0 or int.from_bytes(data[start:start + 8], "little") != size:
        return None
    pos = start + 8
    limit = size_pos
    while pos + 12 <= limit:
        length = int.from_bytes(data[pos:pos + 8], "little")
        pair_id = int.from_bytes(data[pos + 8:pos + 12], "little")
        value_start = pos + 12
        value_end = pos + 8 + length
        if value_end > limit:
            return None
        if pair_id == block_id:
            return value_start, data[value_start:value_end]
        pos = value_end
    return None


def v2_signed_data_location(data):
    """Absolute (start, end) of the first signer's signed-data payload, or None."""
    found = _signing_block_value(data, V2_BLOCK_ID)
    if found is None:
        return None
    value_start, value = found
    try:
        signers_len = int.from_bytes(value[0:4], "little")
        signers = value[4:4 + signers_len]
        signer_len = int.from_bytes(signers[0:4], "little")
        signer = signers[4:4 + signer_len]
        signed_len = int.from_bytes(signer[0:4], "little")
        # value = [signers len][signers]; signers = [signer len][signer];
        # signer = [signed-data len][signed data]...
        signed_start = value_start + 12
        signed_end = signed_start + signed_len
        if signed_len <= 0 or signed_end > len(data):
            return None
        return signed_start, signed_end
    except IndexError:
        return None


def _take(buffer, pos):
    """Read one length-prefixed (u32) field."""
    length = int.from_bytes(buffer[pos:pos + 4], "little")
    start = pos + 4
    return buffer[start:start + length], start + length


def _der_tlv(buffer, pos):
    """Read one DER TLV; returns (tag, content, next position)."""
    tag = buffer[pos]
    pos += 1
    length = buffer[pos]
    pos += 1
    if length & 0x80:
        count = length & 0x7F
        length = int.from_bytes(buffer[pos:pos + count], "big")
        pos += count
    return tag, buffer[pos:pos + length], pos + length


def _der_children(content):
    children = []
    pos = 0
    while pos < len(content):
        tag, value, pos = _der_tlv(content, pos)
        children.append((tag, value))
    return children


def rsa_public_key(certificate):
    """(n, e) from a DER certificate's SubjectPublicKeyInfo."""
    tag, body, _ = _der_tlv(certificate, 0)
    if tag != 0x30:
        return None
    tbs = _der_children(body)[0][1]
    spki = None
    for child_tag, child in _der_children(tbs):
        if child_tag != 0x30:
            continue
        parts = _der_children(child)
        if len(parts) == 2 and parts[0][0] == 0x30 and parts[1][0] == 0x03:
            spki = parts[1][1]
            break
    if spki is None:
        return None
    inner = spki[1:]  # drop the unused-bits byte
    tag, key_body, _ = _der_tlv(inner, 0)
    if tag != 0x30:
        return None
    values = _der_children(key_body)
    if len(values) < 2:
        return None
    return (int.from_bytes(values[0][1], "big"), int.from_bytes(values[1][1], "big"))


def _signing_block_start(data):
    """Absolute offset of the APK Signing Block, or None."""
    magic = data.rfind(APK_SIG_BLOCK_MAGIC)
    if magic < 24:
        return None
    size_pos = magic - 8
    size = int.from_bytes(data[size_pos:magic], "little")
    start = magic + 8 - size
    if start < 0 or int.from_bytes(data[start:start + 8], "little") != size:
        return None
    return start


def apk_content_digest(path):
    """Recompute the v2 content digest of the APK, without an Android SDK.

    APK Signature Scheme v2 protects three sections: the bytes before the signing
    block, the ZIP Central Directory, and the End of Central Directory with its
    central-directory offset rewritten to the signing block's start. Each section
    is split into 1 MiB chunks; each chunk digest is over 0xa5, the chunk length
    (uint32 LE) and the chunk; the top digest is over 0x5a, the chunk count
    (uint32 LE) and the chunk digests in order.

    The 3.4 verifier checked only the signature over the v2 signed data, so a
    package whose ZIP entries or central directory had been altered while its
    signed data stayed intact still passed. This is the digest that covers them.
    """
    with open(path, "rb") as handle:
        data = handle.read()
    block_start = _signing_block_start(data)
    if block_start is None:
        return None
    eocd = data.rfind(b"PK\x05\x06")
    if eocd < 0:
        return None
    cd_size = int.from_bytes(data[eocd + 12:eocd + 16], "little")
    cd_offset = int.from_bytes(data[eocd + 16:eocd + 20], "little")
    if cd_offset + cd_size > len(data) or cd_offset > eocd:
        return None
    tail = bytearray(data[eocd:])
    tail[16:20] = block_start.to_bytes(4, "little")
    sections = (data[:block_start], data[cd_offset:cd_offset + cd_size], bytes(tail))
    chunk_digests = []
    for section in sections:
        for at in range(0, len(section), 1 << 20):
            chunk = section[at:at + (1 << 20)]
            chunk_digests.append(
                hashlib.sha256(b"\xa5" + len(chunk).to_bytes(4, "little") + chunk).digest())
    return hashlib.sha256(
        b"\x5a" + len(chunk_digests).to_bytes(4, "little") + b"".join(chunk_digests)).hexdigest()


def v2_signed_digests(data):
    """{signature algorithm id: content digest} from the first v2 signer."""
    found = _signing_block_value(data, V2_BLOCK_ID)
    if found is None:
        return {}
    _, value = found
    try:
        signers, _ = _take(value, 0)
        signer, _ = _take(signers, 0)
        signed_data, _ = _take(signer, 0)
        digests_blob, _ = _take(signed_data, 0)
    except (IndexError, ValueError):
        return {}
    digests = {}
    pos = 0
    while pos < len(digests_blob):
        record, pos = _take(digests_blob, pos)
        algorithm = int.from_bytes(record[0:4], "little")
        digest, _ = _take(record, 4)
        digests[algorithm] = digest
    return digests


def verify_v2_content_digest(path):
    """The APK's ZIP contents must hash to the digest the signer declared."""
    with open(path, "rb") as handle:
        data = handle.read()
    declared = v2_signed_digests(data)
    expected = declared.get(ALG_RSA_PKCS1_SHA256)
    if expected is None:
        return False, "no SHA-256 content digest in the v2 block"
    actual = apk_content_digest(path)
    if actual is None:
        return False, "the APK layout is not a plain v2 layout (signing block or EOCD not found)"
    if actual != expected.hex():
        return False, "ZIP entries / central directory do not match the signed digest"
    return True, "ZIP entries, central directory and EOCD match the signed digest"


V3_BLOCK_ID = 0xF05368C0
V3_1_BLOCK_ID = 0x1B93AD61
PADDING_BLOCK_ID = 0x42726577
# AGP writes a build-metadata entry ("SDKP") next to the signature blocks; it
# carries no signature material and every channel APK has it.
BUILD_METADATA_BLOCK_ID = 0x504B4453
PROOF_OF_ROTATION_ATTR = 0x3BA06F8C
ALGORITHM_NAMES = {
    0x0101: "RSA-PSS SHA-256",
    0x0102: "RSA-PSS SHA-512",
    0x0103: "RSA PKCS#1 v1.5 SHA-256",
    0x0104: "RSA PKCS#1 v1.5 SHA-512",
    0x0201: "ECDSA SHA-256",
    0x0202: "ECDSA SHA-512",
    0x0301: "DSA SHA-256",
}


def algorithm_name(identifier):
    return ALGORITHM_NAMES.get(identifier, f"unknown algorithm 0x{identifier:04x}")


def _signing_block_pairs(data):
    """[(pair id, value)] of the signing block, or None if it is malformed."""
    start = _signing_block_start(data)
    if start is None:
        return None
    magic = data.rfind(APK_SIG_BLOCK_MAGIC)
    limit = magic - 8
    pairs = []
    pos = start + 8
    while pos + 12 <= limit:
        length = int.from_bytes(data[pos:pos + 8], "little")
        if length < 4:
            return None
        pair_id = int.from_bytes(data[pos + 8:pos + 12], "little")
        value_start = pos + 12
        value_end = pos + 8 + length
        if value_end > limit:
            return None
        pairs.append((pair_id, data[value_start:value_end]))
        pos = value_end
    if pos != limit:
        return None
    return pairs


def _records(blob):
    records = []
    pos = 0
    while pos < len(blob):
        record, pos = _take(blob, pos)
        records.append(record)
    return records


def _algorithm_list(blob):
    return [int.from_bytes(record[0:4], "little") for record in _records(blob)]


def _pinned_certificate(certificates_blob, expected_cert):
    certificates = _records(certificates_blob)
    for certificate in certificates:
        if hashlib.sha256(certificate).hexdigest() == expected_cert:
            return certificate
    return None


def _verify_rsa_signature(signed_data, signatures, certificate, label):
    """Verify the RSA PKCS#1 v1.5 SHA-256 signature over signed-data."""
    keys = rsa_public_key(certificate)
    if keys is None:
        return False, f"the pinned certificate in the {label} block does not carry an RSA public key"
    n, e = keys
    size = (n.bit_length() + 7) // 8
    checked = 0
    for record in _records(signatures):
        algorithm = int.from_bytes(record[0:4], "little")
        if algorithm != ALG_RSA_PKCS1_SHA256:
            continue
        checked += 1
        signature, _ = _take(record, 4)
        message = pow(int.from_bytes(signature, "big"), e, n).to_bytes(size, "big")
        digest = hashlib.sha256(signed_data).digest()
        padding = size - 3 - len(SHA256_DIGEST_INFO) - len(digest)
        expected = b"\x00\x01" + b"\xff" * padding + b"\x00" + SHA256_DIGEST_INFO + digest
        if padding < 8 or message != expected:
            return False, f"the {label} signed data does not match its signature"
    if checked == 0:
        return False, f"no RSA PKCS#1 v1.5 SHA-256 signature in the {label} block"
    return True, f"the {label} signed data verifies with the pinned certificate"


def _check_single_signer(value, label):
    """Parse the single signer of a v2/v3 block; returns (signer, error)."""
    try:
        signers, _ = _take(value, 0)
        records = _records(signers)
    except (IndexError, ValueError):
        return None, f"the {label} signer list could not be parsed"
    if not records:
        return None, f"the {label} block has no signer"
    if len(records) != 1:
        return None, f"the {label} block has {len(records)} signers; the channel policy allows exactly one"
    return records[0], None


def verify_signature_policy(path, expected_cert):
    """Fail closed unless the APK uses exactly the pinned, known signing shape.

    The 3.5 verifier compared only the RSA PKCS#1 v1.5 SHA-256 signature it knew
    about and silently skipped everything else: another algorithm in the list, a
    second signer, an unexpected signing-block entry, a v3 block it did not read
    or a v3.1 key-rotation block all went unexamined. This function turns the
    accepted shape into an explicit allowlist and verifies the v3 block when one
    is present instead of ignoring it.
    """
    with open(path, "rb") as handle:
        data = handle.read()
    pairs = _signing_block_pairs(data)
    if pairs is None:
        return False, "the APK Signing Block is missing or malformed"

    known = {V2_BLOCK_ID, V3_BLOCK_ID, PADDING_BLOCK_ID, BUILD_METADATA_BLOCK_ID}
    unknown = [pair_id for pair_id, _ in pairs if pair_id not in known and pair_id != V3_1_BLOCK_ID]
    if unknown:
        names = ", ".join(f"0x{pair_id:08x}" for pair_id in unknown)
        return False, f"the APK Signing Block carries unexpected entries ({names}); the channel policy allows only v2, v3, padding and the AGP build-metadata entry"
    if any(pair_id == V3_1_BLOCK_ID for pair_id, _ in pairs):
        return False, "the APK carries a v3.1 block (proof-of-rotation); key rotation is outside the channel policy"

    blocks = {pair_id: value for pair_id, value in pairs}
    if V2_BLOCK_ID not in blocks:
        return False, "no APK Signature Scheme v2 block; the channel policy requires one"

    v2_signer, error = _check_single_signer(blocks[V2_BLOCK_ID], "v2")
    if error:
        return False, error
    try:
        v2_signed, pos = _take(v2_signer, 0)
        v2_signatures, _ = _take(v2_signer, pos)
        digests_blob, p = _take(v2_signed, 0)
        certificates_blob, p = _take(v2_signed, p)
    except (IndexError, ValueError):
        return False, "the v2 signer could not be parsed"

    digest_algorithms = _algorithm_list(digests_blob)
    signature_algorithms = _algorithm_list(v2_signatures)
    if digest_algorithms != [ALG_RSA_PKCS1_SHA256]:
        listed = ", ".join(algorithm_name(a) for a in digest_algorithms) or "none"
        return False, f"v2 digests cover {listed}; the channel policy allows only {algorithm_name(ALG_RSA_PKCS1_SHA256)}"
    if signature_algorithms != [ALG_RSA_PKCS1_SHA256]:
        listed = ", ".join(algorithm_name(a) for a in signature_algorithms) or "none"
        return False, f"v2 signatures use {listed}; the channel policy allows only {algorithm_name(ALG_RSA_PKCS1_SHA256)}"

    certificate = _pinned_certificate(certificates_blob, expected_cert)
    if certificate is None:
        return False, "the pinned certificate is not the v2 signer's certificate"
    ok, detail = _verify_rsa_signature(v2_signed, v2_signatures, certificate, "v2")
    if not ok:
        return False, detail

    if V3_BLOCK_ID in blocks:
        v3_signer, error = _check_single_signer(blocks[V3_BLOCK_ID], "v3")
        if error:
            return False, error
        try:
            v3_signed, pos = _take(v3_signer, 0)
            v3_signatures, pos = _take(v3_signer, pos)
            v3_digests, p = _take(v3_signed, 0)
            v3_certificates, p = _take(v3_signed, p)
            p += 8  # minSdkVersion, maxSdkVersion
            v3_attributes, p = _take(v3_signed, p)
        except (IndexError, ValueError):
            return False, "the v3 signer could not be parsed"
        v3_digest_algorithms = _algorithm_list(v3_digests)
        v3_signature_algorithms = _algorithm_list(v3_signatures)
        if v3_digest_algorithms != [ALG_RSA_PKCS1_SHA256] or v3_signature_algorithms != [ALG_RSA_PKCS1_SHA256]:
            listed = ", ".join(algorithm_name(a) for a in v3_digest_algorithms + v3_signature_algorithms)
            return False, f"v3 uses {listed}; the channel policy allows only {algorithm_name(ALG_RSA_PKCS1_SHA256)}"
        try:
            attribute_ids = [int.from_bytes(record[0:4], "little") for record in _records(v3_attributes)]
        except (IndexError, ValueError):
            return False, "the v3 additional attributes could not be parsed"
        if PROOF_OF_ROTATION_ATTR in attribute_ids:
            return False, "the v3 block carries a proof-of-rotation attribute; key rotation is outside the channel policy"
        v3_certificate = _pinned_certificate(v3_certificates, expected_cert)
        if v3_certificate is None:
            return False, "the v3 signer does not use the pinned certificate"
        ok, detail = _verify_rsa_signature(v3_signed, v3_signatures, v3_certificate, "v3")
        if not ok:
            return False, detail
        declared, _ = _take(_records(v3_digests)[0], 4)
        actual = apk_content_digest(path)
        if actual is None or actual != declared.hex():
            return False, "the v3 content digest does not match the APK contents"

    return True, f"only the pinned v2 block ({algorithm_name(ALG_RSA_PKCS1_SHA256)}){', plus a verified v3 block' if V3_BLOCK_ID in blocks else ''} and no rotation"


def verify_v2_signature(path, expected_cert):
    """Verify the APK Signature Scheme v2 block without apksigner.

    The 3.3 fallback only matched the pinned certificate's bytes inside the APK,
    so a package carrying the right certificate with a tampered signed-data blob
    passed the gate. Here the signature over signed-data is verified with the
    public key of that same certificate, and the pinned certificate must be one of
    the signer's certificates.
    """
    with open(path, "rb") as handle:
        data = handle.read()
    found = _signing_block_value(data, V2_BLOCK_ID)
    if found is None:
        return False, "no APK Signature Scheme v2 block"
    _, value = found
    try:
        signers, _ = _take(value, 0)
        signer, _ = _take(signers, 0)
    except (IndexError, ValueError):
        return False, "the v2 signer could not be parsed"
    # signer layout: signed-data, signatures, public key
    try:
        signed_data, pos = _take(signer, 0)
        signatures, pos = _take(signer, pos)
        public_key, pos = _take(signer, pos)
        digests, p = _take(signed_data, 0)
        certificates_blob, p = _take(signed_data, p)
    except (IndexError, ValueError):
        return False, "v2 signed data could not be parsed"

    certificates = []
    pos = 0
    while pos < len(certificates_blob):
        cert, pos = _take(certificates_blob, pos)
        certificates.append(cert)
    pinned = [c for c in certificates if hashlib.sha256(c).hexdigest() == expected_cert]
    if not pinned:
        return False, f"the pinned certificate is not in the signer's {len(certificates)} certificate(s)"

    keys = rsa_public_key(pinned[0])
    if keys is None:
        return False, "the pinned certificate does not carry an RSA public key"
    n, e = keys
    size = (n.bit_length() + 7) // 8

    checked = 0
    pos = 0
    while pos < len(signatures):
        # Each signature is a length-prefixed record: algorithm ID, then the blob.
        record, pos = _take(signatures, pos)
        algorithm = int.from_bytes(record[0:4], "little")
        signature, _ = _take(record, 4)
        if algorithm != ALG_RSA_PKCS1_SHA256:
            continue
        checked += 1
        message = pow(int.from_bytes(signature, "big"), e, n).to_bytes(size, "big")
        digest = hashlib.sha256(signed_data).digest()
        padding = size - 3 - len(SHA256_DIGEST_INFO) - len(digest)
        expected = b"\x00\x01" + b"\xff" * padding + b"\x00" + SHA256_DIGEST_INFO + digest
        if padding < 8 or message != expected:
            return False, "signed data does not match its signature"
    if checked == 0:
        return False, "no RSA PKCS#1 v1.5 SHA-256 signature in the v2 block"
    return True, f"v2 signed data verifies with the pinned certificate ({checked} signature(s))"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--asset", required=True)
    parser.add_argument("--size", required=True, type=int)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--signer", default="")
    parser.add_argument("--version-code", type=int, default=None)
    parser.add_argument("--require-latest", action="store_true")
    parser.add_argument("--metadata", default="")
    parser.add_argument("--local-file", default="")
    args = parser.parse_args()

    expected_sha = args.sha256.strip().lower()
    expected_cert = args.signer.strip().lower()
    report = Report()

    if args.metadata:
        with open(args.metadata, encoding="utf-8") as handle:
            release = json.load(handle)
    else:
        release = fetch_release(args.repo, args.tag)

    report.add(release.get("tag_name") == args.tag, "release tag matches",
               f"{release.get('tag_name')} vs {args.tag}")

    if args.require_latest and not args.metadata:
        latest = fetch_latest(args.repo)
        report.add(latest.get("tag_name") == args.tag, "release is the latest",
                   str(latest.get("tag_name")))

    assets = {a.get("name"): a for a in release.get("assets", [])}
    asset = assets.get(args.asset)
    if not report.add(asset is not None, "asset is attached", args.asset):
        return report.finish()

    report.add(asset.get("state") == "uploaded", "asset state is uploaded",
               str(asset.get("state")))
    report.add(asset.get("size") == args.size, "API size matches the build",
               f"{asset.get('size')} vs {args.size}")
    # A release with no digest cannot be checked by any client; the channel has
    # published one for every release, so a missing digest is a publishing error.
    digest = (asset.get("digest") or "").strip().lower()
    report.add(digest == "sha256:" + expected_sha, "API digest matches the build",
               digest or "no digest published")

    with tempfile.TemporaryDirectory() as work:
        path = os.path.join(work, args.asset)
        if args.local_file:
            with open(args.local_file, "rb") as source, open(path, "wb") as out:
                out.write(source.read())
        else:
            download(asset.get("browser_download_url", ""), path)

        size = os.path.getsize(path)
        report.add(size == args.size, "downloaded bytes match the size", f"{size} vs {args.size}")
        report.add(sha256_of(path) == expected_sha, "downloaded bytes match the sha256",
                   sha256_of(path))
        with open(path, "rb") as handle:
            magic = handle.read(4)
        report.add(magic == b"PK\x03\x04", "downloaded bytes are an APK archive", magic.hex())

        if args.version_code is not None:
            aapt2 = android_tool("aapt2")
            if aapt2:
                output = subprocess.run([aapt2, "dump", "badging", path],
                                        capture_output=True, text=True).stdout
                first = output.splitlines()[0] if output else ""
                report.add(f"versionCode='{args.version_code}'" in first,
                           "APK versionCode matches", first[:120])
            else:
                # No Android SDK on the runner: read the binary manifest directly.
                native = apk_version_code(path)
                report.add(native == args.version_code,
                           "APK versionCode matches (binary manifest)",
                           f"{native} vs {args.version_code}")
        else:
            report.skip("APK versionCode matches", "--version-code not given")

        if expected_cert:
            apksigner = android_tool("apksigner")
            if apksigner:
                output = subprocess.run([apksigner, "verify", "--print-certs", path],
                                        capture_output=True, text=True).stdout
                report.add(expected_cert in output.lower(),
                           "APK signer is the pinned certificate", expected_cert[:16] + "...")
            else:
                # No apksigner: verify the v2 signature ourselves, with the public
                # key of the pinned certificate. Carrying the certificate bytes is
                # not enough — the signed data must actually match the signature.
                ok, detail = verify_v2_signature(path, expected_cert)
                report.add(ok, "APK v2 signature verifies against the pinned certificate",
                           detail)
                # The signature vouches for the signed data; the signed data digests
                # vouch for the ZIP entries, central directory and EOCD. Recompute it
                # so an asset with altered entries cannot pass on the signature alone.
        else:
            report.skip("APK signer is the pinned certificate", "--signer not given")

        if expected_cert:
            # These two run whether or not an Android SDK is present: apksigner
            # accepts more than the channel does, so its verdict alone must not
            # decide whether a release ships.
            ok, detail = verify_v2_content_digest(path)
            report.add(ok, "APK contents match the signed digest", detail)
            ok, detail = verify_signature_policy(path, expected_cert)
            report.add(ok, "signature scheme policy is the pinned one", detail)

    return report.finish()


if __name__ == "__main__":
    sys.exit(main())
