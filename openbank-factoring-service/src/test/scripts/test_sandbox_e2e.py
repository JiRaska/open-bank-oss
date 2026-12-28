#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline regression tests for sandbox_e2e.py; no network or cluster is used."""
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

with patch.dict(os.environ, {"MAKER_TOKEN": "local.maker.token", "CHECKER_TOKEN": "local.checker.token"}):
    import sandbox_e2e as e2e

with patch.dict(os.environ, {"MAKER_TOKEN": "local.maker.token", "CHECKER_TOKEN": "local.checker.token",
                             "MACHINE_TOKEN": "local.machine.token"}):
    import sandbox_failure_recovery as recovery


CONFIG = {
    "FACTORING_ALLOW_WRITES": "1",
    "FACTORING_URL": "http://127.0.0.1:18160/api/v1/factoring",
    "LEDGER_URL": "http://127.0.0.1:18101",
    "TRANSACTION_URL": "http://127.0.0.1:18102",
    "MACHINE_TOKEN": "local.machine.token",
    **{f"OPENBANK_FACTORING_LEDGER_{name}": str(uuid.UUID(int=index)) for index, name in enumerate(
        ("RECEIVABLE", "FEE_INCOME", "DEPOSIT_CONTROL", "SELLER_ACCOUNT", "DEBTOR_ACCOUNT"), 1)},
}
RECEIVABLE = str(uuid.UUID(int=10))
ALLOCATION = str(uuid.UUID(int=11))


def fixture(kind, aggregate_id, lines, side, amount, pocket):
    tx_id = e2e.transaction_id(kind, aggregate_id)
    journal = {
        "id": str(uuid.uuid4()), "transactionId": tx_id, "status": "POSTED", "synthetic": True,
        "origin": {"submitter": "service-account-openbank-factoring", "kind": "OTHER"},
        "entryDate": "2026-12-20", "valueDate": "2026-12-20",
        "lines": [{"glAccountId": gl, "side": direction, "amount": value,
                   "baseAmount": value, "currencyCode": "CZK", "baseCurrencyCode": "CZK", "subAccountId": account}
                  for gl, direction, value, account in lines],
    }
    transaction = {
        "id": tx_id, "referenceNumber": "REC" + tx_id.replace("-", "")[:16], "status": "COMPLETED",
        "type": side, "amount": amount, "currencyCode": "CZK", "bookingDate": "2026-12-20",
        "valueDate": "2026-12-20", "sourceAccountId": pocket if side == "DEBIT" else None,
        "targetAccountId": pocket if side == "CREDIT" else None,
        "description": f"Factoring {kind.replace('_', ' ')} {aggregate_id}",
    }
    return journal, transaction


def scenario():
    receivable, fee, deposit, seller, debtor = (CONFIG[f"OPENBANK_FACTORING_LEDGER_{name}"] for name in
                                               ("RECEIVABLE", "FEE_INCOME", "DEPOSIT_CONTROL", "SELLER_ACCOUNT", "DEBTOR_ACCOUNT"))
    funding = fixture("funding", RECEIVABLE, [(receivable, "DEBIT", "100000.00", None),
        (deposit, "CREDIT", "80000.00", seller), (fee, "CREDIT", "1000.00", None),
        (deposit, "CREDIT", "19000.00", None)], "CREDIT", "80000.00", seller)
    collection = fixture("collection", ALLOCATION, [(deposit, "DEBIT", "100000.00", debtor),
        (receivable, "CREDIT", "100000.00", None)], "DEBIT", "100000.00", debtor)
    reserve = fixture("reserve_release", RECEIVABLE, [(deposit, "DEBIT", "19000.00", None),
        (deposit, "CREDIT", "19000.00", seller)], "CREDIT", "19000.00", seller)
    return funding, collection, reserve


