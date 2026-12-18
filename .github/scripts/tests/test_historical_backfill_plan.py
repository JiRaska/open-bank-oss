# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from decimal import Decimal
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[3] / "scripts" / "statements"
sys.path.insert(0, str(SCRIPTS))

from historical_backfill_plan import InvalidCapture, plan, read_capture

ACCOUNT = "00000000-0000-4000-8000-000000000001"
JOURNAL = "00000000-0000-4000-8000-000000000002"
CAPTURE = "00000000-0000-4000-8000-000000000003"
RECEIPT = "00000000-0000-4000-8000-000000000004"
INTEREST_TX = "bc7ed071-406b-38f5-bee1-6bb35a49d9d4"
BILLING_TX = "2fb84b3a-ba72-3d5a-bef7-6f3514bb91f7"
ENTRY = "2026-08-31"


def fixture(billing=False):
    transaction = BILLING_TX if billing else INTEREST_TX
    side = "DEBIT" if billing else "CREDIT"
    delta = -12 if billing else 12
    origin = (
        {"kind": "BILLING_FEE", "submitter": "service-account-openbank-billing"}
        if billing
        else {
            "kind": "INTEREST_CAPITALIZATION",
            "submitter": "service-account-openbank-interest",
        }
    )
    common = {"id": RECEIPT, "accountId": ACCOUNT, "currency": "CZK"}
    if billing:
        producer = {
            **common,
            "journalId": JOURNAL,
            "idempotencyKey": "fixture-fee-idempotency",
            "feeName": "Synthetic fee",
            "chargedAmount": 12,
            "postingStatus": "POSTED",
            "waived": False,
            "reversalJournalId": None,
        }
    else:
        producer = {
            **common,
            "ledgerEntryId": JOURNAL,
            "productId": "fixture-product",
            "periodFrom": "2026-08-01",
            "periodTo": ENTRY,
            "netAmount": 12,
        }
    pocket = {"accountId": ACCOUNT, "currency": "CZK"}
    return {
        "formatVersion": 1,
        "provenance": {
            "captureId": CAPTURE,
            "sourceCommit": "1" * 40,
            "readReceiptDigest": "2" * 64,
            "inventoryComplete": True,
        },
        "scope": {
            "from": "2026-08-01",
            "to": ENTRY,
            "accountingDay": "2026-09-05",
            "transactionsTo": "2026-09-04",
        },
        "inventory": [pocket],
        "pockets": [
            {
                **pocket,
                "completedFrom": "2026-07-29",
                "completedTo": "2026-09-04",
                "movementPages": [
                    {
                        "offset": 0,
                        "limit": 500,
                        "status": 200,
                        "body": {
                            "movements": [
                                {
                                    "journalEntryId": JOURNAL,
                                    "transactionId": transaction,
                                    "entryDate": ENTRY,
                                    "delta": delta,
                                }
                            ]
                        },
                    }
                ],
                "completedPages": [
                    {
                        "offset": 0,
                        "limit": 200,
                        "status": 200,
                        "body": {"count": 0, "offset": 0, "limit": 200, "data": []},
                    }
                ],
            }
        ],
        "journals": [
            {
                "journalId": JOURNAL,
                "status": 200,
                "body": {
                    "id": JOURNAL,
                    "transactionId": transaction,
                    "entryDate": ENTRY,
                    "valueDate": ENTRY,
                    "description": "Ledger text is intentionally not an input to description provenance",
                    "status": "POSTED",
                    "synthetic": False,
                    "origin": origin,
                    "lines": [
                        {
                            "subAccountId": ACCOUNT,
                            "currencyCode": "CZK",
                            "side": side,
                            "amount": 12,
                        }
                    ],
                },
            }
        ],
        "transactions": [
            {
                "transactionId": transaction,
                "status": 404,
                "body": {"error": f"Transaction not found: {transaction}"},
            }
        ],
        "statements": [{"accountId": ACCOUNT, "status": 200, "body": []}],
        "producerReceipts": [
            {
                "journalId": JOURNAL,
                "producer": "billing" if billing else "interest",
                "sourceDigest": "3" * 64,
                "facts": producer,
            }
        ],
    }


def transaction(currency="CZK", status="COMPLETED"):
    return {
        "id": INTEREST_TX,
        "currencyCode": currency,
        "status": status,
        "amount": 12,
        "sourceAccountId": None,
        "targetAccountId": ACCOUNT,
        "bookingDate": "2026-09-17",
    }


