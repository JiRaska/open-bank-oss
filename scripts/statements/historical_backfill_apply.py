# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Owner-run idempotent apply for the #17825 historical record-only backfill.

Default mode is DRY-RUN: it prints the exact POST /api/v1/transactions/record-only
request body for every ready_for_owner_review finding (chronologically per
pocket, journal-derived booking/value dates alongside) and makes ZERO HTTP
calls. --apply executes those POSTs idempotently against the existing endpoint
(ADR-0392 reading (i)) under per-producer service-account tokens:

  201          recorded
  200          already recorded (replay of identical facts)
  409/422      TERMINAL: stop, report state, abort the remainder
  other 4xx    TERMINAL (auth/validation faults do not retry)
  5xx/network  bounded retry, then abort

Classification and coverage are REUSED from historical_backfill_plan.py — this
tool forks none of that logic. It re-enforces two write-side gates of its own
before any request exists: the completed-id veto (a COMPLETED transaction id
seen anywhere in the capture vetoes recording, even if a ready classification
were presented) and the coverage gate (--apply refuses an incomplete capture).
The tool never calls the ledger and never posts anything but the record-only
endpoint.

Token and target environment (values are never printed):
  OPENBANK_BACKFILL_TOKEN_INTEREST  interest service-account token
  OPENBANK_BACKFILL_TOKEN_BILLING   billing service-account token
  OPENBANK_BACKFILL_BASE_URL        transaction-service base URL (or --base-url)

