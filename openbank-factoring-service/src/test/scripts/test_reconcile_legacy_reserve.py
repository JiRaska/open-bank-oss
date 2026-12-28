#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline regression cases for the historical funding preflight."""
import sqlite3
import unittest
from decimal import Decimal
from unittest.mock import patch

import reconcile_legacy_reserve as audit


def pair(key, day, status="FUNDED"):
    common = [key, "transaction-" + key, day, "factoring:funding:" + key]
    # The same economic amounts are stored at different scales in each database.
    receipt = ["c", "tx-c", day, "factoring:collection:c"] if status == "SETTLED" else [""] * 4
    return (common + ["80.00", "1.00", "19.00", "100.00", status] + receipt,
            common + ["80.000000", "1.000000", "19.000000", "100.000000"])


class HistoricalReserveTest(unittest.TestCase):
    def setUp(self):
        self.first, self.left = pair("a", "2026-01-01")
        self.last, self.right = pair("b", "2026-01-03", "SETTLED")
        self.receipt = self.last[-4:] + ["100", "100"]
        self.items = audit.match([self.first, self.last], [self.right, self.left], [self.receipt])
        self.days = [["2026-01-01", "CUTOFF", "19.00"], ["2026-01-02", "CUTOFF", "19.00"],
                     ["2026-01-03", "CUTOFF", "38.00"]]
        self.end = audit.date(2026, 1, 3)

    def test_settlement_requires_both_booked_collection_legs_once(self):
        for receipts in ([], [self.receipt] * 2, [self.receipt[:-1] + ["99"]]):
            with self.assertRaises(ValueError):
                audit.match([self.last], [self.right], receipts)

    def test_quiet_day_carries_forward_and_settlement_is_not_an_automatic_release(self):
        rows = audit.reconcile(self.items, self.days, self.end)
        self.assertEqual([row[2] for row in rows], [Decimal(19), 0, Decimal(19)])
        self.assertEqual(rows[-1][3], Decimal(38))
        self.assertEqual([i.reserve for i in self.items if i.status == "SETTLED"], [Decimal(19)])

    def test_same_total_does_not_hide_wrong_journal_identity_or_advance_fee_swap(self):
        for index, value in [(0, "different"), (1, "other"), (2, "2026-01-02"), (3, "other-key"),
                             (4, "79.00"), (5, "2.00"), (6, ""), (7, "101.00")]:
            with self.subTest(index=index), self.assertRaises(ValueError):
                altered = self.left.copy()
                altered[index] = value
                audit.match([self.first], [altered], [])

    def test_missing_duplicate_unmatched_and_empty_evidence_stop_review(self):
        for source, books in [([], []), ([self.first], []), ([], [self.left]),
                              ([self.first] * 2, [self.left]), ([self.first], [self.left] * 2)]:
            with self.assertRaises(ValueError):
                audit.match(source, books, [])

    def test_date_gaps_locked_days_and_offsetting_drift_cannot_pass(self):
        for days in [[], self.days[:-1], self.days[::2], self.days + [self.days[-1]],
                     [self.days[0], ["2026-01-02", "LOCKED", "19"], self.days[-1]],
                     [self.days[0], ["2026-01-02", "CUTOFF", "0"], self.days[-1]]]:
            with self.assertRaises(ValueError):
                audit.reconcile(self.items, days, self.end)

    def test_already_corrected_or_double_posted_amount_stops_review(self):
        for delta in ("0", "76"):
            with self.assertRaises(ValueError):
                audit.reconcile(self.items, self.days[:2] + [["2026-01-03", "CUTOFF", delta]], self.end)

    def test_only_supported_positive_splits_are_accepted(self):
        for index, value in [(6, "0"), (6, "18.99"), (8, "IN_RECOURSE")]:
            altered = self.first.copy()
            altered[index] = value
            with self.assertRaises(ValueError):
                audit.match([altered], [self.left], [])

    def test_zero_fee_or_zero_reserve_is_outside_the_four_line_shape_even_when_the_split_balances(self):
        for fee, reserve in (("0", "20"), ("20", "0")):
            source, journal = pair("zero", "2026-01-01")
            source[5:7] = journal[5:7] = [fee, reserve]
            with self.assertRaises(ValueError):
                audit.match([source], [journal], [])

    def test_separate_daily_variances_cannot_cancel_on_the_last_day(self):
        drift = [["2026-01-01", "CUTOFF", "18"], ["2026-01-02", "CUTOFF", "20"], self.days[-1]]
        with self.assertRaises(ValueError):
            audit.reconcile(self.items, drift, self.end)

    def test_psql_starts_read_only_and_returns_no_partial_report_on_failure(self):
        with patch.object(audit.subprocess, "run") as run:
            run.return_value.returncode = 1
            run.return_value.stdout = "partial"
            with self.assertRaises(ValueError):
                audit.read("fixture", audit.FUNDING)
            statement = run.call_args.kwargs["input"]
            self.assertTrue(statement.startswith("BEGIN READ ONLY;"))
            self.assertTrue(statement.endswith("ROLLBACK;\n"))


