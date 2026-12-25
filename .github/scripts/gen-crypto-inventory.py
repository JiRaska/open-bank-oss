#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Generate openbank-admin-ui/crypto-inventory.json — WHERE the platform decides TLS key exchange,
encryption at rest and integrity hashing, with which algorithm, and how that stands against
CNSA 2.0 (ML-KEM-1024, AES-256, SHA-384/512, ML-DSA-87). DERIVED from the tree, never hand-kept.

Why a SEPARATE generator from gen-signing-algorithm-inventory.py: that one answers "who signs
tokens with RSA vs EC" (ADR-0391/0403) and its rows, exceptions and UI are shaped around token
signers and PQ dual-signing. Key exchange and data-at-rest are different subjects with a different
status vocabulary; folding them in would make one 1400-line file carry two unrelated contracts.
Signatures stay THERE; this file deliberately does not re-list signing keys (KMS SIGN_VERIFY keys,
Transit signing keys) so no row is double-counted.

Rows (every one read from the artefact that configures it):

  key-exchange
    * envoy-client-traffic-policy — gitops ClientTrafficPolicy `spec.tls.ecdhCurves`. A policy with
      no ecdhCurves gets Envoy's default groups (X25519, P-256: no ML-KEM) — and a listener-scoped
      policy REPLACES the Gateway-wide one, so it is a real gap, not a formality.
    * cert-manager-certificate — `spec.privateKey.algorithm/size` (absent = cert-manager's
      RSA-2048 default). The certificate key AUTHENTICATES the handshake; CNSA 2.0 wants ML-DSA-87.
    * jvm-default-named-groups — every Dockerfile `FROM eclipse-temurin:<major>` and every
      `FROM openbank-golden-runtime` (Temurin 25 jlink, ADR-0410): services pin no
      jdk.tls.namedGroups, so the JDK default decides. Measured, not assumed: Temurin 25.0.5's
      SSLContext default named groups start with X25519MLKEM768 (hybrid); JDK 20 offers none.
    * jvm-tls-override — any explicit `jdk.tls.namedGroups`, `quarkus.tls.*protocols|cipher-suites`
      or `named-groups` in a service config. Today there are none; one that drops ML-KEM shows here.
    * kafka-listener — Strimzi `Kafka` listeners: `tls: false` is plaintext (gap); a TLS listener's
      groups come from the broker image's JVM, which this repo does not pin (unknown-default).
    * postgres-server — CNPG `Cluster` `postgresql.parameters.ssl_groups|ssl_ecdh_curve`. Absent =
      the server's built-in group list, not pinned here (unknown-default).
    * openbao-listener — `listener "tcp"` stanzas in the OpenBao HCL: `tls_disable = 1` is plaintext.
  at-rest
    * aws-kms-key (ENCRYPT_DECRYPT / SYMMETRIC_DEFAULT = AES-256-GCM), s3-bucket-sse, ebs-volume,
      ecr-repository, eks-secrets-encryption, openbao-transit-key (aes256-gcm96 compliant;
      aes128-gcm96 / chacha20-poly1305 gap), cnpg-backup (barman `data/wal.encryption`; absent =
      S3's default SSE-S3 AES-256), app-cipher (src/main `Cipher.getInstance` + its key length).
  integrity-hash (LISTED ONLY — never gated)
    * hash-usage — per module, how many src/main files use SHA-256 / SHA-384 / SHA-512 / SHA-1 /
      MD5 via MessageDigest or HMAC.

Status: compliant | interim-ok | gap | unknown-default. `interim-ok` = the CNSA 2.0 transition
allows it today (hybrid X25519MLKEM768, classical P-384). `unknown-default` = the repo does not
decide; a default outside it does, and nobody measured it.

Gate (--gate, `crypto-inventory-exceptions`): every key-exchange / at-rest row whose status is
`gap` or `unknown-default` must match an acknowledgement in rules.yaml:
crypto_inventory_exceptions.acknowledged (kind + status [+ file regex], reason, owner, issue,
review_after). It also fails on a STALE acknowledgement (matches nothing) and an expired
review_after, so the list can only shrink by being noticed.

Regenerate: python3 .github/scripts/gen-crypto-inventory.py
Verify:     python3 .github/scripts/gen-crypto-inventory.py --check
Gate:       python3 .github/scripts/gen-crypto-inventory.py --gate
Self-test:  python3 .github/scripts/gen-crypto-inventory.py --self-test
"""
from __future__ import annotations

import datetime as _dt
import json
import pathlib
import re
import subprocess
import sys
import tempfile
from urllib.parse import quote

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT_REL = "openbank-admin-ui/crypto-inventory.json"
RULES_REL = "openbank-libs/governance/rules.yaml"
RULES_KEY = "crypto_inventory_exceptions"
GATED_CATEGORIES = ("key-exchange", "at-rest")
NEEDS_ACK = ("gap", "unknown-default")
STATUSES = ("compliant", "interim-ok", "gap", "unknown-default")
# Measured (SSLContext.getDefault().getDefaultSSLParameters().getNamedGroups()) on Temurin 25.0.5:
# X25519MLKEM768 first. JDK majors below this offer no ML-KEM group by default.
JDK_HYBRID_MIN_MAJOR = 25
MLKEM_RE = re.compile(r"mlkem|ml-kem", re.I)


def rid(*parts: object) -> str:
    return ":".join(quote(str(p), safe="") for p in parts)


def _row(category: str, kind: str, file: str, subject: str, algorithm: str, status: str,
         basis: str) -> dict:
    assert status in STATUSES, status
    return {"id": rid(kind, file, subject), "category": category, "kind": kind, "file": file,
            "subject": subject, "algorithm": algorithm, "cnsaStatus": status, "basis": basis}


class Subjects:
    """Subjects for rows whose source has no name of its own, unique within one file.

    Never a line number or an offset: an unrelated edit above the row would then change its id and
    make the committed inventory stale (PR #20367 did exactly that). A repeat of the same subject
    gets `#2`, `#3`, ... in file order, so only adding or removing an identical sibling moves it.
    """

    def __init__(self) -> None:
        self._seen: dict[tuple[str, str], int] = {}

    def __call__(self, kind: str, subject: str) -> str:
        n = self._seen[(kind, subject)] = self._seen.get((kind, subject), 0) + 1
        return subject if n == 1 else f"{subject}#{n}"


# ── file enumeration ─────────────────────────────────────────────────────────────────────────────
def tracked(root: pathlib.Path) -> list[str]:
    """git-tracked files when root is a checkout (so CI and a dirty laptop agree), else a walk."""
    try:
        out = subprocess.run(["git", "-C", str(root), "ls-files", "-z"], capture_output=True,
                             check=True).stdout.decode()
        if (root / ".git").exists():
            return sorted(p for p in out.split("\0") if p and (root / p).is_file())
    except (OSError, subprocess.CalledProcessError):
        pass
    return sorted(str(p.relative_to(root)) for p in root.rglob("*") if p.is_file()
                  and ".git" not in p.parts and "node_modules" not in p.parts)


def _read(root: pathlib.Path, rel: str) -> str:
    try:
        return (root / rel).read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        return ""


def _docs(text: str) -> list:
    try:
        return [d for d in yaml.safe_load_all(text) if isinstance(d, dict)]
    except yaml.YAMLError:
        return []


def _name(doc: dict) -> str:
    md = doc.get("metadata") or {}
    return f"{md.get('namespace', '')}/{md.get('name', '')}".lstrip("/")


# ── key exchange ─────────────────────────────────────────────────────────────────────────────────
def _ctp_rows(rel: str, doc: dict) -> list[dict]:
    curves = ((doc.get("spec") or {}).get("tls") or {}).get("ecdhCurves")
    if not curves:
        return [_row("key-exchange", "envoy-client-traffic-policy", rel, _name(doc),
                     "Envoy default (X25519, P-256)", "gap",
                     "no tls.ecdhCurves: Envoy's default groups carry no ML-KEM; a listener-scoped "
                     "policy replaces the Gateway-wide one, so the hybrid group is lost there")]
    alg = ", ".join(map(str, curves))
    if any(str(c).upper() in ("MLKEM1024", "SECP384R1MLKEM1024") for c in curves):
        return [_row("key-exchange", "envoy-client-traffic-policy", rel, _name(doc), alg,
                     "compliant", "offers ML-KEM-1024")]
    if MLKEM_RE.search(str(curves[0])):
        return [_row("key-exchange", "envoy-client-traffic-policy", rel, _name(doc), alg,
                     "interim-ok", "hybrid ML-KEM group preferred; classical fallbacks for old clients")]
    return [_row("key-exchange", "envoy-client-traffic-policy", rel, _name(doc), alg, "gap",
                 "no ML-KEM group offered first")]


def _cert_rows(rel: str, doc: dict) -> list[dict]:
    pk = (doc.get("spec") or {}).get("privateKey") or {}
    algo = str(pk.get("algorithm") or "RSA").upper()
    size = pk.get("size")
    if not pk.get("algorithm"):
        size = size or 2048
        basis = "no privateKey.algorithm: cert-manager default RSA-2048"
    else:
        size = size or {"RSA": 2048, "ECDSA": 256, "ED25519": None}.get(algo)
        basis = "declared privateKey"
    alg = f"{algo}-{size}" if size else algo
    if algo == "ECDSA" and int(size or 0) >= 384:
        status, why = "interim-ok", "classical CNSA 1.0 curve; CNSA 2.0 target is ML-DSA-87"
    elif algo == "RSA" and int(size or 0) >= 3072:
        status, why = "interim-ok", "classical CNSA 1.0 size; CNSA 2.0 target is ML-DSA-87"
    else:
        status, why = "gap", "below CNSA 1.0 (P-384 / RSA-3072) and not ML-DSA-87"
    return [_row("key-exchange", "cert-manager-certificate", rel, _name(doc), alg, status,
                 f"{basis}; {why}")]


def _kafka_rows(rel: str, doc: dict) -> list[dict]:
    rows = []
    for li in ((doc.get("spec") or {}).get("kafka") or {}).get("listeners") or []:
        subj = f"{_name(doc)}/{li.get('name')}:{li.get('port')}"
        if li.get("tls"):
            auth = (li.get("authentication") or {}).get("type") or "none"
            rows.append(_row("key-exchange", "kafka-listener", rel, subj, f"TLS (client auth: {auth})",
                             "unknown-default",
                             "named groups come from the broker image's JVM; no ssl.* group/cipher pin in the CR"))
        else:
            rows.append(_row("key-exchange", "kafka-listener", rel, subj, "plaintext", "gap",
                             "tls: false — no key exchange at all"))
    return rows


def _cnpg_rows(rel: str, doc: dict) -> list[dict]:
    spec = doc.get("spec") or {}
    params = ((spec.get("postgresql") or {}).get("parameters")) or {}
    groups = params.get("ssl_groups") or params.get("ssl_ecdh_curve")
    rows = []
    if groups:
        status = "interim-ok" if MLKEM_RE.search(str(groups)) else "gap"
        rows.append(_row("key-exchange", "postgres-server", rel, _name(doc), str(groups), status,
                         "explicit server group list"))
    else:
        rows.append(_row("key-exchange", "postgres-server", rel, _name(doc), "server default groups",
                         "unknown-default",
                         "no ssl_groups/ssl_ecdh_curve: the Postgres build's default list decides"))
    bos = (spec.get("backup") or {}).get("barmanObjectStore")
    if isinstance(bos, dict):
        enc = {str((bos.get(k) or {}).get("encryption") or "") for k in ("data", "wal")} - {""}
        if enc and not enc <= {"AES256", "aws:kms"}:
            rows.append(_row("at-rest", "cnpg-backup", rel, _name(doc), ",".join(sorted(enc)), "gap",
                             "backup encryption other than AES-256 / KMS"))
        else:
            rows.append(_row("at-rest", "cnpg-backup", rel, _name(doc),
                             ",".join(sorted(enc)) or "S3 default SSE-S3 (AES-256)", "compliant",
                             "barman data/wal encryption, or S3's default object encryption (AES-256)"))
    return rows


_HCL_LISTENER = re.compile(r'listener\s+"tcp"\s*\{(.*?)\n\s*\}', re.S)


def _openbao_rows(rel: str, text: str) -> list[dict]:
    rows = []
    subject = Subjects()
    for m in _HCL_LISTENER.finditer(text):
        body = "\n".join(l.split("#", 1)[0] for l in m.group(1).splitlines())
        addr = re.search(r'address\s*=\s*"([^"]+)"', body)
        subj = subject("openbao-listener", addr.group(1) if addr else "no address")
        if re.search(r"tls_disable\s*=\s*(1|true|\"1\"|\"true\")", body):
            rows.append(_row("key-exchange", "openbao-listener", rel, subj, "plaintext", "gap",
                             "tls_disable — no key exchange on this listener"))
        else:
            mv = re.search(r'tls_min_version\s*=\s*"([^"]+)"', body)
            ver = f"TLS (min {mv.group(1) if mv else 'default'})"
            pref = re.search(r'tls_key_exchange_preferences\s*=\s*\[([^\]]*)\]', body)
            groups = re.findall(r'"([^"]+)"', pref.group(1)) if pref else []
            if groups and MLKEM_RE.search(groups[0]):
                rows.append(_row("key-exchange", "openbao-listener", rel, subj,
                                 f"{ver}, {', '.join(groups)}", "interim-ok",
                                 "tls_key_exchange_preferences: hybrid ML-KEM group first; classical fallbacks"))
            elif groups:
                rows.append(_row("key-exchange", "openbao-listener", rel, subj,
                                 f"{ver}, {', '.join(groups)}", "gap",
                                 "tls_key_exchange_preferences pins no ML-KEM group first"))
            else:
                rows.append(_row("key-exchange", "openbao-listener", rel, subj, ver, "unknown-default",
                                 "groups come from the OpenBao binary's Go crypto/tls defaults; version not pinned here"))
    return rows


_FROM_TEMURIN = re.compile(r"^FROM\s+(?:--platform=\S+\s+)?eclipse-temurin:(\d+)[^\s@]*", re.M)
_FROM_GOLDEN = re.compile(r"^FROM\s+(?:--platform=\S+\s+)?openbank-golden-runtime(?::\S+)?\s*$", re.M)


def _dockerfile_rows(rel: str, text: str) -> list[dict]:
    rows = []
    majors = {int(m) for m in _FROM_TEMURIN.findall(text)}
    if _FROM_GOLDEN.search(text):
        majors.add(25)
    for major in sorted(majors):
        if major >= JDK_HYBRID_MIN_MAJOR:
            rows.append(_row("key-exchange", "jvm-default-named-groups", rel, f"temurin-{major}",
                             "X25519MLKEM768 first, then x25519/secp256r1/...", "interim-ok",
                             "JDK default named groups (measured on Temurin 25.0.5); no service pins jdk.tls.namedGroups"))
        else:
            rows.append(_row("key-exchange", "jvm-default-named-groups", rel, f"temurin-{major}",
                             "classical groups only", "gap", "JDK below 25 offers no ML-KEM group"))
    return rows


_TLS_OVERRIDE = re.compile(
    r"(jdk\.tls\.namedGroups|named-groups|quarkus\.tls\.[\w.-]*?(protocols|cipher-suites))\s*[:=]\s*(.+)")


def _override_rows(rel: str, text: str) -> list[dict]:
    rows = []
    subject = Subjects()
    for line in text.splitlines():
        code = line.split("#", 1)[0]
        m = _TLS_OVERRIDE.search(code)
        if not m:
            continue
        val = m.group(3).strip()
        status = "interim-ok" if MLKEM_RE.search(val) or "protocols" in m.group(1) else "gap"
        rows.append(_row("key-exchange", "jvm-tls-override", rel,
                         subject("jvm-tls-override", m.group(1)), val, status,
                         "explicit TLS override in service config"))
    return rows


# ── at rest (terraform) ──────────────────────────────────────────────────────────────────────────
_TF_RES = re.compile(r'^resource\s+"([\w]+)"\s+"([\w-]+)"\s*\{', re.M)


def _tf_blocks(text: str):
    """(type, name, body) for each top-level resource; brace-matched, good enough for HCL here."""
    for m in _TF_RES.finditer(text):
        depth, i = 1, m.end()
        while i < len(text) and depth:
            depth += {"{": 1, "}": -1}.get(text[i], 0)
            i += 1
        yield m.group(1), m.group(2), text[m.end():i - 1]


_TF_TOP = re.compile(r'^(\w+)((?:[ \t]+"[^"\n]+")*)[ \t]*\{', re.M)


def _tf_address(text: str, pos: int) -> str:
    """Address of the top-level block holding `pos`: `<type>.<name>` for a resource (as OpenTofu
    prints it), `<block>[.<label>...]` for anything else, e.g. `locals` or `module.x`."""
    last = None
    for m in _TF_TOP.finditer(text, 0, pos):
        last = m
    if last is None:
        return "top-level"
    labels = re.findall(r'"([^"]+)"', last.group(2))
    return ".".join(labels if last.group(1) == "resource" else [last.group(1), *labels])


def _tf_rows(rel: str, text: str, sse_by_bucket: dict) -> list[dict]:
    rows = []
    subject = Subjects()
    for typ, name, body in _tf_blocks(text):
        code = "\n".join(l.split("#", 1)[0] for l in body.splitlines())
        if typ == "aws_kms_key":
            spec = re.search(r'(?:customer_master_key_spec|key_spec)\s*=\s*"([^"]+)"', code)
            usage = re.search(r'key_usage\s*=\s*"([^"]+)"', code)
            if usage and usage.group(1) != "ENCRYPT_DECRYPT":
                continue  # signing keys live in the signing inventory
            s = spec.group(1) if spec else "SYMMETRIC_DEFAULT"
            ok = s == "SYMMETRIC_DEFAULT"
            rows.append(_row("at-rest", "aws-kms-key", rel, name,
                             "AES-256-GCM" if ok else s, "compliant" if ok else "gap",
                             "KMS SYMMETRIC_DEFAULT is AES-256-GCM" if ok else "non-AES-256 encryption key"))
        elif typ == "aws_s3_bucket":
            alg = sse_by_bucket.get(name)
            rows.append(_row("at-rest", "s3-bucket-sse", rel, name, alg or "S3 default SSE-S3 (AES-256)",
                             "compliant" if alg in (None, "AES256", "aws:kms", "aws:kms:dsse") else "gap",
                             "explicit SSE configuration" if alg else "S3 encrypts every new object with SSE-S3 AES-256 by default"))
        elif typ == "aws_ecr_repository" or "encryption_configuration" in code and typ.startswith("aws_ecr"):
            et = re.search(r'encryption_type\s*=\s*"([^"]+)"', code)
            v = et.group(1) if et else "AES256"
            rows.append(_row("at-rest", "ecr-repository", rel, name, v,
                             "compliant" if v in ("AES256", "KMS", "KMS_DSSE") else "gap",
                             "ECR AES256 = SSE-S3 AES-256; KMS = SYMMETRIC_DEFAULT"))
        elif typ == "aws_eks_cluster":
            enc = "encryption_config" in code
            rows.append(_row("at-rest", "eks-secrets-encryption", rel, name,
                             "KMS envelope (AES-256-GCM)" if enc else "EKS default", "compliant",
                             "Secrets envelope-encrypted with a KMS SYMMETRIC_DEFAULT key" if enc
                             else "EKS encrypts etcd volumes with AES-256 by default"))
        elif typ == "vault_transit_secret_backend_key":
            t = re.search(r'\btype\s*=\s*"([^"]+)"', code)
            v = t.group(1) if t else "aes256-gcm96"
            if not re.match(r"aes|chacha|xchacha", v):
                continue  # signing / HMAC keys are not encryption at rest
            rows.append(_row("at-rest", "openbao-transit-key", rel, name, v,
                             "compliant" if v == "aes256-gcm96" else "gap",
                             "CNSA 2.0 symmetric = AES-256"))
    for m in re.finditer(r"blockDeviceMappings\s*=\s*\[(.*?)\]", text, re.S):
        enc = re.search(r"encrypted\s*=\s*(true|\"true\")", m.group(1))
        rows.append(_row("at-rest", "ebs-volume", rel,
                         subject("ebs-volume", f"{_tf_address(text, m.start())}/blockDeviceMappings"),
                         "EBS AES-256-XTS" if enc else "unencrypted", "compliant" if enc else "gap",
                         "EBS encryption uses AES-256 (XTS) under a KMS key"))
    for m in re.finditer(r'provisioner\s*=\s*"ebs\.csi\.aws\.com"(.*?)\n\s*\}', text, re.S):
        enc = re.search(r"encrypted\s*=\s*\"?true", m.group(1))
        rows.append(_row("at-rest", "ebs-volume", rel,
                         subject("ebs-volume", f"{_tf_address(text, m.start())}/StorageClass"),
                         "EBS AES-256-XTS" if enc else "unencrypted", "compliant" if enc else "gap",
                         "EBS CSI StorageClass parameters.encrypted"))
    return rows


def _s3_sse(texts: dict[str, str]) -> dict[str, str]:
    out = {}
    for text in texts.values():
        for typ, _name, body in _tf_blocks(text):
            if typ != "aws_s3_bucket_server_side_encryption_configuration":
                continue
            b = re.search(r"aws_s3_bucket\.([\w-]+)\.", body)
            a = re.search(r'sse_algorithm\s*=\s*"([^"]+)"', body)
            if b and a:
                out[b.group(1)] = a.group(1)
    return out


# ── at rest (application code) + hashes ──────────────────────────────────────────────────────────
_CIPHER = re.compile(r'Cipher\.getInstance\(\s*("([^"]+)"|(\w+))')
_KEYLEN = re.compile(r"(KEY_(?:LENGTH|SIZE)_?(BYTES|BITS)?\w*)\s*=\s*(\d+)")


def _cipher_rows(rel: str, text: str) -> list[dict]:
    rows = []
    subject = Subjects()
    for m in _CIPHER.finditer(text):
        tr = m.group(2)
        if tr is None:
            c = re.search(rf"\b{re.escape(m.group(3))}\s*=\s*\"([^\"]+)\"", text)
            tr = c.group(1) if c else m.group(3)
        bits = None
        for k in _KEYLEN.finditer(text):
            n = int(k.group(3))
            bits = n * 8 if (k.group(2) or "BYTES") == "BYTES" and n <= 64 else n
        alg = f"{tr} ({bits}-bit key)" if bits else tr
        if not tr.upper().startswith("AES"):
            status, why = "gap", "not AES"
        elif bits == 256:
            status, why = "compliant", "AES with a 256-bit key"
        elif bits:
            status, why = "gap", f"AES with a {bits}-bit key; CNSA 2.0 requires 256"
        else:
            status, why = "unknown-default", "AES key length not derivable from the file"
        rows.append(_row("at-rest", "app-cipher", rel, subject("app-cipher", tr), alg, status, why))
    return rows


_HASHES = (
    ("SHA-256", re.compile(r'"SHA-?256"|Hmac ?SHA-?256|HMAC_?SHA_?256|sha256\(', re.I)),
    ("SHA-384", re.compile(r'"SHA-?384"|Hmac ?SHA-?384|HMAC_?SHA_?384', re.I)),
    ("SHA-512", re.compile(r'"SHA-?512"|Hmac ?SHA-?512|HMAC_?SHA_?512', re.I)),
    ("SHA-1", re.compile(r'"SHA-?1"|Hmac ?SHA-?1\b|HMAC_?SHA_?1\b', re.I)),
    ("MD5", re.compile(r'"MD5"|HmacMD5', re.I)),
)


def strip_comments(src: str) -> str:
    """Drop comments."""
    src = re.sub(r"/\*.*?\*/", lambda m: "\n" * m.group(0).count("\n"), src, flags=re.S)
    return "\n".join("" if l.lstrip().startswith("//") else l for l in src.splitlines())


def _hash_rows(files: dict[str, str]) -> list[dict]:
    counts: dict[tuple[str, str], int] = {}
    for rel, text in files.items():
        code = strip_comments(text)
        module = rel.split("/src/main/", 1)[0]
        for alg, rx in _HASHES:
            if rx.search(code):
                counts[(module, alg)] = counts.get((module, alg), 0) + 1
    rows = []
    for (module, alg), n in sorted(counts.items()):
        status = "compliant" if alg in ("SHA-384", "SHA-512") else "gap"
        rows.append(_row("integrity-hash", "hash-usage", module, alg, f"{alg} in {n} file(s)", status,
                         "CNSA 2.0 hashing is SHA-384/512; listed only, never gated"))
    return rows


# ── derive ───────────────────────────────────────────────────────────────────────────────────────
def derive(root: pathlib.Path) -> list[dict]:
    files = tracked(root)
    rows: list[dict] = []
    tf = {f: _read(root, f) for f in files if f.startswith("openbank-infra/aws/") and f.endswith(".tf")}
    sse = _s3_sse(tf)
    for rel in sorted(tf):
        rows += _tf_rows(rel, tf[rel], sse)
    code: dict[str, str] = {}
    for rel in files:
        base = rel.rsplit("/", 1)[-1]
        if rel.startswith("openbank-infra/gitops/") and rel.endswith((".yaml", ".yml")):
            text = _read(root, rel)
            if 'listener "tcp"' in text and "openbao" in rel:
                rows += _openbao_rows(rel, text)
            if "kind:" not in text:
                continue
            for doc in _docs(text):
                kind, api = doc.get("kind"), str(doc.get("apiVersion", ""))
                if kind == "ClientTrafficPolicy":
                    rows += _ctp_rows(rel, doc)
                elif kind == "Certificate" and api.startswith("cert-manager.io"):
                    rows += _cert_rows(rel, doc)
                elif kind == "Kafka" and api.startswith("kafka.strimzi.io"):
                    rows += _kafka_rows(rel, doc)
                elif kind == "Cluster" and api.startswith("postgresql.cnpg.io"):
                    rows += _cnpg_rows(rel, doc)
        elif base.startswith("Dockerfile") or base.endswith(".Dockerfile"):
            rows += _dockerfile_rows(rel, _read(root, rel))
        elif "/src/main/resources/application" in rel and rel.endswith((".yaml", ".yml", ".properties")):
            rows += _override_rows(rel, _read(root, rel))
        if ("/src/main/" in rel and rel.endswith((".kt", ".java"))
                and not rel.startswith("openbank-libs-testing/")):
            text = _read(root, rel)
            code[rel] = text
            if "Cipher.getInstance" in text:
                rows += _cipher_rows(rel, strip_comments(text))
    rows += _hash_rows(code)
    seen: set[str] = set()
    for r in rows:
        if r["id"] in seen:
            raise ValueError(f"duplicate row id {r['id']}")
        seen.add(r["id"])
    order = {c: i for i, c in enumerate(("key-exchange", "at-rest", "integrity-hash"))}
    return sorted(rows, key=lambda r: (order[r["category"]], r["kind"], r["file"], r["subject"]))


def load_acks(root: pathlib.Path) -> list[dict]:
    try:
        rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    except OSError:
        return []
    return list(((rules.get(RULES_KEY) or {}).get("acknowledged")) or [])


def _ack_matches(ack: dict, row: dict) -> bool:
    return (row["category"] in GATED_CATEGORIES and ack.get("kind") == row["kind"]
            and ack.get("status") == row["cnsaStatus"]
            and re.search(ack.get("files") or "", row["file"]) is not None)


def build(root: pathlib.Path) -> dict:
    rows = derive(root)
    acks = load_acks(root)
    for r in rows:
        a = next((a for a in acks if _ack_matches(a, r)), None)
        r["acknowledged"] = None if a is None else {
            "reason": a.get("reason"), "owner": a.get("owner"), "issue": a.get("issue"),
            "reviewAfter": str(a.get("review_after") or "")}
    summary: dict[str, dict[str, int]] = {}
    for r in rows:
        summary.setdefault(r["category"], {s: 0 for s in STATUSES})[r["cnsaStatus"]] += 1
    return {
        "generatedBy": ".github/scripts/gen-crypto-inventory.py",
        "source": "declared",
        "targets": {"keyExchange": "ML-KEM-1024 (hybrid X25519MLKEM768 interim)",
                    "symmetric": "AES-256", "hash": "SHA-384/512", "signature": "ML-DSA-87"},
        "gatedCategories": list(GATED_CATEGORIES),
        "summary": summary,
        "entries": rows,
    }


def render(root: pathlib.Path) -> str:
    return json.dumps(build(root), indent=2, ensure_ascii=False) + "\n"


def gate(root: pathlib.Path, today: _dt.date | None = None) -> list[str]:
    today = today or _dt.date.today()
    rows = derive(root)
    acks = load_acks(root)
    errs = []
    for a in acks:
        for k in ("kind", "status", "reason", "owner", "issue", "review_after"):
            if not a.get(k):
                errs.append(f"acknowledgement {a.get('kind')}/{a.get('status')} lacks '{k}'")
        if a.get("status") not in NEEDS_ACK:
            errs.append(f"acknowledgement {a.get('kind')} has status {a.get('status')!r}; only gap/unknown-default need one")
        try:
            if _dt.date.fromisoformat(str(a.get("review_after"))) < today:
                errs.append(f"acknowledgement {a.get('kind')}/{a.get('status')} expired on {a.get('review_after')}")
        except ValueError:
            errs.append(f"acknowledgement {a.get('kind')}/{a.get('status')} has no ISO review_after")
        if not any(_ack_matches(a, r) for r in rows):
            errs.append(f"STALE acknowledgement {a.get('kind')}/{a.get('status')} files={a.get('files')!r}: matches no row")
    for r in rows:
        if r["category"] in GATED_CATEGORIES and r["cnsaStatus"] in NEEDS_ACK \
                and not any(_ack_matches(a, r) for a in acks):
            errs.append(f"UNACKNOWLEDGED {r['cnsaStatus']}: {r['kind']} {r['file']} [{r['subject']}] {r['algorithm']}")
    return errs


# ── self-test ────────────────────────────────────────────────────────────────────────────────────
def _w(path: pathlib.Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)


def _fixture(tmp: pathlib.Path, compliant: bool) -> None:
    g = tmp / "openbank-infra/gitops/components"
    curves = "[X25519MLKEM768, X25519]" if compliant else "[X25519, P-256]"
    _w(g / "edge/ctp.yaml", f"""apiVersion: gateway.envoyproxy.io/v1alpha1
kind: ClientTrafficPolicy
metadata: {{name: edge, namespace: gw}}
spec:
  tls:
    ecdhCurves: {curves}
""")
    pk = "{algorithm: ECDSA, size: 384}" if compliant else "{algorithm: ECDSA, size: 256}"
    _w(g / "svc/cert.yaml", f"""apiVersion: cert-manager.io/v1
kind: Certificate
metadata: {{name: svc-tls, namespace: svc}}
spec:
  privateKey: {pk}
""")
    if compliant:
        _w(g / "openbao/openbao.yaml", 'config: |\n  listener "tcp" {\n    address = "[::]:8200"\n'
                                       '    tls_min_version = "tls13"\n'
                                       '    tls_key_exchange_preferences = ["X25519MLKEM768", "X25519"]\n  }\n')
    if not compliant:
        _w(g / "svc/cert-default.yaml", "apiVersion: cert-manager.io/v1\nkind: Certificate\n"
                                        "metadata: {name: legacy}\nspec: {}\n")
        _w(g / "openbao/openbao.yaml", 'config: |\n  listener "tcp" {\n    tls_disable = 1\n'
                                       '    address = "[::]:8200"\n  }\n')
    jdk = "25" if compliant else "21"
    _w(tmp / "openbank-x/Dockerfile", f"FROM eclipse-temurin:{jdk}-jre@sha256:abc\n")
    sse = "AES256"
    _w(tmp / "openbank-infra/aws/envs/e/main.tf", f'''
resource "aws_kms_key" "data" {{
  enable_key_rotation = true
}}
resource "aws_kms_key" "sign" {{
  customer_master_key_spec = "ECC_NIST_P256"
  key_usage = "SIGN_VERIFY"
}}
resource "aws_s3_bucket" "b" {{
  bucket = "x"
}}
resource "aws_s3_bucket_server_side_encryption_configuration" "b" {{
  bucket = aws_s3_bucket.b.id
  rule {{
    apply_server_side_encryption_by_default {{
      sse_algorithm = "{sse}"
    }}
  }}
}}
resource "vault_transit_secret_backend_key" "k" {{
  type = "{'aes256-gcm96' if compliant else 'chacha20-poly1305'}"
}}
resource "vault_transit_secret_backend_key" "s" {{
  type = "ed25519"
}}
locals {{
  nc = {{
    blockDeviceMappings = [{{
      ebs = {{
        encrypted = {'true' if compliant else 'false'}
      }}
    }}]
  }}
}}
resource "kubectl_manifest" "sc" {{
  yaml_body = yamlencode({{
    provisioner = "ebs.csi.aws.com"
    parameters = {{
      encrypted = "true"
    }}
  }})
}}
''')
    _w(tmp / "openbank-y/src/main/resources/application.properties",
       "jdk.tls.namedGroups=X25519MLKEM768\n%dev.jdk.tls.namedGroups=X25519MLKEM768\n")
    keylen = 32 if compliant else 16
    _w(tmp / "openbank-y/src/main/kotlin/C.kt", f'''
// Cipher.getInstance("DES") in a comment must not count
class C {{
  fun f() = Cipher.getInstance(TRANSFORMATION)
  fun g() = Cipher.getInstance(TRANSFORMATION)
  companion object {{
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val KEY_LENGTH_BYTES = {keylen}
  }}
  val d = MessageDigest.getInstance("{'SHA-384' if compliant else 'SHA-256'}")
}}
''')
    _w(tmp / "openbank-libs-testing/src/main/kotlin/T.kt", 'val c = Cipher.getInstance("DES")\n')


def _shift_lines(tmp: pathlib.Path) -> int:
    """Push every scanned source two lines down with comments only: nothing it configures moves."""
    n = 0
    for p in sorted(tmp.rglob("*")):
        if p.is_file() and p.suffix in (".tf", ".kt", ".properties", ".yaml"):
            mark = "//" if p.suffix == ".kt" else "#"
            p.write_text(f"{mark} unrelated\n{mark} unrelated\n" + p.read_text())
            n += 1
    return n


def self_test() -> int:
    failures: list[str] = []
    cases = 0

    def expect(cond: bool, msg: str) -> None:
        nonlocal cases
        cases += 1
        if not cond:
            failures.append(msg)

    for compliant in (True, False):
        with tempfile.TemporaryDirectory() as d:
            tmp = pathlib.Path(d)
            _fixture(tmp, compliant)
            rows = derive(tmp)
            by = {(r["kind"], r["subject"]): r for r in rows}
            label = "compliant" if compliant else "gap"
            gated_bad = [r for r in rows if r["category"] in GATED_CATEGORIES and r["cnsaStatus"] in NEEDS_ACK]
            expect(not any("libs-testing" in r["file"] for r in rows), f"{label}: libs-testing must be skipped")
            expect(not any(r["subject"] in ("sign", "s") for r in rows), f"{label}: signing keys must not be rows")
            expect(render(tmp) == render(tmp), f"{label}: output not deterministic")
            # An edit ABOVE a row must not change the inventory (PR #20367 made it stale that way).
            before = render(tmp)
            expect(_shift_lines(tmp) >= 5, f"{label}: the line-shift case lost its corpus")
            expect(render(tmp) == before, f"{label}: a pure line shift changed the inventory")
            unnamed = {(r["kind"], r["subject"]) for r in rows
                       if r["kind"] in ("ebs-volume", "app-cipher", "jvm-tls-override")}
            expect(unnamed == {("ebs-volume", "locals/blockDeviceMappings"), ("ebs-volume", "kubectl_manifest.sc/StorageClass"),
                               ("app-cipher", "AES/GCM/NoPadding"), ("app-cipher", "AES/GCM/NoPadding#2"),
                               ("jvm-tls-override", "jdk.tls.namedGroups"), ("jvm-tls-override", "jdk.tls.namedGroups#2")},
                   f"{label}: unnamed rows need stable, unique subjects, got {sorted(unnamed)}")
            if compliant:
                # known-NEGATIVE: a compliant tree must flag nothing
                expect(gated_bad == [], f"compliant fixture flagged: {[(r['kind'], r['subject']) for r in gated_bad]}")
                expect(gate(tmp) == [], f"compliant fixture: gate must be green, got {gate(tmp)}")
                expect(by[("envoy-client-traffic-policy", "gw/edge")]["cnsaStatus"] == "interim-ok", "hybrid CTP must be interim-ok")
                expect(by[("cert-manager-certificate", "svc/svc-tls")]["cnsaStatus"] == "interim-ok", "P-384 cert must be interim-ok")
                expect(by[("app-cipher", "AES/GCM/NoPadding")]["cnsaStatus"] == "compliant", "AES-256 cipher must be compliant")
                expect(by[("hash-usage", "SHA-384")]["cnsaStatus"] == "compliant", "SHA-384 must be compliant")
                expect(by[("aws-kms-key", "data")]["cnsaStatus"] == "compliant", "symmetric KMS key must be compliant")
                expect(by[("openbao-listener", "[::]:8200")]["cnsaStatus"] == "interim-ok",
                       "OpenBao listener preferring X25519MLKEM768 must be interim-ok")
            else:
                # known-POSITIVE: every planted gap must be flagged
                want = {("envoy-client-traffic-policy", "gw/edge"), ("cert-manager-certificate", "svc/svc-tls"),
                        ("cert-manager-certificate", "legacy"), ("openbao-listener", "[::]:8200"),
                        ("jvm-default-named-groups", "temurin-21"), ("openbao-transit-key", "k"),
                        ("app-cipher", "AES/GCM/NoPadding")}
                got = {(r["kind"], r["subject"]) for r in gated_bad}
                expect(want <= got, f"gap fixture: missing flags {sorted(want - got)}")
                expect(any(r["kind"] == "ebs-volume" for r in gated_bad), "unencrypted EBS must be flagged")
                expect(by[("cert-manager-certificate", "legacy")]["algorithm"] == "RSA-2048", "absent privateKey must read RSA-2048")
                expect(by[("hash-usage", "SHA-256")]["cnsaStatus"] == "gap", "SHA-256 hash must be listed as gap")
                expect(len(gate(tmp)) == len(gated_bad), "gate must report every unacknowledged gap")
                # an acknowledgement silences its rows; a stale/expired one fails
                _w(tmp / RULES_REL, yaml.safe_dump({RULES_KEY: {"acknowledged": [
                    {"kind": k, "status": "gap", "reason": "r", "owner": "o", "issue": "#1",
                     "review_after": "2999-01-01"} for k in sorted({r["kind"] for r in gated_bad})]
                    + [{"kind": "kafka-listener", "status": "gap", "reason": "r", "owner": "o",
                        "issue": "#1", "review_after": "2000-01-01"}]}}))
                errs = gate(tmp)
                expect(not any(e.startswith("UNACKNOWLEDGED") for e in errs), f"acks must silence rows: {errs}")
                expect(any(e.startswith("STALE") for e in errs), "a stale acknowledgement must fail")
                expect(any("expired" in e for e in errs), "an expired acknowledgement must fail")
                expect(build(tmp)["entries"][0].get("acknowledged") is not None
                       or any(r["acknowledged"] for r in build(tmp)["entries"]), "acks must be joined onto rows")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    if "--gate" in argv:
        errs = gate(ROOT)
        n = sum(1 for r in derive(ROOT) if r["category"] in GATED_CATEGORIES)
        print(f"SUBJECTS={n}")
        for e in errs:
            print(f"::error title=Crypto inventory::{e}")
        print(f"crypto-inventory-exceptions: {n} gated rows, {len(errs)} finding(s)")
        return 1 if errs else 0
    out = ROOT / OUT_REL
    text = render(ROOT)
    n = len(json.loads(text)["entries"])
    if "--check" in argv:
        current = out.read_text(encoding="utf-8") if out.exists() else ""
        print(f"SUBJECTS={n}")
        if current != text:
            sys.stderr.write(f"::error title=Crypto inventory::{OUT_REL} is stale — run "
                             "'python3 .github/scripts/gen-crypto-inventory.py' and commit the result.\n")
            return 1
        print(f"crypto-inventory: {OUT_REL} is in sync ({n} rows).")
        return 0
    out.write_text(text, encoding="utf-8")
    print(f"crypto-inventory: wrote {OUT_REL} ({n} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
