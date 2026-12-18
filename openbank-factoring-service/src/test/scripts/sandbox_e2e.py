#!/usr/bin/env python3
"""Synthetic factoring sandbox E2E; tokens come from the caller's environment."""
import concurrent.futures
import json
import os
import urllib.error
import urllib.request
import uuid
import time
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path

BASE = os.environ.get("FACTORING_URL", "http://127.0.0.1:18160/api/v1/factoring").rstrip("/")
MAKER = os.environ["MAKER_TOKEN"]
CHECKER = os.environ["CHECKER_TOKEN"]
RUN = uuid.uuid4().hex[:10]
STATE = Path(os.environ.get("FACTORING_STATE_FILE", ".factoring-sandbox-state.json"))


def call(method, path, token=None, body=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body or {}).encode() if method == "POST" else None
    request = urllib.request.Request(BASE + path, method=method, headers=headers, data=data)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.status, json.load(response)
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
    request = urllib.request.Request(base.rstrip("/") + path, headers={
        "Authorization": f"Bearer {os.environ[token_name]}"
    })
    with urllib.request.urlopen(request, timeout=20) as response:
        assert response.status == 200
        return json.load(response)


def verify_remote_accounting(funding, allocation):
    ledger_base = os.environ.get("LEDGER_URL")
    transaction_base = os.environ.get("TRANSACTION_URL")
    if not ledger_base or not transaction_base:
        return
    for journal_id, amount, side in [
        (funding["fundingJournalId"], "80000.00", "CREDIT"),
        (allocation["journalId"], allocation["amount"], "DEBIT"),
    ]:
        journal = remote_get(ledger_base, f"/api/v1/journals/{journal_id}")
        assert journal["status"] == "POSTED" and journal["synthetic"] is True
        assert journal["origin"]["submitter"] == "service-account-openbank-factoring"
        debits = sum(Decimal(line["amount"]) for line in journal["lines"] if line["side"] == "DEBIT")
        credits = sum(Decimal(line["amount"]) for line in journal["lines"] if line["side"] == "CREDIT")
        assert debits == credits
        assert any(line["side"] == side and Decimal(line["amount"]) == Decimal(amount)
                   and line.get("subAccountId") for line in journal["lines"])
    for transaction_id, kind in [(funding["fundingRecordOnlyId"], "CREDIT"), (allocation["recordOnlyId"], "DEBIT")]:
        transaction = remote_get(transaction_base, f"/api/v1/transactions/{transaction_id}", "MAKER_TOKEN")
        assert transaction["status"] == "COMPLETED" and transaction["type"] == kind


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
    print(json.dumps({"status": "PASS", "mode": "verify-existing", **evidence}))


def main():
    assert all(MAKER.split(".")) and all(CHECKER.split(".")), "User tokens must be non-empty JWTs"
    if os.environ.get("FACTORING_VERIFY_ONLY") == "1":
        verify_existing()
        return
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
    expect("POST", "/debtor-limits", 200, body={"debtorIco": ico, "creditLimit": "150000"}, key=f"{RUN}-limit")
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
    receipt = expect("POST", "/receipts", 200, body={"externalId": f"SBX-PAY-{RUN}", "amount": "120000"}, key=f"{RUN}-receipt")
    allocation = expect("POST", f"/receipts/{receipt['id']}/allocations", 200, body={"receivableId": invoice["id"]}, key=f"{RUN}-allocate")
    settled = wait_for(f"/receivables/{invoice['id']}", lambda item: item["status"] == "SETTLED", "collection accounting")
    assert settled["collectedAmount"] == "100000.00"
    completed_allocation = expect("GET", f"/receipts/{receipt['id']}", 200)
    allocation_replay = expect("POST", f"/receipts/{receipt['id']}/allocations", 200, body={"receivableId": invoice["id"]}, key=f"{RUN}-allocate")
    assert allocation_replay["id"] == allocation["id"] and allocation_replay["journalId"]
    assert allocation_replay["recordOnlyId"] and allocation_replay["accountingStatus"] == "RECORDED"
    verify_remote_accounting(funded, allocation_replay)
    remaining = expect("GET", f"/receipts/{receipt['id']}", 200)
    assert remaining["unallocated"] == "20000.00"
    events = wait_for(f"/receivables/{invoice['id']}/events",
                      lambda items: items[-1]["type"] == "RESERVE_RELEASED", "reserve release accounting")
    event_types = [event["type"] for event in events]
    assert event_types == [
        "RECEIVABLE_SUBMITTED", "RECEIVABLE_VERIFY", "RECEIVABLE_APPROVE", "FUNDING_REQUESTED", "RECEIVABLE_FUNDED", "COLLECTION_REQUESTED", "CASH_ALLOCATED",
        "RESERVE_RELEASE_REQUESTED", "RESERVE_RELEASED"
    ], event_types
    ai = expect("POST", "/ai/intake-proposals", 200, body={"documentReference": f"synthetic:{RUN}"})
    assert "No LLM is configured" in ai["reason"]
    excessive = expect("POST", "/receivables", 200, body={
        "facilityId": facility["id"], "debtorIco": ico, "invoiceNumber": f"SBX-LIMIT-{RUN}",
        "amount": "200000", "dueDate": str(date.today() + timedelta(days=30))
    }, key=f"{RUN}-excessive")
    expect("POST", f"/receivables/{excessive['id']}/verification", 200, key=f"{RUN}-excessive-verify")
    expect("POST", f"/receivables/{excessive['id']}/approval", 200, token=CHECKER, key=f"{RUN}-excessive-approve")
    expect("POST", f"/receivables/{excessive['id']}/funding", 409, key=f"{RUN}-excessive-fund")
    evidence = {"run": RUN, "receivableId": invoice["id"], "receiptId": receipt["id"],
                "fundingJournalId": funded["fundingJournalId"], "fundingRecordOnlyId": funded["fundingRecordOnlyId"],
                "collectionJournalId": allocation_replay["journalId"], "collectionRecordOnlyId": allocation_replay["recordOnlyId"]}
    STATE.write_text(json.dumps(evidence))
    print(json.dumps({"status": "PASS", **evidence, "eventCount": len(events)}))


if __name__ == "__main__":
    main()