class SourcePopulationTest(unittest.TestCase):
    """Run the actual selection queries offline, before the Python matcher sees their rows."""

    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        # All operands are non-null here, so min over SQLite booleans is PostgreSQL bool_and.
        self.db.executescript("""
            CREATE TABLE factoring_facilities(id, advance_rate, fee_rate);
            CREATE TABLE factoring_receivables(id, facility_id, original_value, funded_amount,
                funding_record_only_id, funding_journal_id, status, outstanding_value, collected_amount,
                credited_amount, recourse_amount);
            CREATE TABLE factoring_accounting_operations(id, kind, aggregate_id, receivable_id, amount,
                entry_date, transaction_id, idempotency_key, status, journal_id, record_only_id);
            CREATE TABLE factoring_allocations(id, receivable_id, amount, journal_id, record_only_id);
            CREATE TABLE journal_entries(id, transaction_id, entry_date, synthetic, status, reversal_of);
            CREATE TABLE ledger_idempotency(journal_id, journal_entry_date, idempotency_key);
            CREATE TABLE gl_accounts(id, code);
            CREATE TABLE journal_lines(journal_id, gl_account_id, amount, base_amount, base_currency,
                currency_code, side, sub_account_id);
            INSERT INTO factoring_facilities VALUES ('terms', 0.8, 0.01);
            INSERT INTO gl_accounts VALUES ('control','2100'), ('asset','1200'), ('fee','4003');
        """)
        for key in ("a", "b"):
            self.db.execute("""
                INSERT INTO factoring_receivables VALUES (?, 'terms', 100, 80, ?, ?, 'FUNDED', 100, 0, 0, 0)
            """, (key, "tx-" + key, key))
            self.db.execute("""
                INSERT INTO factoring_accounting_operations VALUES
                (?, 'FUNDING', ?, ?, 80, '2026-01-01', ?, ?, 'RECORDED', ?, ?)
            """, (key, key, key, "tx-" + key, "factoring:funding:" + key, key, "tx-" + key))
            self.db.execute("INSERT INTO journal_entries VALUES (?, ?, '2026-01-01', 1, 'POSTED', NULL)",
                            (key, "tx-" + key))
            self.db.execute("INSERT INTO ledger_idempotency VALUES (?, '2026-01-01', ?)",
                            (key, "factoring:funding:" + key))
            self.db.executemany("INSERT INTO journal_lines VALUES (?, ?, ?, ?, 'CZK', 'CZK', ?, ?)", [
                (key, "control", 80, 80, "C", "seller"), (key, "fee", 1, 1, "C", None),
                (key, "asset", 100, 100, "D", None), (key, "control", 19, 19, "C", None),
            ])

    def rows(self, query):
        return [["" if value is None else str(value) for value in row]
                for row in self.db.execute(query.replace("bool_and(", "min("))]

    def items(self):
        return audit.match(self.rows(audit.FUNDING), self.rows(audit.JOURNALS), self.rows(audit.COLLECTIONS))

    def test_pending_release_and_reversal_cannot_hide_the_same_invoice(self):
        self.assertEqual(len(self.items()), 2)
        self.db.executescript("""
            INSERT INTO factoring_accounting_operations VALUES
                ('release', 'RESERVE_RELEASE', 'b', 'b', 19, '2026-01-01', 'tx-release',
                 'factoring:reserve_release:b', 'PENDING', NULL, NULL);
            UPDATE journal_entries SET status = 'REVERSED' WHERE id = 'b';
            INSERT INTO journal_entries VALUES ('rev', 'tx-rev', '2026-01-01', 1, 'POSTED', 'b');
            INSERT INTO journal_lines
                SELECT 'rev', gl_account_id, amount, base_amount, base_currency, currency_code,
                       CASE side WHEN 'C' THEN 'D' ELSE 'C' END, sub_account_id
                FROM journal_lines WHERE journal_id = 'b';
        """)
        # The surviving invoice explains the entire residual. BOTH original queries dropped b.
        self.assertEqual(self.db.execute("""
            SELECT sum(CASE side WHEN 'C' THEN base_amount ELSE -base_amount END)
            FROM journal_lines WHERE gl_account_id = 'control' AND sub_account_id IS NULL
        """).fetchone()[0], 19)
        with self.assertRaises(ValueError):
            self.items()
        # Either source alone must expose the missing proof, even after the other side is omitted.
        self.assertEqual(len(self.rows(audit.FUNDING)), 2)
        self.assertEqual(len(self.rows(audit.JOURNALS)), 2)

    def test_funding_lifecycle_alone_requires_evidence_even_when_the_remaining_invoice_ties_out(self):
        self.db.executescript("""
            DELETE FROM factoring_accounting_operations WHERE receivable_id = 'b';
            DELETE FROM ledger_idempotency WHERE journal_id = 'b';
            DELETE FROM journal_lines WHERE journal_id = 'b';
            DELETE FROM journal_entries WHERE id = 'b';
            UPDATE factoring_receivables SET funded_amount = 0, funding_record_only_id = NULL,
                funding_journal_id = NULL WHERE id = 'b';
        """)
        for state in ("SUBMITTED", "VERIFIED", "APPROVED"):
            self.db.execute("UPDATE factoring_receivables SET status = ? WHERE id = 'b'", (state,))
            self.assertEqual([item.reserve for item in self.items()], [Decimal(19)])
        for state in ("FUNDING_PENDING", "FUNDED", "SETTLED", "RECOURSE_PENDING", "RECOURSED"):
            with self.subTest(state=state):
                self.db.execute("UPDATE factoring_receivables SET status = ? WHERE id = 'b'", (state,))
                with self.assertRaisesRegex(ValueError, "Incomplete funding evidence"):
                    self.items()

    def test_sources_missing_on_one_side_or_filtered_by_both_do_not_disappear(self):
        for fault in (
            "DELETE FROM factoring_accounting_operations WHERE receivable_id = 'b'; "
            "DELETE FROM ledger_idempotency WHERE journal_id = 'b'",
            "DELETE FROM factoring_receivables WHERE id = 'b'; DELETE FROM ledger_idempotency WHERE journal_id = 'b'",
            "INSERT INTO ledger_idempotency VALUES ('missing', '2026-01-01', 'factoring:funding:missing')",
            "INSERT INTO ledger_idempotency VALUES ('missing', '2026-01-01', 'factoring:collection:missing')",
        ):
            with self.subTest(fault=fault):
                self.db.execute("SAVEPOINT scenario")
                for statement in fault.split(";"):
                    self.db.execute(statement)
                with self.assertRaises(ValueError):
                    self.items()
                self.db.execute("ROLLBACK TO scenario")
                self.db.execute("RELEASE scenario")


if __name__ == "__main__":
    unittest.main()
