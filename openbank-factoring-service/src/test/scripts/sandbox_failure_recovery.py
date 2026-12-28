#!/usr/bin/env python3
"""Prove durable accounting recovery in the sandbox; always restores the live ledger policy."""
import json
import os
import subprocess
import time
from datetime import datetime, timezone
import urllib.error
import urllib.request
import uuid
from datetime import date, timedelta
from pathlib import Path

from sandbox_e2e import establish_limit, require_distinct_staff

BASE = os.environ.get("FACTORING_URL", "http://127.0.0.1:18160/api/v1/factoring").rstrip("/")
MAKER = os.environ["MAKER_TOKEN"]
CHECKER = os.environ["CHECKER_TOKEN"]
MACHINE = os.environ["MACHINE_TOKEN"]
CONTEXT = os.environ.get("KUBE_CONTEXT", "openbank-sandbox")
KUBECTL = ["kubectl", "--context", CONTEXT]
RUN = uuid.uuid4().hex[:10]
STATE = Path(os.environ.get("FACTORING_RECOVERY_STATE_FILE", ".factoring-recovery-state.json"))
FACTORING_GRANT = 'machine_named("service-account-openbank-factoring")\n\tinput.action in {"ledger.create", "ledger.read"}'
DENIED_GRANT = 'machine_named("service-account-openbank-factoring")\n\tinput.action in {"ledger.read"}'


