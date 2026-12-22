# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Offline review report for #17825. Reads an operator capture and cannot apply it."""

import argparse
import hashlib
import json
import os
import re
import stat
from collections import Counter
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path
from uuid import UUID

MAX_INPUT_BYTES = 32 * 1024 * 1024
ORIGINS = {
    ("INTEREST_CAPITALIZATION", "service-account-openbank-interest"): (
        "interest",
        "CREDIT",
    ),
    ("BILLING_FEE", "service-account-openbank-billing"): ("billing", "DEBIT"),
}


class InvalidCapture(ValueError):
    """Malformed evidence. Messages describe the invariant without printing input."""


def require(condition, message):
    if not condition:
        raise InvalidCapture(message)


def unique_pairs(items):
    result = {}
    for key, value in items:
        require(key not in result, "duplicate evidence key")
        result[key] = value
    return result


def uuid(value):
    return str(UUID(value))


def day(value):
    result = date.fromisoformat(value)
    require(result.isoformat() == value, "noncanonical evidence date")
    return result


def money(value):
    require(
        type(value) is int or isinstance(value, Decimal), "amount must be a JSON number"
    )
    number = Decimal(value)
    require(
        number.is_finite() and abs(number) < Decimal("1e30"),
        "amount outside supported range",
    )
    require(
        number.as_tuple().exponent >= -18, "amount precision outside supported range"
    )
    return number


def pocket(row):
    currency = row["currency"]
    require(re.fullmatch(r"[A-Z]{3}", currency), "invalid pocket currency")
    return uuid(row["accountId"]), currency


def pages(pages_capture, field, limit_cap):
    """Read captured request offsets and require an exhausted page sequence."""
    require(isinstance(pages_capture, list) and pages_capture, "missing page evidence")
    expected = 0
    limit = pages_capture[0]["limit"]
    require(type(limit) is int and 1 <= limit <= limit_cap, "invalid page limit")
    records = []
    for index, page in enumerate(pages_capture):
        require(
            page["status"] == 200
            and page["offset"] == expected
            and page["limit"] == limit,
            "incomplete page sequence",
        )
        body = page["body"]
        rows = body[field]
        require(isinstance(rows, list) and len(rows) <= limit, "invalid page body")
        if field == "data":
            require(
                (body["offset"], body["limit"], body["count"])
                == (expected, limit, len(rows)),
                "transaction response page contradicts capture",
            )
        require(
            (len(rows) < limit) == (index == len(pages_capture) - 1),
            "page sequence does not prove exhaustion",
        )
        records.extend(rows)
        expected += limit
    if field == "data":
        require(len(records) < 20_000, "transaction search exceeds sweep bound")
    return records


def decimal_json(value):
    return format(value, "f")


def producer_description(
    receipt, producer, account, currency, amount, journal_id, transaction_id
):
    """Reconstruct only from the same producer fields used by its posting code."""
    if receipt["producer"] != producer:
        return None
    facts = receipt["facts"]
    uuid(facts["id"])
    if producer == "interest":
        start, end = day(facts["periodFrom"]), day(facts["periodTo"])
        require(
            start <= end and isinstance(facts["productId"], str) and facts["productId"],
            "invalid capitalization receipt",
        )
        key = f"interest-capitalization-{account}-{facts['productId']}-{end}"
        description = f"Interest capitalization {start} to {end}"
        receipt_journal, receipt_amount = facts["ledgerEntryId"], facts["netAmount"]
    else:
        if (
            facts["postingStatus"] != "POSTED"
            or facts["waived"] is not False
            or facts["reversalJournalId"] is not None
        ):
            return None
        key = facts["idempotencyKey"]
        require(
            isinstance(key, str)
            and key
            and isinstance(facts["feeName"], str)
            and facts["feeName"].strip(),
            "invalid fee receipt",
        )
        description = f"Fee charge: {facts['feeName']}"
        receipt_journal, receipt_amount = facts["journalId"], facts["chargedAmount"]
    require(
        re.fullmatch(r"[0-9a-f]{64}", receipt["sourceDigest"]),
        "invalid producer evidence digest",
    )
    computed = UUID(
        bytes=hashlib.md5(key.encode(), usedforsecurity=False).digest(), version=3
    )
    if (
        str(computed) != transaction_id
        or uuid(receipt_journal) != journal_id
        or uuid(facts["accountId"]) != account
        or facts["currency"] != currency
        or money(receipt_amount) != amount
    ):
        return None
    return description


