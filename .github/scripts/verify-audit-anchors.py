#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# OFFLINE, THIRD-PARTY AUDIT-ANCHOR VERIFIER (ADR-0031 D5, issue #5838).
#
# WHY THIS EXISTS
#   `GET /api/v1/audit/anchors/verify` is audit-service checking its own database with its own
#   signer bean. That is a useful self-check and it is NOT independent verification: the one
#   component whose tampering the anchor exists to detect is the component rendering the verdict.
#   Anyone who can rewrite `audit_entries` can equally serve a hand-written "INTACT".
#
#   This script is the other half. It runs on a laptop with no access to the bank, and takes only:
#     * an anchor export      (public evidence — the signed checkpoints)
#     * a public key in PEM   (public by construction; also obtainable straight from AWS KMS
#                              `GetPublicKey`, which is the point — you need not ask OpenBank)
#     * optionally an entry export, to check the log actually matches what was attested
#   It re-implements the canonical forms from first principles rather than importing the
#   service's own code, so a change to the producer that breaks the contract shows up here as a
#   rejection rather than being silently mirrored.
#
# WHAT IT CAN AND CANNOT ESTABLISH — read this before quoting a green run.
#   CAN:  that each anchor row is exactly what was signed (digest recomputation);
#         that the signature is valid under a key the producer does not hold at rest;
#         that the anchor sequence was not truncated, re-ordered or re-anchored backwards;
#         and, with --entries, that the exported log reproduces the attested chain head.
#   CANNOT: prove an anchor EXISTS for a period. A producer that never captured an anchor, or
#         quietly dropped a range before exporting, presents nothing to reject. Absence of
#         evidence is reported as UNVERIFIABLE (exit 3), never as VERIFIED. Nor is there a
#         trusted time source here: `signedAt` is the producer's own claim. An external
#         timestamping authority / transparency log would close both, and does not exist yet.
#
# OUTCOMES ARE FOUR, NOT TWO. A skipped/absent check must never share a result with a passing
# one (this repo already paid for that with PushResult.skipped(), #4348):
#   0  VERIFIED     every anchor recomputed, signature-valid, sequence sound
#   2  TAMPERED     something was rejected — the message names what
#   3  UNVERIFIABLE nothing to verify, or no key for the recorded key id (HMAC anchors land here:
#                   a shared secret is by definition not third-party verifiable)
#   4  INPUT_ERROR  bad arguments or malformed export
#
# Usage:
#   verify-audit-anchors.py --anchors anchors.json --public-key kms-pub.pem [--entries entries.json]
#   verify-audit-anchors.py --self-test

import argparse
import base64
import datetime as dt
import hashlib
import json
import pathlib
import re
import sys

EXIT_VERIFIED = 0
EXIT_TAMPERED = 2
EXIT_UNVERIFIABLE = 3
EXIT_INPUT_ERROR = 4

GENESIS_HASH = "0" * 64

# The fixed literal LocalHmacAnchorSigner records. Compared exactly: keyId is NOT inside the signed
# digest, so whoever edits the row chooses it, and a fuzzy match would hand them an exemption.
HMAC_KEY_ID = "local-hmac-sha256"
# KMS Sign returns the immutable key ARN. An alias or bare id names the same key to AWS while
# comparing unequal to every pin here, so it is never accepted. Used with fullmatch only.
KMS_KEY_ARN = re.compile(r"arn:aws:kms:[a-z0-9-]+:[0-9]{12}:key/[A-Za-z0-9-]+")


def safe(value) -> str:
    """Render export-derived text so it stays on one line and cannot command the CI runner.

    The output goes to a GitHub Actions log and job summary. A raw newline in a field would start a
    line of its own, such as a `::` workflow command or a fake verdict. Every control, separator,
    bidi or surrogate character is escaped. `##[` is broken too, because the runner's legacy command
    syntax is honoured anywhere in a line.
    """
    text = "".join(
        c if c.isprintable() else c.encode("unicode_escape").decode("ascii") for c in str(value)
    )
    return text.replace("##[", "##\\[")


# ── canonical forms, re-implemented from the specification, not imported ──────────────────

def java_instant_to_string(instant: dt.datetime) -> str:
    """Reproduce java.time.Instant.toString() exactly.

    The chain hash covers `occurredAt.toString()` / `recordedAt.toString()`, so a Python
    rendering that differs by a single character rejects every honest row. Java prints the
    fraction in groups of 3, 6 or 9 digits and omits it entirely when zero -- it does NOT
    zero-pad to a fixed width the way isoformat() does.
    """
    instant = instant.astimezone(dt.timezone.utc)
    micros = instant.microsecond
    base = instant.strftime("%Y-%m-%dT%H:%M:%S")
    if micros == 0:
        return base + "Z"
    if micros % 1000 == 0:
        return f"{base}.{micros // 1000:03d}Z"
    return f"{base}.{micros:06d}Z"


def parse_instant(text: str) -> dt.datetime:
    """Parse an ISO-8601 instant, truncated to microseconds as TIMESTAMPTZ stores it."""
    cleaned = text.strip().replace("Z", "+00:00")
    parsed = dt.datetime.fromisoformat(cleaned)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=dt.timezone.utc)
    return parsed.astimezone(dt.timezone.utc)


def sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def epoch_millis(instant: dt.datetime) -> int:
    """Instant.toEpochMilli, in integer arithmetic: float seconds can round across a millisecond."""
    return (instant - dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)) // dt.timedelta(milliseconds=1)


def anchor_digest(last_entry_id, last_record_hash, chained_count, chain_status, signed_at) -> str:
    """AuditAnchor.digest -- SHA-256 over the pipe-joined attested fields."""
    canonical = "|".join([
        last_entry_id or "",
        last_record_hash or "",
        str(chained_count),
        chain_status,
        str(epoch_millis(signed_at)),
    ])
    return sha256_hex(canonical)


