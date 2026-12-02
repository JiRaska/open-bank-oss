#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Every RSA token-signing/verification use must be a DECLARED exception (ADR-0391, #17863).

Re-derives the signing-algorithm inventory from the tree (gen-signing-algorithm-inventory.py's
derive(), never the committed JSON — the drift gate proves that file separately) and compares it
with openbank-libs/governance/rules.yaml: signing_algorithm_exceptions.allowed.

FAILS on:
  * an RSA (RS*/PS*) row with no declaration  — a new RS256 client, verifier pin or realm key;
  * a declaration whose row no longer exists  — a stale exception (removed client, renamed key);
  * a declaration naming a row that is NOT RSA — an exception that excuses nothing;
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


def findings(root: pathlib.Path) -> tuple[list[str], int]:
    rows = gen.derive(root)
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
        elif row["family"] != "RSA":
            out.append(f"declaration {rid} excuses nothing — that row is {row['algorithm']} ({row['family']})")
    for r in rows:
        if r["family"] == "RSA" and r["id"] not in seen:
            out.append(f"UNDECLARED RSA use: {r['id']} = {r['algorithm']} ({r['exposure']}, {r['file']}) — "
                       "move it to ES256, or declare it in rules.yaml: signing_algorithm_exceptions.allowed")
    return out, len(rows)


def self_test() -> int:
    cases = 0
    failures: list[str] = []

    def run(name: str, mutate, expect_substr: str | None) -> None:
        nonlocal cases
        cases += 1
        with tempfile.TemporaryDirectory() as d:
            tmp = pathlib.Path(d)
            gen._fixture(tmp)
            rules = tmp / gen.RULES_REL
            # The fixture declares only `tool`; declare every other RSA row so the baseline is clean.
            rules.write_text(
                "signing_algorithm_exceptions:\n  allowed:\n"
                + "".join(f"    - {{id: '{i}', reason: r, owner: o, issue: '#1'}}\n" for i in BASE))
            mutate(tmp)
            got, _ = findings(tmp)
            if expect_substr is None and got:
                failures.append(f"{name}: expected clean, got {got}")
            if expect_substr is not None and not any(expect_substr in g for g in got):
                failures.append(f"{name}: expected a finding containing {expect_substr!r}, got {got}")

    GR = gen.GITOPS_REL
    BASE = [
        "realm-default:staff", "realm-key:staff:implicit-rsa-generated",
        "client:staff:tool:id.token.signed.response.alg",
        "client:openbank-customers:ext:token.endpoint.auth.signing.alg",
        f"verifier:{GR}/components/svc/svc.yaml:Rollout/pinned:app:partner",
    ]

    def add_rs256_client(tmp: pathlib.Path) -> None:
        import json
        p = tmp / GR / "components/keycloak/customers-realm-template.json"
        d = json.loads(p.read_text())
        d["clients"].append({"clientId": "new-partner", "attributes": {"access.token.signed.response.alg": "RS256"}})
        p.write_text(json.dumps(d))

    def remove_tool_client(tmp: pathlib.Path) -> None:
        import json
        p = tmp / GR / "components/keycloak/realm-template.json"
        d = json.loads(p.read_text())
        d["clients"] = [c for c in d["clients"] if c["clientId"] != "tool"]
        p.write_text(json.dumps(d))

    def declare_ec_row(tmp: pathlib.Path) -> None:
        p = tmp / gen.RULES_REL
        p.write_text(p.read_text() + "    - {id: 'realm-default:openbank-customers', reason: r, owner: o, issue: '#1'}\n")

    def drop_owner(tmp: pathlib.Path) -> None:
        p = tmp / gen.RULES_REL
        p.write_text(p.read_text().replace("owner: o, issue: '#1'}\n", "owner: '', issue: '#1'}\n", 1))

    def rs256_verifier_pin(tmp: pathlib.Path) -> None:
        p = tmp / GR / "components/svc/svc.yaml"
        p.write_text(p.read_text().replace("TOKEN_SIGNATURE_ALGORITHM, value: ES256", "TOKEN_SIGNATURE_ALGORITHM, value: RS256"))

    run("clean baseline", lambda t: None, None)
    run("undeclared RS256 client", add_rs256_client, "UNDECLARED RSA use: client:openbank-customers:new-partner")
    run("undeclared RS256 verifier pin", rs256_verifier_pin, "UNDECLARED RSA use: verifier:")
    run("stale declaration", remove_tool_client, "STALE declaration: client:staff:tool")
    run("declaration excusing an EC row", declare_ec_row, "excuses nothing")
    run("declaration missing owner", drop_owner, "missing owner")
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
