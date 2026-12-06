#!/usr/bin/env python3
# check-no-hardcoded-market-constraint.py — no NEW migration may hard-code a market into a CHECK.
#
# Why: ADR-0394 (generic offering model) makes the home market and the set of cross-border
# operating modes CONFIGURATION of a licensed-entity deployment, not schema. A CHECK constraint
# that compares a host-country column to a home-country literal (`host_country <> 'CZ'`) or closes
# the operating-mode vocabulary (`mode IN ('FOS', 'BRANCH')`) bakes one entity's market into every
# deployment, and because an applied Flyway migration is immutable it can only be undone by a
# further migration. So the rule is a ratchet: the historical constraints are baselined, and no
# new migration may add one.
#
# What counts — only inside a CHECK ( ... ) expression, SQL comments stripped first:
#   home-country    a column whose name contains `country` compared with <>, !=, =, IN or NOT IN
#                   against a two-letter upper-case literal ('CZ')
#   operating-mode  an IN / NOT IN list containing 'FOS' (freedom-of-services passporting mode)
# A regex shape check such as `host_country ~ '^[A-Z]{2}$'` is NOT a finding: it constrains the
# format, not the market. PL/pgSQL branching on `mode = 'FOS'` is NOT a finding: it is not a
# constraint (it is still market logic, but out of this gate's scope).
#
# Exit: 0 clean · 1 finding or stale baseline · 2 could not run.
# Run:  python3 .github/scripts/check-no-hardcoded-market-constraint.py [--root .] [--self-test]

import argparse
import pathlib
import re
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

_PC = "openbank-product-catalog/src/main/resources/db/migration/V17__passport_grant_permit_fence.sql"
_AC = "openbank-account-service/src/main/resources/db/migration/V37__immutable_account_booking_context.sql"
_HIST = (
    "historical: applied migration, immutable under Flyway checksums; predates ADR-0394. "
    "Superseded only by a later migration that drops/replaces the constraint (then remove this entry)."
)
# (repo-relative migration path, kind) -> reason. One file+kind per entry, no wildcards.
BASELINE: dict[tuple[str, str], str] = {
    (_PC, "home-country"): "passport_grant.host_country <> 'CZ' — " + _HIST,
    (_PC, "operating-mode"): "passport_grant.mode IN ('FOS','BRANCH') — " + _HIST,
    (_AC, "home-country"): "account booking_host_country <> 'CZ' — " + _HIST,
    (_AC, "operating-mode"): "account booking_mode IN ('FOS','BRANCH') — " + _HIST,
}

CHECK_KW = re.compile(r"\bCHECK\s*\(", re.I)
_CC = r"'[A-Z]{2}'"
HOME_COUNTRY = re.compile(
    r'"?\w*country\w*"?\s*(?:<>|!=|=|(?:NOT\s+)?IN\s*\(\s*(?:' + _CC + r"\s*,\s*)*)\s*" + _CC, re.I
)
IN_LIST = re.compile(r"\bIN\s*\(([^()]*)\)", re.I)


def strip_comments(sql: str) -> str:
    sql = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    return re.sub(r"--[^\n]*", " ", sql)


def check_bodies(sql: str) -> list[str]:
    sql = strip_comments(sql)
    out = []
    for m in CHECK_KW.finditer(sql):
        depth, i = 1, m.end()
        while i < len(sql) and depth:
            depth += {"(": 1, ")": -1}.get(sql[i], 0)
            i += 1
        out.append(sql[m.end():i - 1])
    return out


def kinds_in(sql: str) -> set[str]:
    kinds = set()
    for body in check_bodies(sql):
        if HOME_COUNTRY.search(body):
            kinds.add("home-country")
        if any(re.search(r"'FOS'", lst.group(1), re.I) for lst in IN_LIST.finditer(body)):
            kinds.add("operating-mode")
    return kinds


def migrations(root: pathlib.Path) -> list[pathlib.Path]:
    return sorted(root.glob("*/src/main/resources/db/migration/*.sql"))