class LimitReviewTest(unittest.TestCase):
    def setUp(self):
        self.review = {"id": str(uuid.UUID(int=42)), "debtorIco": "00123456", "proposedLimit": "150000.00",
                       "status": "PENDING", "canDecide": False}
        self.approved = {**self.review, "status": "APPROVED"}

    def test_limit_must_be_proposed_and_independently_approved_in_both_scenarios(self):
        for script in (e2e, recovery):
            with self.subTest(script=script.__name__), patch.object(script, "call") as call:
                call.side_effect = [(202, self.review), (200, self.approved)]
                script.establish_limit(script.expect, script.MAKER, script.CHECKER, "run", "00123456")
                self.assertEqual(call.call_count, 2)
                self.assertEqual(call.call_args_list[0].args, (
                    "POST", "/debtor-limits", script.MAKER,
                    {"debtorIco": "00123456", "creditLimit": "150000.00"}, "run-limit",
                ))
                self.assertEqual(call.call_args_list[1].args, (
                    "POST", f"/debtor-limit-reviews/{self.review['id']}/decision", script.CHECKER,
                    {"decision": "APPROVE", "reason": "Synthetic invoice exposure verified"}, "run-limit-approve",
                ))

    def test_never_decide_after_a_legacy_write_or_wrong_proposal(self):
        for answer in ((200, self.review), (202, self.approved), (202, {**self.review, "debtorIco": "99999999"}),
                       (202, {**self.review, "canDecide": True}), (202, {**self.review, "proposedLimit": "1.00"})):
            with self.subTest(answer=answer), patch.object(e2e, "call", return_value=answer) as call:
                with self.assertRaises(AssertionError):
                    e2e.establish_limit(e2e.expect, e2e.MAKER, e2e.CHECKER, "run", "00123456")
                call.assert_called_once()

    def test_expired_or_mismatched_review_does_not_authorize_an_invoice(self):
        for changes in ({"status": "EXPIRED"}, {"status": "REJECTED"}, {"id": str(uuid.UUID(int=43))}):
            with self.subTest(changes=changes), patch.object(recovery, "call") as call:
                call.side_effect = [(202, self.review), (200, {**self.approved, **changes})]
                with self.assertRaisesRegex(AssertionError, "Expected approval"):
                    recovery.establish_limit(recovery.expect, recovery.MAKER, recovery.CHECKER, "run", "00123456")

    def test_identical_credentials_stop_settlement_before_any_write(self):
        with patch.object(e2e, "CHECKER", e2e.MAKER), patch.object(e2e, "write_configuration") as writes:
            with patch.dict(os.environ, CONFIG, clear=True), self.assertRaisesRegex(ValueError, "Distinct"):
                e2e.main()
            writes.assert_not_called()

    def test_identical_credentials_stop_recovery_before_any_cluster_call(self):
        with patch.object(recovery, "CHECKER", recovery.MAKER), patch.object(recovery, "ledger_policy") as policy:
            with self.assertRaisesRegex(ValueError, "Distinct"):
                recovery.main()
            policy.assert_not_called()


class SandboxEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.postings = scenario()
        self.journals = {journal["transactionId"]: [journal] for journal, _ in self.postings}
        self.transactions = {transaction["id"]: transaction for _, transaction in self.postings}
        self.search_results = {transaction["referenceNumber"]: [transaction] for _, transaction in self.postings}
        (funding, fund_transaction), (collection, collect_transaction), (reserve, reserve_transaction) = self.postings
        self.funding = {"id": RECEIVABLE, "fundingJournalId": funding["id"], "fundingRecordOnlyId": fund_transaction["id"]}
        self.allocation = {"id": ALLOCATION, "amount": "100000.00", "journalId": collection["id"],
                           "recordOnlyId": collect_transaction["id"]}
        self.release = {"journal": reserve["id"], "recordOnly": reserve_transaction["id"]}

    def remote(self, base, path, token_name="MACHINE_TOKEN"):
        if base == CONFIG["LEDGER_URL"] and path.startswith("/api/v1/journals/transaction/"):
            return self.journals[path.rsplit("/", 1)[-1]]
        if base == CONFIG["TRANSACTION_URL"] and path.startswith("/api/v1/transactions/search?"):
            query = e2e.urllib.parse.parse_qs(e2e.urllib.parse.urlsplit(path).query)
            records = self.search_results[query["referenceNumber"][0]]
            return {"data": records, "count": len(records)}
        if base == CONFIG["TRANSACTION_URL"] and path.startswith("/api/v1/transactions/"):
            return self.transactions[path.rsplit("/", 1)[-1]]
        raise AssertionError(f"Unexpected remote read {path}")

    def verify(self):
        with patch.object(e2e, "remote_get", side_effect=self.remote) as remote:
            e2e.verify_remote_accounting(CONFIG, self.funding, self.allocation, self.release)
        return remote

    def test_optimized_python_cannot_skip_assertions(self):
        script = Path(e2e.__file__)
        result = subprocess.run([sys.executable, "-O", str(script)], capture_output=True, text=True, env={
            "MAKER_TOKEN": "local.maker.token", "CHECKER_TOKEN": "local.checker.token",
            "PYTHONDONTWRITEBYTECODE": "1",
        })
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Python assertions enabled", result.stderr)
        self.assertNotIn('"status": "PASS"', result.stdout)

    def test_write_opt_in_is_required_before_any_network_call(self):
        with patch.dict(os.environ, CONFIG, clear=True):
            del os.environ["FACTORING_ALLOW_WRITES"]
            with patch.object(e2e.OPENER, "open") as network:
                with self.assertRaisesRegex(ValueError, "FACTORING_ALLOW_WRITES"):
                    e2e.main()
                with self.assertRaisesRegex(ValueError, "FACTORING_ALLOW_WRITES"):
                    e2e.call("post", "/facilities")
                network.assert_not_called()

    def test_no_default_factoring_target_for_writes(self):
        with patch.dict(os.environ, CONFIG, clear=True):
            del os.environ["FACTORING_URL"]
            with patch.object(e2e.OPENER, "open") as network:
                with self.assertRaisesRegex(ValueError, "FACTORING_URL must be explicit"):
                    e2e.main()
                network.assert_not_called()

    def test_each_remote_target_requires_separate_opt_in(self):
        remote = {"FACTORING_URL": "https://factoring.invalid/api/v1/factoring",
                  "LEDGER_URL": "https://ledger.invalid", "TRANSACTION_URL": "https://transactions.invalid"}
        for name, value in remote.items():
            with self.subTest(name=name), patch.dict(os.environ, {**CONFIG, name: value}, clear=True):
                with patch.object(e2e.OPENER, "open") as network:
                    with self.assertRaisesRegex(ValueError, f"{name} must use a literal loopback"):
                        e2e.main()
                    network.assert_not_called()
                os.environ["FACTORING_ALLOW_REMOTE_SANDBOX"] = "1"
                self.assertEqual(e2e.write_configuration()["LEDGER_URL"], os.environ["LEDGER_URL"])

    def test_remote_plaintext_http_fails_even_with_both_opt_ins(self):
        for name, value in (("FACTORING_URL", "http://factoring.invalid/api/v1/factoring"),
                            ("LEDGER_URL", "http://ledger.invalid"), ("TRANSACTION_URL", "http://transaction.invalid")):
            with self.subTest(name=name), patch.dict(os.environ, {**CONFIG, name: value, "FACTORING_ALLOW_REMOTE_SANDBOX": "1"}, clear=True):
                with patch.object(e2e.OPENER, "open") as network:
                    with self.assertRaisesRegex(ValueError, "must use HTTPS"):
                        e2e.main()
                    network.assert_not_called()

    def test_verify_only_plaintext_remote_fails_before_network(self):
        env = {**CONFIG, "FACTORING_URL": "http://factoring.invalid/api/v1/factoring", "FACTORING_VERIFY_ONLY": "1"}
        with patch.dict(os.environ, env, clear=True), patch.object(e2e.OPENER, "open") as network:
            with self.assertRaisesRegex(ValueError, "must use HTTPS"):
                e2e.call("GET", "/receivables/fixture", token="local.maker.token")
            with self.assertRaisesRegex(ValueError, "must use HTTPS"):
                e2e.remote_get("http://ledger.invalid", "/api/v1/info")
            network.assert_not_called()

    def test_https_remote_read_allowed_without_write_opt_in(self):
        e2e.validate_url("FACTORING_URL", "https://factoring.invalid/api/v1/factoring", "/api/v1/factoring")
        e2e.validate_url("provider URL", "http://[::1]:18101", "")

    def test_named_host_and_credentials_cannot_disguise_a_loopback_target(self):
        for value in ("http://localhost:18101", "http://127.0.0.1@ledger.invalid", "http://ledger.invalid@127.0.0.1", "http://127.0.0.1/?forward=ledger.invalid"):
            with self.subTest(url=value), patch.dict(os.environ, {**CONFIG, "LEDGER_URL": value}, clear=True):
                with self.assertRaises(ValueError):
                    e2e.write_configuration()

    def test_verify_only_rejects_direct_post_even_with_write_opt_in(self):
        with patch.dict(os.environ, {**CONFIG, "FACTORING_VERIFY_ONLY": "1"}, clear=True):
            with patch.object(e2e.OPENER, "open") as network:
                with self.assertRaisesRegex(ValueError, "FACTORING_ALLOW_WRITES"):
                    e2e.call("POST", "/facilities")
                network.assert_not_called()

    def test_preflight_wrong_service_name_aborts_before_writes(self):
        with patch.dict(os.environ, CONFIG, clear=True), patch.object(e2e, "expect") as factoring:
            with patch.object(e2e, "remote_get", return_value={"service": "openbank-ledger-service", "status": "UP"}):
                with self.assertRaisesRegex(AssertionError, "Unexpected factoring service"):
                    e2e.main()
            factoring.assert_not_called()

    def test_redirect_handler_does_not_create_new_request(self):
        self.assertIsNone(e2e.NoRedirect().redirect_request(None, None, 307, "redirect", {}, "https://remote.invalid"))

    def test_requires_both_accounting_services_before_first_request(self):
        for missing in ("LEDGER_URL", "TRANSACTION_URL"):
            with self.subTest(missing=missing), patch.dict(os.environ, CONFIG, clear=True):
                del os.environ[missing]
                with patch.object(e2e, "expect") as factoring, patch.object(e2e, "remote_get") as remote:
                    with self.assertRaisesRegex(ValueError, missing):
                        e2e.main()
                    factoring.assert_not_called()
                    remote.assert_not_called()

    def test_unreachable_provider_aborts_before_first_factoring_request(self):
        with patch.dict(os.environ, CONFIG, clear=True), patch.object(e2e, "expect") as factoring:
            with patch.object(e2e, "remote_get", side_effect=OSError("unreachable")):
                with self.assertRaises(OSError):
                    e2e.main()
            factoring.assert_not_called()

    def test_all_three_postings_and_projections_are_read(self):
        self.assertEqual(self.verify().call_count, 9)

    def test_duplicate_journal_rejected(self):
        journal, transaction = self.postings[0]
        duplicate = {**journal, "id": str(uuid.uuid4())}
        self.journals[transaction["id"]].append(duplicate)
        with self.assertRaisesRegex(AssertionError, "exactly one journal"):
            self.verify()

    def test_duplicate_projection_reference_rejected(self):
        _, transaction = self.postings[1]
        self.search_results[transaction["referenceNumber"]].append({**transaction, "id": str(uuid.uuid4())})
        with self.assertRaisesRegex(AssertionError, "projection reference is not unique"):
            self.verify()

    def test_wrong_customer_pocket_rejected(self):
        journal, _ = self.postings[0]
        journal["lines"][1]["subAccountId"] = str(uuid.UUID(int=999))
        with self.assertRaisesRegex(AssertionError, "journal lines differ"):
            self.verify()

    def test_wrong_projection_amount_rejected(self):
        _, transaction = self.postings[0]
        transaction["amount"] = "79999.00"
        with self.assertRaises(AssertionError):
            self.verify()

    def test_wrong_reserve_identity_rejected(self):
        self.release["recordOnly"] = self.funding["fundingRecordOnlyId"]
        with self.assertRaisesRegex(AssertionError, "reserve_release projection must retain"):
            self.verify()

    def test_missing_reserve_journal_rejected(self):
        _, transaction = self.postings[2]
        self.journals[transaction["id"]] = []
        with self.assertRaisesRegex(AssertionError, "reserve_release expected exactly one journal"):
            self.verify()

    def test_verify_only_is_neither_a_full_pass_nor_a_write(self):
        evidence = {"receivableId": RECEIVABLE, "receiptId": "receipt", "fundingJournalId": "journal",
                    "fundingRecordOnlyId": "record", "status": "PASS", "mode": "synthetic-e2e"}
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory) / "state.json"
            state.write_text(json.dumps(evidence))
            answer = [{"status": "SETTLED", "fundedAmount": "80000.00", "collectedAmount": "100000.00",
                       "fundingJournalId": "journal", "fundingRecordOnlyId": "record"}, {"unallocated": "20000.00"}]
            output = io.StringIO()
            with patch.dict(os.environ, {"FACTORING_VERIFY_ONLY": "1"}, clear=True), patch.object(e2e, "STATE", state):
                with patch.object(e2e, "expect", side_effect=answer) as factoring, patch.object(e2e, "remote_get") as remote:
                    with contextlib.redirect_stdout(output):
                        e2e.main()
                    self.assertEqual([call.args[0] for call in factoring.call_args_list], ["GET", "GET"])
                    remote.assert_not_called()
            result = json.loads(output.getvalue())
            self.assertEqual(result["status"], "VERIFIED_EXISTING")
            self.assertEqual(result["mode"], "verify-existing")
            self.assertEqual(result["coverage"], "factoring-read-only")


if __name__ == "__main__":
    unittest.main()
