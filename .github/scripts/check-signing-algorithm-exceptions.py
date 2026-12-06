#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Every RSA token-signing/verification use must be a DECLARED exception (ADR-0391, #17863).

Re-derives the signing-algorithm inventory from the tree (gen-signing-algorithm-inventory.py's
derive(), never the committed JSON — the drift gate proves that file separately) and compares it
with openbank-libs/governance/rules.yaml: signing_algorithm_exceptions.allowed.

FAILS on:
  * any row outside EC/HMAC with no declaration — an RS256 client, verifier pin or realm key
    (passive verify-only keys included), an UNPINNED verifier or empty pin, an UNRESOLVED
    valueFrom pin, an unknown `*.alg` client attribute, or an unparseable file naming QUARKUS_OIDC_;
  * duplicate derived row ids (one declaration must never cover two rows);
  * a declaration whose row no longer exists  — a stale exception (removed client, renamed key);
  * a declaration naming an EC/HMAC row — an exception that excuses nothing;
  * a declaration missing reason / owner / issue.

Run:       python3 .github/scripts/check-signing-algorithm-exceptions.py
Self-test: python3 .github/scripts/check-signing-algorithm-exceptions.py --self-test
"""
from __future__ import annotations

import importlib.util
import pathlib
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location(
    "gen_signing_algorithm_inventory", pathlib.Path(__file__).with_name("gen-signing-algorithm-inventory.py"))
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)  # type: ignore[union-attr]


def needs_declaration(row: dict) -> bool:
    return row["family"] not in gen.COMPLIANT_FAMILIES


def findings(root: pathlib.Path) -> tuple[list[str], int]:
    try:
        rows = gen.derive(root)
    except ValueError as exc:  # duplicate derived ids — fail closed, never pick one
        return [str(exc)], 0
    declared = gen.load_exceptions(root)
    by_id = {r["id"]: r for r in rows}
    out: list[str] = []
    seen: set[str] = set()
    for e in declared:
        rid = e.get("id")
        if rid in seen:
            out.append(f"duplicate declaration: {rid}")
        seen.add(rid)
        missing = [k for k in ("reason", "owner", "issue") if not str(e.get(k) or "").strip()]
        if missing:
            out.append(f"declaration {rid} is missing {', '.join(missing)}")
        row = by_id.get(rid)
        if row is None:
            out.append(f"STALE declaration: {rid} — no such row in the derived inventory; delete it")
        elif not needs_declaration(row):
            out.append(f"declaration {rid} excuses nothing — that row is {row['algorithm']} ({row['family']})")
    for r in rows:
        if needs_declaration(r) and r["id"] not in seen:
            what = {"RSA": "RSA use", "unpinned": "UNPINNED verifier / empty pin",
                    "other": "UNRESOLVED or unknown algorithm"}.get(r["family"], r["family"])
            out.append(f"UNDECLARED {what}: {r['id']} = {r['algorithm']} ({r['kind']}, {r['exposure']}, {r['file']}) — "
                       "move it to ES256 / pin it, or declare it in rules.yaml: signing_algorithm_exceptions.allowed")
    return out, len(rows)


def self_test() -> int:
    cases = 0
    failures: list[str] = []
    rid = gen.rid
    # Every row the fixture produces that must be declared, so the baseline is clean.
    BASE = [k for k, (_, fam, _) in gen.FIXTURE_EXPECT.items() if fam not in gen.COMPLIANT_FAMILIES]

    def run(name: str, mutate, expect_substr: str | None) -> None:
        nonlocal cases
        cases += 1
        with tempfile.TemporaryDirectory() as d:
            tmp = pathlib.Path(d)
            gen._fixture(tmp)
            (tmp / gen.RULES_REL).write_text(
                "signing_algorithm_exceptions:\n  allowed:\n"
                + "".join(f"    - {{id: '{i}', reason: r, owner: o, issue: '#1'}}\n" for i in BASE))
            mutate(tmp)
            got, _ = findings(tmp)
            if expect_substr is None and got:
                failures.append(f"{name}: expected clean, got {got}")
            if expect_substr is not None and not any(expect_substr in g for g in got):
                failures.append(f"{name}: expected a finding containing {expect_substr!r}, got {got}")

    def undeclare(row_id: str):
        def m(tmp: pathlib.Path) -> None:
            p = tmp / gen.RULES_REL
            p.write_text("".join(l for l in p.read_text().splitlines(True) if row_id not in l))
        return m

    def add_rs256_client(tmp: pathlib.Path) -> None:
        import json
        p = tmp / gen.KC_CUST
        d = json.loads(p.read_text())
        d["clients"].append({"clientId": "new-partner", "attributes": {"access.token.signed.response.alg": "RS256"}})
        p.write_text(json.dumps(d))

    def remove_tool_client(tmp: pathlib.Path) -> None:
        import json
        p = tmp / gen.KC_STAFF
        d = json.loads(p.read_text())
        d["clients"] = [c for c in d["clients"] if c["clientId"] != "tool"]
        p.write_text(json.dumps(d))

    def declare_ec_row(tmp: pathlib.Path) -> None:
        p = tmp / gen.RULES_REL
        p.write_text(p.read_text() + f"    - {{id: '{rid('realm-default', gen.KC_CUST, 'openbank-customers')}', reason: r, owner: o, issue: '#1'}}\n")

    def drop_owner(tmp: pathlib.Path) -> None:
        p = tmp / gen.RULES_REL
        p.write_text(p.read_text().replace("owner: o, issue: '#1'}\n", "owner: '', issue: '#1'}\n", 1))

    def duplicate_ids(tmp: pathlib.Path) -> None:
        # Two containers with the same name in one workload yield the same id: must fail, not merge.
        p = tmp / gen.SVC
        p.write_text(p.read_text().replace(
            "kind: Deployment\nmetadata: {name: unpinned}\nspec:\n  template:\n    spec:\n      containers:\n",
            "kind: Deployment\nmetadata: {name: unpinned}\nspec:\n  template:\n    spec:\n      containers:\n"
            "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_X, value: y}\n"))

    S = gen.SVC_REL
    V, A = gen._v, gen.A
    run("clean baseline", lambda t: None, None)
    run("undeclared RS256 client", add_rs256_client, "UNDECLARED RSA use: client:")
    run("undeclared RS256 env pin", undeclare(V(gen.SVC, "Rollout/pinned / app", "partner")), "UNDECLARED RSA use: verifier")
    run("empty pin in a patch", undeclare(V(f"{S}/unset.patch.yaml", "Rollout/other / app")), "UNDECLARED UNPINNED")
    run("missing pin on a base workload", undeclare(V(gen.SVC, A.format("unpinned"))), "UNDECLARED UNPINNED")
    run("valueFrom pin that cannot be resolved", undeclare(V(gen.SVC, "Rollout/pinned / app", "secret")), "UNDECLARED UNRESOLVED")
    run("unknown *.alg client attribute", undeclare(rid("client", gen.KC_CUST, "openbank-customers", "a:b", "id.token.encrypted.response.alg")), "UNDECLARED UNRESOLVED")
    run("passive (verify-only) RSA realm key", undeclare(rid("realm-key", gen.KC_CUST, "openbank-customers", "rsa-passive")), "UNDECLARED RSA use: realm-key")
    run("unparseable file mentioning QUARKUS_OIDC_", undeclare(rid("unparseable", f"{S}/broken-oidc.yaml")), "UNDECLARED UNRESOLVED")
    # Review round 2 (#17922): every pin FORM the scanner must place.
    run("JSON6902 op setting RS256", undeclare(V(f"{S}/rs.patch.json", "json6902[0] /data/QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM")), "UNDECLARED RSA use")
    run("JSON6902 positional env edit", undeclare(V(f"{S}/positional.patch.yaml", "json6902[0] /spec/template/spec/containers/0/env/1/value", "positional")), "UNDECLARED UNRESOLVED")
    run("ConfigMap data key (envFrom)", undeclare(V(gen.SVC, "ConfigMap/oidc-env")), "UNDECLARED RSA use")
    run("envFrom-consuming container", undeclare(rid("verifier", gen.SVC, A.format("envfrom"), "default", "envFrom")), "UNDECLARED RSA use")
    run("properties ConfigMap per-tenant pin", undeclare(V(gen.SVC, "ConfigMap/oidc-props", "partner")), "UNDECLARED RSA use")
    run(".json manifest", undeclare(V(f"{S}/manifest.json", A.format("fromjson"))), "UNDECLARED RSA use")
    run("dotted env name", undeclare(V(gen.SVC, A.format("dotted"))), "UNDECLARED RSA use")
    run("lowercase env name", undeclare(V(gen.SVC, A.format("lower"), "x")), "UNDECLARED RSA use")
    run("-D system property in args", undeclare(V(gen.SVC, A.format("args"))), "UNDECLARED RSA use")
    run("unplaced mention (inline kustomize patch)", undeclare(rid("unplaced", f"{S}/kustomization.yaml")), "UNDECLARED UNRESOLVED")
    run("service-config tenant with no pin", undeclare(V("openbank-svcx/src/main/resources/application.yaml", "quarkus.oidc", "nopin")), "UNDECLARED UNPINNED")
    run("service-config pin with no gitops workload", undeclare(V("openbank-svcy/src/main/resources/application.yaml", "quarkus.oidc", "t")), "UNDECLARED UNRESOLVED")
    run("bank-signed user.info signature attribute", undeclare(rid("client", gen.KC_CUST, "openbank-customers", "ext", "user.info.response.signature.alg")), "UNDECLARED RSA use")
    # Review round 3 (#17922).
    run("JSON6902 positional remove of the pin", undeclare(V(f"{S}/remove.patch.yaml", "json6902[0] /spec/template/spec/containers/0/env/1 (remove)", "positional")), "UNDECLARED UNRESOLVED")
    run("YAML alias in an OIDC file", undeclare(rid("yaml-alias", f"{S}/alias.yaml")), "UNDECLARED UNRESOLVED")
    for m_ in ("svce", "svcp", "svcd", "svco"):
        run(f"${{VAR}} unresolvable through {m_}", undeclare(V(f"openbank-{m_}/src/main/resources/application.yaml", "quarkus.oidc", "t")), "UNDECLARED UNRESOLVED")
    run("tenant defined by any key", undeclare(V("openbank-svcz/src/main/resources/application.properties", "quarkus.oidc", "impl")), "UNDECLARED UNPINNED")
    run("unplaceable signature key in service config", undeclare(rid("unplaced", "openbank-svcz/src/main/resources/application.properties#quarkus.oidc.legacy.token.signature-algorithm-override")), "UNDECLARED UNRESOLVED")
    # Review round 4 (#17922).
    run("identity-provider RS256 assertion alg", undeclare(rid("idp", gen.KC_STAFF, "staff", "k8s", "jwtAuthorizationGrantAssertionSignatureAlg")), "UNDECLARED RSA use: idp")
    run("unknown identity-provider *Alg key", undeclare(rid("idp", gen.KC_STAFF, "staff", "k8s", "weirdAlg")), "UNDECLARED UNRESOLVED")
    run("WebAuthn RS256", undeclare(rid("realm-attr", gen.KC_STAFF, "staff", "webAuthnPolicyPasswordlessSignatureAlgorithms", "RS256")), "UNDECLARED RSA use: realm-attr")
    run("tenant named like a default key", undeclare(V("openbank-svcz/src/main/resources/application.properties", "quarkus.oidc", "provider")), "UNDECLARED UNPINNED")
    for m_ in ("svcl", "svcr", "svcm"):
        run(f"${{VAR}} unresolvable through {m_}", undeclare(V(f"openbank-{m_}/src/main/resources/application.yaml", "quarkus.oidc", "t")), "UNDECLARED UNRESOLVED")
    run("stale declaration", remove_tool_client, "STALE declaration: client:")
    run("declaration excusing an EC row", declare_ec_row, "excuses nothing")
    run("declaration missing owner", drop_owner, "missing owner")
    run("duplicate derived ids", duplicate_ids, "duplicate derived row ids")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    got, n = findings(ROOT)
    declared = len(gen.load_exceptions(ROOT))
    print(f"SUBJECTS={n}")
    for g in got:
        print(f"::error title=Signing algorithm exception::{g}")
    if got:
        print(f"signing-algorithm-exceptions: {len(got)} finding(s) over {n} inventory rows, {declared} declared exceptions")
        return 1
    print(f"signing-algorithm-exceptions: OK — {n} inventory rows, {declared} declared RSA exceptions, none stale")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
