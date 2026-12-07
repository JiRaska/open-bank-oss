#!/usr/bin/env python3
# check-no-tenant-dimension.py — no Flyway migration may add a tenant / legal-entity column.
#
# Why: ADR-0152 forbids a tenant dimension in the data model, and ADR-0394 (generic offering
# model) reaffirms it: the platform is deployed ONCE PER LICENSED ENTITY, so the licensed entity
# is a property of the deployment, never a column. A `tenant_id`, `legal_entity_id` or
# `licensed_entity_id` column is the first, cheapest step towards a multi-tenant schema, and once
# applied a Flyway migration is immutable — so the only useful moment to stop one is the PR that
# adds it.
#
# What counts (case-insensitive, quoted or unquoted identifier):
#   - a column definition of that name inside CREATE TABLE ( ... )
#   - ALTER TABLE ... ADD [COLUMN] [IF NOT EXISTS] <name> ...
# SQL comments are stripped first, so prose that MENTIONS the names is not a finding.
#
# Baseline: measured on origin/main at introduction — zero occurrences, so BASELINE is empty.
# An entry added later must name one (file, column) pair with a reason; an entry whose file no
# longer carries that column is reported as stale (exit 1), so a baseline cannot outlive its cause.
#
# Exit: 0 clean · 1 finding or stale baseline · 2 could not run (no tree / no migrations found).
# Run:  python3 .github/scripts/check-no-tenant-dimension.py [--root .] [--self-test]

import argparse
import pathlib
import re
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

FORBIDDEN = ("tenant_id", "legal_entity_id", "licensed_entity_id")

# (repo-relative migration path, column) -> reason. Empty at introduction (measured).
BASELINE: dict[tuple[str, str], str] = {}

_NAME = r'"?(' + "|".join(FORBIDDEN) + r')"?'
CREATE_TABLE = re.compile(r"\bCREATE\s+(?:(?:GLOBAL|LOCAL)\s+)?(?:TEMP(?:ORARY)?\s+|UNLOGGED\s+)?TABLE\b", re.I)
CREATE_COL = re.compile(r"[(,]\s*" + _NAME + r"\s+[A-Za-z]", re.I)
ALTER_ADD = re.compile(r"\bADD\s+(?:COLUMN\s+)?(?:IF\s+NOT\s+EXISTS\s+)?" + _NAME + r"\s+[A-Za-z]", re.I)
ALTER_TABLE = re.compile(r"\bALTER\s+TABLE\b", re.I)


def strip_comments(sql: str) -> str:
    sql = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    return re.sub(r"--[^\n]*", " ", sql)


def columns_in(sql: str) -> set[str]:
    found: set[str] = set()
    for stmt in strip_comments(sql).split(";"):
        if CREATE_TABLE.search(stmt):
            found |= {m.group(1).lower() for m in CREATE_COL.finditer(stmt)}
        if ALTER_TABLE.search(stmt):
            found |= {m.group(1).lower() for m in ALTER_ADD.finditer(stmt)}
    return found


def migrations(root: pathlib.Path) -> list[pathlib.Path]:
    return sorted(root.glob("*/src/main/resources/db/migration/*.sql"))


def scan(root: pathlib.Path, baseline=None):
    baseline = BASELINE if baseline is None else baseline
    files = migrations(root)
    findings, hit = [], set()
    for f in files:
        rel = f.relative_to(root).as_posix()
        for col in sorted(columns_in(f.read_text(encoding="utf-8", errors="replace"))):
            if (rel, col) in baseline:
                hit.add((rel, col))
                continue
            findings.append(
                f"{rel}: adds column '{col}' — a tenant/legal-entity dimension is forbidden "
                f"(ADR-0152, ADR-0394: one deployment per licensed entity)"
            )
    stale = [
        f"stale baseline entry {k}: that migration no longer adds that column — remove the entry"
        for k in sorted(baseline) if k not in hit
    ]
    return findings, stale, len(files)


def self_test() -> int:
    cases = {
        "V1__bad_create.sql": ("CREATE TABLE a (\n  id BIGINT PRIMARY KEY,\n  Tenant_Id UUID NOT NULL\n);", {"tenant_id"}),
        "V2__bad_alter.sql": ('ALTER TABLE a ADD COLUMN IF NOT EXISTS "legal_entity_id" TEXT;', {"legal_entity_id"}),
        "V3__bad_alter_nocol.sql": ("alter table a add licensed_entity_id uuid;", {"licensed_entity_id"}),
        "V4__ok_comment.sql": ("-- we never add tenant_id here\n/* legal_entity_id */\nCREATE TABLE b (id INT);", set()),
        "V5__ok_lookalike.sql": ("CREATE TABLE c (id INT, tenant_id_hash TEXT, my_tenant_id TEXT);", set()),
        "V6__ok_reference.sql": ("SELECT tenant_id FROM x; CREATE INDEX i ON a (tenant_id);", set()),
    }
    failures = 0
    for name, (sql, expect) in cases.items():
        got = columns_in(sql)
        ok = got == expect
        failures += not ok
        print(f"{'pass' if ok else 'FAIL'}  {name}: expect {sorted(expect)} got {sorted(got)}")

    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        mig = root / "openbank-x-service/src/main/resources/db/migration"
        mig.mkdir(parents=True)
        (mig / "V1__bad.sql").write_text(cases["V1__bad_create.sql"][0])
        (mig / "V2__ok.sql").write_text(cases["V5__ok_lookalike.sql"][0])
        rel = "openbank-x-service/src/main/resources/db/migration/V1__bad.sql"
        checks = [
            ("known-positive tree fails", lambda: len(scan(root, {})[0]) == 1),
            ("baselined finding passes", lambda: scan(root, {(rel, "tenant_id"): "t"})[:2] == ([], [])),
            ("stale baseline reported", lambda: len(scan(root, {(rel, "legal_entity_id"): "t"})[1]) == 1),
            ("subject count", lambda: scan(root, {})[2] == 2),
        ]
        for label, fn in checks:
            ok = fn()
            failures += not ok
            print(f"{'pass' if ok else 'FAIL'}  {label}")
    print(f"\nself-test: {failures} failed")
    return 0 if failures == 0 else 1


def main() -> int:
    p = argparse.ArgumentParser(description="no tenant / legal-entity column in migrations")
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
    print(f"no-tenant-dimension: {n} migrations scanned, {len(findings)} finding(s), {len(stale)} stale baseline entry(ies)")
    return 1 if (findings or stale) else 0


if __name__ == "__main__":
    sys.exit(main())
