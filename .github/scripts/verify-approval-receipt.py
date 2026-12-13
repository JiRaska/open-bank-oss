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
  * the signed body keeps every v1 field, with `v` = 2, `alg` = "ES256" and `kid` naming a FRESH
    ES256 key, and adds `mlDsaAlg` = "ML-DSA-87" and `mlDsaKid` (!= `kid`) naming the ML-DSA key;
    distinct kids MUST NOT carry the same EC public key, because that would bypass the downgrade guard;
  * the envelope keeps `signature` and adds `mlDsaSignature`;
  * signing input = b"openbank.mcp.proposal.receipt.v2" + b"\\x00" + JCS(receipt without
    "signature" and without "mlDsaSignature"); BOTH signatures are over these same bytes, and the
    whole signing input is at most 4096 bytes (RAW ML-DSA only, never EXTERNAL_MU);
  * `signature` is ES256, JOSE r||s (64 bytes), base64url without padding;
  * `mlDsaSignature` is ML-DSA-87 (FIPS 204, pure, empty context), the raw 4627-byte signature,
    base64url without padding;
  * key set: the `kid` entry is {"kty":"EC","crv":"P-256","alg":"ES256","receiptVersion":2,x,y,...};
    the `mlDsaKid` entry is {"alg":"ML-DSA-87","use":"sig","publicKey":<raw 2592-byte public key,
    base64url>,...}; each carries its own notBefore/notAfter and `approvedAt` must lie in BOTH;
  * REJECTED, never anything milder: a missing `mlDsaAlg`, `mlDsaKid`, `signature` or
    `mlDsaSignature`; another alg or mlDsaAlg; `mlDsaKid` == `kid`; a key entry whose alg does
    not match the role it is resolved for; an ES256 entry without receiptVersion 2; a wrong
    signature or key length; a signing input over 4096 bytes.
  Cutover is by KEY: the key set publishes a top-level `v2CutoverAt`, REQUIRED as soon as any
  entry carries receiptVersion 2. A v1 receipt verifies only under an unmarked ES256 key whose
  notAfter <= v2CutoverAt, and only if its approvedAt < v2CutoverAt. A key set with a
  receiptVersion-2 key and no v2CutoverAt REJECTS every v1 receipt (fail closed). A v1 check
  never accepts a v2 body (`v` and the algorithms are signed), and a v2 body is never checked
  as v1 (the domain differs).

ES256 is checked with the standard library alone, always. ML-DSA-87 is checked only when the
`cryptography` package has a working ML-DSA-87 backend (ADR-0403 D4): 47.0.0 provides it only on
AWS-LC/BoringSSL builds, 48.0.0 or newer also on OpenSSL >= 3.5. The capability probe below is
authoritative, not the version number. FIPS 204 is NOT implemented here, so without a backend
nothing about the ML-DSA key or signature beyond its length is checked: even an all-zero
2592-byte public key then yields PARTIALLY VERIFIED (exit 3), never VERIFIED.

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
import contextlib
import datetime
import hashlib
import io
import json
import pathlib
import re
import secrets
import sys
import tempfile

PREFIX = b"openbank.mcp.proposal.receipt.v1\x00"
PREFIX_V2 = b"openbank.mcp.proposal.receipt.v2\x00"
TYPE, VERSION, ALG = "openbank.mcp.proposal.receipt", 1, "ES256"
VERSION_V2, ALG_V2, PQ_ALG = 2, "ES256+ML-DSA-87", "ML-DSA-87"
ML_DSA_87_SIGNATURE_BYTES, ML_DSA_87_PUBLIC_KEY_BYTES, MAX_V2_SIGNING_INPUT = 4627, 2592, 4096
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


MAX_JCS_DEPTH, DEFAULT_MAX_JCS_CHARS = 64, 65_536


def _jcs_string(value: str) -> str:
    # json.loads accepts escaped lone surrogates. They are malformed Unicode, not environment errors.
    if any(0xD800 <= ord(char) <= 0xDFFF for char in value):
        raise Outcome(REJECTED, "JCS string has a lone surrogate")
    # json.dumps with ensure_ascii=False escapes exactly ", \\, and control characters (lower-case
    # \\u00xx, short forms for \\b\\f\\n\\r\\t), which is ECMAScript JSON.stringify / RFC 8785.
    return json.dumps(value, ensure_ascii=False)


