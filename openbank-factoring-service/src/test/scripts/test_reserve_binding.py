# SPDX-License-Identifier: Apache-2.0
"""Exercise the aggregate before and after the disabled chart proposal, without a service connection."""

import sqlite3
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROPOSAL = HERE.parents[3] / "docs/runbooks/factoring-reserve-payable.proposal.sql"
CHECK = (HERE / "inspect_reserve_binding.sql").read_text().replace("::uuid", "")
PRIMARY = "a0000000-0000-0000-0000-00000000"


class ReservePreflight(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.create_aggregate("bool_or", 1, AnyTrue)
        self.db.create_aggregate("bool_and", 1, AllTrue)
        self.db.create_function("to_regclass", 1, self.lookup)
        self.db.executescript("""
            CREATE TABLE gl_accounts (
                id TEXT PRIMARY KEY, code TEXT NOT NULL UNIQUE, name TEXT, type TEXT NOT NULL,
                currency_code TEXT NOT NULL, parent_id TEXT, is_leaf INTEGER, is_enabled INTEGER
            );
            CREATE TABLE accounting_class_gl_map(gl_account_id TEXT NOT NULL);
        """)
        for code, kind, suffix in (
            ("1200", "ASSET", "1200"),
            ("4003", "INCOME", "4003"),
            ("2100", "LIABILITY", "0002"),
        ):
            self.db.execute(
                "INSERT INTO gl_accounts VALUES (?,?,NULL,?,'CZK',NULL,1,1)",
                (PRIMARY + suffix, code, kind),
            )

    def lookup(self, table):
        row = self.db.execute(
            "SELECT name FROM sqlite_schema WHERE name=? AND type='table'", (table,)
        ).fetchone()
        return row[0] if row else None

    def inspect(self):
        self.db.execute("PRAGMA query_only=ON")
        try:
            (result,) = self.db.execute(CHECK).fetchall()
            return result
        finally:
            self.db.execute("PRAGMA query_only=OFF")

    def test_candidate_remains_disabled_and_intent_support_is_independent(self):
        self.assertEqual(self.inspect(), (1, "ABSENT", 0, 0))
        self.db.executescript(PROPOSAL.read_text())
        self.assertEqual(self.inspect(), (1, "STAGED_DISABLED", 0, 0))
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.executescript(PROPOSAL.read_text())
        self.db.execute(
            "CREATE TABLE ledger_factoring_posting_intents(idempotency_key TEXT PRIMARY KEY)"
        )
        self.assertEqual(self.inspect(), (1, "STAGED_DISABLED", 0, 1))
        self.db.execute(
            "INSERT INTO accounting_class_gl_map SELECT id FROM gl_accounts WHERE code='2210'"
        )
        self.assertEqual(self.inspect(), (1, "STAGED_DISABLED", 1, 1))

    def test_separate_code_and_id_collisions_do_not_look_staged(self):
        self.db.executescript(PROPOSAL.read_text())
        self.db.execute("UPDATE gl_accounts SET code='other' WHERE code='2210'")
        self.db.execute(
            "INSERT INTO gl_accounts VALUES ('another','2210',NULL,'LIABILITY','CZK',NULL,1,0)"
        )
        self.assertEqual(self.inspect(), (1, "IDENTITY_CONFLICT", 0, 0))

    def test_conflicting_account_chart_and_existing_legs(self):
        self.db.executescript(PROPOSAL.read_text())
        for fault, expected in (
            ("code='XX'", "IDENTITY_CONFLICT"),
            ("id='different'", "IDENTITY_CONFLICT"),
            ("currency_code='EUR'", "INVALID_CLASS"),
            ("type='ASSET'", "INVALID_CLASS"),
            ("is_leaf=0", "INVALID_CLASS"),
            ("is_enabled=1", "ENABLED_REVIEW_REQUIRED"),
        ):
            with self.subTest(fault=fault):
                self.db.execute("SAVEPOINT candidate")
                self.db.execute(
                    "UPDATE gl_accounts SET " + fault + " WHERE code='2210'"
                )
                self.assertEqual(self.inspect(), (1, expected, 0, 0))
                self.db.execute("ROLLBACK TO candidate")
                self.db.execute("RELEASE candidate")
        self.db.execute("UPDATE gl_accounts SET is_enabled=0 WHERE code='4003'")
        self.assertEqual(self.inspect(), (0, "STAGED_DISABLED", 0, 0))


class AnyTrue:
    def __init__(self):
        self.value = False

    def step(self, value):
        self.value = self.value or bool(value)

    def finalize(self):
        return self.value


class AllTrue(AnyTrue):
    def __init__(self):
        self.value = True

    def step(self, value):
        self.value = self.value and bool(value)


if __name__ == "__main__":
    unittest.main()
