#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read-only preflight for synthetic CZK funding, before any correction (#20341)."""

import argparse
import os
import subprocess
import sys
from collections import Counter
from datetime import date, timedelta
from decimal import Decimal, InvalidOperation
from typing import NamedTuple


def with_population(population, evidence):
    """Keep missing evidence visible even when both snapshots exclude the same operation."""
    return f"""
WITH population AS ({population}), evidence AS ({evidence})
SELECT e.* FROM population p LEFT JOIN evidence e ON e.idempotency_key = p.idempotency_key
"""


# Only a known pre-funding state with no funding evidence can be outside the invoice population.
FUNDING = with_population("""
SELECT idempotency_key FROM factoring_accounting_operations WHERE kind = 'FUNDING'
UNION
SELECT 'factoring:funding:' || id FROM factoring_receivables
WHERE funded_amount > 0 OR funding_journal_id IS NOT NULL OR funding_record_only_id IS NOT NULL
   OR status IS NULL OR status NOT IN ('SUBMITTED', 'VERIFIED', 'APPROVED')
""", """
SELECT a.journal_id, a.transaction_id, a.entry_date, a.idempotency_key, a.amount,
       round(r.original_value * f.fee_rate, 2),
       r.original_value - a.amount - round(r.original_value * f.fee_rate, 2),
       r.original_value, r.status, c.journal_id, c.transaction_id, c.entry_date, c.idempotency_key AS collection_key
FROM factoring_accounting_operations a
JOIN factoring_receivables r ON r.id = a.receivable_id
JOIN factoring_facilities f ON f.id = r.facility_id
LEFT JOIN factoring_accounting_operations c ON c.receivable_id = r.id AND c.kind = 'COLLECTION'
WHERE a.kind = 'FUNDING' AND a.status = 'RECORDED'
  AND a.transaction_id = a.record_only_id AND a.transaction_id = r.funding_record_only_id
  AND a.journal_id = r.funding_journal_id AND a.idempotency_key = 'factoring:funding:' || r.id
  AND a.aggregate_id = r.id AND r.funded_amount = a.amount
  AND a.amount = round(r.original_value * f.advance_rate, 2)
  AND r.recourse_amount = 0 AND r.credited_amount = 0
  AND NOT EXISTS (SELECT 1 FROM factoring_accounting_operations x WHERE x.receivable_id = r.id
                  AND (x.kind NOT IN ('FUNDING','COLLECTION') OR x.status <> 'RECORDED'))
  AND ((r.status = 'FUNDED' AND r.outstanding_value = r.original_value AND r.collected_amount = 0
        AND c.id IS NULL)
    OR (r.status = 'SETTLED' AND r.outstanding_value = 0 AND r.collected_amount = r.original_value
        AND c.amount = r.original_value AND c.transaction_id = c.record_only_id
        AND c.idempotency_key = 'factoring:collection:' || c.aggregate_id
        AND EXISTS (SELECT 1 FROM factoring_allocations b
                    WHERE b.id = c.aggregate_id AND b.receivable_id = c.receivable_id
                      AND c.amount = b.amount AND c.journal_id = b.journal_id AND c.record_only_id = b.record_only_id)))
""")

# Only the original four-line shape qualifies. A reversal or a new leg needs separate review.
JOURNALS = with_population("""
SELECT idempotency_key FROM ledger_idempotency WHERE idempotency_key LIKE 'factoring:funding:%'
""", """
SELECT j.id, j.transaction_id, j.entry_date, i.idempotency_key,
       sum(l.base_amount) FILTER (WHERE g.code = '2100' AND l.sub_account_id IS NOT NULL AND l.side = 'C'),
       sum(l.base_amount) FILTER (WHERE g.code = '4003' AND l.sub_account_id IS NULL AND l.side = 'C'),
       sum(l.base_amount) FILTER (WHERE g.code = '2100' AND l.sub_account_id IS NULL AND l.side = 'C'),
       sum(l.base_amount) FILTER (WHERE g.code = '1200' AND l.sub_account_id IS NULL AND l.side = 'D')
FROM journal_entries j
JOIN ledger_idempotency i ON j.id = i.journal_id AND j.entry_date = i.journal_entry_date
JOIN journal_lines l ON j.id = l.journal_id
JOIN gl_accounts g ON g.id = l.gl_account_id
WHERE j.synthetic AND j.status = 'POSTED' AND i.idempotency_key LIKE 'factoring:funding:%'
  AND j.reversal_of IS NULL AND NOT EXISTS (SELECT 1 FROM journal_entries v WHERE v.reversal_of = j.id)
GROUP BY j.id, j.transaction_id, j.entry_date, i.idempotency_key
HAVING count(*) = 4 AND bool_and(l.amount = l.base_amount AND l.base_currency = 'CZK' AND l.currency_code = 'CZK')
""")