def jcs(value, *, max_chars: int = DEFAULT_MAX_JCS_CHARS) -> str:
    """Bounded RFC 8785 for receipt value kinds; malformed Unicode and depth are REJECTED."""
    if not isinstance(max_chars, int) or isinstance(max_chars, bool) or max_chars < 0:
        raise ValueError("JCS output bound must be a non-negative integer")
    output = []
    output_chars = 0

    def append(text: str) -> None:
        nonlocal output_chars
        if output_chars + len(text) > max_chars:
            raise Outcome(REJECTED, f"JCS output exceeds {max_chars} characters")
        output.append(text)
        output_chars += len(text)

    def write(member, depth: int) -> None:
        if depth > MAX_JCS_DEPTH:
            raise Outcome(REJECTED, f"JCS nesting exceeds {MAX_JCS_DEPTH} levels")
        if isinstance(member, bool) or member is None or isinstance(member, float):
            raise Outcome(REJECTED, f"value kind not allowed in a receipt: {type(member).__name__}")
        if isinstance(member, int):
            append(str(member))
        elif isinstance(member, str):
            append(_jcs_string(member))
        elif isinstance(member, dict):
            if not all(isinstance(key, str) for key in member):
                raise Outcome(REJECTED, "object keys must be strings")
            # Validate before UTF-16 sorting, which otherwise raises UnicodeEncodeError.
            for key in member:
                _jcs_string(key)
            keys = sorted(member, key=lambda key: key.encode("utf-16-be"))
            append("{")
            for index, key in enumerate(keys):
                if index:
                    append(",")
                append(_jcs_string(key) + ":")
                write(member[key], depth + 1)
            append("}")
        else:
            raise Outcome(REJECTED, f"value kind not allowed in a receipt: {type(member).__name__}")

    try:
        write(value, 0)
    except RecursionError as error:
        raise Outcome(REJECTED, "JCS nesting exceeds the interpreter recursion limit") from error
    return "".join(output)


def _validate_json_unicode(value) -> None:
    """Reject lone surrogates anywhere in either public input, including key-set extension data."""
    if isinstance(value, str):
        _jcs_string(value)
    elif isinstance(value, dict):
        for key, member in value.items():
            if isinstance(key, str):
                _jcs_string(key)
            _validate_json_unicode(member)
    elif isinstance(value, list):
        for member in value:
            _validate_json_unicode(member)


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
    try:
        _validate_json_unicode(receipt)
        _validate_json_unicode(keys)
        return _verify(receipt, keys)
    except RecursionError as error:
        raise Outcome(REJECTED, "input nesting exceeds the interpreter recursion limit") from error


def _verify(receipt: dict, keys: dict) -> str:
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
    # Prefix match, as the Kotlin verifier (`startsWith("mlDsa")`): any ML-DSA-shaped field marks v2.
    if any(isinstance(field, str) and field.startswith("mlDsa") for field in body):
        raise Outcome(REJECTED, "a v1 receipt carries no ML-DSA fields")
    jwk = _key_in_window(keys, kid, body.get("approvedAt"))
    if jwk.get("alg") != ALG or jwk.get("kty") != "EC":
        raise Outcome(REJECTED, f"key {kid} is not an ES256 key")
    # Downgrade guard (ADR-0403), cutover by KEY: a key published for v2 never signs v1, or whoever
    # can forge ES256 alone strips mlDsaSignature, relabels the body v1 and re-signs it.
    if "receiptVersion" in jwk:
        raise Outcome(REJECTED, f"key {kid} is marked receiptVersion {jwk['receiptVersion']!r}: it never signs v1")
    marked = any(isinstance(e, dict) and "receiptVersion" in e for e in keys["keys"])
    cutover = keys.get("v2CutoverAt")
    if cutover is None:
        if marked:
            # Fail closed: the set publishes v2 keys but no instant bounding ES256-only evidence,
            # so no v1 receipt from it can be told apart from a post-cutover downgrade. REJECTED
            # (not UNVERIFIABLE) because the published set itself says v1 is no longer trustworthy.
            raise Outcome(REJECTED, "key set has a receiptVersion-2 key but publishes no v2CutoverAt")
    else:
        try:
            cut = _timestamp_key(cutover)
            ends_after = _timestamp_key(jwk.get("notAfter")) > cut
        except ValueError as error:
            raise Outcome(UNVERIFIABLE, "key set v2CutoverAt is not a valid UTC timestamp") from error
        if ends_after:
            raise Outcome(REJECTED, f"key {kid} is valid past the v2 cutover: it cannot sign v1")
        if _timestamp_key(body.get("approvedAt")) >= cut:
            raise Outcome(REJECTED, "a v1 receipt approved at or after v2CutoverAt is not accepted")
    _check_es256(receipt["signature"], jwk, PREFIX + jcs(body).encode("utf-8"))
    return f"VERIFIED receipt {body.get('receiptId')} for proposal {body.get('proposalId')} (kid {jwk['kid']})"