def transaction_result(read, account, currency, transaction_id, delta):
    if read is None or read["status"] not in (200, 404):
        return "transaction_unverified"
    body = read["body"]
    if read["status"] == 404:
        return (
            None
            if body == {"error": f"Transaction not found: {transaction_id}"}
            else "transaction_unverified"
        )
    require(uuid(body["id"]) == transaction_id, "transaction lookup identity mismatch")
    debit = delta < 0
    owner = body["sourceAccountId" if debit else "targetAccountId"]
    if owner is not None and uuid(owner) == account and body["status"] == "COMPLETED":
        if body["currencyCode"] != currency:
            return "existing_other_currency_review"
        if money(body["amount"]) == delta.copy_abs():
            return "already_backed"
    return "existing_transaction_review"


def issued_periods(read, account):
    if read is None or read["status"] != 200:
        return None
    seen = set()
    periods = []
    require(isinstance(read["body"], list), "invalid retained statement list")
    for row in read["body"]:
        require(uuid(row["accountId"]) == account, "statement account mismatch")
        start, end = day(row["periodFrom"]), day(row["periodTo"])
        identity = row["pocketCurrency"], row["legalSequenceNumber"]
        require(
            type(identity[1]) is int
            and identity[1] > 0
            and identity not in seen
            and start <= end
            and row["status"] in {"CLOSED", "SUPERSEDED"},
            "invalid or duplicate retained statement",
        )
        seen.add(identity)
        periods.append((identity[0], start, end, row["status"]))
    return periods


def month_index(value):
    return value.year * 12 + value.month


def close_reachability(entry, currency, periods, accounting_day):
    """Classify a pocket month against the captured CloseCalendar cursor."""
    if periods is None:
        return "archive_unverified"
    matching = [
        (start, end, status) for code, start, end, status in periods if code == currency
    ]
    if any(start <= entry <= end for start, end, _ in matching):
        return "issued_period_review"
    month = month_index(entry)
    through = month_index(accounting_day) - 1
    if month > through:
        return "not_in_prior_months"
    closed = [month_index(end) for _, end, status in matching if status == "CLOSED"]
    if not closed:
        return (
            "next_calendar_batch"
            if month == through
            else "older_than_first_close_window_review"
        )
    cursor = max(closed)
    if month <= cursor:
        return "before_or_at_closed_cursor_review"
    if month > cursor + 12:
        return "after_next_calendar_batch"
    return "next_calendar_batch"


def classify(
    entry,
    transaction_id,
    journal_id,
    owner,
    currency,
    delta,
    transactions,
    journals,
    statements,
    receipts,
):
    tx_result = transaction_result(
        transactions.get(transaction_id), owner, currency, transaction_id, delta
    )
    if tx_result:
        return tx_result, None
    read = journals.get(journal_id)
    if read is None or read["status"] != 200:
        return "journal_unverified", None
    journal = read["body"]
    if (
        uuid(journal["id"]) != journal_id
        or uuid(journal["transactionId"]) != transaction_id
        or journal["status"] != "POSTED"
        or day(journal["entryDate"]) != entry
    ):
        return "journal_mismatch", None
    day(journal["valueDate"])
    side = "DEBIT" if delta < 0 else "CREDIT"
    lines = [line for line in journal["lines"] if line.get("subAccountId") is not None]
    # The supported interest/fee journals have one customer line. Refuse ambiguous shapes.
    if (
        len(lines) != 1
        or (
            uuid(lines[0]["subAccountId"]),
            lines[0]["currencyCode"],
            lines[0]["side"],
            money(lines[0]["amount"]),
        )
        != (owner, currency, side, delta.copy_abs())
        or delta == 0
    ):
        return "journal_mismatch", None
    periods = statements[owner]
    if periods is None:
        return "statement_history_unverified", None
    if any(
        code == currency and start <= entry <= end for code, start, end, _ in periods
    ):
        return "issued_statement_review", None
    origin = journal.get("origin")
    if origin is None:
        return "origin_missing_review", None
    if type(journal["synthetic"]) is not bool:
        return "journal_unverified", None
    if journal["synthetic"]:
        return "synthetic_posting_review", None
    authority = ORIGINS.get((origin["kind"], origin["submitter"]))
    if authority is None or authority[1] != side:
        return "unsupported_origin_review", None
    producer = authority[0]
    receipt = receipts.get(journal_id)
    if receipt is None:
        return "producer_evidence_unverified", None
    if (
        producer_description(
            receipt,
            producer,
            owner,
            currency,
            delta.copy_abs(),
            journal_id,
            transaction_id,
        )
        is None
    ):
        return "producer_evidence_review", None
    return "ready_for_owner_review", producer