def chain_hash(prev_hash: str, entry: dict) -> str:
    """AuditRepository.chainHash -- SHA-256 over prev_hash and the evidential fields."""
    canonical = "|".join([
        prev_hash,
        entry["entryId"],
        entry["eventType"],
        entry["aggregateType"],
        entry["aggregateId"],
        entry.get("actorId") or "",
        entry.get("actorType") or "",
        sha256_hex(entry["payload"]),
        entry["sourceService"],
        entry.get("correlationId") or "",
        java_instant_to_string(parse_instant(entry["occurredAt"])),
        java_instant_to_string(parse_instant(entry["recordedAt"])),
    ])
    return sha256_hex(canonical)


# ── signature verification (public key only) ──────────────────────────────────────────────

def verify_signature(public_key_pem: str, digest_hex: str, signature_b64: str):
    """True/False for a decidable answer, None when this key cannot speak to this signature.

    The service signs the ASCII digest string with KMS MessageType.RAW + ECDSA_SHA_256, so KMS
    hashes it; verification is therefore a plain ECDSA-over-SHA256 of those same ASCII bytes.
    """
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
        from cryptography.exceptions import InvalidSignature
    except ImportError:  # pragma: no cover - dependency is declared in the runbook
        return None
    try:
        key = serialization.load_pem_public_key(public_key_pem.encode("utf-8"))
        signature = base64.b64decode(signature_b64, validate=True)
    except Exception:
        return False
    message = digest_hex.encode("utf-8")
    try:
        if isinstance(key, ec.EllipticCurvePublicKey):
            key.verify(signature, message, ec.ECDSA(hashes.SHA256()))
        elif isinstance(key, rsa.RSAPublicKey):
            key.verify(signature, message, padding.PKCS1v15(), hashes.SHA256())
        else:
            return None
        return True
    except InvalidSignature:
        return False
    except Exception:
        return False


ML_DSA_87_SIGNATURE_BYTES = 4627


def verify_ml_dsa_half(anchor, digest_hex, public_keys, findings, label, trusted_ml_dsa_key_ids=None):
    """Verify the ADR-0403 D5 ML-DSA-87 half. True, False (rejection recorded) or None.

    The producer signs the SAME ASCII digest bytes as the classical half with KMS
    ML_DSA_SHAKE_256 + MessageType RAW, i.e. pure FIPS 204 ML-DSA-87 with an empty context
    (MlDsa87.verifies on the service side). The parameter set is pinned by key TYPE: an
    ML-DSA-44/65 key, or any other family, under mlDsaKeyId is a rejection, not a pass.
    """
    signature = anchor.get("mlDsaSignature")
    ml_key_id = anchor.get("mlDsaKeyId")
    key_id = anchor.get("keyId") or ""
    if signature is None or ml_key_id is None or not anchor.get("signature") \
            or ml_key_id == key_id:
        findings.reject(
            f"MALFORMED DUAL ANCHOR: {label} -- an ML-DSA half needs both mlDsaSignature and "
            f"mlDsaKeyId, a classical signature beside it, and a key distinct from keyId"
        )
        return False
    if trusted_ml_dsa_key_ids is not None and ml_key_id not in trusted_ml_dsa_key_ids:
        # The export is the evidence under test; it must never choose its own trust anchor.
        findings.reject(
            f"UNTRUSTED ML-DSA KEY: {label} mlDsaKeyId={ml_key_id} -- not in the independently "
            f"pinned ML-DSA key set, so this half proves nothing about the bank's key"
        )
        return False
    try:
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import mldsa
        from cryptography.exceptions import InvalidSignature
    except ImportError:
        findings.cannot_verify(
            f"NO ML-DSA BACKEND: {label} -- python 'cryptography' with ML-DSA support (the "
            f"hash-pinned audit-anchor-verifier requirements) is not installed"
        )
        return None
    pem = (public_keys or {}).get(ml_key_id)
    if not pem:
        findings.cannot_verify(f"NO PUBLIC KEY SUPPLIED for mlDsaKeyId={ml_key_id}: {label}")
        return None
    try:
        key = serialization.load_pem_public_key(pem.encode("utf-8"))
    except Exception:
        findings.cannot_verify(f"UNUSABLE ML-DSA PUBLIC KEY for mlDsaKeyId={ml_key_id}: {label}")
        return None
    if not isinstance(key, mldsa.MLDSA87PublicKey):
        findings.reject(
            f"ML-DSA KEY IS NOT ML-DSA-87: {label} mlDsaKeyId={ml_key_id} -- the key behind the "
            f"post-quantum half has the wrong parameter set or family"
        )
        return False
    try:
        raw = base64.b64decode(signature, validate=True)
    except Exception:
        raw = b""
    if len(raw) != ML_DSA_87_SIGNATURE_BYTES:
        findings.reject(
            f"INVALID ML-DSA SIGNATURE: {label} mlDsaKeyId={ml_key_id} -- not a "
            f"{ML_DSA_87_SIGNATURE_BYTES}-byte base64 ML-DSA-87 signature"
        )
        return False
    try:
        key.verify(raw, digest_hex.encode("utf-8"))
    except InvalidSignature:
        findings.reject(
            f"INVALID ML-DSA SIGNATURE: {label} mlDsaKeyId={ml_key_id} -- the ML-DSA-87 half "
            f"does not verify under the public key recorded for that key id"
        )
        return False
    return True


# ── the verifier ──────────────────────────────────────────────────────────────────────────

class Findings:
    def __init__(self):
        self.rejections = []
        self.unverifiable = []
        self.verified = 0
        self.excluded_hmac = 0

    def reject(self, message):
        self.rejections.append(safe(message))

    def cannot_verify(self, message):
        self.unverifiable.append(safe(message))


def is_symmetric_key_id(key_id: str) -> bool:
    """True when the recorded key id names a shared secret rather than a key pair.

    `LocalHmacAnchorSigner` records the fixed literal `local-hmac-sha256`; an asymmetric anchor
    records the immutable KMS key id (an `arn:aws:kms:...` / `key/...` reference) that `Sign`
    returned. The distinction has to be drawn BEFORE verification is attempted, because an HMAC
    signature fed to an ECDSA verify is indistinguishable from a forgery -- and reporting the
    platform's whole pre-cutover history as forged is a far more damaging error than declining
    to rule on it.
    """
    return key_id == HMAC_KEY_ID