COLLECTIONS = with_population("""
SELECT idempotency_key FROM ledger_idempotency WHERE idempotency_key LIKE 'factoring:collection:%'
""", """
SELECT j.id, j.transaction_id, j.entry_date, i.idempotency_key,
       sum(l.base_amount) FILTER (WHERE g.code = '2100' AND l.sub_account_id IS NOT NULL AND l.side = 'D'),
       sum(l.base_amount) FILTER (WHERE g.code = '1200' AND l.sub_account_id IS NULL AND l.side = 'C')
FROM journal_entries j
JOIN ledger_idempotency i ON j.id = i.journal_id AND j.entry_date = i.journal_entry_date
JOIN journal_lines l ON j.id = l.journal_id
JOIN gl_accounts g ON g.id = l.gl_account_id
WHERE j.synthetic AND j.status = 'POSTED' AND i.idempotency_key LIKE 'factoring:collection:%'
  AND j.reversal_of IS NULL AND NOT EXISTS (SELECT 1 FROM journal_entries v WHERE v.reversal_of = j.id)
GROUP BY j.id, j.transaction_id, j.entry_date, i.idempotency_key
HAVING count(*) = 2 AND bool_and(l.amount = l.base_amount AND l.base_currency = 'CZK' AND l.currency_code = 'CZK')
""")

# Reproduce the actual cumulative control using ALL booked rows, even outside the synthetic cohort.
# Customer-dimensioned lines cancel in GL minus subledger. REVERSED originals still count.
DAYS = """
SELECT a.business_date, a.status, (
    SELECT coalesce(sum(CASE WHEN l.side = 'C' THEN l.base_amount ELSE -l.base_amount END), 0)
    FROM journal_entries j
    JOIN journal_lines l ON l.journal_id = j.id
    JOIN gl_accounts g ON g.id = l.gl_account_id
    WHERE j.status IN ('POSTED','REVERSED') AND j.entry_date <= a.business_date
      AND g.code = '2100' AND l.base_currency = 'CZK' AND l.sub_account_id IS NULL
) AS delta
FROM ledger_accounting_day a WHERE a.business_date BETWEEN :'start'::date AND :'end'::date
ORDER BY a.business_date
"""


class Exposure(NamedTuple):
    funding_date: date
    reserve: Decimal
    status: str


