#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Require the ADR-0372 repair declaration in migrations that rewrite ledger journals.

V44 introduced the database guard. V1–V44 are immutable history. The database
still verifies the repair declaration applies to the actual rewriting transaction.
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
IDENTIFIER = r"[\w$]+"
QUALIFIER = rf"(?:{IDENTIFIER}\s*\.\s*)?"
TABLE = rf"(?:ONLY\s+)?{QUALIFIER}{IDENTIFIER}(?:\s*\*)?"
REWRITE = re.compile(
    rf"\b(?:UPDATE\s+|DELETE\s+FROM\s+)(?:ONLY\s+)?{QUALIFIER}{JOURNAL}"
    rf"|\bTRUNCATE\s+(?:TABLE\s+)?(?:{TABLE}\s*,\s*)*(?:ONLY\s+)?{QUALIFIER}{JOURNAL}",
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
            if identifier not in {"journal_entries", "journal_lines", "ledger_declare_repair"}:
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
    )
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
        if undeclared_rewrite(path.read_text(encoding="utf-8")):
            violations.append(path.relative_to(args.root))
    for path in violations:
        print(f"{path}: declare the repair with ledger_declare_repair before rewriting a journal", file=sys.stderr)
    print(f"Checked ledger journal rewrite declarations across {checked} post-V{GUARD_VERSION} migrations")
    subjects(checked)
    return int(bool(violations))


if __name__ == "__main__":
    sys.exit(main())
