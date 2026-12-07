#!/usr/bin/env python3
"""Rebuild an APK's signing block with a hostile structural change.

Used by tools/test-release-verifier.sh as fixtures. The v2 signed data and its
signature are left untouched, so the signature still verifies: the verifier must
reject these files on signing-scheme policy alone, not on a broken signature.

Modes:
  extra-signer   duplicate the single v2 signer (two signers)
  extra-alg      add an ECDSA SHA-256 signature record next to the RSA one
  unknown-block  add a pair with an unexpected ID to the signing block
"""

import sys

MAGIC = b"APK Sig Block 42"


def take(buffer, pos):
    """Read one u32-length-prefixed field, as the APK signature block uses."""
    length = int.from_bytes(buffer[pos:pos + 4], "little")
    start = pos + 4
    return buffer[start:start + length], start + length


def tlv(content):
    return len(content).to_bytes(4, "little") + content


def rebuild(data, mode):
    magic = data.rfind(MAGIC)
    if magic < 24:
        raise SystemExit("no APK Signing Block")
    size = int.from_bytes(data[magic - 8:magic], "little")
    start = magic + 8 - size
    pairs = []
    pos = start + 8
    while pos + 12 <= magic - 8:
        length = int.from_bytes(data[pos:pos + 8], "little")
        pair_id = int.from_bytes(data[pos + 8:pos + 12], "little")
        pairs.append((pair_id, data[pos + 12:pos + 8 + length]))
        pos += 8 + length

    v2_index = [index for index, (pair_id, _) in enumerate(pairs) if pair_id == 0x7109871A][0]
    v2_value = pairs[v2_index][1]
    signers, _ = take(v2_value, 0)
    signer, _ = take(signers, 0)
    signed_data, at = take(signer, 0)
    signatures, at = take(signer, at)
    public_key, at = take(signer, at)
    if at != len(signer):
        raise SystemExit("unexpected signer layout")

    if mode == "extra-signer":
        signers = tlv(signer) + tlv(signer)
        v2_value = tlv(signers)
    elif mode == "extra-alg":
        extra = tlv((0x0201).to_bytes(4, "little") + b"\x30" + b"\x00" * 64)
        signer = tlv(signed_data) + tlv(signatures + extra) + tlv(public_key)
        v2_value = tlv(tlv(signer))
    elif mode == "unknown-block":
        pairs.append((0xDEADBEEF, b"\x00\x00\x00\x00"))
    else:
        raise SystemExit(f"unknown mode {mode}")

    if mode != "unknown-block":
        pairs[v2_index] = (0x7109871A, v2_value)
    # The 8-byte length of a pair covers its 4-byte id and its value.
    body = b"".join((len(value) + 4).to_bytes(8, "little") + pair_id.to_bytes(4, "little") + value
                    for pair_id, value in pairs)
    block = (len(body) + 24).to_bytes(8, "little") + body + (len(body) + 24).to_bytes(8, "little") + MAGIC

    eocd = data.rfind(b"PK\x05\x06")
    cd_size = int.from_bytes(data[eocd + 12:eocd + 16], "little")
    cd_offset = int.from_bytes(data[eocd + 16:eocd + 20], "little")
    entries = data[:start]
    tail = bytearray(data[eocd:])
    tail[16:20] = (start + len(block)).to_bytes(4, "little")
    return entries + block + data[cd_offset:cd_offset + cd_size] + bytes(tail)


def main():
    if len(sys.argv) != 4:
        raise SystemExit("usage: make-signing-block-fixtures.py <in.apk> <out.apk> <mode>")
    source, target, mode = sys.argv[1:4]
    with open(source, "rb") as handle:
        data = handle.read()
    with open(target, "wb") as handle:
        handle.write(rebuild(data, mode))


if __name__ == "__main__":
    main()