def verify_anchor_bundle(
    anchors, public_key_pem, findings, public_key_id=None, public_keys=None,
    dual_required_key_ids=None, trusted_ml_dsa_key_ids=None, trusted_classical_key_ids=None,
    exclude_hmac_prefix=False,
):
    """Recompute, signature-check and globally sequence-check every anchor.

    ``public_keys`` maps every immutable KMS key id to independently fetched PEM data. Keeping
    all generations in this one pass is load-bearing: splitting by key resets ``previous`` and
    makes a backwards re-anchor at rotation invisible.

    ``anchors`` must be in capture order, oldest first; they are NOT re-sorted by ``signedAt``, which
    whoever forges a classical signature chooses freely. Capture order is the producer's row order.
    It is not signed either, so it is the same order the producer uses, not proof against someone who
    rewrites the rows: ``dual_required_key_ids`` is what holds when the order itself is forged.
    """
    ordered = list(anchors)
    first_kms = next(
        (i for i, a in enumerate(ordered) if not is_symmetric_key_id(a.get("keyId") or "")),
        len(ordered),
    )
    if dual_required_key_ids and ordered \
            and (ordered[-1].get("keyId") or "") not in dual_required_key_ids:
        # Without this, a window holding no dual anchor at all passes on legacy signatures.
        findings.reject(
            f"NEWEST ANCHOR IS NOT UNDER A DUAL-REQUIRED KEY: anchor "
            f"signedAt={ordered[-1].get('signedAt')} keyId={ordered[-1].get('keyId')} -- dual "
            f"enforcement is on, so capture must be running under a dual-required key"
        )
    first_dual = next(
        (i for i, a in enumerate(ordered)
         if a.get("mlDsaSignature") is not None or a.get("mlDsaKeyId") is not None),
        None,
    )
    positions = {id(a): i for i, a in enumerate(ordered)}

    def after_cutover(anchor):
        if first_dual is None:
            return False
        return positions[id(anchor)] > first_dual or (
            anchor["chainedCount"] > ordered[first_dual]["chainedCount"]
        )

    previous = None
    for anchor in ordered:
        signed_at = parse_instant(anchor["signedAt"])
        label = f"anchor signedAt={anchor['signedAt']} count={anchor.get('chainedCount')}"

        recomputed = anchor_digest(
            anchor.get("lastEntryId"),
            anchor.get("lastRecordHash"),
            anchor["chainedCount"],
            anchor["chainStatus"],
            signed_at,
        )
        if recomputed != anchor["anchorDigest"]:
            findings.reject(
                f"ANCHOR DIGEST MISMATCH: {label} -- the stored anchor row was edited after "
                f"signing (stored {anchor['anchorDigest'][:16]}..., "
                f"recomputed {recomputed[:16]}...)"
            )
            previous = anchor
            continue

        if anchor.get("chainStatus") != "INTACT":
            findings.reject(
                f"ANCHOR ATTESTS A BROKEN CHAIN: {label} -- the producer itself recorded "
                f"chainStatus={anchor.get('chainStatus')} at capture time"
            )

        signature = anchor.get("signature")
        key_id = anchor.get("keyId") or ""
        ml_dsa_signature = anchor.get("mlDsaSignature")
        ml_dsa_key_id = anchor.get("mlDsaKeyId")
        has_dual_material = ml_dsa_signature is not None or ml_dsa_key_id is not None
        generation_key_pem = (
            public_keys.get(key_id) if public_keys is not None else public_key_pem
        )
        # ADR-0403 D5 downgrade protection, mirroring AuditAnchorService.mlDsaVerdict: the ML-DSA
        # half is REQUIRED when the classical key is marked dual-required, or once the data holds
        # a dual anchor (every later anchor, by capture order or by a higher chainedCount), never by
        # signedAt. An anchor with BOTH signatures stripped is the same downgrade.
        required = key_id in (dual_required_key_ids or set()) or after_cutover(anchor)
        symmetric = is_symmetric_key_id(key_id)
        if symmetric and (
            dual_required_key_ids or has_dual_material or positions[id(anchor)] > first_kms
        ):
            findings.reject(
                f"HMAC LABEL ON A KMS-ERA ANCHOR: {label} -- keyId is not covered by the signed "
                f"digest, and an HMAC row can only precede the first KMS anchor, never carries "
                f"ML-DSA fields and cannot appear once dual enforcement is on, so this row was relabelled to escape verification"
            )
        elif not symmetric and not KMS_KEY_ARN.fullmatch(key_id):
            findings.reject(
                f"KEY ID IS NOT AN IMMUTABLE KMS KEY ARN: {label} keyId={key_id!r} -- KMS Sign "
                f"records the key ARN; an alias, bare id or missing value was written afterwards"
            )
        elif not symmetric and trusted_classical_key_ids is not None \
                and key_id not in trusted_classical_key_ids:
            findings.reject(
                f"UNTRUSTED CLASSICAL KEY: {label} keyId={key_id} -- not in the independently "
                f"pinned classical key set"
            )
        elif not has_dual_material and required:
            findings.reject(
                f"ML-DSA HALF MISSING (DOWNGRADE): {label} keyId={key_id} -- this anchor must "
                f"carry an ML-DSA-87 signature (dual-required key, or after the first dual "
                f"anchor) and carries none; a classical-only anchor here is what an attacker who "
                f"broke the classical scheme would produce"
            )
        elif has_dual_material:
            classical_ok = None
            foreign_generation = public_keys is None and public_key_id and key_id != public_key_id
            if signature and generation_key_pem and not foreign_generation:
                classical_ok = verify_signature(generation_key_pem, recomputed, signature)
            ml_dsa_ok = verify_ml_dsa_half(
                anchor, recomputed, public_keys, findings, label, trusted_ml_dsa_key_ids
            )
            if classical_ok is False:
                findings.reject(
                    f"INVALID SIGNATURE: {label} keyId={key_id} -- the classical half of a dual "
                    f"anchor does not verify under the public key recorded for that key id"
                )
            elif ml_dsa_ok is False:
                pass  # verify_ml_dsa_half already recorded the rejection
            elif classical_ok is None:
                findings.cannot_verify(
                    f"DUAL ANCHOR CLASSICAL HALF UNCHECKED: {label} keyId={key_id} -- no usable "
                    f"public key for the classical generation"
                )
            elif ml_dsa_ok is None:
                pass  # verify_ml_dsa_half already recorded why it could not decide
            else:
                findings.verified += 1
        elif symmetric and exclude_hmac_prefix:
            findings.excluded_hmac += 1
        elif not signature:
            findings.cannot_verify(
                f"UNSIGNED ANCHOR: {label} -- captured with no signature, so it attests nothing "
                f"a third party can check"
            )
        elif symmetric:
            # NOT a rejection. A symmetric key cannot produce a signature any public key can
            # check, so this anchor is outside what a third party can decide -- calling it
            # TAMPERED would be a false accusation, and on this platform it would be levelled at
            # every anchor captured before the KMS cutover.
            findings.cannot_verify(
                f"SYMMETRIC (HMAC) ANCHOR: {label} keyId={key_id} -- signed with a shared "
                f"secret, so it is not third-party verifiable by construction. Only the "
                f"producer can check it, which is precisely what an anchor must not require."
            )
        elif public_keys is None and public_key_id and key_id != public_key_id:
            findings.cannot_verify(
                f"KEY GENERATION MISMATCH: {label} was signed by keyId={key_id}, but the "
                f"supplied public key is for {public_key_id} -- fetch that generation's key "
                f"before drawing any conclusion about this anchor."
            )
        elif not generation_key_pem:
            findings.cannot_verify(f"NO PUBLIC KEY SUPPLIED for keyId={key_id}: {label}")
        else:
            outcome = verify_signature(generation_key_pem, recomputed, signature)
            if outcome is False:
                findings.reject(
                    f"INVALID SIGNATURE: {label} keyId={key_id} -- the signature does not "
                    f"verify under the public key recorded for that same key id"
                )
            elif outcome is None:
                findings.cannot_verify(
                    f"KEY CANNOT VERIFY THIS ANCHOR: {label} keyId={key_id} -- unsupported "
                    f"key material, or python 'cryptography' is not installed"
                )
            else:
                findings.verified += 1

        if previous is not None:
            if anchor["chainedCount"] < previous["chainedCount"]:
                findings.reject(
                    f"ANCHOR SEQUENCE WENT BACKWARDS: {label} attests {anchor['chainedCount']} "
                    f"entries after an earlier anchor attested {previous['chainedCount']} -- the "
                    f"log was truncated or re-anchored over a shortened range"
                )
            if anchor["chainedCount"] == previous["chainedCount"] and (
                anchor.get("lastEntryId"), anchor.get("lastRecordHash")
            ) != (
                previous.get("lastEntryId"), previous.get("lastRecordHash")
            ):
                findings.reject(
                    f"EQUAL-COUNT ANCHOR HEAD DIVERGED: {label} attests "
                    f"({anchor.get('lastEntryId')}, {anchor.get('lastRecordHash')}) after an "
                    f"earlier anchor attested ({previous.get('lastEntryId')}, "
                    f"{previous.get('lastRecordHash')}) at the same chainedCount -- a forked history"
                )
            if parse_instant(anchor["signedAt"]) == parse_instant(previous["signedAt"]) \
                    and anchor["anchorDigest"] != previous["anchorDigest"]:
                findings.reject(
                    f"TWO DIFFERENT ANCHORS AT THE SAME INSTANT: {label} -- a forked history"
                )
        previous = anchor
    return ordered


