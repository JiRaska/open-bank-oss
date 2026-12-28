#!/usr/bin/env python3
"""Synthetic factoring sandbox E2E; tokens and test-only account bindings come from the environment.

Set explicit FACTORING_URL, LEDGER_URL, TRANSACTION_URL, MACHINE_TOKEN, and the same OPENBANK_FACTORING_LEDGER_*
account IDs as the isolated factoring deployment. TRANSACTION_READ_TOKEN can override MAKER_TOKEN
for transaction reads and search. Before enabling FACTORING_ALLOW_WRITES=1, independently verify
that all three URLs belong to the same disposable synthetic environment, that its dependencies
and databases are isolated, and that every configured account is a dedicated test fixture. A
loopback address can forward to a live service. Non-loopback URLs additionally require
FACTORING_ALLOW_REMOTE_SANDBOX=1 for writes and HTTPS for all requests, including verify-only.
The preflight checks service identity and read access only.

The settlement scenario requires both accounting APIs and checks all three postings.
The ordinary transaction read API does not expose record-only producer or journal provenance. Those
columns and duplicates under unrelated identities still require isolated database reconciliation.
Credit notes, recourse and fault recovery are outside this settlement scenario.
"""
import concurrent.futures
import hashlib
import ipaddress
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import Counter
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path

MAKER = os.environ["MAKER_TOKEN"]
CHECKER = os.environ["CHECKER_TOKEN"]
RUN = uuid.uuid4().hex[:10]
STATE = Path(os.environ.get("FACTORING_STATE_FILE", ".factoring-sandbox-state.json"))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# A configured URL must be the actual request target, not a proxy or redirect destination.
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def factoring_base():
    return os.environ.get("FACTORING_URL", "http://127.0.0.1:18160/api/v1/factoring").rstrip("/")


def require_write_opt_in():
    if os.environ.get("FACTORING_VERIFY_ONLY") == "1" or os.environ.get("FACTORING_ALLOW_WRITES") != "1":
        raise ValueError("Set FACTORING_ALLOW_WRITES=1 only after independently verifying isolated synthetic fixtures")


def validate_url(name, url, expected_path, writing=False):
    target = urllib.parse.urlsplit(url)
    if (target.scheme not in {"http", "https"} or not target.hostname or target.username is not None
            or target.password is not None or target.query or target.fragment or target.path.rstrip("/") != expected_path):
        raise ValueError(f"Invalid base URL for {name}")
    try:
        loopback = ipaddress.ip_address(target.hostname).is_loopback
    except ValueError:
        loopback = False
    if not loopback and target.scheme != "https":
        raise ValueError(f"{name} must use HTTPS outside literal loopback")
    if writing and not loopback and os.environ.get("FACTORING_ALLOW_REMOTE_SANDBOX") != "1":
        raise ValueError(f"{name} must use a literal loopback address unless FACTORING_ALLOW_REMOTE_SANDBOX=1")


def call(method, path, token=None, body=None, key=None):
    method = method.upper()
    if method not in {"GET", "POST"}:
        raise ValueError("Only GET and POST are supported by this scenario")
    if method == "POST":
        write_configuration()
    validate_url("FACTORING_URL", factoring_base(), "/api/v1/factoring")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body or {}).encode() if method == "POST" else None
    request = urllib.request.Request(factoring_base() + path, method=method, headers=headers, data=data)
    try:
        with OPENER.open(request, timeout=20) as response:
            return response.status, json.load(response, parse_float=Decimal)
    except urllib.error.HTTPError as error:
        payload = error.read().decode()
        return error.code, json.loads(payload) if payload else {}


def expect(method, path, status, token=MAKER, body=None, key=None):
    actual, payload = call(method, path, token, body, key)
    assert actual == status, (method, path, actual, payload)
    return payload


def wait_for(path, predicate, description):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        payload = expect("GET", path, 200)
        if predicate(payload):
            return payload
        time.sleep(1)
    raise AssertionError(f"Timed out waiting for {description}: {payload}")


def remote_get(base, path, token_name="MACHINE_TOKEN"):
    validate_url("provider URL", base, "")
    headers = {"Authorization": f"Bearer {os.environ[token_name]}"} if token_name else {}
    request = urllib.request.Request(base.rstrip("/") + path, headers=headers)
    with OPENER.open(request, timeout=20) as response:
        assert response.status == 200
        return json.load(response, parse_float=Decimal)


