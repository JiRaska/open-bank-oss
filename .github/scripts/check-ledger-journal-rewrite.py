#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Require the ADR-0372 repair declaration in migrations that rewrite ledger journals.

V44 introduced the database guard. V1–V44 are immutable history. The database
still verifies the repair declaration applies to the actual rewriting transaction.
Reject direct destructive partition DDL because the parent statement trigger
cannot audit a detached, dropped or individually truncated partition.
"""

import argparse
from pathlib import Path
import re
import sys

from gatelib import subjects

MIGRATIONS = Path("openbank-ledger-service/src/main/resources/db/migration")
GUARD_VERSION = 44
SQL_TOKEN = re.compile(r"--[^\n]*|/\*|\*/|'(?:''|[^'])*'|\"(?:\"\"|[^\"])*\"")
JOURNAL = r"journal_(?:entries|lines)(?![\w$])"
PARTITION_NAME = r"journal_entries_(?:default|[0-9]{4}(?:_[0-9]{2})?)"
PARTITION = rf"{PARTITION_NAME}(?![\w$])"
PARENT = r"journal_entries(?![\w$])"
IDENTIFIER = r"[\w$]+"
QUALIFIER = rf"(?:{IDENTIFIER}\s*\.\s*)?"
TABLE = rf"(?:ONLY\s+)?{QUALIFIER}{IDENTIFIER}(?:\s*\*)?"
REWRITE = re.compile(
    rf"\b(?:UPDATE\s+|DELETE\s+FROM\s+)(?:ONLY\s+)?{QUALIFIER}(?:{JOURNAL}|{PARTITION})"
    rf"|\bTRUNCATE\s+(?:TABLE\s+)?(?:{TABLE}\s*,\s*)*(?:ONLY\s+)?{QUALIFIER}{JOURNAL}"
    rf"|\bMERGE\s+INTO\s+{QUALIFIER}(?:{JOURNAL}|{PARTITION})\b[^;]*"
    rf"\bWHEN\s+MATCHED\b[^;]*\bTHEN\s+(?:UPDATE|DELETE)\b"
    rf"|\bINSERT\s+INTO\s+{QUALIFIER}(?:{JOURNAL}|{PARTITION})\b[^;]*"
    rf"\bON\s+CONFLICT\b[^;]*\bDO\s+UPDATE\b",
    re.IGNORECASE,
)
UNSAFE_PARTITION_CHANGE = re.compile(
    rf"\bTRUNCATE\s+(?:TABLE\s+)?(?:{TABLE}\s*,\s*)*(?:ONLY\s+)?{QUALIFIER}{PARTITION}"
    rf"|\bDROP\s+TABLE\s+(?:IF\s+EXISTS\s+)?(?:{TABLE}\s*,\s*)*{QUALIFIER}(?:{JOURNAL}|{PARTITION})"
    rf"|\bALTER\s+TABLE\s+(?:IF\s+EXISTS\s+)?(?:ONLY\s+)?{QUALIFIER}{PARENT}\s+DETACH\s+PARTITION\b",
    re.IGNORECASE,
)
DECLARATION = re.compile(
    rf"\b(?:SELECT|PERFORM)\s+{QUALIFIER}ledger_declare_repair\s*\(",
    re.IGNORECASE,
)


def sql_code(sql: str) -> str:
    """Mask comments and literals while leaving SQL in dollar-quoted bodies visible."""
    chunks = []
    position = 0
    while match := SQL_TOKEN.search(sql, position):
        chunks.append(sql[position:match.start()])
        token = match.group()
        position = match.end()
        if token == "/*":
            depth = 1
            while depth:
                delimiter = re.search(r"/\*|\*/", sql[position:])
                if delimiter is None:
                    raise ValueError("unclosed block comment")
                position += delimiter.end()
                depth += 1 if delimiter.group() == "/*" else -1
        if token.startswith('"'):
            identifier = token[1:-1]
            ordinary = identifier in {"journal_entries", "journal_lines", "ledger_declare_repair"}
            if not ordinary and not re.fullmatch(PARTITION_NAME, identifier):
                identifier = "__quoted_identifier__"
            chunks.append(identifier)
        else:
            chunks.append(" ")
    chunks.append(sql[position:])
    return "".join(chunks)


def undeclared_rewrite(sql: str) -> bool:
    code = sql_code(sql)
    rewrite = REWRITE.search(code)
    return rewrite is not None and DECLARATION.search(code, 0, rewrite.start()) is None


def unsafe_partition_change(sql: str) -> bool:
    return UNSAFE_PARTITION_CHANGE.search(sql_code(sql)) is not None


def self_test() -> None:
    cases = (
        ("UPDATE journal_lines SET journal_id = 1;", True),
        ('DELETE FROM ONLY public."journal_entries" WHERE id = 1;', True),
        ("TRUNCATE TABLE journal_lines;", True),
        ('TRUNCATE TABLE staging, ONLY "book data"."journal_lines";', True),
        ('SELECT 1 AS "UPDATE journal_lines";', False),
        ("DO $$ BEGIN UPDATE journal_lines SET journal_id = 1; END $$;", True),
        ("-- SELECT ledger_declare_repair('x');\nDELETE FROM journal_lines;", True),
        ("/* nested /* UPDATE journal_lines */ comment */ SELECT 1;", False),
        ("SELECT 'DELETE FROM journal_lines';", False),
        ("SELECT ledger_declare_repair('approved repair'); UPDATE journal_lines SET journal_id = 1;", False),
        ("UPDATE journal_lines SET journal_id = 1; SELECT ledger_declare_repair('too late');", True),
        ("UPDATE journal_lines_archive SET journal_id = 1;", False),
        (
            "MERGE INTO journal_entries AS target USING source ON target.id = source.id "
            "WHEN MATCHED THEN UPDATE SET status = source.status;",
            True,
        ),
        (
            'MERGE INTO public."journal_lines" AS target USING source ON target.id = source.id '
            "WHEN MATCHED AND target.status = 'POSTED' THEN DELETE;",
            True,
        ),
        (
            "MERGE INTO public /* qualifier */ . /* target */ journal_entries AS target "
            "USING source ON target.id = source.id WHEN MATCHED THEN UPDATE SET status = source.status;",
            True,
        ),
        (
            "SELECT ledger_declare_repair('approved repair'); "
            "MERGE INTO journal_entries AS target USING source ON target.id = source.id "
            "WHEN MATCHED THEN UPDATE SET status = source.status;",
            False,
        ),
        (
            "MERGE INTO journal_entries AS target USING source ON target.id = source.id "
            "WHEN NOT MATCHED THEN INSERT (id) VALUES (source.id);",
            False,
        ),
        (
            "INSERT INTO journal_entries (id) VALUES (1) "
            "ON CONFLICT (id) DO UPDATE SET status = EXCLUDED.status;",
            True,
        ),
        (
            'INSERT INTO "book data"."journal_lines" (id) VALUES (1) '
            "ON CONFLICT (id) DO UPDATE SET journal_id = EXCLUDED.journal_id;",
            True,
        ),
        (
            "INSERT INTO public /* qualifier */ . journal_entries (id) VALUES (1) "
            "ON /* conflict */ CONFLICT (id) DO /* rewrite */ UPDATE SET status = EXCLUDED.status;",
            True,
        ),
        (
            "SELECT ledger_declare_repair('approved repair'); "
            "INSERT INTO journal_lines (id) VALUES (1) "
            "ON CONFLICT (id) DO UPDATE SET journal_id = EXCLUDED.journal_id;",
            False,
        ),
        ("INSERT INTO journal_entries (id) VALUES (1) ON CONFLICT (id) DO NOTHING;", False),
        ("MERGE INTO journal_entries_archive USING source ON target.id = source.id WHEN MATCHED THEN DELETE;", False),
        ("INSERT INTO journal_lines_archive (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 2;", False),
        ("SELECT 'MERGE INTO journal_entries USING source ON true WHEN MATCHED THEN UPDATE SET id = 1';", False),
        ("SELECT 'INSERT INTO journal_lines (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 2';", False),
        ("-- MERGE INTO journal_entries USING source ON true WHEN MATCHED THEN DELETE;\nSELECT 1;", False),
    )
    partition_cases = (
        ('TRUNCATE TABLE staging, ONLY public."journal_entries_2026";', True),
        ("TRUNCATE journal_entries_default;", True),
        ("DROP TABLE IF EXISTS staging, ledger.journal_entries_2027 CASCADE;", True),
        ('ALTER TABLE IF EXISTS public."journal_entries" DETACH PARTITION archive CONCURRENTLY;', True),
        ("ALTER TABLE journal_entries DETACH PARTITION journal_entries_2027 FINALIZE;", True),
        ("SELECT ledger_declare_repair('prior approval'); TRUNCATE journal_entries_2026;", True),
        ("CREATE TABLE journal_entries_2028 PARTITION OF journal_entries FOR VALUES FROM ('2028-01-01') TO ('2029-01-01');", False),
        ("ALTER TABLE journal_entries ATTACH PARTITION journal_entries_2028 FOR VALUES FROM ('2028-01-01') TO ('2029-01-01');", False),
        ("-- Rollback: DROP TABLE journal_entries_2028;\nCREATE INDEX ON journal_entries_2028 (id);", False),
        ("SELECT 'DROP TABLE journal_entries_2028';", False),
        ("DROP TABLE journal_entries_archive;", False),
        ("DROP TABLE journal_entries;", True),
        ("DROP TABLE IF EXISTS public.journal_lines CASCADE;", True),
        ("DROP /* statement */ TABLE public . \"journal_entries\";", True),
        ('DROP TABLE "book data" . "journal_lines";', True),
        ("SELECT 'DROP TABLE journal_entries';", False),
        ("SELECT 'DROP TABLE journal_lines';", False),
        ("-- DROP TABLE journal_entries;\nSELECT 1;", False),
    )
    for sql, expected in partition_cases:
        assert unsafe_partition_change(sql) == expected, sql
    assert undeclared_rewrite('UPDATE public."journal_entries_2026" SET status = \'POSTED\';')
    assert not undeclared_rewrite("SELECT ledger_declare_repair('approved'); DELETE FROM journal_entries_2026;")
    for sql, expected in cases:
        assert undeclared_rewrite(sql) == expected, sql


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return 0

    migrations = sorted((args.root / MIGRATIONS).glob("*.sql"))
    if not any(path.name.startswith(f"V{GUARD_VERSION}__") for path in migrations):
        print(f"Ledger storage guard migration V{GUARD_VERSION} is missing", file=sys.stderr)
        return 1

    violations = []
    checked = 0
    for path in migrations:
        version = re.fullmatch(r"V(\d+)__.+\.sql", path.name)
        if version and int(version[1]) <= GUARD_VERSION:
            continue
        checked += 1
        sql = path.read_text(encoding="utf-8")
        if unsafe_partition_change(sql):
            violations.append((path, "direct journal table/partition TRUNCATE, DROP or DETACH bypasses the storage audit"))
        elif undeclared_rewrite(sql):
            violations.append((path, "declare the repair with ledger_declare_repair before rewriting a journal"))
    for path, reason in violations:
        print(f"{path.relative_to(args.root)}: {reason}", file=sys.stderr)
    print(f"Checked ledger journal rewrite declarations across {checked} post-V{GUARD_VERSION} migrations")
    subjects(checked)
    return int(bool(violations))


if __name__ == "__main__":
    sys.exit(main())