UUID_TEXT = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
SHA256_TEXT = re.compile(r"[0-9a-fA-F]{64}")


def _validate_v2_statement(body: dict) -> None:
    """ADR-0403 D2 keeps every ADR-0401 D1 field; signatures cannot repair a missing statement."""
    for field in ("receiptId", "proposalId", "grantId"):
        if not isinstance(body.get(field), str) or UUID_TEXT.fullmatch(body[field]) is None:
            raise Outcome(REJECTED, f"malformed v2 receipt: {field} must be a UUID string")
    for field in ("payloadSha256",):
        if not isinstance(body.get(field), str) or SHA256_TEXT.fullmatch(body[field]) is None:
            raise Outcome(REJECTED, f"malformed v2 receipt: {field} must be a 64-hex SHA-256")
    if not isinstance(body.get("mcpClientId"), str) or not body["mcpClientId"]:
        raise Outcome(REJECTED, "malformed v2 receipt: mcpClientId must be a non-empty string")
    if not isinstance(body.get("approvedAt"), str):
        raise Outcome(REJECTED, "malformed v2 receipt: approvedAt must be a UTC timestamp string")
    audit = body.get("auditRef")
    if not isinstance(audit, dict):
        raise Outcome(REJECTED, "malformed v2 receipt: auditRef must be an object")
    if not isinstance(audit.get("producer"), str) or not audit["producer"]:
        raise Outcome(REJECTED, "malformed v2 receipt: auditRef.producer must be a non-empty string")
    if not isinstance(audit.get("seq"), int) or isinstance(audit["seq"], bool) or audit["seq"] <= 0:
        raise Outcome(REJECTED, "malformed v2 receipt: auditRef.seq must be a positive integer")
    if not isinstance(audit.get("hash"), str) or SHA256_TEXT.fullmatch(audit["hash"]) is None:
        raise Outcome(REJECTED, "malformed v2 receipt: auditRef.hash must be a 64-hex SHA-256")