def remote_configuration():
    names = ("LEDGER_URL", "TRANSACTION_URL", "MACHINE_TOKEN", "OPENBANK_FACTORING_LEDGER_RECEIVABLE",
             "OPENBANK_FACTORING_LEDGER_FEE_INCOME", "OPENBANK_FACTORING_LEDGER_DEPOSIT_CONTROL",
             "OPENBANK_FACTORING_LEDGER_SELLER_ACCOUNT", "OPENBANK_FACTORING_LEDGER_DEBTOR_ACCOUNT")
    missing = [name for name in names if not os.environ.get(name, "").strip()]
    if missing:
        raise ValueError(f"Settlement scenario requires: {', '.join(missing)}")
    config = {name: os.environ[name] for name in names}
    for name in names[3:]:
        value = uuid.UUID(config[name])
        if value.int == 0:
            raise ValueError(f"{name} must identify the synthetic fixture account")
        config[name] = str(value)
    if config["OPENBANK_FACTORING_LEDGER_SELLER_ACCOUNT"] == config["OPENBANK_FACTORING_LEDGER_DEBTOR_ACCOUNT"]:
        raise ValueError("The seller and debtor fixture accounts must differ")
    return config


def write_configuration():
    require_write_opt_in()
    if not os.environ.get("FACTORING_URL", "").strip():
        raise ValueError("FACTORING_URL must be explicit for a writing run")
    config = remote_configuration()
    validate_url("FACTORING_URL", factoring_base(), "/api/v1/factoring", writing=True)
    for name in ("LEDGER_URL", "TRANSACTION_URL"):
        validate_url(name, config[name], "", writing=True)
    return config


def transaction_id(kind, aggregate_id):
    # Match Java UUID.nameUUIDFromBytes on the durable factoring operation's key.
    return str(uuid.UUID(bytes=hashlib.md5(f"factoring:{kind}:{aggregate_id}".encode()).digest(), version=3))


def search_transaction(base, reference):
    query = urllib.parse.urlencode({"referenceNumber": reference, "limit": 2})
    token = "TRANSACTION_READ_TOKEN" if os.environ.get("TRANSACTION_READ_TOKEN") else "MAKER_TOKEN"
    result = remote_get(base, f"/api/v1/transactions/search?{query}", token)
    assert result["count"] == len(result["data"])
    return result["data"]


def preflight_remote_accounting(config):
    # These API reads identify the service and its read permissions; they cannot identify a common
    # environment, distinguish a tunnel from a local service, or attest to synthetic account ownership.
    for base, service in ((factoring_base().removesuffix("/api/v1/factoring"), "factoring"),
                          (config["LEDGER_URL"], "ledger"), (config["TRANSACTION_URL"], "transaction")):
        info = remote_get(base, "/api/v1/info", None)
        assert info["service"] == f"openbank-{service}-service" and info["status"] == "UP", f"Unexpected {service} service"
    unused = str(uuid.uuid4())
    assert remote_get(config["LEDGER_URL"], f"/api/v1/journals/transaction/{unused}") == []
    assert search_transaction(config["TRANSACTION_URL"], "REC" + unused.replace("-", "")[:16]) == []


def verify_posting(config, kind, aggregate_id, journal_id, record_id, lines, side, customer_amount, customer_account):
    expected_id = transaction_id(kind, aggregate_id)
    assert record_id == expected_id, f"{kind} projection must retain the operation identity"
    journals = remote_get(config["LEDGER_URL"], f"/api/v1/journals/transaction/{expected_id}")
    assert len(journals) == 1, f"{kind} expected exactly one journal, got {len(journals)}"
    journal = journals[0]
    assert journal["id"] == journal_id and journal["transactionId"] == expected_id
    assert journal["status"] == "POSTED" and journal["synthetic"] is True
    assert journal["origin"]["kind"] == "OTHER"
    assert journal["origin"]["submitter"] == "service-account-openbank-factoring"
    assert journal["entryDate"] == journal["valueDate"]
    actual_lines = []
    for line in journal["lines"]:
        amount = Decimal(line["amount"])
        assert amount > 0 and line["currencyCode"] == line["baseCurrencyCode"] == "CZK"
        assert Decimal(line["baseAmount"]) == amount
        actual_lines.append((line["glAccountId"], line["side"], amount, line.get("subAccountId")))
    assert Counter(actual_lines) == Counter(lines), f"{kind} journal lines differ"
    debits = sum(amount for _, direction, amount, _ in actual_lines if direction == "DEBIT")
    credits = sum(amount for _, direction, amount, _ in actual_lines if direction == "CREDIT")
    assert debits == credits
    reference = "REC" + expected_id.replace("-", "")[:16]
    token = "TRANSACTION_READ_TOKEN" if os.environ.get("TRANSACTION_READ_TOKEN") else "MAKER_TOKEN"
    transaction = remote_get(config["TRANSACTION_URL"], f"/api/v1/transactions/{expected_id}", token)
    assert transaction["id"] == expected_id and transaction["referenceNumber"] == reference
    assert transaction["status"] == "COMPLETED" and transaction["type"] == side
    assert Decimal(transaction["amount"]) == Decimal(customer_amount) and transaction["currencyCode"] == "CZK"
    assert transaction["bookingDate"] == journal["entryDate"] and transaction["valueDate"] == journal["valueDate"]
    assert transaction.get("sourceAccountId") == (customer_account if side == "DEBIT" else None)
    assert transaction.get("targetAccountId") == (customer_account if side == "CREDIT" else None)
    assert transaction["description"] == f"Factoring {kind.replace('_', ' ')} {aggregate_id}"
    matches = search_transaction(config["TRANSACTION_URL"], reference)
    assert len(matches) == 1 and matches[0]["id"] == expected_id, f"{kind} projection reference is not unique"


