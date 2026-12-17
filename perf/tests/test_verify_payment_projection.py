# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Projection evidence is separate from the v2 causal Ledger pilot."""

import copy
import importlib.util
import unittest
from datetime import timedelta
from pathlib import Path

from test_verify_payment_ledger_v2 import ENTRY_ID, HASHES, NOW, SOURCE, TARGET, TX_ID, evidence

SPEC = importlib.util.spec_from_file_location(
    "verify_payment_projection", Path(__file__).resolve().parents[1] / "scripts" / "verify-payment-projection.py",
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load projection verifier")
ORACLE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ORACLE)


def artifacts():
    expected, transactions, ledger = evidence()
    expected["started_at"] = (NOW - timedelta(minutes=8)).isoformat()
    end = NOW - timedelta(minutes=6)
    expected["ended_at"] = end.isoformat()
    posted = (end - timedelta(seconds=1)).isoformat()
    ledger["journal_entries"][0]["created_at"] = posted
    ledger["window_journal_entries"][0]["created_at"] = posted
    ledger["ledger_idempotency"][0]["created_at"] = posted
    balance = {
        "schema_version": 2, "run_id": expected["run_id"], "profile_id": expected["profile_id"],
        "profile_version": expected["profile_version"], "source": "balance-service",
        "captured_at": NOW.isoformat(), "journal_ids": [ENTRY_ID], "transaction_ids": [TX_ID],
        "events": [
            {
                "journal_entry_id": ENTRY_ID, "account_id": account, "currency": "CZK", "delta": delta,
                "transaction_id": TX_ID, "entry_date": ledger["journal_entries"][0]["entry_date"],
                "applied_at": (end + timedelta(minutes=5)).isoformat(),
            }
            for account, delta in ((SOURCE, "-10.0000"), (TARGET, "10.0000"))
        ],
    }
    return expected, transactions, ledger, balance


class VerifyPaymentProjectionTest(unittest.TestCase):
    def verify(self, entries):
        return ORACLE.verify_documents(*entries, {**HASHES, "balance": "d" * 64}, now=NOW)

    def test_exact_signed_ledger_deltas_at_deadline_pass(self):
        result = self.verify(artifacts())
        self.assertEqual("pass", result["status"])
        self.assertEqual(2, result["projection_event_count"])
        self.assertEqual("d" * 64, result["derived_from"]["balance"])
        self.assertEqual("not-established-by-this-oracle", result["qualification"])

    def test_missing_leg_and_net_preserving_wrong_amounts_fail(self):
        expected, transactions, ledger, balance = artifacts()
        missing = {**balance, "events": balance["events"][:1]}
        self.assertIn("missing projection event", self.verify((expected, transactions, ledger, missing))["failures"][0])
        balance["events"][0]["delta"] = "-9.0000"
        balance["events"][1]["delta"] = "9.0000"
        result = self.verify((expected, transactions, ledger, balance))
        self.assertEqual("fail", result["status"])
        self.assertEqual(2, sum("signed amount differs" in error for error in result["failures"]))

    def test_duplicates_and_other_journal_on_same_transaction_fail(self):
        items = artifacts()
        duplicate = copy.deepcopy(items[3]["events"][0])
        items[3]["events"].append(duplicate)
        with self.assertRaisesRegex(ValueError, "duplicate snapshot row in projection events"):
            self.verify(items)
        duplicate["journal_entry_id"] = "30000000-0000-0000-0000-000000000099"
        self.assertIn("unexpected projection event", self.verify(items)["failures"][0])

    def test_wrong_transaction_and_wrong_entry_date_fail(self):
        items = artifacts()
        items[3]["events"][0]["transaction_id"] = "20000000-0000-0000-0000-000000000099"
        items[3]["events"][1]["entry_date"] = "2026-10-29"
        self.assertEqual(2, sum("attribution differs" in error for error in self.verify(items)["failures"]))

    def test_late_application_or_early_capture_fail(self):
        items = artifacts()
        items[3]["events"][0]["applied_at"] = (NOW - timedelta(seconds=59)).isoformat()
        self.assertIn("outside its journal-to-convergence window", self.verify(items)["failures"][0])
        items[3]["captured_at"] = (NOW - timedelta(seconds=61)).isoformat()
        with self.assertRaisesRegex(ValueError, "captured after the convergence deadline"):
            self.verify(items)

    def test_wrong_selector_and_status_from_the_caller_fail_closed(self):
        items = artifacts()
        items[3]["transaction_ids"] = []
        with self.assertRaisesRegex(ValueError, "transaction selector differs"):
            self.verify(items)
        items[3]["status"] = "pass"
        with self.assertRaisesRegex(ValueError, "fields mismatch"):
            self.verify(items)

    def test_ledger_failure_cannot_be_promoted_by_balance_rows(self):
        items = artifacts()
        items[2]["journal_lines"][0]["amount"] = "11.00"
        result = self.verify(items)
        self.assertEqual("fail", result["status"])
        self.assertEqual("not-checked", result["projection_status"])

    def test_ambient_ledger_inconclusive_cannot_be_promoted(self):
        items = artifacts()
        items[2]["orphan_journal_lines"] = [{
            "id": "40000000-0000-0000-0000-000000000099",
            "journal_id": "30000000-0000-0000-0000-000000000099",
        }]
        result = self.verify(items)
        self.assertEqual("inconclusive", result["status"])
        self.assertEqual("pass", result["projection_status"])