def kube(*args, data=None):
    result = subprocess.run(KUBECTL + list(args), input=data, text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(f"kubectl {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout.strip()


def promote_ledger():
    result = subprocess.run(
        ["kubectl", "argo", "rollouts", "--context", CONTEXT, "promote", "ledger-service", "--full", "-n", "ledger"],
        text=True, capture_output=True,
    )
    if result.returncode:
        raise RuntimeError(f"ledger promotion failed: {result.stderr.strip()}")


def ledger_policy(replace):
    original = json.loads(kube("-n", "ledger", "get", "configmap", "ledger-opa-bundle", "-o", "json"))
    rego = original["data"]["ledger_rest_ext.rego"]
    assert rego.count(FACTORING_GRANT) == 1, "Unexpected live factoring ledger grant"
    changed = json.loads(json.dumps(original))
    changed["data"]["ledger_rest_ext.rego"] = rego.replace(FACTORING_GRANT, DENIED_GRANT if replace else FACTORING_GRANT)
    return original, changed


def apply_policy(document):
    desired = {
        "apiVersion": "v1", "kind": "ConfigMap",
        "metadata": {"name": "ledger-opa-bundle", "namespace": "ledger"},
        "data": document["data"],
    }
    kube("apply", "-f", "-", data=json.dumps(desired))
    annotation = datetime.now(timezone.utc).isoformat()
    patch = {"spec": {"template": {"metadata": {"annotations": {"openbank.tech/synthetic-recovery-test": annotation}}}}}
    kube("-n", "ledger", "patch", "rollout", "ledger-service", "--type=merge", "-p", json.dumps(patch))
    promote_ledger()
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        rollout = json.loads(kube("-n", "ledger", "get", "rollout", "ledger-service", "-o", "json"))
        status = rollout.get("status", {})
        if str(status.get("observedGeneration")) == str(rollout["metadata"]["generation"]) and status.get("phase") == "Healthy":
            return
        time.sleep(2)
    raise AssertionError(f"Ledger did not become Healthy after policy restart: {status}")


def call(method, path, token=MAKER, body=None, key=None, base=BASE):
    headers = {"Content-Type": "application/json", "Authorization": f"Bearer {token}"}
    if key:
        headers["Idempotency-Key"] = key
    request = urllib.request.Request(
        base + path,
        method=method,
        headers=headers,
        data=json.dumps(body or {}).encode() if method == "POST" else None,
    )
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


def operation(operation_id):
    query = (
        "SELECT json_build_object('id',id,'kind',kind,'receivableId',receivable_id,"
        "'transactionId',transaction_id,'idempotencyKey',idempotency_key,'status',status,"
        "'journalId',journal_id,'recordOnlyId',record_only_id,'entryDate',entry_date,'failure',failure) "
        f"FROM factoring_accounting_operations WHERE id='{operation_id}'"
    )
    return json.loads(kube(
        "-n", "factoring", "exec", "factoring-db-1", "--",
        "psql", "-U", "postgres", "-d", "openbank_factoring", "-qtA", "-c", query,
    ))


def read_recovered_journal(recorded):
    forward = subprocess.Popen(
        KUBECTL + ["-n", "ledger", "port-forward", "svc/ledger-service", "18101:8101"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    try:
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            try:
                status, journal = call(
                    "GET", f"/api/v1/journals/{recorded['journalId']}", MACHINE, base=os.environ["LEDGER_URL"],
                )
                assert status == 200 and journal["status"] == "POSTED"
                assert journal["transactionId"] == recorded["transactionId"]
                return
            except (OSError, urllib.error.URLError):
                time.sleep(1)
        raise AssertionError("Recovered ledger journal could not be read through a fresh tunnel")
    finally:
        forward.terminate()
        forward.wait(timeout=10)


def wait_operation(operation_id, status):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        current = operation(operation_id)
        if current["status"] == status:
            return current
        time.sleep(1)
    raise AssertionError(f"Timed out waiting for accounting {status}: {current}")


def main():
    if not __debug__:
        raise RuntimeError("Run this evidence script with Python assertions enabled")
    require_distinct_staff(MAKER, CHECKER)
    original, denied = ledger_policy(True)
    restored = False
    invoice = None
    try:
        apply_policy(denied)
        facility = expect("POST", "/facilities", 200, body={
            "sellerId": f"recovery-seller-{RUN}", "creditLimit": "200000", "advanceRate": "0.8", "feeRate": "0.01",
        }, key=f"{RUN}-facility")
        ico = str(int(RUN[:8], 16) % 100000000).zfill(8)
        establish_limit(expect, MAKER, CHECKER, RUN, ico)
        invoice = expect("POST", "/receivables", 200, body={
            "facilityId": facility["id"], "debtorIco": ico, "invoiceNumber": f"RECOVERY-{RUN}",
            "amount": "100000", "dueDate": str(date.today() + timedelta(days=30)),
        }, key=f"{RUN}-invoice")
        expect("POST", f"/receivables/{invoice['id']}/verification", 200, key=f"{RUN}-verify")
        expect("POST", f"/receivables/{invoice['id']}/approval", 200, token=CHECKER, key=f"{RUN}-approve")
        expect("POST", f"/receivables/{invoice['id']}/funding", 200, key=f"{RUN}-fund")
        failed = wait_operation(invoice["id"], "FAILED")
        time.sleep(5)
        assert operation(invoice["id"])["status"] == "FAILED", "A deterministic refusal must await explicit retry"
        expect("POST", f"/accounting-operations/{invoice['id']}/retry", 403, token=MACHINE, key=f"{RUN}-machine-retry")
    finally:
        apply_policy(original)
        restored = True

    assert restored and invoice
    before = failed
    retried = expect(
        "POST", f"/accounting-operations/{invoice['id']}/retry", 200, key=f"{RUN}-operator-retry",
    )
    assert retried["id"] == before["id"] and retried["status"] == "PENDING"
    recorded = wait_operation(invoice["id"], "RECORDED")
    for field in ["id", "transactionId", "idempotencyKey", "entryDate"]:
        assert recorded[field] == before[field], (field, before[field], recorded[field])
    assert recorded["journalId"] and recorded["recordOnlyId"] and recorded["failure"] is None
    replay = expect(
        "POST", f"/accounting-operations/{invoice['id']}/retry", 200, key=f"{RUN}-operator-retry",
    )
    assert replay["id"] == recorded["id"]
    expect("POST", f"/accounting-operations/{invoice['id']}/retry", 409, key=f"{RUN}-second-retry")
    receivable = expect("GET", f"/receivables/{invoice['id']}", 200)
    assert receivable["status"] == "FUNDED" and receivable["fundingJournalId"] == recorded["journalId"]
    read_recovered_journal(recorded)
    events = expect("GET", f"/receivables/{invoice['id']}/events", 200)
    retry_events = [event for event in events if event["type"] == "ACCOUNTING_RETRY_REQUESTED"]
    assert len(retry_events) == 1 and retry_events[0]["actor"] == receivable["verifiedBy"]
    evidence = {
        "status": "PASS", "run": RUN, "receivableId": invoice["id"], "operationId": recorded["id"],
        "transactionId": recorded["transactionId"], "idempotencyKey": recorded["idempotencyKey"],
        "journalId": recorded["journalId"], "recordOnlyId": recorded["recordOnlyId"],
        "failedStatus": failed["status"], "recoveredStatus": recorded["status"], "policyRestored": True,
    }
    STATE.write_text(json.dumps(evidence))
    print(json.dumps(evidence))


if __name__ == "__main__":
    main()
