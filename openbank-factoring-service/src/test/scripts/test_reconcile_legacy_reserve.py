#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline regression cases for the historical funding preflight."""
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


if __name__ == "__main__":
    unittest.main()
