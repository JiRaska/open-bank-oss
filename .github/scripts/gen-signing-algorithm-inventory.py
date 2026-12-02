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

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT_REL = "openbank-admin-ui/signing-algorithm-inventory.json"
GITOPS_REL = "openbank-infra/gitops"
RULES_REL = "openbank-libs/governance/rules.yaml"
EXTERNAL_REALMS = {"openbank-customers"}
KEYCLOAK_DEFAULT_ALG = "RS256"  # Keycloak's default when a realm declares none

PIN_RE = re.compile(r"^QUARKUS_OIDC_(?:([A-Z0-9_]+)_)?TOKEN_SIGNATURE_ALGORITHM$")
CLIENT_ATTRS = {
    # attribute -> (kind, signer)
    "access.token.signed.response.alg": ("client-token-signing", "bank"),
    "id.token.signed.response.alg": ("client-token-signing", "bank"),
    "userinfo.token.signed.response.alg": ("client-token-signing", "bank"),
    "authorization.signed.response.alg": ("client-token-signing", "bank"),
    "token.endpoint.auth.signing.alg": ("client-assertion", "client"),
}
# Key providers that SIGN tokens. rsa-enc / aes are encryption keys, not signing ones.
SIGNING_PROVIDERS = {"rsa-generated", "rsa", "java-keystore", "ecdsa-generated", "eddsa-generated",
                     "hmac-generated", "hmac-generated-hs512"}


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
    default = doc.get("defaultSignatureAlgorithm")
    rows.append({
        "id": f"realm-default:{realm}",
        "kind": "realm-default",
        "realm": realm,
        "subject": realm,
        "algorithm": default or KEYCLOAK_DEFAULT_ALG,
        "implicit": default is None,
        "signer": "bank",
        "exposure": exposure,
        "file": rel,
    })
    providers = (doc.get("components") or {}).get("org.keycloak.keys.KeyProvider")
    if providers is None:
        rows.append({
            "id": f"realm-key:{realm}:implicit-rsa-generated",
            "kind": "realm-signing-key",
            "realm": realm,
            "subject": "rsa-generated (Keycloak default, undeclared)",
            "algorithm": KEYCLOAK_DEFAULT_ALG,
            "implicit": True,
            "signer": "bank",
            "exposure": exposure,
            "file": rel,
        })
    for p in providers or []:
        pid = p.get("providerId") or ""
        if pid not in SIGNING_PROVIDERS:
            continue
        cfg = p.get("config") or {}
        first = lambda k: (cfg.get(k) or [None])[0]  # noqa: E731 — Keycloak config values are lists
        if first("enabled") == "false" or first("active") == "false":
            continue  # a disabled/passive key signs nothing
        if pid.startswith("ecdsa"):
            curve = first("ecdsaEllipticCurveKey") or "P-256"
            alg = {"P-256": "ES256", "P-384": "ES384", "P-521": "ES512"}.get(curve, "ES256")
        elif pid.startswith("eddsa"):
            alg = "EdDSA"
        elif pid.startswith("hmac"):
            alg = first("algorithm") or "HS256"
        else:
            alg = first("algorithm") or "RS256"
        rows.append({
            "id": f"realm-key:{realm}:{p.get('name') or pid}",
            "kind": "realm-signing-key",
            "realm": realm,
            "subject": p.get("name") or pid,
            "algorithm": alg,
            "implicit": False,
            "signer": "bank",
            "exposure": exposure,
            "file": rel,
        })
    for c in doc.get("clients") or []:
        attrs = c.get("attributes") or {}
        for attr, (kind, signer) in CLIENT_ATTRS.items():
            alg = attrs.get(attr)
            if not alg:
                continue  # no override: the client inherits the realm default row above
            rows.append({
                "id": f"client:{realm}:{c.get('clientId')}:{attr}",
                "kind": kind,
                "realm": realm,
                "subject": f"{c.get('clientId')} ({attr})",
                "algorithm": alg,
                "implicit": False,
                "signer": signer,
                "exposure": exposure,
                "file": rel,
            })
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


def _workload_rows(path: pathlib.Path, rel: str) -> list[dict]:
    try:
        docs = list(yaml.safe_load_all(path.read_text(encoding="utf-8")))
    except yaml.YAMLError:
        return []  # templated / non-YAML files are not workloads this generator can read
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
            base = {
                "kind": "verifier-pin",
                "realm": None,
                "signer": "bank",
                "exposure": "internal",
                "file": rel,
            }
            # A kustomize patch only ADDS to its base: no pin in the patch means "inherits the
            # base's pin", not "unpinned" — so a patch contributes explicit pins only.
            if not pins and not is_patch:
                rows.append({**base, "id": f"verifier:{rel}:{workload}:{c.get('name')}:default",
                             "subject": f"{workload} / {c.get('name')}", "algorithm": None,
                             "implicit": True})
            for m, e in pins:
                tenant = (m.group(1) or "default").lower()
                value = e.get("value") if "value" in e else None
                rows.append({**base, "id": f"verifier:{rel}:{workload}:{c.get('name')}:{tenant}",
                             "subject": f"{workload} / {c.get('name')}"
                                        + ("" if tenant == "default" else f" [tenant {tenant}]"),
                             "algorithm": str(value) if value is not None else "unresolved (valueFrom)",
                             "implicit": False})
    return rows