def verify_entries_against_anchors(entries, ordered_anchors, findings):
    """Recompute the record-hash chain and confirm it reproduces every attested head."""
    expected_prev = GENESIS_HASH
    positions = {}
    for index, entry in enumerate(entries, start=1):
        entry_id = entry.get("entryId")
        stored_prev = entry.get("prevHash")
        stored_record = entry.get("recordHash")
        if stored_record is None:
            findings.cannot_verify(
                f"UNCHAINED ENTRY at position {index} (entryId={entry_id}): written before the "
                f"V5 hash chain, so it cannot be verified retroactively"
            )
            continue
        if entry.get("hashVersion") is None:
            findings.cannot_verify(
                f"LEGACY HASH VERSION at position {index} (entryId={entry_id}): hashed in the "
                f"pre-#3586 canonical form whose digits the database truncated"
            )
            continue
        if stored_prev != expected_prev:
            findings.reject(
                f"CHAIN LINK BROKEN at position {index} (entryId={entry_id}): prevHash "
                f"{str(stored_prev)[:16]}... does not match the preceding record hash "
                f"{expected_prev[:16]}... -- an entry was DELETED, RE-ORDERED or INSERTED here"
            )
            expected_prev = stored_record
            positions[entry_id] = (index, stored_record)
            continue
        recomputed = chain_hash(stored_prev, entry)
        if recomputed != stored_record:
            findings.reject(
                f"ENTRY ALTERED at position {index} (entryId={entry_id}): recomputed record hash "
                f"{recomputed[:16]}... does not match the stored {stored_record[:16]}... -- the "
                f"row's evidential fields were modified after it was written"
            )
        expected_prev = stored_record
        positions[entry_id] = (index, stored_record)

    for anchor in ordered_anchors:
        attested_id = anchor.get("lastEntryId")
        if attested_id is None:
            continue
        label = f"anchor signedAt={anchor['signedAt']}"
        if attested_id not in positions:
            findings.reject(
                f"ATTESTED HEAD IS MISSING FROM THE LOG: {label} attests entryId={attested_id}, "
                f"which does not appear in the exported entries -- the attested entry was DELETED"
            )
            continue
        position, record_hash = positions[attested_id]
        if record_hash != anchor.get("lastRecordHash"):
            findings.reject(
                f"ATTESTED HEAD HASH MISMATCH: {label} attests lastRecordHash "
                f"{str(anchor.get('lastRecordHash'))[:16]}... but the log now holds "
                f"{record_hash[:16]}... for that entry -- the log was rewritten under the anchor"
            )
        if position != anchor.get("chainedCount"):
            findings.reject(
                f"CHAIN LENGTH GAP: {label} attests {anchor.get('chainedCount')} chained entries "
                f"up to entryId={attested_id}, but that entry now sits at position {position} -- "
                f"{anchor.get('chainedCount') - position} entries are MISSING from the log"
            )


