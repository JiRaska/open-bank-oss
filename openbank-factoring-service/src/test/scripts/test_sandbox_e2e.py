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
        ("RECEIVABLE", "FEE_INCOME", "DEPOSIT_CONTROL", "SELLER_ACCOUNT", "DEBTOR_ACCOUNT", "RESERVE_PAYABLE"), 1)},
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
    receivable, fee, deposit, seller, debtor, payable = (CONFIG[f"OPENBANK_FACTORING_LEDGER_{name}"] for name in
                                               ("RECEIVABLE", "FEE_INCOME", "DEPOSIT_CONTROL", "SELLER_ACCOUNT", "DEBTOR_ACCOUNT", "RESERVE_PAYABLE"))
    funding = fixture("funding", RECEIVABLE, [(receivable, "DEBIT", "100000.00", None),
        (deposit, "CREDIT", "80000.00", seller), (fee, "CREDIT", "1000.00", None),
        (payable, "CREDIT", "19000.00", None)], "CREDIT", "80000.00", seller)
    collection = fixture("collection", ALLOCATION, [(deposit, "DEBIT", "100000.00", debtor),
        (receivable, "CREDIT", "100000.00", None)], "DEBIT", "100000.00", debtor)
    reserve = fixture("reserve_release", RECEIVABLE, [(payable, "DEBIT", "19000.00", None),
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

    def test_invalid_mode_is_rejected_before_authorizing_a_write(self):
        for mode in ("", "acounting", "false", "0 "):
            with self.subTest(mode=mode), patch.dict(os.environ, {"FACTORING_VERIFY_ONLY": mode}, clear=True):
                with patch.object(e2e, "require_distinct_staff") as staff, patch.object(e2e, "write_configuration") as writes:
                    with self.assertRaisesRegex(ValueError, "Invalid FACTORING_VERIFY_ONLY"):
                        e2e.main()
                    staff.assert_not_called()
                    writes.assert_not_called()

    def test_accepted_write_mode_checks_staff_then_accounting_before_any_product_call(self):
        for mode in ({}, {"FACTORING_VERIFY_ONLY": "0"}):
            with self.subTest(mode=mode), patch.dict(os.environ, mode, clear=True), contextlib.ExitStack() as stack:
                events = []
                staff = stack.enter_context(
                    patch.object(e2e, "require_distinct_staff", side_effect=lambda *args: events.append("staff"))
                )

                def configuration():
                    events.append("configuration")
                    return {}

                stack.enter_context(patch.object(e2e, "write_configuration", side_effect=configuration))
                preflight = stack.enter_context(
                    patch.object(e2e, "preflight_remote_accounting", side_effect=ValueError("not ready"))
                )
                remote = stack.enter_context(patch.object(e2e, "expect"))
                with self.assertRaisesRegex(ValueError, "not ready"):
                    e2e.main()
                staff.assert_called_once_with(e2e.MAKER, e2e.CHECKER)
                self.assertEqual(events, ["staff", "configuration"])
                preflight.assert_called_once_with({})
                remote.assert_not_called()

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

    def test_control_without_a_customer_fails_even_when_the_entry_balances(self):
        for index in (0, 2):
            with self.subTest(posting=index):
                journal = self.postings[index][0]
                line = next(row for row in journal["lines"] if row["glAccountId"] == CONFIG["OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE"])
                line["glAccountId"] = CONFIG["OPENBANK_FACTORING_LEDGER_DEPOSIT_CONTROL"]
                with self.assertRaisesRegex(AssertionError, "journal lines differ"):
                    self.verify()
                line["glAccountId"] = CONFIG["OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE"]

    def test_reserve_must_have_a_distinct_account_before_initial_command(self):
        env = {**CONFIG, "OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE": CONFIG["OPENBANK_FACTORING_LEDGER_DEPOSIT_CONTROL"]}
        with patch.dict(os.environ, env, clear=True), patch.object(e2e.OPENER, "open") as network:
            with self.assertRaisesRegex(ValueError, "GL accounts"):
                e2e.main()
            network.assert_not_called()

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

    def advance_case(self):
        journal, transaction = self.postings[0]
        state = {"receivableId": RECEIVABLE, "facilityId": str(uuid.UUID(int=17)), "sellerId": "fixture",
                 "invoiceNumber": "SYN-001", "currency": "CZK", "originalValue": "1000.00", "fundedAmount": "800.00",
                 "fee": "20.00", "reserveRelease": "180.00"}
        invoice = {**self.funding, "facilityId": state["facilityId"], "sellerId": "fixture", "invoiceNumber": "SYN-001",
                   "status": "FUNDED", "originalValue": "1000.00", "fundedAmount": "800.00", "creditedAmount": "0.00",
                   "collectedAmount": "0.00", "recourseAmount": "0.00", "outstandingValue": "1000.00"}
        events = [{"type": "RECEIVABLE_FUNDED", "aggregateId": RECEIVABLE,
                   "details": f"journal={journal['id']},recordOnly={transaction['id']}"}]
        for line, amount in zip(journal["lines"], ("1000.00", "800.00", "20.00", "180.00")):
            line["amount"] = line["baseAmount"] = amount
        transaction["amount"] = "800.00"
        return state, invoice, events

    def read_advance(self, state, invoice, events, after=None):
        output = io.StringIO()
        with patch.dict(os.environ, {**CONFIG, "FACTORING_VERIFY_ONLY": "funding"}, clear=True), \
                patch.object(e2e, "STATE") as report, \
                patch.object(e2e, "remote_get", side_effect=self.remote) as remote, \
                patch.object(e2e, "expect", side_effect=[invoice, events, after or invoice]) as bank, \
                contextlib.redirect_stdout(output):
            report.read_text.return_value = json.dumps(state)
            e2e.main()
            report.write_text.assert_not_called()
        self.assertEqual([call.args[0] for call in bank.call_args_list], ["GET", "GET", "GET"])
        self.assertEqual(remote.call_count, 3)
        return json.loads(output.getvalue())

    def test_holdback_on_control_cannot_prove_the_advance(self):
        state, invoice, events = self.advance_case()
        charge = self.postings[0][0]["lines"][-1]
        charge["glAccountId"] = CONFIG["OPENBANK_FACTORING_LEDGER_DEPOSIT_CONTROL"]
        with self.assertRaisesRegex(AssertionError, "funding journal lines differ"):
            self.read_advance(state, invoice, events)

    def test_approved_read_requires_a_separate_reserve_liability(self):
        for other in ("RECEIVABLE", "DEPOSIT_CONTROL", "FEE_INCOME"):
            with self.subTest(other=other):
                config = {**CONFIG, "OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE": CONFIG["OPENBANK_FACTORING_LEDGER_" + other]}
                with patch.dict(os.environ, config, clear=True), patch.object(e2e.OPENER, "open") as network:
                    with self.assertRaisesRegex(ValueError, "GL accounts"):
                        e2e.read_configuration()
                    network.assert_not_called()

    def test_synthetic_customer_advance_reconciles_before_collection(self):
        proof = self.read_advance(*self.advance_case())
        self.assertEqual(proof["coverage"], "funding-three-service-api-read-only")
        self.assertIn("customer-signature", proof["unverified"])
        self.assertNotIn(self.funding["fundingJournalId"], json.dumps(proof))

    def test_fee_free_advance_does_not_require_a_zero_journal_line(self):
        state, invoice, events = self.advance_case()
        state.update(fee="0.00", reserveRelease="200.00")
        lines = self.postings[0][0]["lines"]
        del lines[2]
        lines[-1]["amount"] = lines[-1]["baseAmount"] = "200.00"
        self.assertEqual(self.read_advance(state, invoice, events)["mode"], "verify-funding")

    def test_advance_must_match_reviewed_invoice_terms_and_customer(self):
        for key, changed in (("facilityId", str(uuid.UUID(int=51))), ("sellerId", "other"),
                             ("invoiceNumber", "other"), ("currency", "EUR"), ("fundedAmount", "799.99"),
                             ("originalValue", "1000.01"), ("fee", "21.00"), ("reserveRelease", "200.00")):
            with self.subTest(field=key):
                state, invoice, events = self.advance_case()
                state[key] = changed
                with self.assertRaises(AssertionError):
                    self.read_advance(state, invoice, events)

    def test_advance_checks_the_approved_split_even_when_it_balances(self):
        state, invoice, events = self.advance_case()
        state.update(fee="19.00", reserveRelease="181.00")
        with self.assertRaisesRegex(AssertionError, "funding journal lines differ"):
            self.read_advance(state, invoice, events)

    def test_advance_rejects_pending_duplicate_or_changed_funding(self):
        state, invoice, events = self.advance_case()
        pending = {**invoice, "status": "FUNDING_PENDING"}
        for case in ((pending, events, None), (invoice, events * 2, None),
                     (invoice, [], None), (invoice, events, pending)):
            with self.subTest(status=case[0]["status"], count=len(case[1])), self.assertRaises(AssertionError):
                self.read_advance(state, *case)

    def settlement(self):
        receipt_id = str(uuid.UUID(int=42))
        state = {"run": "123456789a", "receivableId": RECEIVABLE, "receiptId": receipt_id, "allocationId": ALLOCATION}
        invoice = {**self.funding, "status": "SETTLED", "invoiceNumber": "SBX-123456789a", "originalValue": "100000.00",
                   "outstandingValue": "0.00", "fundedAmount": "80000.00", "collectedAmount": "100000.00"}
        receipt = {"id": receipt_id, "externalId": "SBX-PAY-123456789a", "amount": "120000.00",
                   "allocatedAmount": "100000.00", "unallocated": "20000.00"}
        events = [{"type": kind, "aggregateId": RECEIVABLE} for kind in (
            "RECEIVABLE_SUBMITTED", "RECEIVABLE_VERIFY", "RECEIVABLE_APPROVE", "FUNDING_REQUESTED",
            "RECEIVABLE_FUNDED", "COLLECTION_REQUESTED", "CASH_ALLOCATED", "RESERVE_RELEASE_REQUESTED",
            "RESERVE_RELEASED")]
        events[5]["details"] = f"receipt={receipt_id},amount=100000.00 CZK"
        for index, kind, (journal, transaction) in zip((4, 6, 8), ("funding", "collection", "reserve"), self.postings):
            state[kind + "JournalId"] = journal["id"]
            state[kind + "RecordOnlyId"] = transaction["id"]
            events[index]["details"] = f"journal={journal['id']},recordOnly={transaction['id']}"
        return state, invoice, receipt, events

    def reconcile(self, state, invoice, receipt, events):
        env = {**CONFIG, "FACTORING_VERIFY_ONLY": "accounting"}
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            saved = Path(directory) / "settlement.json"
            original = json.dumps(state)
            saved.write_text(original)
            with patch.dict(os.environ, env, clear=True), patch.object(e2e, "STATE", saved), \
                    patch.object(e2e, "remote_get", side_effect=self.remote) as remote, \
                    patch.object(e2e, "expect", side_effect=[invoice, receipt, events]) as factoring, \
                    contextlib.redirect_stdout(output):
                e2e.main()
            self.assertEqual(original, saved.read_text())
        self.assertEqual([call.args[:2] for call in factoring.call_args_list], [
            ("GET", f"/receivables/{RECEIVABLE}"), ("GET", f"/receipts/{receipt['id']}"),
            ("GET", f"/receivables/{RECEIVABLE}/events")])
        self.assertEqual(remote.call_count, 9)
        return json.loads(output.getvalue())

    def test_reconcile_reads_three_services_without_replaying_commands(self):
        fixture = self.settlement()
        first = self.reconcile(*fixture)
        self.assertEqual(first["coverage"], "settlement-three-service-api-read-only")
        self.assertEqual(first["status"], "VERIFIED_EXISTING")
        self.assertEqual(first, self.reconcile(*fixture))

    def test_reconcile_rejects_unrelated_or_duplicate_evidence(self):
        for field in ("receipt", "invoice", "aggregate", "journal", "collection", "reserve", "extra", "allocation"):
            with self.subTest(field=field):
                state, invoice, receipt, events = self.settlement()
                wrong = str(uuid.UUID(int=999))
                if field == "receipt":
                    receipt["externalId"] = "other"
                elif field == "invoice":
                    invoice["invoiceNumber"] = "other"
                elif field == "aggregate":
                    events[4]["aggregateId"] = wrong
                elif field == "journal":
                    state["fundingJournalId"] = invoice["fundingJournalId"] = wrong
                elif field == "collection":
                    events[5]["details"] = f"receipt={wrong},amount=100000.00 CZK"
                elif field == "reserve":
                    events[-1]["details"] += ",journal=" + state["reserveJournalId"]
                elif field == "extra":
                    events.append(events[-1])
                else:
                    state["allocationId"] = wrong
                with self.assertRaises(AssertionError):
                    self.reconcile(state, invoice, receipt, events)

    def test_reconcile_rejects_missing_or_malformed_ids_before_network(self):
        for invalid in (None, "bad/path", str(uuid.UUID(int=0))):
            state, *fixture = self.settlement()
            if invalid is None:
                del state["allocationId"]
            else:
                state["receivableId"] = invalid
            with self.subTest(value=invalid), patch.object(e2e, "OPENER") as client:
                with self.assertRaises(ValueError):
                    self.reconcile(state, *fixture)
                client.open.assert_not_called()

    def test_reconcile_detects_a_missing_journal_after_settlement(self):
        self.journals[self.postings[1][1]["id"]] = []
        with self.assertRaisesRegex(AssertionError, "collection expected exactly one journal"):
            self.reconcile(*self.settlement())

    def test_read_only_and_invalid_modes_cannot_write_with_an_inherited_write_flag(self):
        for mode in ("accounting", "funding", "acounting", "true", ""):
            with self.subTest(mode=mode), patch.dict(os.environ, {**CONFIG, "FACTORING_VERIFY_ONLY": mode}, clear=True):
                with patch.object(e2e.OPENER, "open") as network:
                    with self.assertRaises(ValueError):
                        e2e.call("POST", "/receipts")
                    if mode not in ("accounting", "funding"):
                        with self.assertRaisesRegex(ValueError, "FACTORING_VERIFY_ONLY"):
                            e2e.main()
                    network.assert_not_called()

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
