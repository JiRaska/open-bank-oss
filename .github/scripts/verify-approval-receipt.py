#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Offline verifier for ADR-0401 signed approval receipts (v1 ES256, v2 ES256 + ML-DSA-87).

A receipt is the bank's signed statement of an approved customer MCP payment proposal. Anyone
holding it and the published key set can check it here, without trusting the bank's systems and
without installing anything: this is the tool a customer, a proposing client or a dispute handler
runs on their own machine (ADR-0401 D1/D2, gate `approval-receipt-offline-verifier`).

What VERIFIED means, exactly (ADR-0401 D1/D2):
  * `type` is `openbank.mcp.proposal.receipt`, `v` is 1 and `alg` is ES256 inside the signed body;
  * the key `kid` is in the key set, and `approvedAt` lies in that key's [notBefore, notAfter);
  * the ES256 signature (JOSE r||s, base64url) verifies over
        b"openbank.mcp.proposal.receipt.v1" + b"\\x00" + JCS(receipt without "signature")
    with JCS = RFC 8785 for the value kinds a receipt uses (objects, strings, integers).

Receipt format v2 (ADR-0403 D2/D3; the KDoc of ApprovalReceiptsV2 states the same, verbatim):
  * the body is v1's with `v` = 2, `alg` = "ES256+ML-DSA-87", `kid` naming the ES256 key and
    `pqKid` naming the ML-DSA-87 key; the receipt adds two members, `signature` and `pqSignature`;
  * signing input = b"openbank.mcp.proposal.receipt.v2" + b"\x00" + JCS(receipt without
    "signature" and without "pqSignature"); BOTH signatures are over these same bytes;
  * `signature` is ES256, JOSE r||s (64 bytes), base64url without padding;
  * `pqSignature` is ML-DSA-87 (FIPS 204, pure, empty context), the raw 4627-byte signature,
    base64url without padding;
  * key set: the `kid` entry is {"kty":"EC","crv":"P-256","alg":"ES256",x,y,...}; the `pqKid`
    entry is {"kty":"AKP","alg":"ML-DSA-87","pub":<raw 2592-byte public key, base64url>,...};
    each carries notBefore/notAfter and `approvedAt` must lie in BOTH windows.
  A v1 check never accepts a v2 body (it requires v == 1 and alg ES256, both inside the signed
  bytes), and a v2 body is never checked as v1 (the domain string differs).

ES256 is checked with the standard library alone, always. ML-DSA-87 is checked only when the
`cryptography` package with ML-DSA support is importable (first released in cryptography 47.0.0
on AWS-LC/BoringSSL builds, OpenSSL >= 3.5 builds from 48.0.0; the import below probes the
backend, so an older or ML-DSA-less build counts as absent). FIPS 204 is NOT implemented here.

Every other result is a distinct, non-zero outcome (never the same exit as success):
  exit 0 VERIFIED | 1 REJECTED (bad signature, tampered, wrong encoding, outside key window,
  wrong type/version/alg) | 2 UNVERIFIABLE (no signature, unknown kid, unreadable input)
  | 3 PARTIALLY VERIFIED (classical only): a v2 receipt whose ES256 half verifies and whose
  ML-DSA half could not be checked here because no ML-DSA library is available.

Usage:
  python3 .github/scripts/verify-approval-receipt.py RECEIPT.json --keys KEYS.json
  python3 .github/scripts/verify-approval-receipt.py --self-test