def _verify_v2(receipt: dict, keys: dict) -> str:
    missing = [f for f in ("signature", "mlDsaSignature", "mlDsaAlg", "mlDsaKid") if f not in receipt]
    if missing:
        raise Outcome(REJECTED, f"malformed v2 receipt: missing {', '.join(missing)}")
    body = {k: v for k, v in receipt.items() if k not in ("signature", "mlDsaSignature")}
    if body.get("type") != TYPE or body.get("alg") != ALG or body.get("mlDsaAlg") != PQ_ALG:
        raise Outcome(REJECTED, "type, alg or mlDsaAlg is not openbank.mcp.proposal.receipt v2 ES256 + ML-DSA-87")
    kid, ml_kid = body.get("kid"), body.get("mlDsaKid")
    if not isinstance(kid, str) or not kid or not isinstance(ml_kid, str) or not ml_kid or kid == ml_kid:
        raise Outcome(REJECTED, "receipt kid and mlDsaKid must be distinct non-empty strings")
    _validate_v2_statement(body)
    message = PREFIX_V2 + jcs(body, max_chars=MAX_V2_SIGNING_INPUT - len(PREFIX_V2)).encode("utf-8")
    if len(message) > MAX_V2_SIGNING_INPUT:
        raise Outcome(REJECTED, f"v2 signing input is {len(message)} bytes, over the {MAX_V2_SIGNING_INPUT}-byte RAW cap")
    jwk = _key_in_window(keys, kid, body.get("approvedAt"))
    ml_jwk = _key_in_window(keys, ml_kid, body.get("approvedAt"))
    if jwk.get("alg") != ALG or jwk.get("kty") != "EC":
        raise Outcome(REJECTED, f"key {kid} is not an ES256 key")
    if jwk.get("receiptVersion") != VERSION_V2:
        raise Outcome(REJECTED, f"key {kid} is not published for v2 (receiptVersion 2)")
    if ml_jwk.get("alg") != PQ_ALG or ml_jwk.get("use") != "sig" or "kty" in ml_jwk:
        raise Outcome(REJECTED, f"key {ml_kid} is not an ML-DSA-87 signing key")
    ml_pub = _b64u_decode(ml_jwk.get("publicKey"))
    if len(ml_pub) != ML_DSA_87_PUBLIC_KEY_BYTES:
        raise Outcome(REJECTED, f"key {ml_kid} is not a {ML_DSA_87_PUBLIC_KEY_BYTES}-byte ML-DSA-87 key")
    ml_sig = _b64u_decode(receipt["mlDsaSignature"])
    if len(ml_sig) != ML_DSA_87_SIGNATURE_BYTES:
        raise Outcome(REJECTED, f"mlDsaSignature is not a {ML_DSA_87_SIGNATURE_BYTES}-byte ML-DSA-87 signature")
    # The classical half first: a bad ES256 signature is REJECTED whether or not ML-DSA is available.
    _check_es256(receipt["signature"], jwk, message)
    who = f"receipt {body.get('receiptId')} for proposal {body.get('proposalId')} (kid {kid}, mlDsaKid {ml_kid})"
    mldsa = _mldsa_provider()
    if mldsa is None:
        raise Outcome(PARTIALLY_VERIFIED, f"ES256 verifies for {who}; ML-DSA-87 NOT checked: no ML-DSA "
                                          "backend here (see ADR-0403 D4: cryptography 47 on AWS-LC/BoringSSL, 48+ on OpenSSL 3.5+)")
    public_key_class, invalid_signature = mldsa
    try:
        public_key_class.from_public_bytes(ml_pub).verify(ml_sig, message)
    except ValueError as error:
        raise Outcome(REJECTED, f"key {ml_kid} is not a valid ML-DSA-87 public key") from error
    except invalid_signature as error:
        raise Outcome(REJECTED, "mlDsaSignature does not verify over the domain-separated JCS body") from error
    return f"VERIFIED {who} (ES256 + ML-DSA-87)"


def _key_in_window(keys: dict, kid: str, approved: object) -> dict:
    key_entries = keys.get("keys") if isinstance(keys, dict) else None
    if not isinstance(key_entries, list):
        raise Outcome(UNVERIFIABLE, "key set must contain a keys array")
    by_kid = {}
    seen_ec_keys = {}
    for entry in key_entries:
        entry_kid = entry.get("kid") if isinstance(entry, dict) else None
        if not isinstance(entry_kid, str) or not entry_kid or entry_kid in by_kid:
            raise Outcome(UNVERIFIABLE, "key set contains a missing, invalid or duplicate kid")
        by_kid[entry_kid] = entry
        # A fresh kid is not a fresh key. Reusing ES256 material under a legacy kid would let an
        # ES256 forger rename a stripped v2 receipt back to that legacy kid and bypass the cutover.
        if entry.get("kty") == "EC" and entry.get("crv") == "P-256":
            try:
                ec_identity = _public_key(entry)
            except Outcome:
                continue  # The selected key is checked strictly below; unrelated bad entries stay inert.
            if ec_identity in seen_ec_keys:
                raise Outcome(UNVERIFIABLE, "key set reuses one EC public key under distinct kids")
            seen_ec_keys[ec_identity] = entry_kid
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

    try:
        return json.loads(pathlib.Path(path).read_text(encoding="utf-8"), object_pairs_hook=unique_members)
    except RecursionError as error:
        raise Outcome(REJECTED, "JSON nesting exceeds the interpreter recursion limit") from error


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


def _drop(mapping: dict, field: str) -> dict:
    return {k: v for k, v in mapping.items() if k != field}