def match(funding, journals, collections):
    """Require one-to-one evidence even if the totals alone would agree."""
    expected = {}
    transactions = set()
    keys = set()
    settled = {}
    for source in funding:
        journal, transaction, day, key, advance, fee, retained, face, status, *receipt = source
        if status not in ("FUNDED", "SETTLED") or not all((journal, transaction, key)):
            raise ValueError("Incomplete funding evidence")
        if status == "SETTLED":
            if len(receipt) != 4 or not all(receipt) or receipt[0] in settled or receipt[2] < day:
                raise ValueError("Missing or duplicate collection evidence")
            settled[receipt[0]] = (*receipt[1:], Decimal(face), Decimal(face))
        elif receipt != [""] * 4:
            raise ValueError("Unexpected collection on an outstanding invoice")
        if journal in expected or transaction in transactions or key in keys:
            raise ValueError("Duplicate funding identity")
        transactions.add(transaction)
        keys.add(key)
        amounts = tuple(map(Decimal, (advance, fee, retained, face)))
        if any(not value.is_finite() or value <= 0 for value in amounts) or sum(amounts[:3]) != amounts[3]:
            raise ValueError("Invalid funding split")
        expected[journal] = (transaction, day, key, amounts, status)

    for journal, transaction, day, key, debit, credit in collections:
        if not debit or not credit or journal in expected or transaction in transactions:
            raise ValueError("Incomplete or reused collection identity")
        transactions.add(transaction)
        if settled.pop(journal, None) != (transaction, day, key, Decimal(debit), Decimal(credit)):
            raise ValueError("Collection does not match the recorded allocation")
    if settled:
        raise ValueError("Missing collection journal")

    result = []
    for journal, transaction, day, key, *lines in journals:
        if not all(lines) or journal not in expected:
            raise ValueError("Unmatched, duplicate or incomplete legacy journal")
        tx, booked, identity, amounts, status = expected.pop(journal)
        if (tx, booked, identity, amounts) != (transaction, day, key, tuple(map(Decimal, lines))):
            raise ValueError("Journal identity, date or amounts differ from Factoring")
        result.append(Exposure(date.fromisoformat(day), amounts[2], status))
    if expected or not result:
        raise ValueError("Partial or empty funding population")
    return result


def reconcile(items, days, through):
    """Check every date including days without new funding. Never infer a successful close."""
    movements = Counter()
    for item in items:
        movements[item.funding_date] += item.reserve
    current = min(movements)
    if max(movements) > through:
        raise ValueError("Requested range omits funding")
    total = Decimal(0)
    report = []
    for day, state, delta in days:
        if day != current.isoformat() or state != "CUTOFF":
            raise ValueError("Accounting dates must be contiguous and in CUTOFF")
        total += movements[current]
        if Decimal(delta) != total:
            raise ValueError(f"{day}: other control movement or a correction already exists")
        report.append((day, state, movements[current], total))
        current += timedelta(days=1)
    if current != through + timedelta(days=1):
        raise ValueError("Missing or unexpected accounting dates")
    return report


def read(service, query, *variables):
    # Use libpq service profiles. Never pass connection strings, credentials or customer data on argv.
    if not service.strip():
        raise ValueError("Missing connection profile")
    command = ["psql", "-X", "-qAt", "-w", "-v", "ON_ERROR_STOP=1", "-P", "pager=off"]
    for variable in variables:
        command.extend(["-v", variable])
    result = subprocess.run(
        command, env={**os.environ, "PGSERVICE": service}, capture_output=True, text=True, timeout=45, check=False,
        input="BEGIN READ ONLY; SET LOCAL statement_timeout = '15s'; SET LOCAL lock_timeout = '1s';\n"
              + query + ";\nROLLBACK;\n",
    )
    if result.returncode:
        raise ValueError("Snapshot read failed. Check read-only access and schema versions.")
    return [line.split("|") for line in result.stdout.splitlines()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--through", required=True, type=date.fromisoformat, help="Last CUTOFF business date")
    args = parser.parse_args()
    factoring = os.environ["FACTORING_PGSERVICE"]
    ledger = os.environ["LEDGER_PGSERVICE"]
    if factoring == ledger:
        raise ValueError("Expected distinct Factoring and Ledger snapshots")
    items = match(read(factoring, FUNDING), read(ledger, JOURNALS), read(ledger, COLLECTIONS))
    days = read(
        ledger, DAYS,
        "start=" + min(item.funding_date for item in items).isoformat(),
        "end=" + args.through.isoformat(),
    )
    report = reconcile(items, days, args.through)
    print("date status new_reserve_czk cumulative_break_czk")
    for day, state, change, total in report:
        print(day, state, f"{change:.2f}", f"{total:.2f}")
    for status in ("FUNDED", "SETTLED"):
        subset = [item for item in items if item.status == status]
        print(status, len(subset), f"{sum(item.reserve for item in subset):.2f}")
    print("Source evidence matched. Posting, release and day close require separate review.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, InvalidOperation, KeyError, OSError, subprocess.TimeoutExpired):
        sys.exit("STOP: missing or inconsistent evidence. Check both snapshots before proceeding.")
