# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Tests for the #17825 owner-run record-only apply tool.

Reuses the two synthetic captures from test_historical_backfill_plan.py. Runs
under `python3 -I`: both the tool directory and this test directory are added
to sys.path explicitly (the #19179 lesson).
"""

import io
import json
import subprocess
import sys
import tempfile
import unittest
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / "scripts" / "statements"
TESTS = Path(__file__).resolve().parent
for entry in (str(SCRIPTS), str(TESTS)):
    if entry not in sys.path:
        sys.path.insert(0, entry)

import historical_backfill_apply as apply
from historical_backfill_plan import plan
from test_historical_backfill_plan import (
    ACCOUNT,
    BILLING_TX,
    ENTRY,
    INTEREST_TX,
    JOURNAL,
    RECEIPT,
    fixture,
    transaction,
)

JOURNAL_B = "00000000-0000-4000-8000-000000000005"
RECEIPT_B = "00000000-0000-4000-8000-000000000006"
BILLING_ENTRY = "2026-08-15"
# The billing journal's value date differs from its entry date and from every
# receipt field, so an assertion on it proves the dates come FROM THE JOURNAL.
BILLING_VALUE = "2026-08-16"
BASE_URL = "https://transactions.internal.example"
RECORD_URL = BASE_URL + "/api/v1/transactions/record-only"
TOKENS = {"interest": "interest-token", "billing": "billing-token"}

INTEREST_BODY = {
    "transactionId": INTEREST_TX,
    "journalId": JOURNAL,
    "accountId": ACCOUNT,
    "side": "CREDIT",
    "amount": Decimal("12"),
    "currencyCode": "CZK",
    "type": "INTEREST",
    "description": "Interest capitalization 2026-08-01 to 2026-08-31",
}
BILLING_BODY = {
    "transactionId": BILLING_TX,
    "journalId": JOURNAL_B,
    "accountId": ACCOUNT,
    "side": "DEBIT",
    "amount": Decimal("12"),
    "currencyCode": "CZK",
    "type": "FEE",
    "description": "Fee charge: Synthetic fee",
}
BODY_FIELDS = sorted(INTEREST_BODY)


def combined_capture():
    """One pocket, two ready findings: interest (page order first, entry last)
    and billing (page order last, entry first). ADR-0392 decision 4 puts the
    billing value date off its entry date so date provenance is observable."""
    evidence = fixture()
    evidence["pockets"][0]["movementPages"][0]["body"]["movements"].append(
        {
            "journalEntryId": JOURNAL_B,
            "transactionId": BILLING_TX,
            "entryDate": BILLING_ENTRY,
            "delta": -12,
        }
    )
    evidence["journals"].append(
        {
            "journalId": JOURNAL_B,
            "status": 200,
            "body": {
                "id": JOURNAL_B,
                "transactionId": BILLING_TX,
                "entryDate": BILLING_ENTRY,
                "valueDate": BILLING_VALUE,
                "description": "Ledger text is not an input",
                "status": "POSTED",
                "synthetic": False,
                "origin": {
                    "kind": "BILLING_FEE",
                    "submitter": "service-account-openbank-billing",
                },
                "lines": [
                    {
                        "subAccountId": ACCOUNT,
                        "currencyCode": "CZK",
                        "side": "DEBIT",
                        "amount": 12,
                    }
                ],
            },
        }
    )
    evidence["transactions"].append(
        {
            "transactionId": BILLING_TX,
            "status": 404,
            "body": {"error": f"Transaction not found: {BILLING_TX}"},
        }
    )
    evidence["producerReceipts"].append(
        {
            "journalId": JOURNAL_B,
            "producer": "billing",
            "sourceDigest": "4" * 64,
            "facts": {
                "id": RECEIPT_B,
                "accountId": ACCOUNT,
                "currency": "CZK",
                "journalId": JOURNAL_B,
                "idempotencyKey": "fixture-fee-idempotency",
                "feeName": "Synthetic fee",
                "chargedAmount": 12,
                "postingStatus": "POSTED",
                "waived": False,
                "reversalJournalId": None,
            },
        }
    )
    return evidence


class StubTransport:
    """Records every request. Answers the queued statuses in order; the last
    one repeats. An Exception entry is raised instead (network failure)."""

    def __init__(self, *statuses):
        self.statuses = list(statuses) or [201]
        self.requests = []
        self.calls = 0

    def __call__(self, url, headers, payload):
        self.calls += 1
        self.requests.append(
            {
                "url": url,
                "headers": dict(headers),
                "body": json.loads(payload, parse_float=Decimal),
            }
        )
        status = self.statuses.pop(0) if len(self.statuses) > 1 else self.statuses[0]
        if isinstance(status, BaseException):
            raise status
        return status, "{}"


def run_tool(
    capture,
    stub,
    *,
    execute=True,
    private_details=False,
    report=None,
    tokens=TOKENS,
    base_url=BASE_URL,
):
    out = io.StringIO()
    sleeps = []
    code = apply.run(
        capture,
        execute=execute,
        private_details=private_details,
        base_url=base_url,
        transport=stub,
        tokens=tokens,
        sleep=sleeps.append,
        out=out,
        report=report,
    )
    text = out.getvalue()
    lines = [
        json.loads(line, parse_float=Decimal)
        for line in text.splitlines()
        if line.strip()
    ]
    return code, text, lines, sleeps


def doctored_ready_report():
    """A ready classification for the fixture finding, as if the review layer
    had missed the completed id. The apply-side veto must still catch it."""
    return {
        "coverageComplete": True,
        "counts": {"ready_for_owner_review": 1},
        "rows": [
            {
                "journalId": JOURNAL,
                "accountId": ACCOUNT,
                "currency": "CZK",
                "entryDate": ENTRY,
                "signedDelta": "12",
                "descriptionSource": "interest",
                "category": "ready_for_owner_review",
                "closeReachability": "next_calendar_batch",
            }
        ],
    }


class DryRunTest(unittest.TestCase):
    def test_dry_run_prints_exact_payloads_and_makes_zero_http_requests(self):
        stub = StubTransport(201)
        code, _, lines, _ = run_tool(combined_capture(), stub, execute=False)
        self.assertEqual(code, 0)
        # Dry-run is read-only BY CONSTRUCTION: the transport is never touched.
        self.assertEqual(stub.calls, 0)
        self.assertEqual(stub.requests, [])
        records = [line for line in lines if "request" in line]
        self.assertEqual(len(records), 2)
        # Chronological per pocket: billing (08-15) prints before interest
        # (08-31) even though the capture page lists interest first.
        self.assertEqual(records[0]["producer"], "billing")
        self.assertEqual(records[1]["producer"], "interest")
        self.assertEqual(records[0]["request"], BILLING_BODY)
        self.assertEqual(records[1]["request"], INTEREST_BODY)
        # The body is exactly the endpoint's schema: no producer field (it
        # rides on the token) and no dates (the service derives them from the
        # journal). The printed dates come from the journal body.
        self.assertEqual(sorted(records[0]["request"]), BODY_FIELDS)
        self.assertEqual(
            (records[0]["bookingDate"], records[0]["valueDate"]),
            (BILLING_ENTRY, BILLING_VALUE),
        )
        self.assertEqual(
            (records[1]["bookingDate"], records[1]["valueDate"]), (ENTRY, ENTRY)
        )
        summary = lines[-1]
        self.assertEqual(summary["mode"], "dry-run")
        self.assertEqual(summary["httpRequests"], 0)
        self.assertEqual(summary["requests"], 2)
        self.assertEqual(summary["byProducer"], {"billing": 1, "interest": 1})

    def test_private_details_includes_the_plan_finding_row(self):
        capture = combined_capture()
        stub = StubTransport(201)
        _, _, plain, _ = run_tool(capture, stub, execute=False)
        self.assertNotIn("finding", plain[0])
        _, _, detailed, _ = run_tool(
            capture, stub, execute=False, private_details=True
        )
        rows = plan(capture, details=True)["rows"]
        findings = [line["finding"] for line in detailed if "request" in line]
        self.assertEqual(
            [row["journalId"] for row in findings], [row["journalId"] for row in rows]
        )
        for finding in findings:
            self.assertEqual(finding["category"], "ready_for_owner_review")


class ApplyIdempotencyTest(unittest.TestCase):
    def test_apply_then_replay_is_idempotent_and_hits_only_record_only(self):
        capture = combined_capture()
        first = StubTransport(201)
        code, _, lines, _ = run_tool(capture, first)
        self.assertEqual(code, 0)
        self.assertEqual(len(first.requests), 2)
        self.assertEqual(lines[-1]["recorded"], 2)
        self.assertEqual(lines[-1]["alreadyRecorded"], 0)
        token_by_transaction = {BILLING_TX: "billing", INTEREST_TX: "interest"}
        for request in first.requests:
            # The only HTTP the tool ever emits: the record-only endpoint.
            self.assertEqual(request["url"], RECORD_URL)
            producer = token_by_transaction[request["body"]["transactionId"]]
            self.assertEqual(
                request["headers"]["Authorization"], f"Bearer {TOKENS[producer]}"
            )
            self.assertEqual(request["headers"]["Content-Type"], "application/json")
        self.assertEqual(
            [request["body"] for request in first.requests], [BILLING_BODY, INTEREST_BODY]
        )
        # Second run: the service answers 200 (replay). Same POSTs, no
        # duplicate, reported as already recorded, exit 0 both times.
        second = StubTransport(200)
        code2, text2, lines2, _ = run_tool(capture, second)
        self.assertEqual(code2, 0)
        self.assertEqual(
            [request["body"] for request in second.requests],
            [request["body"] for request in first.requests],
        )
        self.assertEqual(lines2[-1]["recorded"], 0)
        self.assertEqual(lines2[-1]["alreadyRecorded"], 2)
        self.assertIn("already recorded", text2)

    def test_retryable_5xx_and_network_get_bounded_retries(self):
        transient = StubTransport(503, 201)
        code, _, lines, sleeps = run_tool(combined_capture(), transient)
        self.assertEqual(code, 0)
        self.assertEqual(transient.calls, 3)  # one retry for the first finding
        self.assertEqual(sleeps, [2])
        self.assertEqual(lines[-1]["recorded"], 2)

        exhausted = StubTransport(503)
        code2, _, lines2, sleeps2 = run_tool(combined_capture(), exhausted)
        self.assertEqual(code2, 5)
        self.assertEqual(exhausted.calls, 3)  # MAX_ATTEMPTS, then abort
        self.assertEqual(lines2[-1]["httpStatus"], 503)
        self.assertEqual(lines2[-1]["remainingAborted"], 1)
        self.assertEqual(sleeps2, [2, 4])

        network = StubTransport(OSError("connection reset"), 201)
        code3, _, _, sleeps3 = run_tool(combined_capture(), network)
        self.assertEqual(code3, 0)
        self.assertEqual(network.calls, 3)
        self.assertEqual(sleeps3, [2])


class TerminalAbortTest(unittest.TestCase):
    def test_terminal_422_or_409_aborts_the_remainder_with_state(self):
        for status in (422, 409):
            with self.subTest(status=status):
                stub = StubTransport(status, 201)
                code, _, lines, _ = run_tool(combined_capture(), stub)
                self.assertEqual(code, 4)
                # The first finding (billing, chronological) got the terminal
                # answer; the interest remainder was NEVER attempted.
                self.assertEqual(len(stub.requests), 1)
                self.assertEqual(stub.requests[0]["body"]["transactionId"], BILLING_TX)
                abort = lines[-1]
                self.assertEqual(abort["result"], "aborted")
                self.assertEqual(abort["httpStatus"], status)
                self.assertEqual(abort["remainingAborted"], 1)
                self.assertEqual(abort["recorded"], 0)
                self.assertEqual(abort["alreadyRecorded"], 0)

    def test_other_4xx_is_terminal_not_retryable(self):
        stub = StubTransport(403, 201)
        code, _, lines, sleeps = run_tool(combined_capture(), stub)
        self.assertEqual(code, 4)
        self.assertEqual(stub.calls, 1)
        self.assertEqual(sleeps, [])
        self.assertEqual(lines[-1]["remainingAborted"], 1)


class CompletedIdVetoTest(unittest.TestCase):
    def completed_capture(self):
        capture = fixture()
        row = transaction(currency="EUR")
        row["bookingDate"] = ENTRY
        capture["pockets"][0]["completedPages"][0]["body"].update(data=[row], count=1)
        return capture

    def test_honest_path_records_nothing_for_a_completed_id(self):
        capture = self.completed_capture()
        report = plan(capture, details=True)
        self.assertEqual(report["counts"], {"existing_transaction_review": 1})
        stub = StubTransport(201)
        code, _, lines, _ = run_tool(capture, stub)
        self.assertEqual(code, 0)
        self.assertEqual(stub.requests, [])
        self.assertEqual(lines[-1]["requests"], 0)

    def test_completed_id_veto_refuses_even_a_ready_classification(self):
        # Verify-by-effect: with the veto removed from build_requests, this
        # capture+report would POST INTEREST_TX and exit 0, failing the test.
        capture = self.completed_capture()
        for execute in (True, False):
            with self.subTest(execute=execute):
                stub = StubTransport(201)
                code, text, _, _ = run_tool(
                    capture, stub, execute=execute, report=doctored_ready_report()
                )
                self.assertEqual(code, 3)
                self.assertEqual(stub.requests, [])
                self.assertIn("completed-id veto", text)

    def test_completed_id_in_a_direct_read_also_vetoes(self):
        capture = fixture()
        capture["transactions"].append(
            {
                "transactionId": BILLING_TX,
                "status": 200,
                "body": {**transaction(), "id": BILLING_TX},
            }
        )
        report = doctored_ready_report()
        # The doctored row's journal carries INTEREST_TX, so add a billing row
        # whose journal resolves to the completed BILLING_TX read above.
        capture["journals"][0]["body"]["transactionId"] = BILLING_TX
        capture["journals"][0]["body"]["lines"][0]["side"] = "DEBIT"
        report["rows"][0]["signedDelta"] = "-12"
        report["rows"][0]["descriptionSource"] = "billing"
        capture["journals"][0]["body"]["origin"] = {
            "kind": "BILLING_FEE",
            "submitter": "service-account-openbank-billing",
        }
        capture["producerReceipts"][0]["producer"] = "billing"
        capture["producerReceipts"][0]["facts"] = {
            "id": RECEIPT,
            "accountId": ACCOUNT,
            "currency": "CZK",
            "journalId": JOURNAL,
            "idempotencyKey": "fixture-fee-idempotency",
            "feeName": "Synthetic fee",
            "chargedAmount": 12,
            "postingStatus": "POSTED",
            "waived": False,
            "reversalJournalId": None,
        }
        stub = StubTransport(201)
        code, text, _, _ = run_tool(capture, stub, report=report)
        self.assertEqual(code, 3)
        self.assertEqual(stub.requests, [])
        self.assertIn("completed-id veto", text)


class ExclusionTest(unittest.TestCase):
    def test_fx_representation_review_never_reaches_the_apply_set(self):
        capture = fixture()
        capture["transactions"][0].update(status=200, body=transaction("EUR"))
        report = plan(capture, details=True)
        self.assertEqual(report["counts"], {"existing_other_currency_review": 1})
        self.assertEqual(apply.build_requests(capture, report), [])
        stub = StubTransport(201)
        code, _, lines, _ = run_tool(capture, stub)
        self.assertEqual(code, 0)
        self.assertEqual(stub.requests, [])
        self.assertEqual(lines[-1]["requests"], 0)

    def test_completed_movement_mismatch_review_never_reaches_the_apply_set(self):
        capture = fixture()
        row = transaction()
        row.update(bookingDate=ENTRY, amount=13)
        capture["pockets"][0]["completedPages"][0]["body"].update(data=[row], count=1)
        report = plan(capture, details=True)
        self.assertEqual(report["counts"], {"completed_movement_mismatch_review": 1})
        self.assertEqual(apply.build_requests(capture, report), [])
        stub = StubTransport(201)
        code, _, _, _ = run_tool(capture, stub)
        self.assertEqual(code, 0)
        self.assertEqual(stub.requests, [])

    def test_incomplete_coverage_refuses_apply_but_not_dry_run(self):
        capture = fixture()
        rows = capture["pockets"][0]["movementPages"][0]["body"]["movements"]
        rows.append({**rows[0], "journalEntryId": RECEIPT, "transactionId": BILLING_TX})
        report = plan(capture, details=True)
        self.assertFalse(report["coverageComplete"])
        self.assertEqual(
            report["counts"],
            {"coverage_incomplete_review": 1, "transaction_unverified": 1},
        )
        stub = StubTransport(201)
        code, text, _, _ = run_tool(capture, stub, report=report)
        self.assertEqual(code, 3)
        self.assertEqual(stub.requests, [])
        self.assertIn("coverage", text)
        dry = StubTransport(201)
        code2, text2, lines2, _ = run_tool(capture, dry, execute=False, report=report)
        self.assertEqual(code2, 0)
        self.assertEqual(dry.requests, [])
        self.assertIn("applyRefused", text2)
        self.assertEqual(lines2[-1]["requests"], 0)

    def test_missing_token_or_base_url_refuses_before_any_request(self):
        stub = StubTransport(201)
        code, text, _, _ = run_tool(
            combined_capture(), stub, tokens={"interest": "only-interest"}
        )
        self.assertEqual(code, 3)
        self.assertEqual(stub.requests, [])
        self.assertIn("OPENBANK_BACKFILL_TOKEN_BILLING", text)

        stub2 = StubTransport(201)
        code2, text2, _, _ = run_tool(combined_capture(), stub2, base_url=None)
        self.assertEqual(code2, 3)
        self.assertEqual(stub2.requests, [])
        self.assertIn("OPENBANK_BACKFILL_BASE_URL", text2)


class CliTest(unittest.TestCase):
    def test_cli_dry_run_under_isolated_python_makes_no_http(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "capture.json"
            path.write_text(json.dumps(combined_capture()))
            path.chmod(0o600)
            script = SCRIPTS / "historical_backfill_apply.py"
            result = subprocess.run(
                [sys.executable, "-I", str(script), str(path)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            lines = [
                json.loads(line, parse_float=Decimal)
                for line in result.stdout.splitlines()
                if line.strip()
            ]
            requests = [line["request"] for line in lines if "request" in line]
            self.assertEqual(requests, [BILLING_BODY, INTEREST_BODY])
            self.assertEqual(lines[-1]["httpRequests"], 0)
            # --apply without a base URL refuses with exit 3 and cannot dial.
            refused = subprocess.run(
                [sys.executable, "-I", str(script), str(path), "--apply"],
                capture_output=True,
                text=True,
                check=False,
                env={"PATH": ""},
            )
            self.assertEqual(refused.returncode, 3)
            self.assertIn("OPENBANK_BACKFILL_BASE_URL", refused.stderr + refused.stdout)


if __name__ == "__main__":
    unittest.main()