def _cli_surrogate_subject(receipt: dict, keys: dict) -> bool:
    """Exercise the real CLI adapter, not just verify(), for high and low lone surrogates."""
    with tempfile.TemporaryDirectory() as directory:
        receipt_path, keys_path = pathlib.Path(directory, "receipt.json"), pathlib.Path(directory, "keys.json")
        for surrogate in ("\ud800", "\udc00"):
            for malformed_receipt in (receipt | {"mcpClientId": surrogate}, receipt | {surrogate: "member-name"}):
                receipt_path.write_text(json.dumps(malformed_receipt), encoding="utf-8")
                keys_path.write_text(json.dumps(keys), encoding="utf-8")
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    code = _run(str(receipt_path), str(keys_path))
                if code != REJECTED or not output.getvalue().startswith("REJECTED: "):
                    return False
            receipt_path.write_text(json.dumps(receipt), encoding="utf-8")
            for malformed_keys in (keys | {"note": surrogate}, keys | {surrogate: "member-name"}):
                keys_path.write_text(json.dumps(malformed_keys), encoding="utf-8")
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    code = _run(str(receipt_path), str(keys_path))
                if code != REJECTED or not output.getvalue().startswith("REJECTED: "):
                    return False
    return True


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
    ml_tampered = json.loads((VECTOR_V2 / "receipt.ml-dsa-tampered.json").read_text())
    keys2 = json.loads((VECTOR_V2 / "receipt-keys.json").read_text())
    signing_input2 = bytes.fromhex((VECTOR_V2 / "signing-input.txt").read_text().strip())
    body2 = {k: v for k, v in receipt2.items() if k not in ("signature", "mlDsaSignature")}
    es2, ml2 = keys2["keys"]
    # The attacker who can forge ES256 is simulated by holding the private key behind the v2 kid.
    forged_keys2 = {"keys": [own_keys["keys"][0] | {"kid": es2["kid"], "receiptVersion": 2}, ml2]}
    resign2 = lambda b: _sign_receipt(b, d, prefix=PREFIX_V2) | {"mlDsaSignature": receipt2["mlDsaSignature"]}  # noqa: E731
    es_forged2 = resign2(body2)
    # Downgrade: drop the ML-DSA half, relabel v1, re-sign under the SAME v2 kid.
    downgraded = _sign_receipt({k: v for k, v in body2.items() if k not in ("mlDsaAlg", "mlDsaKid")} | {"v": 1}, d)
    legacy = own_keys["keys"][0] | {"kid": es2["kid"]}            # unmarked, notAfter 2027-01-01
    legacy_keys = {"keys": [legacy], "v2CutoverAt": "2027-01-01T00:00:00Z"}
    other_x, other_y = _mul(secrets.randbelow(N - 1) + 1, G)   # distinct EC key material for the v2 key
    v2_es = own_keys["keys"][0] | {"kid": "v2-es", "receiptVersion": 2,
                                   "x": _b64u(other_x.to_bytes(32, "big")), "y": _b64u(other_y.to_bytes(32, "big"))}
    mixed_no_cutover = {"keys": [legacy | {"notAfter": "2027-12-01T00:00:00Z"}, v2_es, ml2]}
    # 4096 / 4097-byte signing-input boundary: pad mcpClientId to land exactly on each.
    pad = 4096 - len(PREFIX_V2 + jcs(body2).encode()) + len(body2["mcpClientId"])
    at_cap, over_cap = (resign2(body2 | {"mcpClientId": "x" * n}) for n in (pad, pad + 1))
    no_mldsa = ("simulate: ML-DSA backend hidden", None)
    two_byte_cap = "é" * (pad // 2) + "x" * (pad % 2)
    four_byte_cap = "😀" * (pad // 4) + "x" * (pad % 4)
    multibyte_caps = [
        (resign2(body2 | {"mcpClientId": value}), no_mldsa)
        for value in (two_byte_cap, two_byte_cap + "x", four_byte_cap, four_byte_cap + "x")
    ]

    # Fresh signatures over malformed bodies prove schema validation happens before either success mode.
    from cryptography.hazmat.primitives.asymmetric.mldsa import MLDSA87PrivateKey
    ml_private = MLDSA87PrivateKey.generate()
    dual_keys2 = {"keys": [forged_keys2["keys"][0], ml2 | {
        "publicKey": _b64u(ml_private.public_key().public_bytes_raw()),
    }]}
    def dual_resign2(body: dict) -> dict:
        message = PREFIX_V2 + jcs(body).encode("utf-8")
        return _sign_receipt(body, d, prefix=PREFIX_V2) | {
            "mlDsaSignature": _b64u(ml_private.sign(message)),
        }
    required_v1_fields = (
        "receiptId", "proposalId", "payloadSha256", "mcpClientId", "grantId", "approvedAt", "auditRef",
    )
    missing_required_cases = [
        (f"v2: dual-signed body missing {field} is REJECTED{suffix}",
         dual_resign2(_drop(body2, field)) if provider is None else (dual_resign2(_drop(body2, field)), provider),
         dual_keys2, REJECTED)
        for field in required_v1_fields
        for suffix, provider in (("", None), (" with backend hidden", no_mldsa))
    ]
    deep = current = {}
    for _ in range(65):
        current["x"] = {}
        current = current["x"]
    very_deep = current = {}
    for _ in range(1100):
        current["x"] = {}
        current = current["x"]
    at_depth = current = {}
    for _ in range(64):
        current["x"] = {}
        current = current["x"]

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
        ("a v1 receipt with any mlDsa-prefixed field (not only the three v2 names) is rejected",
         _sign_receipt(body | {"mlDsaExtra": "x"}, d), own_keys, REJECTED),
        ("a signature with a non-base64url character is rejected",
         good_own | {"signature": good_own["signature"] + "!"}, own_keys, REJECTED),
        # ---- ADR-0403 receipt v2 (ES256 + ML-DSA-87) ----
        ("v2: an ML-DSA-87 backend is available to this gate (the gate FAILS without one)", "backend", None, None),
        ("v2: the vector's JCS + v2 prefix equals its committed signing input", "v2-input", None, None),
        ("v2: the dual-signed vector verifies", receipt2, keys2, VERIFIED),
        ("v2: ES256-valid with a tampered ML-DSA half is REJECTED", ml_tampered, keys2, REJECTED),
        ("v2: backend hidden => PARTIALLY VERIFIED (exit 3), never VERIFIED", (receipt2, no_mldsa), keys2,
         PARTIALLY_VERIFIED),
        ("v2: backend hidden + forged ES256 half => REJECTED", (es_forged2, no_mldsa), keys2, REJECTED),
        ("v2: an ES256 half by a key the kid does not name is REJECTED", es_forged2, keys2, REJECTED),
        *missing_required_cases,
        ("v1: direct API rejects a high lone surrogate in a receipt value", good_own | {"mcpClientId": "\ud800"},
         own_keys, REJECTED),
        ("v1: direct API rejects a low lone surrogate in a receipt value", good_own | {"mcpClientId": "\udc00"},
         own_keys, REJECTED),
        ("v2: direct API rejects a high lone surrogate in a receipt value", receipt2 | {"mcpClientId": "\ud800"},
         keys2, REJECTED),
        ("v2: direct API rejects a low lone surrogate in a receipt value", receipt2 | {"mcpClientId": "\udc00"},
         keys2, REJECTED),
        ("v1: direct API rejects a high lone surrogate in a receipt member name", good_own | {"\ud800": "x"},
         own_keys, REJECTED),
        ("v1: direct API rejects a low lone surrogate in a receipt member name", good_own | {"\udc00": "x"},
         own_keys, REJECTED),
        ("v2: direct API rejects a high lone surrogate in a receipt member name", receipt2 | {"\ud800": "x"},
         keys2, REJECTED),
        ("v2: direct API rejects a low lone surrogate in a receipt member name", receipt2 | {"\udc00": "x"},
         keys2, REJECTED),
        ("v1: direct API rejects lone surrogates in the key set", good_own, own_keys | {"note": "\ud800"}, REJECTED),
        ("v2: direct API rejects lone surrogates in the key set", receipt2, keys2 | {"note": "\udc00"}, REJECTED),
        ("v1: CLI rejects lone surrogates in receipt and key set", "cli-v1", (good_own, own_keys), REJECTED),
        ("v2: CLI rejects lone surrogates in receipt and key set", "cli-v2", (receipt2, keys2), REJECTED),
        ("JCS: nesting at depth 64 is canonicalized", "depth-ok", at_depth, None),
        ("JCS: nesting beyond depth 64 is REJECTED", "depth-over", deep, REJECTED),
        ("JCS: 1100-level nesting is REJECTED, never an escaped RecursionError", "depth-over", very_deep, REJECTED),
        ("v1: direct API maps 1100-level receipt nesting to REJECTED", good_own | {"x": very_deep}, own_keys, REJECTED),
        ("JCS: caller output bound is enforced", "output-bound", None, REJECTED),
        ("v2: missing mlDsaSignature is REJECTED (malformed)", _drop(receipt2, "mlDsaSignature"), keys2, REJECTED),
        ("v2: missing signature is REJECTED (malformed)", _drop(receipt2, "signature"), keys2, REJECTED),
        ("v2: missing mlDsaAlg is REJECTED", _drop(receipt2, "mlDsaAlg"), keys2, REJECTED),
        ("v2: missing mlDsaKid is REJECTED", _drop(receipt2, "mlDsaKid"), keys2, REJECTED),
        ("v2: missing fields are REJECTED even with the backend hidden",
         (_drop(receipt2, "mlDsaSignature"), no_mldsa), keys2, REJECTED),
        ("v2: alg other than ES256 is REJECTED", receipt2 | {"alg": "ES384"}, keys2, REJECTED),
        ("v2: mlDsaAlg other than ML-DSA-87 is REJECTED", receipt2 | {"mlDsaAlg": "ML-DSA-65"}, keys2, REJECTED),
        ("v2: mlDsaKid equal to kid is REJECTED", receipt2 | {"mlDsaKid": receipt2["kid"]}, keys2, REJECTED),
        ("v2: the EC entry resolved for the ML-DSA check is REJECTED", receipt2 | {"mlDsaKid": es2["kid"], "kid": "x"},
         {"keys": [es2, ml2, own_keys["keys"][0] | {"kid": "x", "receiptVersion": 2}]}, REJECTED),
        ("v2: the ML-DSA entry resolved for the ES256 check is REJECTED", receipt2 | {"kid": ml2["kid"], "mlDsaKid": "y"},
         {"keys": [ml2, ml2 | {"kid": "y"}]}, REJECTED),
        ("v2: an ML-DSA entry declaring ML-DSA-65 is REJECTED", receipt2, {"keys": [es2, ml2 | {"alg": "ML-DSA-65"}]},
         REJECTED),
        ("v2: an ES256 entry without receiptVersion 2 is REJECTED", receipt2, {"keys": [_drop(es2, "receiptVersion"), ml2]},
         REJECTED),
        ("v2: a truncated mlDsaSignature (not 4627 bytes) is REJECTED",
         receipt2 | {"mlDsaSignature": receipt2["mlDsaSignature"][:-4]}, keys2, REJECTED),
        ("v2: a truncated ML-DSA public key (not 2592 bytes) is REJECTED", receipt2,
         {"keys": [es2, ml2 | {"publicKey": ml2["publicKey"][:-4]}]}, REJECTED),
        ("v2: a signing input of exactly 4096 bytes passes the cap (backend hidden => exit 3)",
         (at_cap, no_mldsa), forged_keys2, PARTIALLY_VERIFIED),
        ("v2: a signing input of 4097 bytes is REJECTED (backend hidden, so only the cap decides)",
         (over_cap, no_mldsa), forged_keys2, REJECTED),
        ("v2: the cap counts UTF-8 bytes: 2000 x 'é' (< 4096 chars, > 4096 bytes) is REJECTED",
         (resign2(body2 | {"mcpClientId": "\u00e9" * 2000}), no_mldsa), forged_keys2, REJECTED),
        ("v2: exactly 4096 bytes with two-byte UTF-8 passes the cap", multibyte_caps[0], forged_keys2,
         PARTIALLY_VERIFIED),
        ("v2: 4097 bytes with two-byte UTF-8 is REJECTED", multibyte_caps[1], forged_keys2, REJECTED),
        ("v2: exactly 4096 bytes with four-byte UTF-8 passes the cap", multibyte_caps[2], forged_keys2,
         PARTIALLY_VERIFIED),
        ("v2: 4097 bytes with four-byte UTF-8 is REJECTED", multibyte_caps[3], forged_keys2, REJECTED),
        ("v2: approvedAt outside the ML-DSA key's own window is REJECTED", receipt2,
         {"keys": [es2, ml2 | {"notBefore": "2026-12-03T00:00:00Z"}]}, REJECTED),
        ("v2: an unknown mlDsaKid is UNVERIFIABLE", receipt2 | {"mlDsaKid": "nobody"}, keys2, UNVERIFIABLE),
        ("v2: a v2 body relabelled v1 is REJECTED", _drop(receipt2 | {"v": 1}, "mlDsaSignature"), keys2, REJECTED),
        ("downgrade: v2 re-signed as v1 under the receiptVersion-2 kid is REJECTED", downgraded, forged_keys2,
         REJECTED),
        ("downgrade: v1 under an unmarked key with notAfter beyond v2CutoverAt is REJECTED", downgraded,
         legacy_keys | {"v2CutoverAt": "2026-12-15T00:00:00Z"}, REJECTED),
        ("downgrade: a receiptVersion-2 key present and NO v2CutoverAt rejects every v1 receipt", downgraded,
         mixed_no_cutover, REJECTED),
        ("downgrade: v1 approved at or after v2CutoverAt is REJECTED",
         _sign_receipt({k: v for k, v in downgraded.items() if k != "signature"}
                       | {"approvedAt": "2026-12-20T00:00:00Z"}, d),
         {"keys": [legacy | {"notAfter": "2026-12-31T00:00:00Z"}], "v2CutoverAt": "2026-12-20T00:00:00Z"}, REJECTED),
        ("v1 control: an unmarked key ending at v2CutoverAt, approvedAt before it, verifies",
         downgraded, legacy_keys | {"keys": [legacy, v2_es, ml2]}, VERIFIED),
        ("v1: a key whose alg is not ES256 is REJECTED", receipt, {"keys": [keys["keys"][0] | {"alg": "ML-DSA-87"}]},
         REJECTED),
        ("v1: the committed v1 vector still verifies next to v2 keys and the published cutover", receipt,
         keys2 | {"keys": keys["keys"] + keys2["keys"]}, VERIFIED),
        ("downgrade: the same EC key under legacy and v2 kids is UNVERIFIABLE", downgraded | {"kid": "legacy"},
         {"keys": [own_keys["keys"][0] | {"kid": "legacy"}, own_keys["keys"][0] | {"kid": es2["kid"],
          "receiptVersion": 2}, ml2]}, UNVERIFIABLE),
        ("v2: duplicate EC key material under distinct kids is UNVERIFIABLE", es_forged2,
         {"keys": [own_keys["keys"][0] | {"kid": "legacy"}, *forged_keys2["keys"]]}, UNVERIFIABLE),
    ]
    global _mldsa_provider
    failures = 0
    for name, rec, ks, expected in cases:
        if rec is None:
            got_input = PREFIX + jcs({k: v for k, v in receipt.items() if k != "signature"}).encode()
            ok = got_input == signing_input
            detail = "match" if ok else "differs"
        elif rec == "v2-input":
            ok = PREFIX_V2 + jcs(body2).encode() == signing_input2
            detail = "match" if ok else "differs"
        elif rec == "backend":
            ok = _load_mldsa() is not None
            detail = "present" if ok else "MISSING: pip install --require-hashes -r .github/scripts/receipt-verifier-requirements.txt"
        elif rec in ("cli-v1", "cli-v2"):
            ok = _cli_surrogate_subject(*ks)
            detail = "high/low receipt + key-set outcomes" if ok else "wrong CLI outcome or exit"
        elif rec in ("depth-ok", "depth-over"):
            try:
                jcs(ks)
                code = VERIFIED
            except Outcome as outcome:
                code = outcome.code
            except RecursionError:
                code = -1
            ok = code == (VERIFIED if rec == "depth-ok" else expected)
            detail = f"exit {code}"
        elif rec == "output-bound":
            try:
                jcs({"x": "too large"}, max_chars=4)
                code = VERIFIED
            except Outcome as outcome:
                code = outcome.code
            ok = code == expected
            detail = f"exit {code}"
        else:
            provider = _mldsa_provider
            if isinstance(rec, tuple):
                rec, (_, simulated) = rec
                _mldsa_provider = lambda simulated=simulated: simulated  # noqa: E731 - the simulated absence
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
    print(f"SUBJECTS={len(cases)}  # acceptance, rejection, UNVERIFIABLE and PARTIALLY VERIFIED cases")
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