def scan(root: pathlib.Path, baseline=None):
    baseline = BASELINE if baseline is None else baseline
    files = migrations(root)
    findings, hit = [], set()
    for f in files:
        rel = f.relative_to(root).as_posix()
        for kind in sorted(kinds_in(f.read_text(encoding="utf-8", errors="replace"))):
            if (rel, kind) in baseline:
                hit.add((rel, kind))
                continue
            findings.append(
                f"{rel}: CHECK constraint hard-codes a market ({kind}) — home country and operating "
                f"modes are deployment configuration under ADR-0394, not schema"
            )
    stale = [
        f"stale baseline entry {k}: that migration no longer carries that constraint — remove the entry"
        for k in sorted(baseline) if k not in hit
    ]
    return findings, stale, len(files)


def self_test() -> int:
    cases = {
        "home-country <>": ("CREATE TABLE g (host_country CHAR(2) CHECK (host_country ~ '^[A-Z]{2}$' AND host_country <> 'CZ'));", {"home-country"}),
        "home-country NOT IN": ("ALTER TABLE g ADD CONSTRAINT c CHECK (booking_host_country NOT IN ('CZ', 'SK'));", {"home-country"}),
        "operating-mode IN": ("CREATE TABLE g (mode TEXT NOT NULL CHECK (mode IN ('FOS', 'BRANCH')));", {"operating-mode"}),
        "both, nested parens": ("ALTER TABLE a ADD CONSTRAINT k CHECK ((m IS NULL OR m IN ('FOS','BRANCH')) AND (host_country IS NULL OR (host_country <> 'CZ')));", {"home-country", "operating-mode"}),
        "ok: format-only regex": ("CREATE TABLE g (host_country CHAR(2) CHECK (host_country ~ '^[A-Z]{2}$'));", set()),
        "ok: non-market enum": ("CREATE TABLE g (ch TEXT CHECK (ch IN ('APP', 'BRANCH', 'EMAIL')));", set()),
        "ok: plpgsql branch": ("CREATE FUNCTION f() RETURNS void AS $$ BEGIN IF r.mode <> 'FOS' THEN RETURN; END IF; END $$ LANGUAGE plpgsql;", set()),
        "ok: comment": ("-- CHECK (host_country <> 'CZ')\nCREATE TABLE g (id INT);", set()),
    }
    failures = 0
    for name, (sql, expect) in cases.items():
        got = kinds_in(sql)
        ok = got == expect
        failures += not ok
        print(f"{'pass' if ok else 'FAIL'}  {name}: expect {sorted(expect)} got {sorted(got)}")

    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        mig = root / "openbank-x-service/src/main/resources/db/migration"
        mig.mkdir(parents=True)
        (mig / "V1__old.sql").write_text(cases["home-country <>"][0])
        (mig / "V2__ok.sql").write_text(cases["ok: format-only regex"][0])
        rel = "openbank-x-service/src/main/resources/db/migration/V1__old.sql"
        checks = [
            ("known-positive tree fails", lambda: len(scan(root, {})[0]) == 1),
            ("baselined historical constraint passes", lambda: scan(root, {(rel, "home-country"): "t"})[:2] == ([], [])),
            ("stale baseline reported", lambda: len(scan(root, {(rel, "operating-mode"): "t"})[1]) == 1),
            ("subject count", lambda: scan(root, {})[2] == 2),
        ]
        for label, fn in checks:
            ok = fn()
            failures += not ok
            print(f"{'pass' if ok else 'FAIL'}  {label}")
    print(f"\nself-test: {failures} failed")
    return 0 if failures == 0 else 1


def main() -> int:
    p = argparse.ArgumentParser(description="no hard-coded market in migration CHECK constraints")
    p.add_argument("--root", default=".")
    p.add_argument("--self-test", action="store_true")
    a = p.parse_args()
    if a.self_test:
        return self_test()
    root = pathlib.Path(a.root)
    if not root.is_dir():
        print(f"::error::tree not found: {root} — the check could not run. This is NOT a pass.")
        return 2
    findings, stale, n = scan(root)
    gatelib.subjects(n, "Flyway migration files scanned")
    if n == 0:
        print("::error::no migrations found — the glob matched nothing. This is NOT a pass.")
        return 2
    for x in findings + stale:
        print(f"::error::{x}")
    print(
        f"no-hardcoded-market-constraint: {n} migrations scanned, {len(findings)} finding(s), "
        f"{len(stale)} stale baseline entry(ies), {len(BASELINE) - len(stale)} historical baselined"
    )
    return 1 if (findings or stale) else 0


if __name__ == "__main__":
    sys.exit(main())
