<!-- SPDX-License-Identifier: Apache-2.0 -->
# Reconcile legacy synthetic factoring reserves before correction

Use this preflight for issue #20341 on the original synthetic CZK funding population.
An invoice can balance as a journal while an unassigned reserve increases deposit control
without a matching customer balance. A funding-only scan also cannot tell a collected
invoice from an outstanding one.

## Capture independent evidence

1. Use matched, quiescent read-only snapshots of Factoring and Ledger, before any corrective
   entry. The script starts independent read-only transactions. It cannot synchronise the two
   databases. Keep original identifiers and per-invoice approvals in the restricted case file.
2. Select two distinct read-only libpq service profiles via `FACTORING_PGSERVICE` and
   `LEDGER_PGSERVICE`. Use the last cut-off business date on the bank calendar. Run from
   the repository root with Python 3 and psql.

   ```bash
   python3 openbank-factoring-service/src/test/scripts/reconcile_legacy_reserve.py --through "$LAST_CUTOFF"
   ```

3. Use the complete legacy snapshots. The preflight starts from all funding operations and
   funded receivables in Factoring and all funding and collection keys in Ledger. A source
   excluded by the checks stops the run, even if the other database excludes it too.
   The invoice status alone requires evidence from funding onward, including settlement
   and recourse. Pending funding and pending recourse stop the run for separate review.
   Compare the counts with the independent case inventory and check exposure by state.
   Match every funding journal to its recorded operation by journal, transaction, posting
   date and idempotency key.
   The advance, fee and retained amount must add up to face value. The legacy four-line
   check requires all three amounts to be positive. A zero fee or zero retained amount
   needs a separate review, even when the remaining legs balance. A settled invoice needs
   its recorded allocation and both matching collection legs. A credit note, recourse,
   reversal, partial receipt, disputed amount or prior release needs a separate review.
   A nonzero exit means stop. A successful preflight explains a break. It grants no posting authority.
4. Compare the daily **cumulative** difference to the Ledger tie-out for each day, including
   days without new funding. Only the **movement** column is additive. Include unrelated
   postings when calculating the control. Stop on residual drift. Check the original customer
   projections, recipient ownership, subsequent payments and any existing corrective journals independently.

## Correct under accounting change control

- Hold affected operations during review. Require an approved reserve liability and independent
  money-path approvals. Verify the corrected writer and the ledger-side rejection before resuming.
- For each eligible source, prepare an individually linked, balanced correction through the
  supported journal process. The economic change is a debit to unassigned deposit control
  and a credit to the approved reserve liability for the retained amount only. The advance,
  fee, receivable, collection and customer balances must have zero net movement from that change.
  Reconcile each accepted journal before retrying. Do not replay funding or grant the seller a second advance.
- Keep a separate disposition for collected invoices. Before any release, prove the remaining
  contractual entitlement and rule out previous credits through all channels. A payable reclassification
  alone never authorises a seller credit.
- Follow [ADR-0207](../adr/0207-business-date-authority-and-the-accounting-day-state-machine.md)
  for dates. Preserve the original journal and its audit trail. Use only a permitted open day.
  A forward adjustment does **not** make an earlier as-of tie-out pass. Escalate each historical
  CUTOFF residual to the close owner for an approved resolution. Never force a day transition,
  change the alert or substitute a new successful verdict for missing evidence.
- Require fresh, independently verified tie-out evidence for each affected date, the expected
  liability balance, unchanged customer projections after reclassification, and no duplicate
  posting or outbox dispatch. Record the alert state separately after its lookback window.

Offline regression tests use generated amounts and require no database:

```bash
python3 -B -m unittest discover -s openbank-factoring-service/src/test/scripts -p 'test_reconcile_legacy_reserve.py'
```