def run(
    anchors, public_key_pem, entries, public_key_id=None, public_keys=None,
    dual_required_key_ids=None, trusted_ml_dsa_key_ids=None, trusted_classical_key_ids=None,
    exclude_hmac_prefix=False,
):
    """Verify ``anchors``, which must be in capture order, oldest first."""
    findings = Findings()
    if not anchors:
        findings.cannot_verify(
            "NO ANCHORS: the export contains no checkpoints at all. Nothing was attested, so "
            "nothing can be verified -- this is NOT the same result as a verified log."
        )
        return findings, EXIT_UNVERIFIABLE
    ordered = verify_anchor_bundle(
        anchors, public_key_pem, findings, public_key_id, public_keys, dual_required_key_ids,
        trusted_ml_dsa_key_ids, trusted_classical_key_ids, exclude_hmac_prefix,
    )
    if entries is not None:
        verify_entries_against_anchors(entries, ordered, findings)
    if findings.rejections:
        return findings, EXIT_TAMPERED
    if findings.unverifiable or findings.verified == 0:
        return findings, EXIT_UNVERIFIABLE
    return findings, EXIT_VERIFIED


def report(findings, code, anchors, entries):
    verdict = {
        EXIT_VERIFIED: "VERIFIED",
        EXIT_TAMPERED: "TAMPERED",
        EXIT_UNVERIFIABLE: "UNVERIFIABLE",
    }[code]
    print(f"verdict: {verdict}")
    print(f"anchors examined: {len(anchors)}  signature-verified: {findings.verified}  "
          f"pre-KMS HMAC prefix excluded: {findings.excluded_hmac}")
    if entries is None:
        print("entries: NOT SUPPLIED -- the attested heads were not checked against a log. "
              "Signature validity alone does not establish that the log still matches.")
    else:
        print(f"entries examined: {len(entries)}")
    for message in findings.rejections:
        print(f"  REJECTED: {message}")
    for message in findings.unverifiable:
        print(f"  UNVERIFIABLE: {message}")
    if code == EXIT_VERIFIED:
        print("Every included anchor recomputed to its stored digest and verified under its public "
              f"key. HMAC anchors excluded, no signature checked: {findings.excluded_hmac}. Note what this does NOT show: that an anchor exists for every period, "
              "and that signedAt is a trustworthy time (it is the producer's own claim).")


# ── self-test: the verifier is only worth what it REJECTS ─────────────────────────────────

