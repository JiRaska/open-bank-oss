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
    scanning src/main) with no `signing_algorithm_exceptions.code_signers` entry or an unknown
    status; a `classical-exception` without counterparty or review_date, or whose review_date is
    malformed, past or more than 18 months out; a stale code_signers entry.
    `pending-issuer` is allowed on a code row (a verify-only signer of an issuer's tokens, such as
    McpReadDelegationEvidence) ONLY with reason, owner, issue and a valid review_date, and only when
    the row is not in `d5_scope_files` (D5 signers must be `dual` or `pending-dual`).
    `symmetric` (HMAC, not a post-quantum risk: Grover halves the strength, HMAC-SHA256 keeps 128 bits)
    is valid ONLY on a row whose family is HMAC, needs reason (naming the hash), owner and issue, and
    can never be a D5-scope row.
    `dual` needs `evidence`: the row's own file, or a src/main file in the same module (top-level
    directory), naming ML-DSA in code; evidence from an unrelated module is rejected.
    Token rows are `pending-issuer` by derivation (D7) and need no entry.

Run:       python3 .github/scripts/check-signing-algorithm-exceptions.py
Self-test: python3 .github/scripts/check-signing-algorithm-exceptions.py --self-test
"""
from __future__ import annotations

import datetime
import importlib.util
import json
import pathlib
import re
import sys
import tempfile
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location(
    "gen_signing_algorithm_inventory", pathlib.Path(__file__).with_name("gen-signing-algorithm-inventory.py"))
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)  # type: ignore[union-attr]


def needs_declaration(row: dict) -> bool:
    # In-code signers are governed by their pq_status entry, not by the RSA-exception list.
    return row["kind"] != gen.CODE_KIND and row["family"] not in gen.COMPLIANT_FAMILIES


REVIEW_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
ISSUE_RE = re.compile(r"^#\d+$")
MAX_REVIEW_MONTHS = 18
MIN_CODE_SIGNER_ROWS = 20  # floor for the code-signer rows (the gates.yaml floor covers token rows)
EVIDENCE_RE = re.compile(r"ML[-_]DSA", re.IGNORECASE)
HASH_RE = re.compile(r"\bSHA[-_]?(?:1|224|256|384|512)\b|\bSHA3[-_]\d+\b", re.IGNORECASE)
SELF_COUNTERPARTY_RE = re.compile(r"\b(?:openbank|open-bank)|^\s*bank\s*\(\s*self", re.IGNORECASE)


def today_utc() -> datetime.date:
    return datetime.datetime.now(datetime.timezone.utc).date()


def add_months(d: datetime.date, months: int) -> datetime.date:
    y, m = divmod(d.month - 1 + months, 12)
    year, month = d.year + y, m + 1
    last = (datetime.date(year + (month == 12), month % 12 + 1, 1) - datetime.timedelta(days=1)).day
    return datetime.date(year, month, min(d.day, last))


def _review_date_findings(rid_: str, label: str, value, today: datetime.date) -> list[str]:
    text = str(value if value is not None else "").strip()
    if not text:
        return [f"{label} {rid_} is missing review_date"]
    if not REVIEW_DATE_RE.match(text):
        return [f"{label} {rid_}: review_date {text!r} is not YYYY-MM-DD"]
    try:
        when = datetime.date.fromisoformat(text)
    except ValueError:
        return [f"{label} {rid_}: review_date {text!r} is not a real date"]
    if when < today:
        return [f"EXPIRED {label} {rid_}: review_date {when} is in the past (today {today} UTC) — "
                "re-review it and move the date, or move the signer to dual"]
    limit = add_months(today, MAX_REVIEW_MONTHS)
    if when > limit:
        return [f"{label} {rid_}: review_date {when} is more than {MAX_REVIEW_MONTHS} months out (limit {limit}) — "
                "an exception cannot be parked far in the future"]
    return []


def _missing(rid_: str, label: str, d: dict, keys: tuple[str, ...]) -> list[str]:
    return [f"{label} {rid_} is missing {k}" for k in keys if not str(d.get(k) or "").strip()]


def _evidence_findings(rid_: str, d: dict, root: pathlib.Path, row_file: str) -> list[str]:
    ev = str(d.get("evidence") or "").strip()
    if not ev:
        return [f"dual {rid_} is missing evidence (a src/main file whose code names ML-DSA)"]
    path = pathlib.PurePosixPath(ev)
    if path.is_absolute() or ".." in path.parts or "src/main" not in ev:
        return [f"dual {rid_}: evidence {ev!r} must be a repo-relative src/main path"]
    if ev != row_file and ev.split("/", 1)[0] != row_file.split("/", 1)[0]:
        return [f"dual {rid_}: evidence {ev!r} is in another module than the signer ({row_file}) — "
                "it must be the signer's own file or a file of the same module"]
    f = root / ev
    if not f.is_file():
        return [f"dual {rid_}: evidence file {ev} does not exist"]
    # Comments do not count: a TODO naming ML-DSA is not a signer.
    if not EVIDENCE_RE.search(gen.strip_comments(f.read_text(encoding="utf-8", errors="replace"))):
        return [f"dual {rid_}: evidence file {ev} never names ML-DSA / ML_DSA in code"]
    return []


def pq_findings(rows: list[dict], root: pathlib.Path, today: datetime.date, min_code: int = 0) -> list[str]:
    out: list[str] = []
    decls = gen.load_code_signers(root)
    code_rows = {r["id"]: r for r in rows if r["kind"] == gen.CODE_KIND}
    if len(code_rows) < min_code:
        out.append(f"only {len(code_rows)} in-code signer rows derived, floor is {min_code} — the scan lost its subject")
    by_id: dict = {}
    for d in decls:
        did = d.get("id")
        if did in by_id:
            out.append(f"duplicate code_signers declaration: {did}")
        by_id[did] = d
        if did not in code_rows:
            out.append(f"STALE code_signers declaration: {did} — no such in-code signer in the derived inventory; delete it")
    files = {r["file"]: r for r in code_rows.values()}
    for f in gen.load_d5_scope(root):
        row = files.get(f)
        if row is None:
            out.append(f"STALE d5_scope_files entry: {f} — no such in-code signer; delete it")
        elif gen.pq_status(row, by_id.get(row["id"])) not in ("dual", "pending-dual"):
            out.append(f"ADR-0403 D5 scope signer {f} must be dual or pending-dual, not "
                       f"{gen.pq_status(row, by_id.get(row['id']))!r} — a bank-owned signer cannot be a classical exception")
    for r in rows:
        d = by_id.get(r["id"]) if r["kind"] == gen.CODE_KIND else None
        status = gen.pq_status(r, d)
        rid_ = r["id"]
        if status is None:
            out.append(f"UNCLASSIFIED code signer (no post-quantum status): {rid_} = {r['algorithm']} ({r['file']}) — "
                       "declare it in rules.yaml: signing_algorithm_exceptions.code_signers")
            continue
        if status not in gen.PQ_STATUSES:
            out.append(f"{rid_}: unknown pq_status {status!r} (allowed: {', '.join(gen.PQ_STATUSES)})")
            continue
        if r["kind"] != gen.CODE_KIND:
            continue
        issue_bad = (not ISSUE_RE.match(str(d.get("issue") or "").strip()))
        if status == "dual":
            out += _evidence_findings(rid_, d, root, r["file"])
            if issue_bad:
                out.append(f"dual {rid_} needs an issue ref like '#123'")
        elif status in ("pending-dual", "pending-issuer"):
            out += _missing(rid_, status, d, ("reason", "owner"))
            if issue_bad:
                out.append(f"{status} {rid_} needs an issue ref like '#123'")
            out += _review_date_findings(rid_, status, d.get("review_date"), today)
        elif status == "symmetric":
            out += _missing(rid_, status, d, ("reason", "owner"))
            if issue_bad:
                out.append(f"symmetric {rid_} needs an issue ref like '#123'")
            if r["family"] != "HMAC":
                out.append(f"symmetric {rid_} is only valid on an HMAC row, this one is {r['family']} ({r['algorithm']}) — "
                           "asymmetric signatures are never symmetric")
            if not HASH_RE.search(str(d.get("reason") or "")):
                out.append(f"symmetric {rid_}: the reason must state the hash, e.g. HMAC-SHA256")
        elif status == "classical-exception":
            out += _missing(rid_, status, d, ("counterparty", "reason", "owner", "issue"))
            if SELF_COUNTERPARTY_RE.search(str(d.get("counterparty") or "")):
                out.append(f"classical-exception {rid_}: counterparty {d.get('counterparty')!r} is the bank itself — "
                           "a self-referential exception excuses nothing; use pending-dual with an issue")
            out += _review_date_findings(rid_, status, d.get("review_date"), today)
    return out


def inventory_json_findings(root: pathlib.Path) -> list[str]:
    """The artifact the UI reads must itself carry a valid status on EVERY row (ADR-0403 delivery check)."""
    f = root / gen.OUT_REL
    if not f.is_file():
        return [f"{gen.OUT_REL} is missing"]
    try:
        entries = json.loads(f.read_text(encoding="utf-8"))["entries"]
    except (ValueError, KeyError, TypeError):
        return [f"{gen.OUT_REL} is not a valid inventory"]
    return [f"inventory JSON row without a post-quantum status: {e.get('id')}" for e in entries
            if e.get("pqStatus") not in gen.PQ_STATUSES]


def findings(root: pathlib.Path, today: datetime.date | None = None, min_code: int = 0,
             check_json: bool = True) -> tuple[list[str], int]:
    try:
        rows = gen.derive(root)
    except ValueError as exc:  # duplicate derived ids — fail closed, never pick one
        return [str(exc)], 0
    declared = gen.load_exceptions(root)
    by_id = {r["id"]: r for r in rows}
    out: list[str] = pq_findings(rows, root, today or today_utc(), min_code)
    if check_json:
        out += inventory_json_findings(root)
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
    return out, sum(1 for r in rows if r["kind"] != gen.CODE_KIND)


def self_test() -> int:
    cases = 0
    failures: list[str] = []
    rid = gen.rid
    # Every row the fixture produces that must be declared, so the baseline is clean.
    BASE = [k for k, (_, fam, _) in gen.FIXTURE_EXPECT.items()
            if fam not in gen.COMPLIANT_FAMILIES and not k.startswith("code-signer:")]
    KP = "openbank-svcsig/src/main/kotlin/p"
    CA, CB, CC = (rid("code-signer", f"{KP}/{n}.kt") for n in "ABC")
    CR, CP8 = (rid("code-signer", f"{KP}/{n}.kt") for n in ("R", "P8"))
    CX = rid("code-signer", "openbank-infra/docker/keycloak/extension/src/main/java/p/X.java")
    CODE_IDS = [k for k in gen.FIXTURE_EXPECT if k.startswith("code-signer:")]
    TODAY = today_utc()   # read once: every case is built and judged with this date
    SOON = (TODAY + datetime.timedelta(days=60)).isoformat()

    def code_rules() -> str:
        lines = ["  d5_scope_files:\n", f"    - {KP}/C.kt\n", "  code_signers:\n"]
        for i in CODE_IDS:
            if i == CB:
                lines.append(f"    - {{id: '{i}', pq_status: dual, evidence: {KP}/O.kt, issue: '#2'}}\n")
            elif i in (CR, CP8):
                lines.append(f"    - {{id: '{i}', pq_status: symmetric, reason: 'HMAC-SHA256 MAC, symmetric', owner: o, issue: '#2'}}\n")
            elif i == CX:
                lines.append(f"    - {{id: '{i}', pq_status: pending-issuer, review_date: '{SOON}', reason: r, owner: o, issue: '#2'}}\n")
            elif i == CC:
                lines.append(f"    - {{id: '{i}', pq_status: pending-dual, review_date: '{SOON}', reason: r, owner: o, issue: '#2'}}\n")
            else:
                lines.append(f"    - {{id: '{i}', pq_status: classical-exception, counterparty: cp, review_date: '{SOON}', reason: r, owner: o, issue: '#2'}}\n")
        return "".join(lines)

    def write_baseline(tmp: pathlib.Path) -> None:
        (tmp / gen.RULES_REL).write_text(
            "signing_algorithm_exceptions:\n" + code_rules() + "  allowed:\n"
            + "".join(f"    - {{id: '{i}', reason: r, owner: o, issue: '#1'}}\n" for i in BASE))
        (tmp / gen.OUT_REL).parent.mkdir(parents=True, exist_ok=True)
        (tmp / gen.OUT_REL).write_text(gen.render(tmp))

    def run(name: str, mutate, expect_substr: str | None, today: datetime.date | None = TODAY) -> None:
        nonlocal cases
        cases += 1
        with tempfile.TemporaryDirectory() as d:
            tmp = pathlib.Path(d)
            gen._fixture(tmp)
            write_baseline(tmp)
            mutate(tmp)
            got, _ = findings(tmp, today, min_code=len(CODE_IDS))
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
    # ADR-0403 post-quantum status: every failure the gate promises.
    run("code signer with no declaration", undeclare(CA), "UNCLASSIFIED code signer")
    run("every code signer unclassified", edit_rules("  code_signers:\n", "  code_signers_typo:\n"), "UNCLASSIFIED code signer")
    run("classical-exception without counterparty", edit_rules("counterparty: cp,", "counterparty: '',", ), "is missing counterparty")
    run("classical-exception without review_date", edit_rules(f"review_date: '{SOON}', reason: r, owner: o, issue: '#2'}}", "reason: r, owner: o, issue: '#2'}"), "is missing review_date")
    run("review_date in the past", edit_rules(f"'{SOON}'", "'2020-01-01'"), "EXPIRED")
    run("review_date not YYYY-MM-DD", edit_rules(f"'{SOON}'", "'soon'"), "is not YYYY-MM-DD")
    run("review_date 2026-1-5 (not zero padded)", edit_rules(f"'{SOON}'", "'2027-1-5'"), "is not YYYY-MM-DD")
    run("review_date is not a real day", edit_rules(f"'{SOON}'", "'2027-02-31'"), "is not a real date")
    run("review_date parked 19 months out", edit_rules(f"'{SOON}'", f"'{add_months(TODAY, 19).isoformat()}'"), "months out")
    run("review_date exactly 18 months out is fine", edit_rules(f"'{SOON}'", f"'{add_months(TODAY, 18).isoformat()}'"), None)
    run("review_date is today (UTC) is fine", edit_rules(f"'{SOON}'", f"'{TODAY.isoformat()}'"), None)
    run("review_date yesterday (UTC)", edit_rules(f"'{SOON}'", f"'{(TODAY - datetime.timedelta(days=1)).isoformat()}'"), "EXPIRED")
    run("same date, clock one day later", lambda t: None, "EXPIRED", today=datetime.date.fromisoformat(SOON) + datetime.timedelta(days=1))
    # 2026-12-27 00:02Z: a run on main crossed midnight UTC between building the fixture and judging it, so
    # "today" was already yesterday. The cases must judge with the date the fixture was built with; only the
    # gate itself reads the clock.
    with mock.patch.dict(globals(), {"today_utc": lambda: TODAY + datetime.timedelta(days=1)}):
        run("midnight UTC passes after the fixture is built", edit_rules(f"'{SOON}'", f"'{TODAY.isoformat()}'"), None)
        run("the gate itself still follows the clock", edit_rules(f"'{SOON}'", f"'{TODAY.isoformat()}'"), "EXPIRED", today=None)
    run("unknown pq_status", edit_rules("pq_status: dual", "pq_status: quantum-safe"), "unknown pq_status")
    run("self-referential counterparty", edit_rules("counterparty: cp,", "counterparty: 'bank (self)',"), "is the bank itself")
    run("counterparty naming the bank's own stack", edit_rules("counterparty: cp,", "counterparty: 'OpenBank Keycloak',"), "is the bank itself")
    run("stale code_signers declaration", edit_rules("  code_signers:\n", "  code_signers:\n    - {id: 'code-signer:gone', pq_status: dual}\n"), "STALE code_signers declaration")
    run("duplicate code_signers declaration", edit_rules("  code_signers:\n", f"  code_signers:\n    - {{id: '{CB}', pq_status: dual}}\n"), "duplicate code_signers declaration")
    run("code signer excused via the RSA list", edit_rules("  allowed:\n", f"  allowed:\n    - {{id: '{CB}', reason: r, owner: o, issue: '#1'}}\n"), "excuses nothing")
    run("pending-dual without issue", edit_rules(f"pending-dual, review_date: '{SOON}', reason: r, owner: o, issue: '#2'", f"pending-dual, review_date: '{SOON}', reason: r, owner: o, issue: 'later'"), "needs an issue ref")
    run("pending-dual past review_date", edit_rules(f"pending-dual, review_date: '{SOON}'", "pending-dual, review_date: '2020-01-01'"), "EXPIRED pending-dual")
    # pending-issuer on a code row: the baseline already carries a valid one (X.java), so the clean
    # baseline proves it is allowed; each requirement and the D5 exclusion is then proven below.
    PI = f"{CX}', pq_status: pending-issuer, review_date: '{SOON}', reason: r, owner: o, issue: '#2'"
    run("pending-issuer code row without reason", edit_rules(PI, PI.replace("reason: r, ", "")), "is missing reason")
    run("pending-issuer code row without owner", edit_rules(PI, PI.replace("owner: o, ", "")), "is missing owner")
    run("pending-issuer code row without issue", edit_rules(PI, PI.replace("issue: '#2'", "issue: ''")), "needs an issue ref")
    run("pending-issuer code row without review_date", edit_rules(PI, PI.replace(f"review_date: '{SOON}', ", "")), "is missing review_date")
    run("pending-issuer code row with a past review_date", edit_rules(PI, PI.replace(SOON, "2020-01-01")), "EXPIRED pending-issuer")
    run("D5 scope signer declared pending-issuer", edit_rules(f"{CC}', pq_status: pending-dual", f"{CC}', pq_status: pending-issuer"), "must be dual or pending-dual")
    # symmetric: only on an HMAC row, never on a D5 file, reason must name the hash
    SY = f"{CR}', pq_status: symmetric, reason: 'HMAC-SHA256 MAC, symmetric', owner: o, issue: '#2'"
    run("symmetric on an HMAC row is fine (baseline), without its hash is not", edit_rules(SY, SY.replace("HMAC-SHA256 MAC, symmetric", "just a MAC")), "must state the hash")
    run("symmetric on an EC row", edit_rules(f"{CA}', pq_status: classical-exception, counterparty: cp, review_date: '{SOON}', reason: r, owner: o, issue: '#2'",
        f"{CA}', pq_status: symmetric, reason: 'HMAC-SHA256', owner: o, issue: '#2'"), "only valid on an HMAC row")
    run("symmetric on an unresolved (other) row", edit_rules(f"{CC}', pq_status: pending-dual, review_date: '{SOON}', reason: r, owner: o, issue: '#2'",
        f"{CC}', pq_status: symmetric, reason: 'HMAC-SHA256', owner: o, issue: '#2'"), "only valid on an HMAC row")
    run("symmetric without owner", edit_rules(SY, SY.replace("owner: o, ", "")), "is missing owner")
    # a D5 file can never be symmetric, even when its family IS HMAC (R.kt joins the D5 list)
    run("symmetric on a D5-scope file", edit_rules("  d5_scope_files:\n", f"  d5_scope_files:\n    - {KP}/R.kt\n"), "must be dual or pending-dual")
    # dual evidence: own file or same module only
    run("dual with its own file as evidence", edit_rules(f"evidence: {KP}/O.kt", f"evidence: {KP}/B.kt"), "never names ML-DSA")  # own file exists but names no ML-DSA
    run("dual with evidence from an unrelated module", edit_rules(f"evidence: {KP}/O.kt", "evidence: openbank-other/src/main/resources/ml.txt"), "another module")
    # dual needs evidence
    run("dual without evidence", edit_rules(f"evidence: {KP}/O.kt, ", ""), "missing evidence")
    run("dual with evidence that does not exist", edit_rules(f"{KP}/O.kt, issue", f"{KP}/Nope.kt, issue"), "does not exist")
    run("dual with evidence that never names ML-DSA", edit_rules(f"evidence: {KP}/O.kt", f"evidence: {KP}/A.kt"), "never names ML-DSA")
    run("dual with evidence outside src/main", edit_rules(f"evidence: {KP}/O.kt", "evidence: ../../etc/passwd"), "repo-relative src/main path")
    run("dual with evidence only in a comment", lambda t: (t / KP / "O.kt").write_text('// "ML-DSA-87"\nval a = 1\n'), "never names ML-DSA")
    run("dual without issue", edit_rules(f"evidence: {KP}/O.kt, issue: '#2'", f"evidence: {KP}/O.kt, issue: ''"), "needs an issue ref")
    # ADR-0403 D5 scope
    run("D5 scope signer declared classical-exception", edit_rules(f"{CC}', pq_status: pending-dual, review_date: '{SOON}', reason: r, owner: o, issue: '#2'",
        f"{CC}', pq_status: classical-exception, counterparty: cp, review_date: '{SOON}', reason: r, owner: o, issue: '#2'"), "D5 scope signer")
    run("stale d5_scope_files entry", edit_rules("  d5_scope_files:\n", "  d5_scope_files:\n    - openbank-gone/src/main/X.kt\n"), "STALE d5_scope_files")
    # a token row of the committed JSON without a status (real data, no monkeypatch)
    def drop_json_status(tmp: pathlib.Path) -> None:
        f = tmp / gen.OUT_REL
        d = json.loads(f.read_text())
        tok = next(e for e in d["entries"] if e["kind"] != gen.CODE_KIND)
        del tok["pqStatus"]
        f.write_text(json.dumps(d))
    run("token row of the inventory JSON without a status", drop_json_status, "inventory JSON row without a post-quantum status")
    def junk_json_status(tmp: pathlib.Path) -> None:
        f = tmp / gen.OUT_REL
        d = json.loads(f.read_text())
        d["entries"][0]["pqStatus"] = "green"
        f.write_text(json.dumps(d))
    run("inventory JSON row with an invented status", junk_json_status, "inventory JSON row without a post-quantum status")
    run("inventory JSON missing", lambda t: (t / gen.OUT_REL).unlink(), "is missing")
    # the floor for code-signer rows
    cases += 1
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        gen._fixture(tmp)
        write_baseline(tmp)
        if not any("floor" in g for g in findings(tmp, TODAY, min_code=len(CODE_IDS) + 1)[0]):
            failures.append("a code-signer floor above the derived count must fail")
    # scanner families: unknown or unresolved is never green EC
    cases += 1
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        gen._fixture(tmp)
        fam = {r["id"]: r["family"] for r in gen.derive(tmp) if r["kind"] == gen.CODE_KIND}
        for k, want in ((rid("code-signer", f"{KP}/Q.kt"), "other"), (rid("code-signer", f"{KP}/C.kt"), "other"),
                        (rid("code-signer", f"{KP}/O.kt"), "ML-DSA"), (rid("code-signer", f"{KP}/R.kt"), "HMAC")):
            if fam.get(k) != want:
                failures.append(f"family of {k} must be {want}, got {fam.get(k)}")
    # every real-shape signer in the fixture needs a classification (undeclaring each one is caught)
    for i in CODE_IDS:
        if i in (CA,):
            continue
        run(f"undeclared real-shape signer {i.split('%2F')[-1]}", undeclare(i), "UNCLASSIFIED code signer")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    got, n = findings(ROOT, min_code=MIN_CODE_SIGNER_ROWS)
    declared = len(gen.load_exceptions(ROOT))
    print(f"SUBJECTS={n}  # token rows; the code-signer floor ({MIN_CODE_SIGNER_ROWS}) is enforced in this script")
    for g in got:
        print(f"::error title=Signing algorithm exception::{g}")
    if got:
        print(f"signing-algorithm-exceptions: {len(got)} finding(s) over {n} inventory rows, {declared} declared exceptions")
        return 1
    print(f"signing-algorithm-exceptions: OK — {n} inventory rows, {declared} declared RSA exceptions, none stale")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