"""
from __future__ import annotations

import argparse
import base64
import datetime
import hashlib
import json
import pathlib
import re
import secrets
import sys

PREFIX = b"openbank.mcp.proposal.receipt.v1\x00"
PREFIX_V2 = b"openbank.mcp.proposal.receipt.v2\x00"
TYPE, VERSION, ALG = "openbank.mcp.proposal.receipt", 1, "ES256"
VERSION_V2, ALG_V2, PQ_ALG = 2, "ES256+ML-DSA-87", "ML-DSA-87"
ML_DSA_87_SIGNATURE_BYTES, ML_DSA_87_PUBLIC_KEY_BYTES = 4627, 2592
VERIFIED, REJECTED, UNVERIFIABLE, PARTIALLY_VERIFIED = 0, 1, 2, 3


def _load_mldsa():
    """The ML-DSA-87 public-key class, or None when no usable ML-DSA implementation is installed."""
    try:
        from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
        from cryptography.hazmat.primitives.asymmetric.mldsa import MLDSA87PublicKey
    except ImportError:
        return None
    try:
        # A build without ML-DSA in its backend imports fine and fails here instead.
        MLDSA87PublicKey.from_public_bytes(b"\x00" * ML_DSA_87_PUBLIC_KEY_BYTES)
    except UnsupportedAlgorithm:
        return None
    except ValueError:
        pass
    return MLDSA87PublicKey, InvalidSignature


# Resolved lazily; the self-test replaces it to simulate an environment with no ML-DSA library.
_mldsa_provider = _load_mldsa

# NIST P-256 (secp256r1) domain parameters, FIPS 186-4 D.1.2.3.
P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
A = P - 3
B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
     0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)


class Outcome(Exception):
    def __init__(self, code: int, reason: str):
        super().__init__(reason)
        self.code, self.reason = code, reason


# ---- P-256 arithmetic (affine; verification inputs are public, so constant time is not needed) ----
def _add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    (x1, y1), (x2, y2) = p1, p2
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if p1 == p2:
        lam = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (lam * lam - x1 - x2) % P
    return x3, (lam * (x1 - x3) - y1) % P


def _mul(k: int, point):
    result, addend = None, point
    while k:
        if k & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        k >>= 1
    return result


def _on_curve(point) -> bool:
    x, y = point
    return 0 <= x < P and 0 <= y < P and (y * y - (x * x * x + A * x + B)) % P == 0


def _ecdsa_verify(pub, message: bytes, r: int, s: int) -> bool:
    if not (1 <= r < N and 1 <= s < N) or not _on_curve(pub):
        return False
    e = int.from_bytes(hashlib.sha256(message).digest(), "big")
    w = pow(s, -1, N)
    point = _add(_mul(e * w % N, G), _mul(r * w % N, pub))
    return point is not None and point[0] % N == r


def _ecdsa_sign(d: int, message: bytes) -> tuple[int, int]:
    """Self-test only: signs with a throwaway key so the rejection cases need no fixture key."""
    e = int.from_bytes(hashlib.sha256(message).digest(), "big")
    while True:
        k = secrets.randbelow(N - 1) + 1
        r = _mul(k, G)[0] % N
        s = pow(k, -1, N) * (e + r * d) % N
        if r and s:
            return r, s


# ---- encodings ----
def _b64u_decode(text: object, *, code: int = REJECTED) -> bytes:
    if not isinstance(text, str) or re.fullmatch(r"[A-Za-z0-9_-]+", text) is None or len(text) % 4 == 1:
        raise Outcome(code, "signature/key field is not unpadded base64url")
    data = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    if _b64u(data) != text:
        raise Outcome(code, "signature/key field is not canonical base64url")
    return data


def _b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def jcs(value) -> str:
    """RFC 8785 for objects with string keys, strings and integers; anything else is refused."""
    if isinstance(value, bool) or value is None or isinstance(value, float):
        raise Outcome(REJECTED, f"value kind not allowed in a receipt: {type(value).__name__}")
    if isinstance(value, int):
        return str(value)
    if isinstance(value, str):
        # json.dumps with ensure_ascii=False escapes exactly ", \\, and control characters (lower-case
        # \\u00xx, short forms for \\b\\f\\n\\r\\t), which is ECMAScript JSON.stringify / RFC 8785.
        return json.dumps(value, ensure_ascii=False)
    if isinstance(value, dict):
        if not all(isinstance(k, str) for k in value):
            raise Outcome(REJECTED, "object keys must be strings")
        # RFC 8785 sorts by UTF-16 code units; for the ASCII keys a receipt uses that is str order.
        keys = sorted(value, key=lambda k: k.encode("utf-16-be"))
        return "{" + ",".join(json.dumps(k, ensure_ascii=False) + ":" + jcs(value[k]) for k in keys) + "}"
    raise Outcome(REJECTED, f"value kind not allowed in a receipt: {type(value).__name__}")


def _public_key(jwk: dict):
    if jwk.get("kty") != "EC" or jwk.get("crv") != "P-256":
        raise Outcome(UNVERIFIABLE, f"key {jwk.get('kid')} is not an EC P-256 key")
    x_raw = _b64u_decode(jwk.get("x"), code=UNVERIFIABLE)
    y_raw = _b64u_decode(jwk.get("y"), code=UNVERIFIABLE)
    if len(x_raw) != 32 or len(y_raw) != 32:
        raise Outcome(UNVERIFIABLE, "P-256 coordinates must be 32 bytes each")
    x, y = int.from_bytes(x_raw, "big"), int.from_bytes(y_raw, "big")
    if not _on_curve((x, y)):
        raise Outcome(UNVERIFIABLE, f"key {jwk.get('kid')} is not a point on P-256")
    return x, y


UTC_TIMESTAMP = re.compile(
    r"([0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9])"
    r"(?:\.([0-9]{1,9}))?Z"
)


def _timestamp_key(value: object) -> tuple[datetime.datetime, int]:
    match = UTC_TIMESTAMP.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        raise ValueError("expected a UTC timestamp with up to nine fractional digits")
    seconds, fraction = match.groups()
    return datetime.datetime.fromisoformat(seconds), int((fraction or "").ljust(9, "0"))


# ---- verification ----
def verify(receipt: dict, keys: dict) -> str:
    if not isinstance(receipt, dict):
        raise Outcome(UNVERIFIABLE, "receipt is not a JSON object")
    if receipt.get("v") == VERSION_V2:
        return _verify_v2(receipt, keys)
    if "signature" not in receipt:
        raise Outcome(UNVERIFIABLE, "receipt carries no signature")
    body = {k: v for k, v in receipt.items() if k != "signature"}
    if body.get("type") != TYPE or body.get("v") != VERSION or body.get("alg") != ALG:
        raise Outcome(REJECTED, "type, version or alg is not openbank.mcp.proposal.receipt v1 ES256")
    kid = body.get("kid")
    if not isinstance(kid, str) or not kid:
        raise Outcome(REJECTED, "receipt kid must be a non-empty string")
    jwk = _key_in_window(keys, kid, body.get("approvedAt"))
    _check_es256(receipt["signature"], jwk, PREFIX + jcs(body).encode("utf-8"))
    return f"VERIFIED receipt {body.get('receiptId')} for proposal {body.get('proposalId')} (kid {jwk['kid']})"


def _verify_v2(receipt: dict, keys: dict) -> str:
    if "signature" not in receipt or "pqSignature" not in receipt:
        raise Outcome(UNVERIFIABLE, "v2 receipt lacks signature or pqSignature")
    body = {k: v for k, v in receipt.items() if k not in ("signature", "pqSignature")}
    if body.get("type") != TYPE or body.get("alg") != ALG_V2:
        raise Outcome(REJECTED, "type or alg is not openbank.mcp.proposal.receipt v2 ES256+ML-DSA-87")
    kid, pq_kid = body.get("kid"), body.get("pqKid")
    if not isinstance(kid, str) or not kid or not isinstance(pq_kid, str) or not pq_kid or kid == pq_kid:
        raise Outcome(REJECTED, "receipt kid and pqKid must be distinct non-empty strings")
    jwk = _key_in_window(keys, kid, body.get("approvedAt"))
    pq_jwk = _key_in_window(keys, pq_kid, body.get("approvedAt"))
    if jwk.get("alg") != ALG:
        raise Outcome(UNVERIFIABLE, f"key {kid} is not declared alg ES256")
    if pq_jwk.get("kty") != "AKP" or pq_jwk.get("alg") != PQ_ALG:
        raise Outcome(UNVERIFIABLE, f"key {pq_kid} is not declared kty AKP, alg ML-DSA-87")
    pq_pub = _b64u_decode(pq_jwk.get("pub"), code=UNVERIFIABLE)
    if len(pq_pub) != ML_DSA_87_PUBLIC_KEY_BYTES:
        raise Outcome(UNVERIFIABLE, f"key {pq_kid} is not a {ML_DSA_87_PUBLIC_KEY_BYTES}-byte ML-DSA-87 key")
    pq_sig = _b64u_decode(receipt["pqSignature"])
    if len(pq_sig) != ML_DSA_87_SIGNATURE_BYTES:
        raise Outcome(REJECTED, f"pqSignature is not a {ML_DSA_87_SIGNATURE_BYTES}-byte ML-DSA-87 signature")
    message = PREFIX_V2 + jcs(body).encode("utf-8")
    # The classical half first: a bad ES256 signature is REJECTED whether or not ML-DSA is available.
    _check_es256(receipt["signature"], jwk, message)
    who = f"receipt {body.get('receiptId')} for proposal {body.get('proposalId')} (kid {kid}, pqKid {pq_kid})"
    mldsa = _mldsa_provider()
    if mldsa is None:
        raise Outcome(PARTIALLY_VERIFIED, f"ES256 verifies for {who}; ML-DSA-87 NOT checked: no ML-DSA "
                                          "library here (pip install 'cryptography>=48')")
    public_key_class, invalid_signature = mldsa
    try:
        public_key_class.from_public_bytes(pq_pub).verify(pq_sig, message)
    except ValueError as error:
        raise Outcome(UNVERIFIABLE, f"key {pq_kid} is not a valid ML-DSA-87 public key") from error
    except invalid_signature as error:
        raise Outcome(REJECTED, "pqSignature does not verify over the domain-separated JCS body") from error
    return f"VERIFIED {who} (ES256 + ML-DSA-87)"


def _key_in_window(keys: dict, kid: str, approved: object) -> dict:
    key_entries = keys.get("keys") if isinstance(keys, dict) else None
    if not isinstance(key_entries, list):
        raise Outcome(UNVERIFIABLE, "key set must contain a keys array")
    by_kid = {}
    for entry in key_entries:
        entry_kid = entry.get("kid") if isinstance(entry, dict) else None
        if not isinstance(entry_kid, str) or not entry_kid or entry_kid in by_kid:
            raise Outcome(UNVERIFIABLE, "key set contains a missing, invalid or duplicate kid")
        by_kid[entry_kid] = entry
    jwk = by_kid.get(kid)
    if jwk is None:
        raise Outcome(UNVERIFIABLE, f"kid {kid!r} is not in the key set")
    try:
        approval_time = _timestamp_key(approved)
    except ValueError as error:
        raise Outcome(REJECTED, "approvedAt is not a valid UTC timestamp") from error
    try:
        not_before = _timestamp_key(jwk.get("notBefore"))
        not_after = _timestamp_key(jwk.get("notAfter"))
    except ValueError as error:
        raise Outcome(UNVERIFIABLE, f"key {jwk['kid']} has an invalid validity timestamp") from error
    if not_before >= not_after:
        raise Outcome(UNVERIFIABLE, f"key {jwk['kid']} has an empty validity window")
    if not (not_before <= approval_time < not_after):
        raise Outcome(REJECTED, f"approvedAt {approved} is outside key {jwk['kid']}'s validity window")
    return jwk


def _check_es256(signature: object, jwk: dict, message: bytes) -> None:
    raw = _b64u_decode(signature)
    if len(raw) != 64:
        raise Outcome(REJECTED, "signature is not a 64-byte JOSE r||s value (DER is not accepted)")
    r, s = int.from_bytes(raw[:32], "big"), int.from_bytes(raw[32:], "big")
    if not _ecdsa_verify(_public_key(jwk), message, r, s):
        raise Outcome(REJECTED, "signature does not verify over the domain-separated JCS body")


def _read_json(path: str, duplicate_code: int):
    def unique_members(pairs):
        value = {}
        for key, member in pairs:
            if key in value:
                raise Outcome(duplicate_code, "JSON object contains duplicate members")
            value[key] = member
        return value

    return json.loads(pathlib.Path(path).read_text(encoding="utf-8"), object_pairs_hook=unique_members)


def _run(receipt_path: str, keys_path: str) -> int:
    try:
        receipt = _read_json(receipt_path, REJECTED)
        keys = _read_json(keys_path, UNVERIFIABLE)
        print(verify(receipt, keys))
        return VERIFIED
    except Outcome as o:
        label = {REJECTED: "REJECTED: ", UNVERIFIABLE: "UNVERIFIABLE: ",
                 PARTIALLY_VERIFIED: "PARTIALLY VERIFIED (classical only): "}[o.code]
        print(label + o.reason)
        return o.code
    except (OSError, ValueError) as e:
        print(f"UNVERIFIABLE: cannot read input ({type(e).__name__})")
        return UNVERIFIABLE


# ---- self-test: the committed ADR-0401 vector plus generated rejection cases ----
VECTOR = pathlib.Path(__file__).resolve().parents[2] / "openbank-contracts/openbank-delegation-service/receipt-test-vector"
VECTOR_V2 = VECTOR.with_name("receipt-test-vector-v2")


def _sign_receipt(body: dict, d: int, prefix: bytes = PREFIX, der: bool = False) -> dict:
    r, s = _ecdsa_sign(d, prefix + jcs(body).encode("utf-8"))
    if der:
        def integer(v: int) -> bytes:
            b = v.to_bytes((v.bit_length() + 8) // 8, "big")
            return b"\x02" + bytes([len(b)]) + b
        seq = integer(r) + integer(s)
        sig = _b64u(b"\x30" + bytes([len(seq)]) + seq)
    else:
        sig = _b64u(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    return {**body, "signature": sig}


def self_test() -> int:
    receipt = json.loads((VECTOR / "receipt.json").read_text())
    tampered = json.loads((VECTOR / "receipt.tampered.json").read_text())
    keys = json.loads((VECTOR / "receipt-keys.json").read_text())
    signing_input = bytes.fromhex((VECTOR / "signing-input.txt").read_text().strip())

    d = secrets.randbelow(N - 1) + 1
    qx, qy = _mul(d, G)
    own_kid = "self-test"
    own_keys = {"keys": [{"kty": "EC", "crv": "P-256", "kid": own_kid, "alg": "ES256",
                          "x": _b64u(qx.to_bytes(32, "big")), "y": _b64u(qy.to_bytes(32, "big")),
                          "notBefore": "2026-01-01T00:00:00Z", "notAfter": "2027-01-01T00:00:00Z"}]}
    body = {k: v for k, v in receipt.items() if k != "signature"} | {"kid": own_kid}
    good_own = _sign_receipt(body, d)
    foreign = secrets.randbelow(N - 1) + 1

    receipt2 = json.loads((VECTOR_V2 / "receipt.json").read_text())
    pq_tampered = json.loads((VECTOR_V2 / "receipt.pq-tampered.json").read_text())
    keys2 = json.loads((VECTOR_V2 / "receipt-keys.json").read_text())
    signing_input2 = bytes.fromhex((VECTOR_V2 / "signing-input.txt").read_text().strip())
    body2 = {k: v for k, v in receipt2.items() if k not in ("signature", "pqSignature")}
    # The genuine ML-DSA half, with an ES256 half re-made by a key the receipt's kid does not hold.
    es_forged2 = _sign_receipt(body2, d, prefix=PREFIX_V2) | {"pqSignature": receipt2["pqSignature"]}
    no_mldsa = ("simulate: no ML-DSA library", None)
    mldsa_present = _load_mldsa() is not None

    cases = [
        ("the committed ADR-0401 vector verifies", receipt, keys, VERIFIED),
        ("the vector's JCS + prefix equals its committed signing input", None, None, None),
        ("a receipt signed by a freshly generated key verifies", good_own, own_keys, VERIFIED),
        ("the committed tampered vector is rejected", tampered, keys, REJECTED),
        ("one changed field is rejected", {**good_own, "mcpClientId": "other"}, own_keys, REJECTED),
        ("a signature from a foreign key is rejected", _sign_receipt(body, foreign), own_keys, REJECTED),
        ("a signature without the domain prefix is rejected",
         _sign_receipt(body, d, prefix=b""), own_keys, REJECTED),
        ("a DER-encoded signature is rejected", _sign_receipt(body, d, der=True), own_keys, REJECTED),
        ("approvedAt outside the key window is rejected",
         _sign_receipt(body | {"approvedAt": "2027-06-01T00:00:00Z"}, d), own_keys, REJECTED),
        ("the first nanosecond after an integral lower bound is accepted",
         _sign_receipt(body | {"approvedAt": "2026-01-01T00:00:00.000000001Z"}, d), own_keys, VERIFIED),
        ("a fractional instant after the integral upper bound is rejected",
         _sign_receipt(body | {"approvedAt": "2027-01-01T00:00:00.000000001Z"}, d), own_keys, REJECTED),
        ("the integral upper bound itself is rejected",
         _sign_receipt(body | {"approvedAt": "2027-01-01T00:00:00Z"}, d), own_keys, REJECTED),
        ("a signed invalid calendar date is rejected",
         _sign_receipt(body | {"approvedAt": "2026-02-30T00:00:00Z"}, d), own_keys, REJECTED),
        ("an out-of-range hour is rejected even when signed",
         _sign_receipt(body | {"approvedAt": "2026-12-01T24:00:00Z"}, d), own_keys, REJECTED),
        ("a malformed key validity timestamp is unverifiable", good_own,
         {"keys": [own_keys["keys"][0] | {"notAfter": "2027-02-30T00:00:00Z"}]}, UNVERIFIABLE),
        ("a wrong type is rejected", _sign_receipt(body | {"type": "x"}, d), own_keys, REJECTED),
        ("an unknown kid is UNVERIFIABLE, not rejected and not verified",
         _sign_receipt(body | {"kid": "nobody"}, d), own_keys, UNVERIFIABLE),
        ("a missing signature is UNVERIFIABLE, never success", body, own_keys, UNVERIFIABLE),
        ("a non-string receipt kid is rejected", good_own | {"kid": []}, own_keys, REJECTED),
        ("a non-object key set is unverifiable", good_own, [], UNVERIFIABLE),
        ("a missing public coordinate is unverifiable", good_own,
         {"keys": [{k: v for k, v in own_keys["keys"][0].items() if k != "x"}]}, UNVERIFIABLE),
        ("a duplicate kid is unverifiable", good_own, {"keys": own_keys["keys"] * 2}, UNVERIFIABLE),
        ("a signature with a non-base64url character is rejected",
         good_own | {"signature": good_own["signature"] + "!"}, own_keys, REJECTED),
        # ---- ADR-0403 receipt v2 (ES256 + ML-DSA-87) ----
        ("v2: the vector's JCS + v2 prefix equals its committed signing input", "v2-input", None, None),
        ("v2: the dual-signed vector verifies (ML-DSA library present)", receipt2, keys2,
         VERIFIED if mldsa_present else "skip"),
        ("v2: ES256-valid with a tampered ML-DSA half is REJECTED", pq_tampered, keys2,
         REJECTED if mldsa_present else "skip"),
        ("v2: no ML-DSA library => PARTIALLY VERIFIED, never VERIFIED", (receipt2, no_mldsa), keys2,
         PARTIALLY_VERIFIED),
        ("v2: no ML-DSA library and tampered ML-DSA half => still not VERIFIED", (pq_tampered, no_mldsa), keys2,
         PARTIALLY_VERIFIED),
        ("v2: a forged ES256 half is REJECTED even without an ML-DSA library", (es_forged2, no_mldsa), keys2,
         REJECTED),
        ("v2: an ES256 half by the wrong key is REJECTED", es_forged2, keys2, REJECTED),
        ("v2: a v2 body relabelled v1 is rejected", receipt2 | {"v": 1}, keys2, REJECTED),
        ("v2: a v2 body stripped of pqSignature and relabelled v1 is rejected",
         {k: v for k, v in receipt2.items() if k != "pqSignature"} | {"v": 1}, keys2, REJECTED),
        ("v2: a v2 receipt without pqSignature is UNVERIFIABLE",
         {k: v for k, v in receipt2.items() if k != "pqSignature"}, keys2, UNVERIFIABLE),
        ("v2: the v1 alg in a v2 body is rejected", receipt2 | {"alg": "ES256"}, keys2, REJECTED),
        ("v2: a truncated pqSignature is rejected",
         receipt2 | {"pqSignature": receipt2["pqSignature"][:-4]}, keys2, REJECTED),
        ("v2: a pqKid whose entry is not ML-DSA-87 is UNVERIFIABLE", receipt2,
         {"keys": [keys2["keys"][0], keys2["keys"][1] | {"alg": "ML-DSA-65"}]}, UNVERIFIABLE),
        ("v2: an ES256 key used as pqKid is rejected", receipt2 | {"pqKid": receipt2["kid"]}, keys2, REJECTED),
        ("v2: an unknown pqKid is UNVERIFIABLE", receipt2 | {"pqKid": "nobody"}, keys2, UNVERIFIABLE),
        ("v2: a v1 receipt still verifies unchanged next to v2 keys", receipt,
         {"keys": keys["keys"] + [keys2["keys"][1]]}, VERIFIED),
    ]
    failures = 0
    global _mldsa_provider
    for name, rec, ks, expected in cases:
        if rec is None:
            got_input = PREFIX + jcs({k: v for k, v in receipt.items() if k != "signature"}).encode()
            ok = got_input == signing_input
            detail = "match" if ok else "differs"
        elif rec == "v2-input":
            ok = PREFIX_V2 + jcs(body2).encode() == signing_input2
            detail = "match" if ok else "differs"
        elif expected == "skip":
            print(f"  [skip] {name} (no ML-DSA library: install cryptography>=48 to run it)")
            continue
        else:
            provider = _mldsa_provider
            if isinstance(rec, tuple):
                rec, (_, simulated) = rec
                _mldsa_provider = lambda: simulated  # noqa: E731 - the simulated absence
            try:
                verify(rec, ks)
                code = VERIFIED
            except Outcome as o:
                code = o.code
            finally:
                _mldsa_provider = provider
            ok = code == expected
            detail = f"exit {code}, expected {expected}"
        print(f"  [{'ok ' if ok else 'BAD'}] {name} ({detail})")
        failures += not ok
    ran = sum(1 for case in cases if case[3] != "skip")
    print(f"SUBJECTS={ran}  # acceptance, rejection, UNVERIFIABLE and PARTIALLY VERIFIED cases")
    return 1 if failures else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("receipt", nargs="?")
    parser.add_argument("--keys")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if not args.receipt or not args.keys:
        parser.error("RECEIPT and --keys are required")
    return _run(args.receipt, args.keys)


if __name__ == "__main__":
    sys.exit(main())
