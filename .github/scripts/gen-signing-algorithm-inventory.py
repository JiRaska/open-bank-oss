#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Generate openbank-admin-ui/signing-algorithm-inventory.json — WHERE the platform signs or
verifies tokens with which algorithm, DERIVED from the tree (ADR-0391, issue #17863).

Why derived: a hand-kept list of "who still uses RSA" drifts the day a client is added. Every
row here is read from the artefact that actually configures it:

  * Keycloak realm templates (openbank-infra/gitops/**/*realm-template.json):
      - `defaultSignatureAlgorithm` (ABSENT means Keycloak's own default, RS256 — reported as
        such, never as "unknown"),
      - the signing key providers under `components["org.keycloak.keys.KeyProvider"]` (a realm
        that declares NONE gets Keycloak's generated RSA key — reported as an implicit RS256 key),
      - per-client `*.signed.response.alg` (what the BANK signs for that client) and
        `token.endpoint.auth.signing.alg` (what the CLIENT signs its assertion with).
  * gitops workloads (openbank-infra/gitops/**/*.yaml): every container that configures a Quarkus
    OIDC verifier (`QUARKUS_OIDC_*` env, excluding the `QUARKUS_OIDC_CLIENT_*` token client) and
    the `QUARKUS_OIDC[_<TENANT>]_TOKEN_SIGNATURE_ALGORITHM` it pins — or that it pins nothing.

Everything here is DECLARED state (what the repo says). It is never presented as measured: the
admin UI measures the live JWKS separately and labels the two apart.

Exposure rule (stated in the output, not implied): the customer realm `openbank-customers` faces
customers and third-party clients => `external`; the staff realm and every in-cluster verifier
=> `internal`.

Allowed RSA uses are declared in openbank-libs/governance/rules.yaml: signing_algorithm_exceptions
and joined onto the rows here so the UI can show reason + owner; the enforcement lives in
check-signing-algorithm-exceptions.py, which uses derive() below on the live tree.

Regenerate: python3 .github/scripts/gen-signing-algorithm-inventory.py
Verify:     python3 .github/scripts/gen-signing-algorithm-inventory.py --check
Self-test:  python3 .github/scripts/gen-signing-algorithm-inventory.py --self-test
"""
from __future__ import annotations

import json
import pathlib
import re
import sys
import tempfile
from urllib.parse import quote

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT_REL = "openbank-admin-ui/signing-algorithm-inventory.json"
GITOPS_REL = "openbank-infra/gitops"
RULES_REL = "openbank-libs/governance/rules.yaml"
EXTERNAL_REALMS = {"openbank-customers"}
KEYCLOAK_DEFAULT_ALG = "RS256"  # Keycloak's default when a realm declares none

PIN_RE = re.compile(r"^QUARKUS_OIDC_(?:([A-Z0-9_]+)_)?TOKEN_SIGNATURE_ALGORITHM$")
def classify_client_attr(attr: str) -> tuple[str, str] | None:
    """(kind, signer) for any algorithm-bearing client attribute; None if it carries no algorithm.
    Open-ended on purpose: an attribute ending in `.alg` that is not recognised becomes
    `client-unknown-alg`, which the gate treats as needing a declaration (fail closed)."""
    if not attr.endswith(".alg"):
        return None
    if attr.endswith("signed.response.alg"):
        return ("client-token-signing", "bank")
    if attr.endswith(("signing.alg", "signature.alg")):
        return ("client-assertion", "client")
    return ("client-unknown-alg", "unknown")
# Key providers that SIGN tokens. rsa-enc / aes are encryption keys, not signing ones.
SIGNING_PROVIDERS = {"rsa-generated", "rsa", "java-keystore", "ecdsa-generated", "eddsa-generated",
                     "hmac-generated", "hmac-generated-hs512"}


def rid(*parts: object) -> str:
    """Row id: every component percent-encoded, so ':' inside a client id or path cannot forge a
    collision, and every id carries its SOURCE FILE so two files can never share one exception."""
    return ":".join(quote(str(p), safe="") for p in parts)


# Files that may legitimately fail to parse as YAML (templating). A file that fails to parse AND
# mentions QUARKUS_OIDC_ and is not listed here becomes an `unparseable` row, which fails closed.
UNPARSEABLE_ALLOWLIST: set[str] = set()


def family(alg: str | None) -> str:
    if not alg:
        return "unpinned"
    a = alg.upper()
    if a.startswith(("RS", "PS")):
        return "RSA"
    if a.startswith("ES") or a in {"EDDSA", "ED25519", "ED448"}:
        return "EC"
    if a.startswith("HS"):
        return "HMAC"
    return "other"


def _realm_rows(path: pathlib.Path, rel: str) -> list[dict]:
    doc = json.loads(path.read_text(encoding="utf-8"))
    realm = doc.get("realm") or path.stem
    exposure = "external" if realm in EXTERNAL_REALMS else "internal"
    rows: list[dict] = []
    base = {"realm": realm, "signer": "bank", "exposure": exposure, "file": rel}
    default = doc.get("defaultSignatureAlgorithm")
    rows.append({**base, "id": rid("realm-default", rel, realm), "kind": "realm-default", "subject": realm,
                 "algorithm": default or KEYCLOAK_DEFAULT_ALG, "implicit": default is None})
    providers = (doc.get("components") or {}).get("org.keycloak.keys.KeyProvider")
    if providers is None:
        rows.append({**base, "id": rid("realm-key", rel, realm, "implicit-rsa-generated"),
                     "kind": "realm-signing-key", "subject": "rsa-generated (Keycloak default, undeclared)",
                     "algorithm": KEYCLOAK_DEFAULT_ALG, "implicit": True})
    for p in providers or []:
        pid = p.get("providerId") or ""
        if pid not in SIGNING_PROVIDERS:
            continue
        cfg = p.get("config") or {}
        def first(k: str, cfg: dict = cfg) -> str | None:  # Keycloak config values are lists
            return (cfg.get(k) or [None])[0]
        if first("enabled") == "false":
            continue  # a DISABLED key is not in the JWKS: it neither signs nor verifies
        # A PASSIVE key (active=false) signs nothing but is still published and still VERIFIES
        # tokens — an RSA one keeps RS256 acceptable, so it is a row and needs a declaration too.
        passive = first("active") == "false"
        if pid.startswith("ecdsa"):
            curve = first("ecdsaEllipticCurveKey") or "P-256"
            alg = {"P-256": "ES256", "P-384": "ES384", "P-521": "ES512"}.get(curve, "ES256")
        elif pid.startswith("eddsa"):
            alg = "EdDSA"
        elif pid.startswith("hmac"):
            alg = first("algorithm") or "HS256"
        else:
            alg = first("algorithm") or "RS256"
        rows.append({**base, "id": rid("realm-key", rel, realm, p.get("name") or pid),
                     "kind": "realm-verification-key" if passive else "realm-signing-key",
                     "subject": p.get("name") or pid, "algorithm": alg, "implicit": False})
    for c in doc.get("clients") or []:
        attrs = c.get("attributes") or {}
        for attr in sorted(attrs):
            cls = classify_client_attr(attr)
            if cls is None:
                continue
            kind, signer = cls
            alg = attrs.get(attr)
            if alg is None or (alg == "" and kind != "client-unknown-alg"):
                continue  # no override: the client inherits the realm default row above
            rows.append({**base, "id": rid("client", rel, realm, c.get("clientId"), attr), "kind": kind,
                         "subject": f"{c.get('clientId')} ({attr})", "algorithm": str(alg),
                         "implicit": False, "signer": signer})
    return rows


def _containers(node):
    """Every container dict under a workload document, whatever the kind nesting."""
    if isinstance(node, dict):
        for k, v in node.items():
            if k in ("containers", "initContainers") and isinstance(v, list):
                for c in v:
                    if isinstance(c, dict):
                        yield c
            else:
                yield from _containers(v)
    elif isinstance(node, list):
        for v in node:
            yield from _containers(v)


def _configmaps(directory: pathlib.Path, cache: dict) -> dict:
    """name -> data for every ConfigMap declared in the same directory (= kustomization)."""
    if directory not in cache:
        found: dict = {}
        for f in sorted(list(directory.glob("*.yaml")) + list(directory.glob("*.yml"))):
            try:
                for d in yaml.safe_load_all(f.read_text(encoding="utf-8")):
                    if isinstance(d, dict) and d.get("kind") == "ConfigMap":
                        found[(d.get("metadata") or {}).get("name")] = d.get("data") or {}
            except yaml.YAMLError:
                continue
        cache[directory] = found
    return cache[directory]


def _resolve_pin(e: dict, directory: pathlib.Path, cache: dict) -> str | None:
    """The pinned value, or None when it cannot be resolved (=> `unresolved`, fails closed)."""
    if "valueFrom" not in e or e.get("valueFrom") is None:
        return "" if e.get("value") is None else str(e.get("value"))
    ref = (e.get("valueFrom") or {}).get("configMapKeyRef") or {}
    data = _configmaps(directory, cache).get(ref.get("name"))
    if data is not None and ref.get("key") in data:
        return str(data[ref["key"]])
    return None  # secretKeyRef, fieldRef, or a ConfigMap this tree does not declare here


def _workload_rows(path: pathlib.Path, rel: str, cache: dict) -> list[dict]:
    text = path.read_text(encoding="utf-8", errors="replace")
    try:
        docs = list(yaml.safe_load_all(text))
    except yaml.YAMLError:
        if "QUARKUS_OIDC_" in text and rel not in UNPARSEABLE_ALLOWLIST:
            # Fail closed: a verifier we cannot read is not a verifier we may call compliant.
            return [{"id": rid("unparseable", rel), "kind": "unparseable", "realm": None, "signer": "bank",
                     "exposure": "internal", "file": rel, "subject": rel, "algorithm": None,
                     "implicit": False}]
        return []
    rows: list[dict] = []
    is_patch = "patch" in path.name
    for doc in docs:
        if not isinstance(doc, dict) or not doc.get("kind"):
            continue
        meta = doc.get("metadata") or {}
        workload = f"{doc['kind']}/{meta.get('name', '?')}"
        for c in _containers(doc.get("spec") or {}):
            env = [e for e in (c.get("env") or []) if isinstance(e, dict) and e.get("name")]
            oidc = [e for e in env if str(e["name"]).startswith("QUARKUS_OIDC_")
                    and not str(e["name"]).startswith("QUARKUS_OIDC_CLIENT_")]
            if not oidc:
                continue
            pins = [(PIN_RE.match(e["name"]), e) for e in oidc]
            pins = [(m, e) for m, e in pins if m]
            base = {"kind": "verifier-pin", "realm": None, "signer": "bank", "exposure": "internal", "file": rel}
            # A kustomize patch only ADDS to its base: no pin in the patch means "inherits the
            # base's pin", not "unpinned" — so a patch contributes explicit pins only. An explicit
            # EMPTY pin in a patch (value: "") does unset the base pin, and is a row (unpinned).
            if not pins and not is_patch:
                rows.append({**base, "id": rid("verifier", rel, workload, c.get("name"), "default"),
                             "subject": f"{workload} / {c.get('name')}", "algorithm": None, "implicit": True})
            for m, e in pins:
                tenant = (m.group(1) or "default").lower()
                value = _resolve_pin(e, path.parent, cache)
                rows.append({**base, "id": rid("verifier", rel, workload, c.get("name"), tenant),
                             "subject": f"{workload} / {c.get('name')}"
                                        + ("" if tenant == "default" else f" [tenant {tenant}]"),
                             "algorithm": "unresolved" if value is None else (value or None),
                             "implicit": False})
    return rows


def load_exceptions(root: pathlib.Path) -> list[dict]:
    rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    block = rules.get("signing_algorithm_exceptions") or {}
    return list(block.get("allowed") or [])


# Families that may stand WITHOUT a declaration. Everything else — RSA, unpinned, unresolved,
# unknown attribute, unparseable file — needs one (fail closed).
COMPLIANT_FAMILIES = {"EC", "HMAC"}


def derive(root: pathlib.Path) -> list[dict]:
    gitops = root / GITOPS_REL
    rows: list[dict] = []
    for p in sorted(gitops.rglob("*realm-template.json")):
        rows += _realm_rows(p, p.relative_to(root).as_posix())
    cache: dict = {}
    for p in sorted(list(gitops.rglob("*.yaml")) + list(gitops.rglob("*.yml"))):
        rows += _workload_rows(p, p.relative_to(root).as_posix(), cache)
    for r in rows:
        alg = r["algorithm"]
        if r["kind"] in ("unparseable", "client-unknown-alg") or alg == "unresolved":
            r["family"] = "other"
        else:
            r["family"] = family(alg)
    ids = [r["id"] for r in rows]
    dupes = sorted({i for i in ids if ids.count(i) > 1})
    if dupes:
        raise ValueError(f"duplicate derived row ids (one exception would cover several rows): {dupes}")
    rows.sort(key=lambda r: (r["exposure"] != "external", r["kind"], r["id"]))
    return rows


def build(root: pathlib.Path) -> dict:
    rows = derive(root)
    by_id = {e.get("id"): e for e in load_exceptions(root)}
    for r in rows:
        e = by_id.get(r["id"])
        r["exception"] = None if e is None else {
            "reason": e.get("reason"), "owner": e.get("owner"), "issue": e.get("issue")}
    return {
        "generatedBy": ".github/scripts/gen-signing-algorithm-inventory.py",
        "adr": "ADR-0391",
        "source": "declared",
        "exposureRule": "realm openbank-customers => external; staff realm and in-cluster verifiers => internal",
        "entries": rows,
    }


def render(root: pathlib.Path) -> str:
    return json.dumps(build(root), indent=2, ensure_ascii=False, sort_keys=False) + "\n"


# ── self-test: every manifest shape the generator claims to read, plus near-misses ──────────────
KC_REL = f"{GITOPS_REL}/components/keycloak"
SVC_REL = f"{GITOPS_REL}/components/svc"


def _fixture(tmp: pathlib.Path) -> None:
    kc = tmp / KC_REL
    kc.mkdir(parents=True)
    (kc / "realm-template.json").write_text(json.dumps({
        "realm": "staff",  # no defaultSignatureAlgorithm, no key providers => implicit RS256 twice
        "clients": [{"clientId": "tool", "attributes": {"id.token.signed.response.alg": "RS256"}},
                    {"clientId": "plain", "attributes": {"pkce.code.challenge.method": "S256"}}],
    }))
    (kc / "customers-realm-template.json").write_text(json.dumps({
        "realm": "openbank-customers", "defaultSignatureAlgorithm": "ES256",
        "components": {"org.keycloak.keys.KeyProvider": [
            {"name": "ec", "providerId": "ecdsa-generated", "config": {"ecdsaEllipticCurveKey": ["P-256"]}},
            {"name": "rsa-passive", "providerId": "rsa-generated", "config": {"active": ["false"]}},
            {"name": "rsa-off", "providerId": "rsa-generated", "config": {"enabled": ["false"]}},
            {"name": "enc", "providerId": "rsa-enc-generated", "config": {"algorithm": ["RSA-OAEP"]}},
        ]},
        "clients": [{"clientId": "ext", "attributes": {"token.endpoint.auth.signing.alg": "RS256"}},
                    {"clientId": "a:b", "attributes": {"id.token.encrypted.response.alg": "RSA-OAEP"}}],
    }))
    svc = tmp / SVC_REL
    svc.mkdir(parents=True)
    (svc / "svc.yaml").write_text("""
apiVersion: argoproj.io/v1alpha1
kind: Rollout
metadata: {name: pinned}
spec:
  template:
    spec:
      containers:
        - name: app
          env:
            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc}
            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}
            - {name: QUARKUS_OIDC_PARTNER_TOKEN_SIGNATURE_ALGORITHM, value: RS256}
            - name: QUARKUS_OIDC_CM_TOKEN_SIGNATURE_ALGORITHM
              valueFrom: {configMapKeyRef: {name: oidc-pins, key: alg}}
            - name: QUARKUS_OIDC_SECRET_TOKEN_SIGNATURE_ALGORITHM
              valueFrom: {secretKeyRef: {name: s, key: alg}}
