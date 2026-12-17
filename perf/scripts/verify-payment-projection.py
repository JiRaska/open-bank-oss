#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Check stored Balance projection effects against the independently verified ledger pilot."""

from __future__ import annotations

import argparse
import importlib.util
import json
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

SPEC = importlib.util.spec_from_file_location(
    "payment_ledger_v2", Path(__file__).with_name("verify-payment-ledger-v2.py"),
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load v2 ledger verifier")
LEDGER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(LEDGER)
V1 = LEDGER.V1
EvidenceError = V1.EvidenceError
CONVERGENCE_SECONDS = 300  # ADR-0356 D3, after arrivals stop.


def _delta(value: Any, label: str) -> int:
    text = V1._string(value, label)
    sign, magnitude = (-1, text[1:]) if text.startswith("-") else (1, text)
    return sign * V1._minor_units(V1._amount(magnitude, label))


def _id_set(values: Any, label: str) -> set[str]:
    if not isinstance(values, list):
        raise EvidenceError(f"{label} must be a UUID list")
    result = {LEDGER._uuid(value, label) for value in values}
    if len(result) != len(values):
        raise EvidenceError(f"{label} contains duplicate IDs")
    return result


def _check_selectors(expected, transactions, ledger, balance) -> None:
    transaction_ids = {
        row[key].lower()
        for rows, key in (
            (transactions["claims"], "transaction_id"),
            (transactions["rows"], "id"),
            (expected["instructions"], "observed_transaction_id"),
        )
        for row in rows
        if key in row
    }
    journal_ids = {row["id"].lower() for row in ledger["journal_entries"]}
    journal_ids.update(row["journal_id"].lower() for row in ledger["ledger_idempotency"])
    if _id_set(balance["transaction_ids"], "balance.transaction_ids") != transaction_ids:
        raise EvidenceError("Balance transaction selector differs from the v2 causal union")
    if _id_set(balance["journal_ids"], "balance.journal_ids") != journal_ids:
        raise EvidenceError("Balance journal selector differs from the v2 causal union")


def _projection_errors(ledger, balance, deadline: datetime, captured: datetime) -> list[str]:
    headers = {row["id"].lower(): row for row in ledger["journal_entries"]}
    # The v2 oracle has proved that each journal has the two intended deposit-control
    # legs, with exact CZK base amounts. Match the sign used by JournalEntry.bookedDeltas.
    wanted = {
        (line["journal_id"].lower(), line["sub_account_id"].lower(), line["base_currency"]):
        (1 if line["side"] == "C" else -1) * V1._minor_units(V1._amount(line["base_amount"], "ledger base amount"))
        for line in ledger["journal_lines"]
    }
    seen: set[tuple[str, str, str]] = set()
    errors: list[str] = []
    for row in LEDGER._list(balance["events"], "projection events", ("journal_entry_id", "account_id", "currency")):
        V1._keys(row, {
            "journal_entry_id", "account_id", "currency", "delta", "transaction_id", "entry_date", "applied_at",
        }, "projection event")
        journal_id = LEDGER._uuid(row["journal_entry_id"], "projection journal")
        account_id = LEDGER._uuid(row["account_id"], "projection account")
        key = (journal_id, account_id, V1._string(row["currency"], "projection currency"))
        if key in seen:
            errors.append(f"duplicate projection event for {key}")
        seen.add(key)
        tx_id = LEDGER._uuid(row["transaction_id"], "projection transaction")
        actual = _delta(row["delta"], "projection delta")
        applied = V1._timestamp(row["applied_at"], "projection applied_at")
        if key not in wanted:
            errors.append(f"unexpected projection event for {key}")
            continue
        header = headers[journal_id]
        if tx_id != header["transaction_id"].lower() or row["entry_date"] != header["entry_date"]:
            errors.append(f"projection attribution differs from the ledger for {key}")
        if actual != wanted[key]:
            errors.append(f"projected signed amount differs from the ledger for {key}")
        if not V1._timestamp(header["created_at"], "journal created_at") <= applied <= min(deadline, captured):
            errors.append(f"projection application time is outside its journal-to-convergence window for {key}")
    errors.extend(f"missing projection event for {key}" for key in sorted(wanted.keys() - seen))
    return errors


def verify_documents(expected, transactions, ledger, balance, hashes, *, now=None) -> dict[str, Any]:
    now = now or datetime.now(timezone.utc)
    upstream = LEDGER.verify_documents(expected, transactions, ledger, hashes, now=now)
    result = {
        "schema_version": 1,
        "oracle": "internal-czk-transfer-projection-pilot",
        "qualification": "not-established-by-this-oracle",
        "attestation_boundary": "offline-artifact-integrity-only",
        "derived_from": hashes,
        "run_id": expected["run_id"],
        "ledger_status": upstream["status"],
        "ledger_ambient_census_status": upstream["ambient_census_status"],
        "unattributed_ledger_entry_count": upstream["counts"]["unattributed_window_entries"],
        "ledger_orphan_line_count": upstream["counts"]["whole_table_orphan_journal_lines"],
        "projection_status": "not-checked",
        "status": "fail",
    }
    if upstream["linked_run_status"] != "pass":
        result["failures"] = upstream["linked_failures"]
        return result

    LEDGER._snapshot(balance, "balance-service", expected["run_id"], {
        "schema_version", "source", "run_id", "profile_id", "profile_version", "captured_at",
        "transaction_ids", "journal_ids", "events",
    })
    captured = V1._timestamp(balance["captured_at"], "Balance capture")
    deadline = V1._timestamp(expected["ended_at"], "expected.ended_at") + timedelta(seconds=CONVERGENCE_SECONDS)
    captures = (captured, V1._timestamp(transactions["captured_at"], "transaction capture"),
                V1._timestamp(ledger["captured_at"], "ledger capture"))
    if not deadline <= captured <= now or (now - captured).total_seconds() > V1.MAX_SNAPSHOT_AGE_SECONDS:
        raise EvidenceError("Balance snapshot must be fresh and captured after the convergence deadline")
    if (max(captures) - min(captures)).total_seconds() > V1.MAX_SNAPSHOT_SKEW_SECONDS:
        raise EvidenceError("Balance, Ledger and Transaction capture skew exceeds the v2 limit")
    _check_selectors(expected, transactions, ledger, balance)
    failures = _projection_errors(ledger, balance, deadline, captured)
    result.update(
        projection_status="fail" if failures else "pass",
        status="fail" if failures else upstream["status"],
        failures=failures + upstream["ambient_census_issues"],
        journal_count=len(ledger["journal_entries"]),
        projection_event_count=len(balance["events"]),
        convergence_seconds=CONVERGENCE_SECONDS,
    )
    return result


def main() -> int:
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("expected", "transactions", "ledger", "balance"):
        cli.add_argument(f"--{name}", type=Path, required=True)
    args = vars(cli.parse_args())
    hashes: dict[str, str] = {}
    documents = {}
    try:
        for name, path in args.items():
            documents[name], hashes[name] = V1._load_json(path)
        result = verify_documents(**documents, hashes=hashes)
    except (EvidenceError, OSError, TypeError, KeyError) as error:
        result = {"status": "fail", "projection_status": "not-checked", "derived_from": hashes,
                  "qualification": "not-established-by-this-oracle", "failures": [str(error)]}
    sys.stdout.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
    return 0 if result["status"] == "pass" else 1


if __name__ == "__main__":
    raise SystemExit(main())