class BackfillPlanTest(unittest.TestCase):
    def assert_category(self, evidence, category):
        report = plan(evidence)
        self.assertEqual(report["counts"], {category: 1})
        self.assertFalse(report["applyAuthorized"])
        return report

    def test_owner_review_requires_matching_authoritative_financial_facts(self):
        for billing in (False, True):
            with self.subTest(billing=billing):
                evidence = fixture(billing)
                report = self.assert_category(evidence, "ready_for_owner_review")
                self.assertTrue(report["coverageComplete"])
                self.assertNotIn(ACCOUNT, json.dumps(report))
                details = plan(evidence, details=True)["rows"][0]
                self.assertEqual(details["journalId"], JOURNAL)
                self.assertEqual(
                    details["descriptionSource"], "billing" if billing else "interest"
                )
                self.assertEqual(details["signedDelta"], "-12" if billing else "12")
                self.assertNotIn("description", details)

    def test_absence_requires_canonical_missing_body(self):
        for status, body in ((403, {}), (404, {}), (500, {})):
            evidence = fixture()
            evidence["transactions"][0].update(status=status, body=body)
            self.assertFalse(
                self.assert_category(evidence, "transaction_unverified")[
                    "coverageComplete"
                ]
            )

    def test_late_completed_and_other_currency_are_never_new_records(self):
        for body, category in (
            (transaction(), "already_backed"),
            (transaction("EUR"), "existing_other_currency_review"),
            (transaction(status="FAILED"), "existing_transaction_review"),
        ):
            evidence = fixture()
            evidence["transactions"][0].update(status=200, body=body)
            self.assert_category(evidence, category)

    def test_complete_pocket_search_recreates_daily_membership(self):
        evidence = fixture()
        row = transaction()
        row["bookingDate"] = ENTRY
        evidence["pockets"][0]["completedPages"][0]["body"].update(data=[row], count=1)
        self.assertEqual(plan(evidence)["unbackedCandidates"], 0)

    def test_completed_membership_keeps_amount_and_direction_diagnostics_separate(self):
        for attributes in (
            {"amount": 13},
            {"sourceAccountId": ACCOUNT, "targetAccountId": None},
        ):
            with self.subTest(attributes=attributes):
                evidence = fixture()
                row = transaction()
                row.update(bookingDate=ENTRY, **attributes)
                evidence["pockets"][0]["completedPages"][0]["body"].update(
                    data=[row], count=1
                )
                report = self.assert_category(
                    evidence, "completed_movement_mismatch_review"
                )
                self.assertEqual(report["unbackedCandidates"], 0)

    def test_completed_search_requires_amount_in_each_currency(self):
        for currency in ("CZK", "EUR"):
            with self.subTest(currency=currency):
                evidence = fixture()
                row = transaction(currency=currency)
                row["bookingDate"] = ENTRY
                del row["amount"]
                evidence["pockets"][0]["completedPages"][0]["body"].update(
                    data=[row], count=1
                )
                with self.assertRaisesRegex(
                    InvalidCapture, "completed transaction amount missing"
                ):
                    plan(evidence)
                for wrong in ("12", None, True):
                    row["amount"] = wrong
                    with self.assertRaisesRegex(
                        InvalidCapture, "amount must be a JSON number"
                    ):
                        plan(evidence)
                row["amount"] = -12
                with self.assertRaisesRegex(
                    InvalidCapture, "completed transaction amount must not be negative"
                ):
                    plan(evidence)

    def test_self_transfer_is_not_assumed_to_have_one_statement_side(self):
        evidence = fixture()
        row = transaction()
        row.update(bookingDate=ENTRY, sourceAccountId=ACCOUNT, amount=13)
        evidence["pockets"][0]["completedPages"][0]["body"].update(data=[row], count=1)
        self.assertEqual(plan(evidence)["counts"], {})

    def test_completed_search_in_another_currency_vetoes_absent_lookup(self):
        evidence = fixture()
        row = transaction(currency="EUR")
        row.update(bookingDate=ENTRY)
        evidence["pockets"][0]["completedPages"][0]["body"].update(data=[row], count=1)
        report = self.assert_category(evidence, "existing_transaction_review")
        self.assertEqual(report["unbackedCandidates"], 1)

    def test_missing_page_duplicate_and_incomplete_inventory_fail_closed(self):
        for mutation in ("duplicate", "missing-page", "inventory"):
            evidence = fixture()
            pages = evidence["pockets"][0]["movementPages"]
            if mutation == "duplicate":
                pages[0]["body"]["movements"] *= 2
            elif mutation == "missing-page":
                pages[0]["limit"] = 1
            else:
                evidence["inventory"] = []
            with self.subTest(mutation=mutation), self.assertRaises(InvalidCapture):
                plan(evidence)

    def test_close_reachability_does_not_change_record_eligibility(self):
        def retained(start, end, status="CLOSED"):
            return {
                "accountId": ACCOUNT,
                "pocketCurrency": "CZK",
                "periodFrom": start,
                "periodTo": end,
                "legalSequenceNumber": 1,
                "status": status,
            }

        cases = (
            ("2026-09-05", [], "next_calendar_batch"),
            ("2026-10-05", [], "older_than_first_close_window_review"),
            (
                "2026-10-05",
                [retained("2026-09-01", "2026-09-30")],
                "before_or_at_closed_cursor_review",
            ),
            (
                "2026-10-05",
                [retained("2026-09-01", "2026-09-30", "SUPERSEDED")],
                "older_than_first_close_window_review",
            ),
            (
                "2026-10-05",
                [retained("2026-07-01", "2026-07-31")],
                "next_calendar_batch",
            ),
            (
                "2026-10-05",
                [retained("2025-08-01", "2025-08-31")],
                "next_calendar_batch",
            ),
            (
                "2026-10-05",
                [retained("2025-07-01", "2025-07-31")],
                "after_next_calendar_batch",
            ),
        )
        for accounting_day, archive, category in cases:
            with self.subTest(category=category, archive=archive):
                evidence = fixture()
                evidence["scope"]["accountingDay"] = accounting_day
                evidence["statements"][0]["body"] = archive
                report = plan(evidence, details=True)
                self.assertEqual(report["counts"], {"ready_for_owner_review": 1})
                self.assertFalse(report["applyAuthorized"])
                self.assertEqual(report["closeReachability"], {category: 1})
                self.assertEqual(report["rows"][0]["closeReachability"], category)

    def test_retained_or_superseded_period_goes_to_restatement_review(self):
        for status in ("CLOSED", "SUPERSEDED"):
            evidence = fixture()
            evidence["statements"][0]["body"] = [
                {
                    "accountId": ACCOUNT,
                    "pocketCurrency": "CZK",
                    "periodFrom": "2026-08-01",
                    "periodTo": ENTRY,
                    "legalSequenceNumber": 1,
                    "status": status,
                    "snapshot": None,
                }
            ]
            self.assert_category(evidence, "issued_statement_review")

    def test_missing_archive_is_not_empty_history(self):
        evidence = fixture()
        evidence["statements"] = []
        self.assertFalse(
            self.assert_category(evidence, "statement_history_unverified")[
                "coverageComplete"
            ]
        )
        evidence["statements"] = [{"accountId": ACCOUNT, "status": 200, "body": {}}]
        with self.assertRaises(InvalidCapture):
            plan(evidence)

    def test_originless_foreign_synthetic_and_ambiguous_line_are_not_ready(self):
        cases = (
            ({"origin": None}, "origin_missing_review"),
            (
                {
                    "origin": {
                        "kind": "INTEREST_CAPITALIZATION",
                        "submitter": "different",
                    }
                },
                "unsupported_origin_review",
            ),
            ({"synthetic": True}, "synthetic_posting_review"),
            (
                {"lines": fixture()["journals"][0]["body"]["lines"] * 2},
                "journal_mismatch",
            ),
            ({"status": "PENDING"}, "journal_mismatch"),
        )
        for updates, category in cases:
            evidence = fixture()
            evidence["journals"][0]["body"].update(updates)
            self.assert_category(evidence, category)

    def test_does_not_infer_description_provenance(self):
        evidence = fixture()
        evidence["producerReceipts"] = []
        self.assert_category(evidence, "producer_evidence_unverified")
        evidence = fixture(billing=True)
        evidence["producerReceipts"][0]["facts"]["idempotencyKey"] = (
            "unrelated-fixture-fee"
        )
        self.assert_category(evidence, "producer_evidence_review")

    def test_exact_decimal_mismatch_is_not_rounded_away(self):
        evidence = fixture()
        journal = evidence["journals"][0]["body"]
        journal["lines"][0]["amount"] = Decimal("12.000000000000000001")
        self.assert_category(evidence, "journal_mismatch")

    def test_duplicate_transaction_offers_are_review_only(self):
        evidence = fixture()
        rows = evidence["pockets"][0]["movementPages"][0]["body"]["movements"]
        second = copy.deepcopy(rows[0])
        second["journalEntryId"] = RECEIPT
        rows.append(second)
        self.assertEqual(plan(evidence)["counts"], {"ambiguous_transaction_review": 2})

    def test_unverified_peer_prevents_producing_a_ready_subset(self):
        evidence = fixture()
        rows = evidence["pockets"][0]["movementPages"][0]["body"]["movements"]
        rows.append({**rows[0], "journalEntryId": RECEIPT, "transactionId": BILLING_TX})
        report = plan(evidence, details=True)
        self.assertFalse(report["coverageComplete"])
        self.assertEqual(
            report["counts"],
            {"coverage_incomplete_review": 1, "transaction_unverified": 1},
        )

    def test_private_cli_and_duplicate_json_keys(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "capture.json"
            path.write_text(json.dumps(fixture()))
            path.chmod(0o600)
            script = SCRIPTS / "historical_backfill_plan.py"
            result = subprocess.run(
                [sys.executable, str(script), str(path)],
                capture_output=True,
                text=True,
                check=True,
            )
            self.assertNotIn(ACCOUNT, result.stdout)
            self.assertEqual(
                json.loads(result.stdout)["counts"], {"ready_for_owner_review": 1}
            )
            path.chmod(0o644)
            with self.assertRaises(InvalidCapture):
                read_capture(path)
            path.chmod(0o400)
            link = path.with_name("link")
            link.symlink_to(path)
            with self.assertRaises(OSError):
                read_capture(link)
            path.chmod(0o600)
            path.write_text('{"amount": 12, "amount": 13}')
            with self.assertRaises(InvalidCapture):
                read_capture(path)