def self_test():
    """Falsify the verifier: it must reject four distinct tamperings and accept a clean log.

    Every case is constructed here from scratch with a throwaway EC key, so the test needs no
    cluster, no database and no KMS. A verifier that could only ever answer VERIFIED would pass
    a test that only fed it good data -- so the good case is one of six, not the whole suite.
    """
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
    except ImportError:
        print("SELF-TEST CANNOT RUN: python 'cryptography' is not installed.", file=sys.stderr)
        return EXIT_INPUT_ERROR

    private_key = ec.generate_private_key(ec.SECP256R1())
    pem = private_key.public_key().public_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    ).decode("utf-8")

    def make_entries(count):
        built = []
        prev = GENESIS_HASH
        for i in range(count):
            entry = {
                "entryId": f"00000000-0000-0000-0000-00000000000{i}",
                "eventType": "payment.initiated",
                "aggregateType": "Payment",
                "aggregateId": f"PMT-{i}",
                "actorId": "operator-1",
                "actorType": "HUMAN",
                "payload": json.dumps({"amount": 100 + i}),
                "sourceService": "openbank-payment-service",
                "correlationId": f"corr-{i}",
                "occurredAt": f"2026-08-21T10:0{i}:00Z",
                "recordedAt": f"2026-08-21T10:0{i}:01Z",
                "prevHash": prev,
                "hashVersion": 1,
            }
            entry["recordHash"] = chain_hash(prev, entry)
            prev = entry["recordHash"]
            built.append(entry)
        return built

    def make_anchor(entries):
        head = entries[-1]
        signed_at = parse_instant("2026-08-21T11:00:00Z")
        digest = anchor_digest(head["entryId"], head["recordHash"], len(entries), "INTACT", signed_at)
        signature = private_key.sign(digest.encode("utf-8"), ec.ECDSA(hashes.SHA256()))
        return {
            "lastEntryId": head["entryId"],
            "lastRecordHash": head["recordHash"],
            "chainedCount": len(entries),
            "chainStatus": "INTACT",
            "anchorDigest": digest,
            "signature": base64.b64encode(signature).decode("ascii"),
            "keyId": "arn:aws:kms:eu-north-1:000000000000:key/self-test",
            "signedAt": "2026-08-21T11:00:00Z",
        }

    failures = []
    cases = 0

    def expect(name, entries, anchors, want_code, want_phrase):
        nonlocal cases
        cases += 1
        findings, code = run(anchors, pem, entries)
        messages = " | ".join(findings.rejections + findings.unverifiable)
        if code != want_code:
            failures.append(f"{name}: expected exit {want_code}, got {code} ({messages})")
        elif want_phrase and want_phrase not in messages:
            failures.append(f"{name}: expected a message naming '{want_phrase}', got: {messages}")
        else:
            print(f"  ok  {name}: exit {code}"
                  + (f" -- {want_phrase}" if want_phrase else " -- accepted"))

    # 1. the control: an untampered range must be ACCEPTED, or every rejection below is vacuous.
    clean = make_entries(4)
    expect("clean range is accepted", clean, [make_anchor(clean)], EXIT_VERIFIED, "")

    # 2. an ALTERED entry -- the classic in-place edit the DB rules silently allow to no-op.
    altered = json.loads(json.dumps(clean))
    anchor_for_altered = make_anchor(clean)
    altered[1]["payload"] = json.dumps({"amount": 999999})
    expect("altered entry is rejected", altered, [anchor_for_altered],
           EXIT_TAMPERED, "ENTRY ALTERED")

    # 3. a DELETED entry -- the count no longer reaches the attested head.
    deleted = json.loads(json.dumps(clean))
    del deleted[1]
    expect("deleted entry is rejected", deleted, [make_anchor(clean)],
           EXIT_TAMPERED, "CHAIN LINK BROKEN")

    # 4. a RE-ORDERED pair -- both rows are individually valid; only the links disagree.
    reordered = json.loads(json.dumps(clean))
    reordered[1], reordered[2] = reordered[2], reordered[1]
    expect("re-ordered pair is rejected", reordered, [make_anchor(clean)],
           EXIT_TAMPERED, "CHAIN LINK BROKEN")

    # 5. a GAP -- a self-consistent shorter log that an internal walk alone would call INTACT.
    truncated = make_entries(2)
    gap_anchor = make_anchor(clean)
    expect("gap in the chain is rejected", truncated, [gap_anchor],
           EXIT_TAMPERED, "ATTESTED HEAD IS MISSING FROM THE LOG")

    # 6. an EDITED ANCHOR ROW -- digest recomputation catches it before any signature check.
    edited = make_anchor(clean)
    edited["chainedCount"] = 99
    expect("edited anchor row is rejected", clean, [edited],
           EXIT_TAMPERED, "ANCHOR DIGEST MISMATCH")

    # 7. a FORGED SIGNATURE under a foreign key.
    forged = make_anchor(clean)
    other = ec.generate_private_key(ec.SECP256R1())
    forged["signature"] = base64.b64encode(
        other.sign(forged["anchorDigest"].encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    ).decode("ascii")
    expect("foreign-key signature is rejected", clean, [forged],
           EXIT_TAMPERED, "INVALID SIGNATURE")

    # 8. NO ANCHORS must be its own outcome, never a pass (the PushResult.skipped() lesson).
    expect("absent anchors are UNVERIFIABLE, not verified", clean, [],
           EXIT_UNVERIFIABLE, "NO ANCHORS")

    # 9. an UNSIGNED anchor is likewise not a verification.
    unsigned = make_anchor(clean)
    unsigned["signature"] = None
    expect("unsigned anchor is UNVERIFIABLE", clean, [unsigned],
           EXIT_UNVERIFIABLE, "UNSIGNED ANCHOR")

    # 10. an anchor that went BACKWARDS -- a re-anchor over a shortened range.
    long_anchor = make_anchor(clean)
    short = make_entries(2)
    short_anchor = make_anchor(short)
    short_anchor["signedAt"] = "2026-08-21T12:00:00Z"
    signed_at = parse_instant(short_anchor["signedAt"])
    short_anchor["anchorDigest"] = anchor_digest(
        short_anchor["lastEntryId"], short_anchor["lastRecordHash"], 2, "INTACT", signed_at)
    short_anchor["signature"] = base64.b64encode(
        private_key.sign(short_anchor["anchorDigest"].encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    ).decode("ascii")
    expect("backwards re-anchor is rejected", None, [long_anchor, short_anchor],
           EXIT_TAMPERED, "ANCHOR SEQUENCE WENT BACKWARDS")

    # 11. an HMAC anchor must be UNVERIFIABLE, NOT tampered. Regression test for a real defect:
    # the first cut of this tool fed the HMAC signature to an ECDSA verify, which of course
    # failed, and reported all 1186 pre-cutover production anchors as forged. A false accusation
    # of tampering is the most expensive wrong answer this tool can give.
    hmac_anchor = make_anchor(clean)
    hmac_anchor["keyId"] = "local-hmac-sha256"
    hmac_anchor["signature"] = base64.b64encode(b"an-hmac-tag-not-an-ecdsa-signature").decode("ascii")
    expect("HMAC anchor is UNVERIFIABLE, not tampered", clean, [hmac_anchor],
           EXIT_UNVERIFIABLE, "SYMMETRIC (HMAC) ANCHOR")

    # 12. a key for a DIFFERENT generation must likewise decline rather than accuse.
    other_generation = make_anchor(clean)
    other_generation["keyId"] = "arn:aws:kms:eu-north-1:000000000000:key/some-other-generation"
    findings, code = run([other_generation], pem, None,
                         "arn:aws:kms:eu-north-1:000000000000:key/self-test")
    cases += 1
    messages = " | ".join(findings.rejections + findings.unverifiable)
    if code != EXIT_UNVERIFIABLE or "KEY GENERATION MISMATCH" not in messages:
        failures.append(f"key-generation mismatch: expected UNVERIFIABLE, got {code} ({messages})")
    else:
        print("  ok  wrong key generation is UNVERIFIABLE, not tampered: "
              f"exit {code} -- KEY GENERATION MISMATCH")

    # 13. ...but the matching generation must still VERIFY, or 12 passes by refusing everything.
    matching = make_anchor(clean)
    matching["keyId"] = "arn:aws:kms:eu-north-1:000000000000:key/self-test"
    expect("matching key generation still verifies", clean, [matching], EXIT_VERIFIED, "")

    # ── ADR-0403 D5 dual anchors (ECDSA + ML-DSA-87). Throwaway local ML-DSA key, never KMS. ──
    try:
        from cryptography.hazmat.primitives.asymmetric import mldsa
    except ImportError:
        print("SELF-TEST CANNOT RUN: python 'cryptography' lacks ML-DSA; install the hash-pinned "
              ".github/workflows/requirements/audit-anchor-verifier.txt", file=sys.stderr)
        return EXIT_INPUT_ERROR
    classical_id = "arn:aws:kms:eu-north-1:000000000000:key/self-test"
    ml_id = "arn:aws:kms:eu-north-1:000000000000:key/self-test-ml-dsa"
    ml_key = mldsa.MLDSA87PrivateKey.generate()
    keys = {
        classical_id: pem,
        ml_id: ml_key.public_key().public_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        ).decode("utf-8"),
    }

    def make_dual(entries):
        anchor = make_anchor(entries)
        anchor["keyId"] = classical_id
        anchor["mlDsaSignature"] = base64.b64encode(
            ml_key.sign(anchor["anchorDigest"].encode("utf-8"))
        ).decode("ascii")
        anchor["mlDsaKeyId"] = ml_id
        return anchor

    def expect_dual(name, anchors, want_code, want_phrase, required=(), trusted=(ml_id,)):
        nonlocal cases
        cases += 1
        findings, code = run(anchors, None, None, public_keys=keys,
                             dual_required_key_ids=set(required),
                             trusted_ml_dsa_key_ids=set(trusted))
        messages = " | ".join(findings.rejections + findings.unverifiable)
        if code != want_code or (want_phrase and want_phrase not in messages):
            failures.append(f"{name}: expected exit {want_code} '{want_phrase}', got {code} "
                            f"({messages})")
        else:
            print(f"  ok  {name}: exit {code}"
                  + (f" -- {want_phrase}" if want_phrase else " -- accepted"))

    # 14. a valid dual anchor under a dual-required key VERIFIES -- the control for 15-17.
    expect_dual("valid dual anchor verifies", [make_dual(clean)], EXIT_VERIFIED, "",
                required=[classical_id])

    # 15. a tampered ML-DSA half is a rejection even though the classical half is valid.
    tampered = make_dual(clean)
    raw = bytearray(base64.b64decode(tampered["mlDsaSignature"]))
    raw[100] ^= 0x01
    tampered["mlDsaSignature"] = base64.b64encode(bytes(raw)).decode("ascii")
    expect_dual("tampered ML-DSA half is rejected", [tampered], EXIT_TAMPERED,
                "INVALID ML-DSA SIGNATURE", required=[classical_id])

    # 16. the downgrade: ML-DSA fields stripped under a dual-required key. The classical half
    # alone is valid, so only the requirement can catch it.
    stripped = make_dual(clean)
    del stripped["mlDsaSignature"], stripped["mlDsaKeyId"]
    expect_dual("stripped ML-DSA half under dual-required key is rejected", [stripped],
                EXIT_TAMPERED, "ML-DSA HALF MISSING", required=[classical_id])

    # 17. the same downgrade with an EMPTY dual-required list: the anchor after the first dual
    # one must still carry its half (data-derived cutover, as the producer enforces).
    later = make_dual(clean)
    later["signedAt"] = "2026-08-21T12:00:00Z"
    later["anchorDigest"] = anchor_digest(later["lastEntryId"], later["lastRecordHash"],
                                          later["chainedCount"], "INTACT",
                                          parse_instant(later["signedAt"]))
    later["signature"] = base64.b64encode(
        private_key.sign(later["anchorDigest"].encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    ).decode("ascii")
    del later["mlDsaSignature"], later["mlDsaKeyId"]
    expect_dual("classical-only anchor after the first dual anchor is rejected",
                [make_dual(clean), later], EXIT_TAMPERED, "ML-DSA HALF MISSING")

    # 18. a dual anchor whose ML-DSA key is NOT pinned is rejected even though both halves are
    # mathematically valid: the export must never pick its own trust anchor.
    expect_dual("dual anchor under an unpinned ML-DSA key is rejected", [make_dual(clean)],
                EXIT_TAMPERED, "UNTRUSTED ML-DSA KEY", required=[classical_id],
                trusted=["arn:aws:kms:eu-north-1:000000000000:key/pinned-other"])

    # 19. a legacy classical anchor before the cutover still verifies, with enforcement on.
    fresh_id = "arn:aws:kms:eu-north-1:000000000000:key/self-test-fresh"
    keys[fresh_id] = pem
    legacy = make_anchor(clean)
    legacy["keyId"] = classical_id
    current = make_dual(clean)
    current["keyId"] = fresh_id
    expect_dual("legacy classical anchor still verifies", [legacy, current], EXIT_VERIFIED, "",
                required=[fresh_id])

    # 20. ...but a window that never reached the dual-required key does not.
    expect_dual("window without a dual-required anchor is rejected", [legacy], EXIT_TAMPERED,
                "NEWEST ANCHOR IS NOT UNDER A DUAL-REQUIRED KEY", required=[fresh_id])

    # 21. both halves stripped is the same downgrade, not a mere unsigned anchor.
    bare = make_dual(clean)
    bare["signature"] = bare["mlDsaSignature"] = bare["mlDsaKeyId"] = None
    expect_dual("both signatures stripped under a dual-required key is rejected", [bare],
                EXIT_TAMPERED, "ML-DSA HALF MISSING", required=[classical_id])

    # 22-23. keyId is outside the signed digest: relabelling must never buy an exemption.
    aliased = make_anchor(clean)
    aliased["keyId"] = "arn:aws:kms:eu-north-1:000000000000:alias/audit"
    expect_dual("alias-ARN keyId is rejected", [aliased], EXIT_TAMPERED,
                "NOT AN IMMUTABLE KMS KEY ARN")
    relabelled = make_anchor(clean)
    relabelled["keyId"] = HMAC_KEY_ID
    expect_dual("HMAC label after a KMS anchor is rejected", [legacy, relabelled], EXIT_TAMPERED,
                "HMAC LABEL ON A KMS-ERA ANCHOR")

    if failures:
        print("\nSELF-TEST FAILED:", file=sys.stderr)
        for failure in failures:
            print(f"  {failure}", file=sys.stderr)
        return 1
    # The runner checks this against gates.yaml `min_subjects`, so a suite that silently
    # stopped constructing cases cannot read as a pass on the strength of the ones left.
    print(f"SUBJECTS={cases}")
    print(f"\nself-test: {cases}/{cases} cases behaved as specified "
          "(4 acceptances, 15 rejections, 4 distinct UNVERIFIABLE outcomes)")
    return 0


def load_json(path, what):
    try:
        return json.loads(pathlib.Path(path).read_text(encoding="utf-8"))
    except Exception as exc:
        print(f"cannot read {what} from {path}: {safe(exc)}", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)


class InputArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        self.exit(EXIT_INPUT_ERROR, f"{self.prog}: error: {message}\n")


def main():
    parser = InputArgumentParser(description=__doc__)
    parser.add_argument("--anchors", help="anchor export from GET /api/v1/audit/anchors")
    parser.add_argument("--public-key", help="PEM public key (KMS GetPublicKey)")
    parser.add_argument(
        "--public-key-manifest",
        help="JSON object mapping every anchor keyId to its independently fetched KMS PEM path",
    )
    parser.add_argument(
        "--dual-required-key-ids",
        help="JSON array file of classical key ids that must carry ML-DSA (prevents field stripping)",
    )
    parser.add_argument(
        "--ml-dsa-trusted-key-ids",
        help="JSON array file pinning the ML-DSA-87 key ids to trust; a dual anchor naming any "
             "other mlDsaKeyId is TAMPERED. Without it the manifest alone decides (offline use).",
    )
    parser.add_argument(
        "--classical-trusted-key-ids",
        help="JSON array file pinning the classical KMS key ARNs to trust; an anchor naming any "
             "other keyId is TAMPERED",
    )
    parser.add_argument(
        "--order", choices=("id-desc", "id-asc"), default="id-desc",
        help="order of the export array; the API returns newest first (id-desc)",
    )
    parser.add_argument(
        "--exclude-hmac-prefix", action="store_true",
        help="leave HMAC anchors captured before the first KMS anchor out of the claim instead of "
             "reporting them UNVERIFIABLE; an HMAC anchor anywhere else, or any at all once "
             "--dual-required-key-ids is non-empty, is TAMPERED regardless",
    )
    parser.add_argument("--public-key-id",
                        help="key id the --public-key belongs to; anchors signed by any other "
                             "generation are reported UNVERIFIABLE rather than invalid")
    parser.add_argument("--entries", help="optional audit-entry export, to check attested heads")
    parser.add_argument("--self-test", action="store_true", help="falsify this verifier")
    args = parser.parse_args()

    if args.self_test:
        sys.exit(self_test())
    if not args.anchors:
        print("--anchors is required (or use --self-test)", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)

    anchors = load_json(args.anchors, "anchor export")
    if isinstance(anchors, dict):
        anchors = anchors.get("anchors", [])
    if not isinstance(anchors, list):
        print("anchor export must be a JSON array of anchors", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)
    if args.order == "id-desc":
        anchors = anchors[::-1]

    entries = None
    if args.entries:
        entries = load_json(args.entries, "entry export")
        if isinstance(entries, dict):
            entries = entries.get("entries", [])
        if not isinstance(entries, list):
            print("entry export must be a JSON array of entries", file=sys.stderr)
            sys.exit(EXIT_INPUT_ERROR)

    public_key_pem = None
    public_keys = None
    if args.public_key and args.public_key_manifest:
        print("--public-key and --public-key-manifest are mutually exclusive", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)
    if args.public_key:
        try:
            public_key_pem = pathlib.Path(args.public_key).read_text(encoding="utf-8")
        except Exception as exc:
            print(f"cannot read public key from {args.public_key}: {exc}", file=sys.stderr)
            sys.exit(EXIT_INPUT_ERROR)
    if args.public_key_manifest:
        manifest_path = pathlib.Path(args.public_key_manifest)
        manifest = load_json(args.public_key_manifest, "public-key manifest")
        if not isinstance(manifest, dict) or not all(
            isinstance(key, str) and key and isinstance(value, str) and value
            for key, value in manifest.items()
        ):
            print("public-key manifest must map non-empty key ids to PEM paths", file=sys.stderr)
            sys.exit(EXIT_INPUT_ERROR)
        public_keys = {}
        for key_id, pem_path in manifest.items():
            path = pathlib.Path(pem_path)
            if not path.is_absolute():
                path = manifest_path.parent / path
            try:
                public_keys[key_id] = path.read_text(encoding="utf-8")
            except Exception as exc:
                print(f"cannot read public key for {safe(key_id)} from {safe(path)}: {safe(exc)}", file=sys.stderr)
                sys.exit(EXIT_INPUT_ERROR)

    def load_pins(path, what):
        if not path:
            return None
        pins = load_json(path, what)
        if not isinstance(pins, list) or not all(
            isinstance(k, str) and KMS_KEY_ARN.fullmatch(k) for k in pins
        ):
            print(f"{what} must be a JSON array of immutable KMS key ARNs", file=sys.stderr)
            sys.exit(EXIT_INPUT_ERROR)
        return set(pins)

    dual_required_key_ids = load_pins(args.dual_required_key_ids, "dual-required key ids") or set()
    trusted_ml_dsa_key_ids = load_pins(args.ml_dsa_trusted_key_ids, "trusted ML-DSA key ids")
    trusted_classical_key_ids = load_pins(
        args.classical_trusted_key_ids, "trusted classical key ids")
    if trusted_classical_key_ids is not None and (
        not trusted_classical_key_ids or not dual_required_key_ids <= trusted_classical_key_ids
    ):
        print("trusted classical key ids must be non-empty and include every dual-required key",
              file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)
    if dual_required_key_ids and trusted_ml_dsa_key_ids is not None and not trusted_ml_dsa_key_ids:
        print("dual-required key ids are set but no ML-DSA key is trusted", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)

    try:
        findings, code = run(
            anchors, public_key_pem, entries, args.public_key_id, public_keys,
            dual_required_key_ids, trusted_ml_dsa_key_ids, trusted_classical_key_ids,
            args.exclude_hmac_prefix,
        )
    except Exception as exc:
        print(f"malformed anchor or entry export: {safe(exc)}", file=sys.stderr)
        sys.exit(EXIT_INPUT_ERROR)
    report(findings, code, anchors, entries)
    sys.exit(code)


if __name__ == "__main__":
    main()