Exit codes: 0 ok; 2 capture rejected; 3 apply refused (veto, coverage, missing
token or base URL); 4 terminal HTTP refusal aborted the remainder; 5 retries
exhausted on 5xx/network.
"""

import argparse
import http.client
import json
import os
import sys
import time
import urllib.error
import urllib.request
from decimal import Decimal
from pathlib import Path

_TOOL_DIR = Path(__file__).resolve().parent
if str(_TOOL_DIR) not in sys.path:
    sys.path.insert(0, str(_TOOL_DIR))

import historical_backfill_plan as review
from historical_backfill_plan import (
    ORIGINS,
    InvalidCapture,
    producer_description,
    read_capture,
)

RECORD_PATH = "/api/v1/transactions/record-only"
# The record-only type each producer's own outbox dispatcher sends for these
# postings (InterestRecordOnlyOutbox: INTEREST; BillingRecordOnlyOutbox: FEE —
# reversals never reach this tool: producer_description refuses reversed fees).
RECORD_TYPES = {"interest": "INTEREST", "billing": "FEE"}
TOKEN_ENV = {
    "interest": "OPENBANK_BACKFILL_TOKEN_INTEREST",
    "billing": "OPENBANK_BACKFILL_TOKEN_BILLING",
}
BASE_URL_ENV = "OPENBANK_BACKFILL_BASE_URL"
MAX_ATTEMPTS = 3
RETRY_DELAYS_SECONDS = (2, 4)
BODY_FIELDS = (
    "transactionId",
    "journalId",
    "accountId",
    "side",
    "amount",
    "currencyCode",
    "type",
    "description",
)


class ApplyRefused(RuntimeError):
    """The apply-side gates refuse to produce or send any request."""


def dumps(value):
    """JSON with exact Decimal numbers (stdlib json cannot carry them)."""
    if isinstance(value, Decimal):
        return review.decimal_json(value)
    if isinstance(value, dict):
        return (
            "{"
            + ", ".join(f"{json.dumps(key)}: {dumps(item)}" for key, item in value.items())
            + "}"
        )
    if isinstance(value, (list, tuple)):
        return "[" + ", ".join(dumps(item) for item in value) + "]"
    return json.dumps(value)


def completed_transaction_ids(capture):
    """Every COMPLETED transaction id seen ANYWHERE in the capture: the pocket
    sweeps and the direct transaction reads. Reuses the plan tool's validated
    page reader; a malformed direct read fails closed."""
    ids = set()
    for bundle in capture["pockets"]:
        for row in review.pages(bundle["completedPages"], "data", 200):
            review.require(row["status"] == "COMPLETED", "sweep row is not COMPLETED")
            ids.add(review.uuid(row["id"]))
    for read in capture["transactions"]:
        if read["status"] != 200 or not isinstance(read["body"], dict):
            continue
        if read["body"].get("status") == "COMPLETED":
            try:
                ids.add(review.uuid(read["body"]["id"]))
            except (ValueError, KeyError, TypeError, AttributeError):
                raise InvalidCapture("unreadable completed transaction evidence") from None
    return ids


def build_requests(capture, report):
    """The apply set: ready_for_owner_review rows, in the plan's chronological
    order, each turned into the exact record-only body. Every fact is taken
    from the capture's journal read and producer receipt for that finding; the
    completed-id veto is re-enforced here, independently of the classification.
    """
    rows = [
        row
        for row in report.get("rows", [])
        if row.get("category") == "ready_for_owner_review"
    ]
    completed = completed_transaction_ids(capture)
    journals = {review.uuid(read["journalId"]): read for read in capture["journals"]}
    receipts = {
        review.uuid(read["journalId"]): read for read in capture["producerReceipts"]
    }
    requests = []
    for row in rows:
        producer = row["descriptionSource"]
        review.require(producer in RECORD_TYPES, "ready finding without a known producer")
        read = journals.get(row["journalId"])
        review.require(
            read is not None and read["status"] == 200,
            "ready finding without a verified journal read",
        )
        journal = read["body"]
        transaction_id = review.uuid(journal["transactionId"])
        if transaction_id in completed:
            raise ApplyRefused(
                "completed-id veto: transaction "
                f"{transaction_id} is COMPLETED somewhere in the capture; recording nothing"
            )
        origin = journal.get("origin") or {}
        authority = ORIGINS.get((origin.get("kind"), origin.get("submitter")))
        review.require(
            authority is not None and authority[0] == producer,
            "ready finding whose journal origin does not name its producer",
        )
        side = authority[1]
        delta = Decimal(row["signedDelta"])
        review.require(
            delta != 0 and ("DEBIT" if delta < 0 else "CREDIT") == side,
            "ready finding whose signed delta contradicts its origin side",
        )
        amount = review.money(delta.copy_abs())
        receipt = receipts.get(row["journalId"])
        review.require(receipt is not None, "ready finding without a producer receipt")
        description = producer_description(
            receipt,
            producer,
            row["accountId"],
            row["currency"],
            amount,
            row["journalId"],
            transaction_id,
        )
        review.require(
            description is not None,
            "producer receipt no longer reconstructs the ready finding's description",
        )
        # ADR-0392 decision 4: the recorded row is dated BY THE JOURNAL (the
        # service derives booking/value dates from it; they are never taken
        # from the capture scope or the receipt, and never sent in the body).
        booking, value = review.day(journal["entryDate"]), review.day(journal["valueDate"])
        review.require(
            booking.isoformat() == row["entryDate"],
            "journal entry date contradicts the finding",
        )
        requests.append(
            {
                "producer": producer,
                "bookingDate": booking.isoformat(),
                "valueDate": value.isoformat(),
                "body": {
                    "transactionId": transaction_id,
                    "journalId": row["journalId"],
                    "accountId": row["accountId"],
                    "side": side,
                    "amount": amount,
                    "currencyCode": row["currency"],
                    "type": RECORD_TYPES[producer],
                    "description": description,
                },
                "finding": row,
            }
        )
    return requests


def http_transport(timeout=30.0):
    """The only transport this tool ever builds: POST to the record-only path.
    Network failures surface as OSError for the bounded-retry loop."""

    def post(url, headers, payload):
        request = urllib.request.Request(
            url, data=payload.encode("utf-8"), headers=headers, method="POST"
        )
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as error:
            return error.code, error.read().decode("utf-8", "replace")

    return post


def _attempt(url, headers, payload, transport, sleep):
    """One request under bounded retry. Returns (status, detail, attempts);
    status is None when the last attempt was a network failure."""
    status, detail = None, ""
    for attempt in range(1, MAX_ATTEMPTS + 1):
        try:
            status, detail = transport(url, headers, payload)
        except (OSError, http.client.HTTPException) as error:
            status, detail = None, type(error).__name__
        if status is not None and status < 500:
            return status, detail, attempt
        if attempt < MAX_ATTEMPTS:
            sleep(RETRY_DELAYS_SECONDS[attempt - 1])
    return status, detail, MAX_ATTEMPTS


def execute_requests(requests, base_url, transport, tokens, out, sleep):
    url = base_url.rstrip("/") + RECORD_PATH
    recorded = replayed = 0
    for index, item in enumerate(requests):
        headers = {
            "Authorization": f"Bearer {tokens[item['producer']]}",
            "Content-Type": "application/json",
        }
        status, detail, attempts = _attempt(
            url, headers, dumps(item["body"]), transport, sleep
        )
        identity = {
            "sequence": index + 1,
            "producer": item["producer"],
            "transactionId": item["body"]["transactionId"],
        }
        if status == 201:
            recorded += 1
            print(dumps({**identity, "result": "recorded"}), file=out)
        elif status == 200:
            replayed += 1
            print(dumps({**identity, "result": "already recorded (replay)"}), file=out)
        else:
            # Terminal: print the state and abort the remainder.
            print(
                dumps(
                    {
                        **identity,
                        "result": "aborted",
                        "httpStatus": status,
                        "attempts": attempts,
                        "detail": detail[:512],
                        "recorded": recorded,
                        "alreadyRecorded": replayed,
                        "remainingAborted": len(requests) - index - 1,
                    }
                ),
                file=out,
            )
            return 5 if status is None or status >= 500 else 4
    print(
        dumps(
            {
                "mode": "apply",
                "result": "completed",
                "requests": len(requests),
                "recorded": recorded,
                "alreadyRecorded": replayed,
            }
        ),
        file=out,
    )
    return 0


def run(
    capture,
    *,
    execute=False,
    private_details=False,
    base_url=None,
    transport=None,
    tokens=None,
    sleep=time.sleep,
    out=sys.stdout,
    report=None,
):
    """Dry-run (default) or apply a capture. `transport` and `report` are
    injectable for tests; the CLI never passes `report`."""
    if report is None:
        report = review.plan(capture, details=True)
    tokens = tokens or {}
    try:
        requests = build_requests(capture, report)
    except ApplyRefused as refusal:
        print(dumps({"mode": "apply" if execute else "dry-run", "refused": str(refusal)}), file=out)
        return 3
    coverage_complete = report.get("coverageComplete") is True
    if not execute:
        # Read-only by construction: nothing below can reach a transport.
        for index, item in enumerate(requests):
            record = {
                "sequence": index + 1,
                "producer": item["producer"],
                "bookingDate": item["bookingDate"],
                "valueDate": item["valueDate"],
                "endpoint": f"POST {RECORD_PATH}",
                "request": item["body"],
            }
            if private_details:
                record["finding"] = item["finding"]
            print(dumps(record), file=out)
        by_producer = {}
        for item in requests:
            by_producer[item["producer"]] = by_producer.get(item["producer"], 0) + 1
        summary = {
            "mode": "dry-run",
            "httpRequests": 0,
            "requests": len(requests),
            "byProducer": dict(sorted(by_producer.items())),
            "coverageComplete": coverage_complete,
        }
        if not coverage_complete:
            summary["applyRefused"] = (
                "capture coverage is incomplete; --apply would record nothing"
            )
        print(dumps(summary), file=out)
        return 0
    if not coverage_complete:
        print(
            dumps(
                {
                    "mode": "apply",
                    "refused": "capture coverage is incomplete "
                    "(coverage_incomplete_review or unverified reads); recording nothing",
                }
            ),
            file=out,
        )
        return 3
    if not requests:
        print(
            dumps(
                {
                    "mode": "apply",
                    "result": "completed",
                    "requests": 0,
                    "recorded": 0,
                    "alreadyRecorded": 0,
                }
            ),
            file=out,
        )
        return 0
    if not base_url or not base_url.startswith(("http://", "https://")):
        print(
            dumps(
                {
                    "mode": "apply",
                    "refused": f"--base-url or {BASE_URL_ENV} is required with --apply",
                }
            ),
            file=out,
        )
        return 3
    missing = sorted(
        TOKEN_ENV[producer]
        for producer in {item["producer"] for item in requests}
        if not tokens.get(producer)
    )
    if missing:
        print(
            dumps(
                {
                    "mode": "apply",
                    "refused": "missing producer token environment: " + ", ".join(missing),
                }
            ),
            file=out,
        )
        return 3
    if transport is None:
        transport = http_transport()
    return execute_requests(requests, base_url, transport, tokens, out, sleep)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument(
        "--apply",
        action="store_true",
        help="execute the record-only POSTs (default: dry-run with zero HTTP)",
    )
    parser.add_argument(
        "--private-details",
        action="store_true",
        help="include the plan finding row with each printed request",
    )
    parser.add_argument(
        "--base-url",
        default=None,
        help=f"transaction-service base URL (required with --apply; or {BASE_URL_ENV})",
    )
    parser.add_argument("--timeout-seconds", type=float, default=30.0)
    args = parser.parse_args(argv)
    try:
        capture = read_capture(args.capture)
        return run(
            capture,
            execute=args.apply,
            private_details=args.private_details,
            base_url=args.base_url,
            transport=http_transport(timeout=args.timeout_seconds),
            tokens={
                producer: value
                for producer, name in TOKEN_ENV.items()
                if (value := os.environ.get(name))
            },
        )
    except InvalidCapture as error:
        parser.exit(2, f"capture rejected: {error}\n")
    except (
        OSError,
        ValueError,
        TypeError,
        KeyError,
        AttributeError,
        ArithmeticError,
    ):
        parser.exit(2, "capture rejected: unreadable or malformed evidence\n")


if __name__ == "__main__":
    raise SystemExit(main())