def verify_remote_accounting(config, funding, allocation, release):
    receivable_gl = config["OPENBANK_FACTORING_LEDGER_RECEIVABLE"]
    fee_gl = config["OPENBANK_FACTORING_LEDGER_FEE_INCOME"]
    deposit_gl = config["OPENBANK_FACTORING_LEDGER_DEPOSIT_CONTROL"]
    seller = config["OPENBANK_FACTORING_LEDGER_SELLER_ACCOUNT"]
    debtor = config["OPENBANK_FACTORING_LEDGER_DEBTOR_ACCOUNT"]
    verify_posting(config, "funding", funding["id"], funding["fundingJournalId"], funding["fundingRecordOnlyId"], [
        (receivable_gl, "DEBIT", Decimal("100000"), None),
        (deposit_gl, "CREDIT", Decimal("80000"), seller),
        (fee_gl, "CREDIT", Decimal("1000"), None),
        (deposit_gl, "CREDIT", Decimal("19000"), None),
    ], "CREDIT", "80000", seller)
    assert allocation["amount"] == "100000.00"
    verify_posting(config, "collection", allocation["id"], allocation["journalId"], allocation["recordOnlyId"], [
        (deposit_gl, "DEBIT", Decimal("100000"), debtor),
        (receivable_gl, "CREDIT", Decimal("100000"), None),
    ], "DEBIT", "100000", debtor)
    verify_posting(config, "reserve_release", funding["id"], release["journal"], release["recordOnly"], [
        (deposit_gl, "DEBIT", Decimal("19000"), None),
        (deposit_gl, "CREDIT", Decimal("19000"), seller),
    ], "CREDIT", "19000", seller)


def concurrent_funding(receivable):
    def fund(suffix):
        status = call("POST", f"/receivables/{receivable}/funding", MAKER, key=f"{RUN}-fund-{suffix}")[0]
        return suffix, status
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(fund, ("a", "b")))
    assert sorted(status for _, status in results) == [200, 409], results
    winners = [suffix for suffix, status in results if status == 200]
    return f"{RUN}-fund-{winners[0]}"


def verify_existing():
    evidence = json.loads(STATE.read_text())
    receivable = expect("GET", f"/receivables/{evidence['receivableId']}", 200)
    receipt = expect("GET", f"/receipts/{evidence['receiptId']}", 200)
    assert receivable["status"] == "SETTLED" and receivable["fundedAmount"] == "80000.00"
    assert receivable["collectedAmount"] == "100000.00"
    assert receivable["fundingJournalId"] == evidence["fundingJournalId"]
    assert receivable["fundingRecordOnlyId"] == evidence["fundingRecordOnlyId"]
    assert receipt["unallocated"] == "20000.00"
    print(json.dumps({**evidence, "status": "VERIFIED_EXISTING", "mode": "verify-existing",
                      "coverage": "factoring-read-only"}))


def require_distinct_staff(maker, checker):
    if not maker or not checker or maker == checker:
        raise ValueError("Distinct maker and checker tokens are required")