---
apiVersion: v1
kind: ConfigMap
metadata: {name: oidc-pins}
data: {alg: ES256}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: unpinned}
spec:
  template:
    spec:
      containers:
        - name: app
          env:
            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc}
---
apiVersion: batch/v1
kind: CronJob
metadata: {name: client-only}
spec:
  jobTemplate:
    spec:
      template:
        spec:
          containers:
            - name: job
              env:
                - {name: QUARKUS_OIDC_CLIENT_AUTH_SERVER_URL, value: http://kc}
""")
    (svc / "broken.yaml").write_text("key: {{ not yaml\n")
    (svc / "broken-oidc.yaml").write_text("env: {{ QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM }}: [\n")
    (svc / "svc-env.patch.yaml").write_text(
        "kind: Rollout\nmetadata: {name: pinned}\nspec:\n  template:\n    spec:\n      containers:\n"
        "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://other}\n")
    (svc / "unset.patch.yaml").write_text(
        "kind: Rollout\nmetadata: {name: other}\nspec:\n  template:\n    spec:\n      containers:\n"
        "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: \"\"}\n")
    gov = tmp / "openbank-libs/governance"
    gov.mkdir(parents=True)
    (gov / "rules.yaml").write_text("signing_algorithm_exceptions:\n  allowed:\n"
                                    f"    - {{id: '{rid('client', KC_REL + '/realm-template.json', 'staff', 'tool', 'id.token.signed.response.alg')}', reason: r, owner: o, issue: '#1'}}\n")


KC_STAFF = f"{KC_REL}/realm-template.json"
KC_CUST = f"{KC_REL}/customers-realm-template.json"
SVC = f"{SVC_REL}/svc.yaml"
FIXTURE_EXPECT = {
    rid("realm-default", KC_STAFF, "staff"): ("RS256", "RSA", "internal"),
    rid("realm-key", KC_STAFF, "staff", "implicit-rsa-generated"): ("RS256", "RSA", "internal"),
    rid("client", KC_STAFF, "staff", "tool", "id.token.signed.response.alg"): ("RS256", "RSA", "internal"),
    rid("realm-default", KC_CUST, "openbank-customers"): ("ES256", "EC", "external"),
    rid("realm-key", KC_CUST, "openbank-customers", "ec"): ("ES256", "EC", "external"),
    rid("realm-key", KC_CUST, "openbank-customers", "rsa-passive"): ("RS256", "RSA", "external"),
    rid("client", KC_CUST, "openbank-customers", "ext", "token.endpoint.auth.signing.alg"): ("RS256", "RSA", "external"),
    rid("client", KC_CUST, "openbank-customers", "a:b", "id.token.encrypted.response.alg"): ("RSA-OAEP", "other", "external"),
    rid("verifier", SVC, "Rollout/pinned", "app", "default"): ("ES256", "EC", "internal"),
    rid("verifier", SVC, "Rollout/pinned", "app", "partner"): ("RS256", "RSA", "internal"),
    rid("verifier", SVC, "Rollout/pinned", "app", "cm"): ("ES256", "EC", "internal"),
    rid("verifier", SVC, "Rollout/pinned", "app", "secret"): ("unresolved", "other", "internal"),
    rid("verifier", SVC, "Deployment/unpinned", "app", "default"): (None, "unpinned", "internal"),
    rid("verifier", f"{SVC_REL}/unset.patch.yaml", "Rollout/other", "app", "default"): (None, "unpinned", "internal"),
    rid("unparseable", f"{SVC_REL}/broken-oidc.yaml"): (None, "other", "internal"),
}


def self_test() -> int:
    failures: list[str] = []
    cases = 0
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        _fixture(tmp)
        rows = {r["id"]: r for r in build(tmp)["entries"]}
        for rid_, (alg, fam, exp) in FIXTURE_EXPECT.items():
            cases += 1
            r = rows.get(rid_)
            if r is None:
                failures.append(f"missing row {rid_}")
            elif (r["algorithm"], r["family"], r["exposure"]) != (alg, fam, exp):
                failures.append(f"{rid_}: got {(r['algorithm'], r['family'], r['exposure'])}, want {(alg, fam, exp)}")
        cases += 4
        if any("rsa-off" in x or ":enc" in x for x in rows):
            failures.append("a DISABLED key and an encryption key must not be rows")
        if any("client-only" in x or "plain" in x or "broken.yaml" in x for x in rows):
            failures.append("OIDC-client-only workload / alg-less client / OIDC-free broken file must not be rows")
        if ((rows.get(rid("client", KC_STAFF, "staff", "tool", "id.token.signed.response.alg")) or {})
                .get("exception") or {}).get("owner") != "o":
            failures.append("declared exception not joined onto its row")
        if len(rows) != len(FIXTURE_EXPECT):
            failures.append(f"row count {len(rows)} != {len(FIXTURE_EXPECT)}: {sorted(set(rows) - set(FIXTURE_EXPECT))}")
        if render(tmp) != render(tmp):
            failures.append("output is not deterministic")
        # Two realm files with the same realm name: ids differ by source path, never collide.
        cases += 1
        cp = tmp / KC_REL / "copy-realm-template.json"
        cp.write_text((tmp / KC_STAFF).read_text())
        try:
            ids = [r["id"] for r in derive(tmp) if r["realm"] == "staff"]
            if len(ids) != len(set(ids)) or len(ids) != 6:
                failures.append(f"same-name realms in two files must yield 6 distinct ids, got {ids}")
        except ValueError as exc:
            failures.append(f"same-name realms in two files collided: {exc}")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    out = ROOT / OUT_REL
    text = render(ROOT)
    n = len(json.loads(text)["entries"])
    if "--check" in argv:
        current = out.read_text(encoding="utf-8") if out.exists() else ""
        print(f"SUBJECTS={n}")
        if current != text:
            sys.stderr.write(
                f"::error title=Signing algorithm inventory::{OUT_REL} is stale — run "
                "'python3 .github/scripts/gen-signing-algorithm-inventory.py' and commit the result.\n")
            return 1
        print(f"signing-algorithm-inventory: {OUT_REL} is in sync ({n} rows).")
        return 0
    out.write_text(text, encoding="utf-8")
    print(f"signing-algorithm-inventory: wrote {OUT_REL} ({n} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