def load_exceptions(root: pathlib.Path) -> list[dict]:
    rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    block = rules.get("signing_algorithm_exceptions") or {}
    return list(block.get("allowed") or [])


def derive(root: pathlib.Path) -> list[dict]:
    gitops = root / GITOPS_REL
    rows: list[dict] = []
    for p in sorted(gitops.rglob("*realm-template.json")):
        rows += _realm_rows(p, p.relative_to(root).as_posix())
    for p in sorted(list(gitops.rglob("*.yaml")) + list(gitops.rglob("*.yml"))):
        rows += _workload_rows(p, p.relative_to(root).as_posix())
    for r in rows:
        r["family"] = "other" if r["algorithm"] and r["algorithm"].startswith("unresolved") else family(r["algorithm"])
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
def _fixture(tmp: pathlib.Path) -> None:
    kc = tmp / GITOPS_REL / "components/keycloak"
    kc.mkdir(parents=True)
    (kc / "realm-template.json").write_text(json.dumps({
        "realm": "staff",  # no defaultSignatureAlgorithm, no key providers => implicit RS256 twice
        "clients": [{"clientId": "tool", "attributes": {"id.token.signed.response.alg": "RS256"}},
                    {"clientId": "plain", "attributes": {}}],
    }))
    (kc / "customers-realm-template.json").write_text(json.dumps({
        "realm": "openbank-customers", "defaultSignatureAlgorithm": "ES256",
        "components": {"org.keycloak.keys.KeyProvider": [
            {"name": "ec", "providerId": "ecdsa-generated", "config": {"ecdsaEllipticCurveKey": ["P-256"]}},
            {"name": "rsa-off", "providerId": "rsa-generated", "config": {"active": ["false"]}},
            {"name": "enc", "providerId": "rsa-enc-generated", "config": {"algorithm": ["RSA-OAEP"]}},
        ]},
        "clients": [{"clientId": "ext", "attributes": {"token.endpoint.auth.signing.alg": "RS256"}}],
    }))
    svc = tmp / GITOPS_REL / "components/svc"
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
    (svc / "svc-env.patch.yaml").write_text(
        "kind: Rollout\nmetadata: {name: pinned}\nspec:\n  template:\n    spec:\n      containers:\n"
        "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://other}\n")
    gov = tmp / "openbank-libs/governance"
    gov.mkdir(parents=True)
    (gov / "rules.yaml").write_text("signing_algorithm_exceptions:\n  allowed:\n"
                                    "    - {id: 'client:staff:tool:id.token.signed.response.alg', reason: r, owner: o, issue: '#1'}\n")


def self_test() -> int:
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        _fixture(tmp)
        rows = {r["id"]: r for r in build(tmp)["entries"]}
        expect = {
            "realm-default:staff": ("RS256", "RSA", "internal"),
            "realm-key:staff:implicit-rsa-generated": ("RS256", "RSA", "internal"),
            "client:staff:tool:id.token.signed.response.alg": ("RS256", "RSA", "internal"),
            "realm-default:openbank-customers": ("ES256", "EC", "external"),
            "realm-key:openbank-customers:ec": ("ES256", "EC", "external"),
            "client:openbank-customers:ext:token.endpoint.auth.signing.alg": ("RS256", "RSA", "external"),
            f"verifier:{GITOPS_REL}/components/svc/svc.yaml:Rollout/pinned:app:default": ("ES256", "EC", "internal"),
            f"verifier:{GITOPS_REL}/components/svc/svc.yaml:Rollout/pinned:app:partner": ("RS256", "RSA", "internal"),
            f"verifier:{GITOPS_REL}/components/svc/svc.yaml:Deployment/unpinned:app:default": (None, "unpinned", "internal"),
        }
        failures = []
        for rid, (alg, fam, exp) in expect.items():
            r = rows.get(rid)
            if r is None:
                failures.append(f"missing row {rid}")
            elif (r["algorithm"], r["family"], r["exposure"]) != (alg, fam, exp):
                failures.append(f"{rid}: got {(r['algorithm'], r['family'], r['exposure'])}, want {(alg, fam, exp)}")
        must_absent = ["realm-key:openbank-customers:rsa-off", "realm-key:openbank-customers:enc"]
        failures += [f"row must be absent: {x}" for x in must_absent if x in rows]
        if any("client-only" in x for x in rows):
            failures.append("QUARKUS_OIDC_CLIENT_-only workload must not be a verifier row")
        if any("client:staff:plain" in x for x in rows):
            failures.append("a client with no alg attribute must not be a row (it inherits the realm default)")
        if ((rows.get("client:staff:tool:id.token.signed.response.alg") or {}).get("exception") or {}).get("owner") != "o":
            failures.append("declared exception not joined onto its row")
        if len(rows) != len(expect):
            failures.append(f"row count {len(rows)} != {len(expect)}: {sorted(set(rows) - set(expect))}")
        if render(tmp) != render(tmp):
            failures.append("output is not deterministic")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {len(expect) + len(must_absent) + 4} cases, {len(failures)} failure(s)")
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