def plan(capture, details=False):
    require(
        type(capture["formatVersion"]) is int and capture["formatVersion"] == 1,
        "unsupported capture version",
    )
    provenance = capture["provenance"]
    uuid(provenance["captureId"])
    require(
        re.fullmatch(r"[0-9a-f]{40}", provenance["sourceCommit"]),
        "invalid source commit",
    )
    require(
        re.fullmatch(r"[0-9a-f]{64}", provenance["readReceiptDigest"]),
        "invalid read receipt digest",
    )
    require(provenance["inventoryComplete"] is True, "incomplete account inventory")
    scope = capture["scope"]
    start, end, closed_before = (
        day(scope[field]) for field in ("from", "to", "accountingDay")
    )
    tx_to = day(scope["transactionsTo"])
    require(
        start <= end < closed_before and tx_to >= end + timedelta(days=3),
        "invalid historical capture window",
    )
    inventory = [pocket(row) for row in capture["inventory"]]
    pockets = unique_pairs((pocket(row), row) for row in capture["pockets"])
    require(
        inventory
        and len(set(inventory)) == len(inventory)
        and set(inventory) == set(pockets),
        "incomplete or duplicate pocket inventory",
    )

    tx_reads = unique_pairs(
        (uuid(row["transactionId"]), row) for row in capture["transactions"]
    )
    journals = unique_pairs(
        (uuid(row["journalId"]), row) for row in capture["journals"]
    )
    statement_reads = unique_pairs(
        (uuid(row["accountId"]), row) for row in capture["statements"]
    )
    archive = {
        account: issued_periods(statement_reads.get(account), account)
        for account, _ in pockets
    }
    receipts = unique_pairs(
        (uuid(row["journalId"]), row) for row in capture["producerReceipts"]
    )
    movements, finding_ids = [], Counter()
    completed_ids, mismatches = set(), []
    checked = 0
    for (account, currency), bundle in sorted(pockets.items()):
        require(
            day(bundle["completedFrom"]) == start - timedelta(days=3),
            "incorrect sweep transaction lookback",
        )
        require(day(bundle["completedTo"]) == tx_to, "incorrect sweep transaction end")
        seen_journals = set()
        backed, pocket_movements = {}, Counter()
        pocket_mismatches = []
        for row in pages(bundle["completedPages"], "data", 200):
            require(
                row["status"] == "COMPLETED"
                and start - timedelta(days=3) <= day(row["bookingDate"]) <= tx_to
                and account
                in (
                    uuid(row[key]) if row[key] is not None else None
                    for key in ("sourceAccountId", "targetAccountId")
                ),
                "transaction search row outside requested scope",
            )
            require("amount" in row, "completed transaction amount missing")
            amount = money(row["amount"])
            # The search response carries a magnitude; direction comes from source/target.
            require(amount >= 0, "completed transaction amount must not be negative")
            identity = uuid(row["id"])
            completed_ids.add(identity)
            if row["currencyCode"] == currency:
                require(
                    identity not in backed, "duplicate completed transaction in pocket"
                )
                source, target = (row["sourceAccountId"], row["targetAccountId"])
                debit = source is not None and uuid(source) == account
                credit = target is not None and uuid(target) == account
                backed[identity] = (
                    None
                    if debit == credit or not amount
                    else (amount.copy_negate() if debit else amount)
                )
        for row in pages(bundle["movementPages"], "movements", 1000):
            journal_id, transaction_id, entry = (
                uuid(row["journalEntryId"]),
                uuid(row["transactionId"]),
                day(row["entryDate"]),
            )
            require(
                journal_id not in seen_journals and start <= entry <= end,
                "duplicate or out-of-window movement",
            )
            seen_journals.add(journal_id)
            checked += 1
            delta = money(row["delta"])
            movement = (entry, journal_id, transaction_id, account, currency, delta)
            pocket_movements[transaction_id] += 1
            if transaction_id not in backed:
                movements.append(movement)
                finding_ids[transaction_id] += 1
            elif delta and backed[transaction_id] not in (None, delta):
                pocket_mismatches.append(movement)
        mismatches.extend(
            movement
            for movement in pocket_mismatches
            if pocket_movements[movement[2]] == 1
        )
    counts = Counter()
    detail = []
    reachability = {}
    review = set(mismatches)
    for movement in sorted(movements + mismatches):
        entry, journal_id, transaction_id, account, currency, delta = movement
        if movement in review:
            category, producer = "completed_movement_mismatch_review", None
        elif transaction_id in completed_ids:
            category, producer = "existing_transaction_review", None
        elif finding_ids[transaction_id] != 1:
            category, producer = "ambiguous_transaction_review", None
        else:
            category, producer = classify(
                entry,
                transaction_id,
                journal_id,
                account,
                currency,
                delta,
                tx_reads,
                journals,
                archive,
                receipts,
            )
        counts[category] += 1
        reach = None
        if movement not in review:
            pocket_month = account, currency, month_index(entry)
            reach = close_reachability(entry, currency, archive[account], closed_before)
            reachability.setdefault(pocket_month, set()).add(reach)
        if details:
            detail.append(
                {
                    "journalId": journal_id,
                    "accountId": account,
                    "currency": currency,
                    "entryDate": entry.isoformat(),
                    "signedDelta": decimal_json(delta),
                    "descriptionSource": producer,
                    "category": category,
                    "closeReachability": reach,
                }
            )
    coverage_complete = all(
        periods is not None for periods in archive.values()
    ) and not any(category.endswith("_unverified") for category in counts)
    if not coverage_complete and counts.get("ready_for_owner_review"):
        counts["coverage_incomplete_review"] = counts.pop("ready_for_owner_review")
        for row in detail:
            if row["category"] == "ready_for_owner_review":
                row["category"] = "coverage_incomplete_review"
    report = {
        "applyAuthorized": False,
        "coverageComplete": coverage_complete,
        "pocketsChecked": len(pockets),
        "movementsChecked": checked,
        "unbackedCandidates": len(movements),
        "counts": dict(sorted(counts.items())),
        "closeReachability": dict(
            sorted(
                Counter(
                    next(iter(results))
                    if len(results) == 1
                    else "mixed_retained_period_review"
                    for results in reachability.values()
                ).items()
            )
        ),
    }
    if details:
        report["rows"] = detail
    return report


