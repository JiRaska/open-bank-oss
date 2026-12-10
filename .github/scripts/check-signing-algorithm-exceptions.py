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
  * a declaration missing reason / owner / issue;
  * ADR-0403 post-quantum status: a row with no status; an in-code signer (kind code-signer, found by
    scanning src/main) with no `signing_algorithm_exceptions.code_signers` entry, an unknown status,
    or `pending-issuer` (reserved for token rows); a `classical-exception` without counterparty or
    review_date, or whose review_date is malformed or in the past; a stale code_signers entry.
    `pending-dual` marks ADR-0403 D5 rollout scope and needs no counterparty or review_date.
    Token rows are `pending-issuer` by derivation (D7) and need no entry.

Run:       python3 .github/scripts/check-signing-algorithm-exceptions.py
Self-test: python3 .github/scripts/check-signing-algorithm-exceptions.py --self-test
"""
from __future__ import annotations

import datetime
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
    # In-code signers are governed by their pq_status entry, not by the RSA-exception list.
    return row["kind"] != gen.CODE_KIND and row["family"] not in gen.COMPLIANT_FAMILIES


def _as_date(v) -> datetime.date | None:
    if isinstance(v, datetime.datetime):
        return v.date()
    if isinstance(v, datetime.date):
        return v
    try:
        return datetime.date.fromisoformat(str(v).strip())
    except ValueError:
        return None


def pq_findings(rows: list[dict], root: pathlib.Path, today: datetime.date) -> list[str]:
    out: list[str] = []
    decls = gen.load_code_signers(root)
    code_ids = {r["id"] for r in rows if r["kind"] == gen.CODE_KIND}
    by_id: dict = {}
    for d in decls:
        did = d.get("id")
        if did in by_id:
            out.append(f"duplicate code_signers declaration: {did}")
        by_id[did] = d
        if did not in code_ids:
            out.append(f"STALE code_signers declaration: {did} — no such in-code signer in the derived inventory; delete it")
    for r in rows:
        d = by_id.get(r["id"]) if r["kind"] == gen.CODE_KIND else None
        status = gen.pq_status(r, d)
        if status is None:
            out.append(f"UNCLASSIFIED code signer (no post-quantum status): {r['id']} = {r['algorithm']} ({r['file']}) — "
                       "declare it in rules.yaml: signing_algorithm_exceptions.code_signers")
            continue
        if status not in gen.PQ_STATUSES:
            out.append(f"{r['id']}: unknown pq_status {status!r} (allowed: {', '.join(gen.PQ_STATUSES)})")
            continue
        if r["kind"] == gen.CODE_KIND and status == "pending-issuer":
            out.append(f"{r['id']}: pending-issuer is for token rows; a code signer is dual, pending-dual or classical-exception")
        if r["kind"] == gen.CODE_KIND and status == "classical-exception":
            for k in ("counterparty", "review_date", "reason", "owner", "issue"):
                if not str(d.get(k) or "").strip():
                    out.append(f"classical-exception {r['id']} is missing {k}")
            if str(d.get("review_date") or "").strip():
                when = _as_date(d.get("review_date"))
                if when is None:
                    out.append(f"classical-exception {r['id']}: review_date {d.get('review_date')!r} is not YYYY-MM-DD")
                elif when < today:
                    out.append(f"EXPIRED classical-exception {r['id']}: review_date {when} is in the past (today {today}) — "
                               "re-review it and move the date, or move the signer to dual")
    return out


def findings(root: pathlib.Path, today: datetime.date | None = None) -> tuple[list[str], int]:
    try:
        rows = gen.derive(root)
    except ValueError as exc:  # duplicate derived ids — fail closed, never pick one
        return [str(exc)], 0
    declared = gen.load_exceptions(root)
    by_id = {r["id"]: r for r in rows}
    out: list[str] = pq_findings(rows, root, today or datetime.date.today())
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
    BASE = [k for k, (_, fam, _) in gen.FIXTURE_EXPECT.items()
            if fam not in gen.COMPLIANT_FAMILIES and not k.startswith("code-signer:")]
    CA, CB, CC, CD = (rid("code-signer", f"openbank-svcsig/src/main/kotlin/p/{n}.kt") for n in "ABCD")
    CODE_RULES = (
        "  code_signers:\n"
        f"    - {{id: '{CA}', pq_status: classical-exception, counterparty: cp, review_date: '2099-01-01', reason: r, owner: o, issue: '#2'}}\n"
        f"    - {{id: '{CB}', pq_status: pending-dual}}\n"
        f"    - {{id: '{CC}', pq_status: classical-exception, counterparty: cp, review_date: 2099-01-01, reason: r, owner: o, issue: '#1'}}\n"
        f"    - {{id: '{CD}', pq_status: dual}}\n")

    def run(name: str, mutate, expect_substr: str | None) -> None:
        nonlocal cases
        cases += 1
        with tempfile.TemporaryDirectory() as d:
            tmp = pathlib.Path(d)
            gen._fixture(tmp)
            (tmp / gen.RULES_REL).write_text(
                "signing_algorithm_exceptions:\n" + CODE_RULES + "  allowed:\n"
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

    def edit_rules(old: str, new: str):
        def m(tmp: pathlib.Path) -> None:
            p = tmp / gen.RULES_REL
            t = p.read_text()
            assert old in t, old
            p.write_text(t.replace(old, new, 1))
        return m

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
    # ADR-0403 post-quantum status: every failure the gate promises, plus the clean cases.
    run("code signer with no declaration", undeclare(CA), "UNCLASSIFIED code signer")
    run("code signer unclassified (all entries gone)", edit_rules("  code_signers:\n", "  code_signers_typo:\n"), "UNCLASSIFIED code signer")
    run("classical-exception without counterparty", edit_rules("counterparty: cp, review_date: '2099-01-01'", "counterparty: '', review_date: '2099-01-01'"), "is missing counterparty")
    run("classical-exception without review_date", edit_rules("review_date: '2099-01-01', ", ""), "is missing review_date")
    run("review_date in the past", edit_rules("'2099-01-01'", "'2020-01-01'"), "EXPIRED classical-exception")
    run("review_date not a date", edit_rules("'2099-01-01'", "'soon'"), "is not YYYY-MM-DD")
    run("unknown pq_status", edit_rules("pq_status: dual", "pq_status: quantum-safe"), "unknown pq_status")
    run("code signer marked pending-issuer", edit_rules("pq_status: dual", "pq_status: pending-issuer"), "pending-issuer is for token rows")
    run("stale code_signers declaration", edit_rules("  code_signers:\n", f"  code_signers:\n    - {{id: 'code-signer:gone', pq_status: dual}}\n"), "STALE code_signers declaration")
    run("duplicate code_signers declaration", edit_rules("  code_signers:\n", f"  code_signers:\n    - {{id: '{CB}', pq_status: dual}}\n"), "duplicate code_signers declaration")
    run("code signer excused via the RSA list",
        edit_rules("  allowed:\n", f"  allowed:\n    - {{id: '{CB}', reason: r, owner: o, issue: '#1'}}\n"), "excuses nothing")
    # A token row whose status vanished (the generator derives it, so patch the deriver).
    cases += 1
    real = gen.pq_status
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        gen._fixture(tmp)
        (tmp / gen.RULES_REL).write_text(
            "signing_algorithm_exceptions:\n" + CODE_RULES + "  allowed:\n"
            + "".join(f"    - {{id: '{i}', reason: r, owner: o, issue: '#1'}}\n" for i in BASE))
        gen.pq_status = lambda row, decl: None if row["kind"] != gen.CODE_KIND else real(row, decl)
        try:
            got, _ = findings(tmp)
        finally:
            gen.pq_status = real
        if not any("no post-quantum status" in g for g in got):
            failures.append(f"a token row without a status must fail, got {got}")
    # The date comparison itself: today == review_date is fine, one day later is expired.
    cases += 2
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        gen._fixture(tmp)
        (tmp / gen.RULES_REL).write_text(
            "signing_algorithm_exceptions:\n" + CODE_RULES + "  allowed:\n"
            + "".join(f"    - {{id: '{i}', reason: r, owner: o, issue: '#1'}}\n" for i in BASE))
        edge = datetime.date(2099, 1, 1)
        if findings(tmp, edge)[0]:
            failures.append("a review_date equal to today must still pass")
        if not any("EXPIRED" in g for g in findings(tmp, edge + datetime.timedelta(days=1))[0]):
            failures.append("a review_date one day past must be EXPIRED")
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