def establish_limit(expect_response, maker, checker, run, ico):
    """Do not submit an invoice until another staff member has approved its exact limit."""
    require_distinct_staff(maker, checker)
    pending = expect_response("POST", "/debtor-limits", 202, token=maker,
                              body={"debtorIco": ico, "creditLimit": "150000.00"}, key=f"{run}-limit")
    if (pending["status"], pending["debtorIco"], pending["proposedLimit"], pending["canDecide"]) != (
            "PENDING", ico, "150000.00", False):
        raise AssertionError("Unexpected debtor limit proposal")
    review_id = str(uuid.UUID(pending["id"]))
    approved = expect_response("POST", f"/debtor-limit-reviews/{review_id}/decision", 200, token=checker,
                               body={"decision": "APPROVE", "reason": "Synthetic invoice exposure verified"},
                               key=f"{run}-limit-approve")
    if (approved["id"], approved["status"], approved["debtorIco"], approved["proposedLimit"]) != (
            review_id, "APPROVED", ico, "150000.00"):
        raise AssertionError("Expected approval of the submitted debtor limit")


def main():
    if not __debug__:
        raise RuntimeError("Run this evidence script with Python assertions enabled")
    assert all(MAKER.split(".")) and all(CHECKER.split(".")), "User tokens must be non-empty JWTs"
    if os.environ.get("FACTORING_VERIFY_ONLY") == "1":
        verify_existing()
        return
    require_distinct_staff(MAKER, CHECKER)
    config = write_configuration()
    preflight_remote_accounting(config)
    expect("GET", "/reports/aging", 401, token=None)
    if os.environ.get("DENY_MACHINE_TOKEN"):
        expect("POST", "/facilities", 403, token=os.environ["DENY_MACHINE_TOKEN"], body={}, key=f"{RUN}-machine-deny")
    facility = expect("POST", "/facilities", 200, body={
        "sellerId": f"sandbox-seller-{RUN}", "creditLimit": "200000", "advanceRate": "0.8", "feeRate": "0.01"
    }, key=f"{RUN}-facility")
    expect("POST", "/facilities", 409, body={
        "sellerId": f"other-{RUN}", "creditLimit": "1", "advanceRate": "0.8", "feeRate": "0.01"
    }, key=f"{RUN}-facility")
    ico = str(int(RUN[:8], 16) % 100000000).zfill(8)
    establish_limit(expect, MAKER, CHECKER, RUN, ico)
    invoice = expect("POST", "/receivables", 200, body={
        "facilityId": facility["id"], "debtorIco": ico, "invoiceNumber": f"SBX-{RUN}",
        "amount": "100000", "dueDate": str(date.today() + timedelta(days=30))
    }, key=f"{RUN}-invoice")
    expect("POST", f"/receivables/{invoice['id']}/verification", 200, key=f"{RUN}-verify")
    expect("POST", "/receivables", 409, body={
        "facilityId": facility["id"], "debtorIco": ico, "invoiceNumber": f"SBX-{RUN}",
        "amount": "100000", "dueDate": str(date.today() + timedelta(days=30))
    }, key=f"{RUN}-duplicate")
    expect("POST", f"/receivables/{invoice['id']}/approval", 403, key=f"{RUN}-same-role-deny")
    expect("POST", f"/receivables/{invoice['id']}/approval", 200, token=CHECKER, key=f"{RUN}-approve")
    winning_funding_key = concurrent_funding(invoice["id"])
    replay = expect("POST", f"/receivables/{invoice['id']}/funding", 200, key=winning_funding_key)
    assert replay["fundedAmount"] == "80000.00" and replay["status"] in ["FUNDING_PENDING", "FUNDED"]
    funded = wait_for(f"/receivables/{invoice['id']}", lambda item: item["status"] == "FUNDED", "funding accounting")
    assert funded["fundingJournalId"] and funded["fundingRecordOnlyId"]
    replay_after = expect("POST", f"/receivables/{invoice['id']}/funding", 200, key=winning_funding_key)
    assert replay_after["fundingJournalId"] == funded["fundingJournalId"]
    assert replay_after["fundingRecordOnlyId"] == funded["fundingRecordOnlyId"]
    receipt = expect("POST", "/receipts", 200, body={"externalId": f"SBX-PAY-{RUN}", "amount": "120000"}, key=f"{RUN}-receipt")
    allocation = expect("POST", f"/receipts/{receipt['id']}/allocations", 200, body={"receivableId": invoice["id"]}, key=f"{RUN}-allocate")
    settled = wait_for(f"/receivables/{invoice['id']}", lambda item: item["status"] == "SETTLED", "collection accounting")
    assert settled["collectedAmount"] == "100000.00"
    allocation_replay = expect("POST", f"/receipts/{receipt['id']}/allocations", 200, body={"receivableId": invoice["id"]}, key=f"{RUN}-allocate")
    assert allocation_replay["id"] == allocation["id"] and allocation_replay["journalId"]
    assert allocation_replay["recordOnlyId"] and allocation_replay["accountingStatus"] == "RECORDED"
    remaining = expect("GET", f"/receipts/{receipt['id']}", 200)
    assert remaining["unallocated"] == "20000.00" and remaining["allocatedAmount"] == "100000.00"
    events = wait_for(f"/receivables/{invoice['id']}/events",
                      lambda items: items[-1]["type"] == "RESERVE_RELEASED", "reserve release accounting")
    event_types = [event["type"] for event in events]
    assert event_types == [
        "RECEIVABLE_SUBMITTED", "RECEIVABLE_VERIFY", "RECEIVABLE_APPROVE", "FUNDING_REQUESTED", "RECEIVABLE_FUNDED", "COLLECTION_REQUESTED", "CASH_ALLOCATED",
        "RESERVE_RELEASE_REQUESTED", "RESERVE_RELEASED"
    ], event_types
    release = dict(item.split("=", 1) for item in events[-1]["details"].split(","))
    verify_remote_accounting(config, funded, allocation_replay, release)
    # Re-read after the final idempotent replay, including the reserve-release journal/projection.
    replay_after_settlement = expect("POST", f"/receivables/{invoice['id']}/funding", 200, key=winning_funding_key)
    assert replay_after_settlement["fundingJournalId"] == funded["fundingJournalId"]
    assert replay_after_settlement["fundingRecordOnlyId"] == funded["fundingRecordOnlyId"]
    assert replay_after_settlement["status"] == "SETTLED"
    assert replay_after_settlement["fundedAmount"] == "80000.00"
    assert replay_after_settlement["collectedAmount"] == "100000.00"
    allocation_again = expect("POST", f"/receipts/{receipt['id']}/allocations", 200,
                              body={"receivableId": invoice["id"]}, key=f"{RUN}-allocate")
    assert allocation_again == allocation_replay
    verify_remote_accounting(config, funded, allocation_again, release)
    assert expect("GET", f"/receipts/{receipt['id']}", 200) == remaining
    assert expect("GET", f"/receivables/{invoice['id']}/events", 200) == events
    ai = expect("POST", "/ai/intake-proposals", 200, body={"documentReference": f"synthetic:{RUN}"})
    assert "No LLM is configured" in ai["reason"]
    excessive = expect("POST", "/receivables", 200, body={
        "facilityId": facility["id"], "debtorIco": ico, "invoiceNumber": f"SBX-LIMIT-{RUN}",
        "amount": "200000", "dueDate": str(date.today() + timedelta(days=30))
    }, key=f"{RUN}-excessive")
    expect("POST", f"/receivables/{excessive['id']}/verification", 200, key=f"{RUN}-excessive-verify")
    expect("POST", f"/receivables/{excessive['id']}/approval", 200, token=CHECKER, key=f"{RUN}-excessive-approve")
    expect("POST", f"/receivables/{excessive['id']}/funding", 409, key=f"{RUN}-excessive-fund")
    rejected_id = transaction_id("funding", excessive["id"])
    assert remote_get(config["LEDGER_URL"], f"/api/v1/journals/transaction/{rejected_id}") == []
    assert search_transaction(config["TRANSACTION_URL"], "REC" + rejected_id.replace("-", "")[:16]) == []
    evidence = {"run": RUN, "receivableId": invoice["id"], "receiptId": receipt["id"],
                "fundingJournalId": funded["fundingJournalId"], "fundingRecordOnlyId": funded["fundingRecordOnlyId"],
                "collectionJournalId": allocation_replay["journalId"], "collectionRecordOnlyId": allocation_replay["recordOnlyId"],
                "reserveJournalId": release["journal"], "reserveRecordOnlyId": release["recordOnly"]}
    STATE.write_text(json.dumps(evidence))
    print(json.dumps({"status": "PASS", "mode": "synthetic-settlement",
                      "coverage": "settlement-three-service-api-canonical-identities",
                      "unverified": ["environment-isolation-and-fixture-ownership", "transaction-storage-provenance",
                                     "duplicates-under-unrelated-identities",
                                     "credit-note", "recourse", "fault-recovery"],
                      **evidence, "eventCount": len(events)}))


if __name__ == "__main__":
    main()