def reject_constant(_value):
    raise InvalidCapture("non-finite JSON amount")


def read_capture(path):
    with os.fdopen(
        os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb"
    ) as source:
        info = os.fstat(source.fileno())
        require(
            stat.S_ISREG(info.st_mode)
            and info.st_uid == os.getuid()
            and stat.S_IMODE(info.st_mode) in {0o400, 0o600},
            "capture must be an owner-only regular file",
        )
        require(info.st_size <= MAX_INPUT_BYTES, "capture too large")
        data = source.read(MAX_INPUT_BYTES + 1)
        require(len(data) <= MAX_INPUT_BYTES, "capture too large")
    return json.loads(
        data,
        parse_float=Decimal,
        parse_constant=reject_constant,
        object_pairs_hook=unique_pairs,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument(
        "--private-details",
        action="store_true",
        help="include pocket and journal IDs on stdout",
    )
    args = parser.parse_args()
    try:
        report = plan(read_capture(args.capture), details=args.private_details)
    except InvalidCapture as error:
        parser.exit(2, f"capture rejected: {error}\n")
    except (
        OSError,
        ValueError,
        TypeError,
        KeyError,
        AttributeError,
        ArithmeticError,
        OverflowError,
    ):
        parser.exit(2, "capture rejected: unreadable or malformed evidence\n")
    print(json.dumps(report, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
