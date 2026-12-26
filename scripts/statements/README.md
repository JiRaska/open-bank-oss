# Historical posting review for #17825

The report compares captured Balance movements with captured COMPLETED Transaction
search results over the same windows as the #17819 detector. It keeps entries
sourced from Transaction and makes no service calls or writes. The operator must
first arrange an authorized, complete historical capture in the owning environment.
The standard 35-day sweep and its WARN lines are insufficient for this historical
window. The report itself never authorizes or applies a backfill; the
[owner-run apply](#owner-run-apply-17825) below records to the existing endpoint
under separate owner authority.
The [partial owner-side extracts](owner-export/README.md) cover the Statement
registry snapshot, Billing assessed-fee receipt and Interest capitalization receipt.

Run with an owner-only regular JSON file. By default stdout contains aggregate
counts. `--private-details` includes the account and journal IDs, currency, signed
amount, entry date, outcome and producer description source for each finding.
Run it only where those values can be handled privately. Proposed descriptions are
checked using producer records and need not be printed.

```sh
python3 scripts/statements/historical_backfill_plan.py capture.json
python3 -m unittest discover -s .github/scripts/tests -p 'test_historical_backfill_plan.py' -v
```

## Capture contract

Use the [v1 JSON Schema](historical-backfill-capture.schema.json) and the two
complete synthetic captures in [the test fixture](../../.github/scripts/tests/test_historical_backfill_plan.py).
Capture headers and collection names are a local evidence envelope. They are
created by the authorized exporter and are separate from service response fields.
Keep the operator's read receipt and the source producer records separately in the
authorized environment and verify the referenced SHA-256 digests there. The offline
report validates the digest shape and cross-checks the presented evidence. A valid
digest string alone conveys no authority.

| Envelope field | Source and completeness |
| --- | --- |
| `provenance` | Owner-assigned capture UUID, exact source revision for the contracts (`sourceCommit`), SHA-256 of the separately retained read receipt, and `inventoryComplete: true` only after the owner has reconciled capture scope against the account registry and the pocket currencies returned by Account. The receipt binds the capture time, extraction scope, contract revisions and data used to produce this file. |
| `scope` | Inclusive posting window `from` and `to`, accounting day at capture, and `transactionsTo`. Pass the same transaction end as the historical sweep, at least three days after `to`. No open accounting day is accepted. |
| `inventory`, `pockets` | Same exact account UUID and currency pairs as the verified scope, each once. Every pocket includes complete pages of Balance `GET /api/v1/balances/{accountId}/{currency}/movements` and Transaction `GET /api/v1/transactions/search` for the same account, `status=COMPLETED`, `dateFrom=from-3 days`, `dateTo=transactionsTo`. Record capture request offset, limit, HTTP status and JSON body in each page. The final successful page must be short, including an empty page after an exact multiple. The search response's own offset, limit and count must agree. |
| `transactions` | For each detected finding, date-independent Transaction `GET /api/v1/transactions/{transactionId}`. Record the requested ID, status and response body. An absent transaction requires HTTP 404 with the exact service mapper body for the requested ID. A bare 404, non-200/404, missing row of capture evidence, or proxy failure leaves absence unknown. A present ID vetoes recording. Other-currency results require FX representation review. |
| `journals` | Ledger `GET /api/v1/journals/{journalId}`. Record the requested ID, status and `JournalEntryResponse` fields from the schema. Keep values as JSON numbers, the original entry and value dates, and the original `origin` if present. The tool requires a POSTED journal with matching IDs, entry date, and one unambiguous customer-pocket line. |
| `statements` | Statement `GET /api/v1/statements/{accountId}` retained period list. Export only the fields listed in the schema. A successfully read empty array is different from an unreadable or missing history. An overlapping CLOSED or SUPERSEDED period goes to separate restatement review. A rendered PDF or a summary replay is not archive evidence. |
| `producerReceipts` | An authorized local copy of the named producer's persisted capitalization or fee-assessment fields from the schema. Record a digest of the authoritative source record separately from the compact facts. Interest derives the transaction UUID and description from its capitalization identity and period. Billing derives them from the fee idempotency key and fee name and requires a posted, unwaived fee with no reversal. The tool matches the receipt's account, currency, exact amount and journal ID. |

The daily sweep's `unbackedCandidates` count measures missing same-currency
IDs. The separate `completed_movement_mismatch_review` category in `counts`
can include a present ID when a single observed movement for that pocket and
ID differs from the signed amount of its one-sided completed transaction.
A bounded window may show only one leg of a reversal or split posting, so
this is a manual review observation. Self-transfers and multiple observed
movements for that pocket and ID lack an unambiguous per-row comparison.
A completed ID seen anywhere in the capture vetoes a proposed backfill
even when the direct lookup returned a contradictory 404.

### Catch-up reachability

`closeReachability` counts distinct account, currency and entry-month combinations
among the missing-ID candidates. Private output includes the diagnostic per
movement. It models what the current close calendar selects as of the captured
accounting day. A pocket with no CLOSED statement is selected only for the
previous month. Otherwise selection begins in the month after its latest
CLOSED period and is limited to the oldest 12 due months per pass. Retained
SUPERSEDED periods still matter for issued-period review. They do not advance
the cursor. A later successful close can leave an older missing month behind
the cursor. Movement dates in one pocket month can straddle a retained period,
in which case the aggregate reports mixed retained-period review.

This diagnostic is independent of record eligibility. Calendar selection does
not predict closing success, authorize replay, or prove this archive is
current. Refresh retained statements before a real close. The explicit-month
`POST /api/v1/statements/{accountId}/close?from=...&to=...` is available only
through the authorized human operator flow and applies to all active pockets of
the account. It assigns legal sequences when it creates periods. Check the
sequence, archive, and effect on every pocket with the Statement owner before
using it on an older gap, in chronological order. Issued records stay in the
separate restatement decision.

The report deliberately leaves unknown, foreign, origin-less, mismatched and
ambiguous findings for review. ADR-0392 requires a separately authorized path for
historical journals without origin. The operator must not infer ownership from a
description or from the shape of an ID. If any required read is unverified, the
report withholds all `ready_for_owner_review` classifications. A ready classification
requires fresh authoritative rechecks and separate approval before an owner takes
action. It does not generate a write payload or restatement request; the apply tool
below builds those payloads from the same capture and classification.

## Owner-run apply (#17825)

`historical_backfill_apply.py` is the apply half. It reuses the report's
classification and coverage logic and forks none of it, then turns each
`ready_for_owner_review` finding into the exact
`POST /api/v1/transactions/record-only` body. Default mode is dry-run: it prints
every request body with the journal-derived booking and value dates and makes
zero HTTP calls. Run the dry-run first, privately. `--apply` executes those
POSTs idempotently against the existing record-only endpoint. It is owner-only:
the tokens are per-producer service-account credentials and the writes land on
a deployed transaction-service.

```sh
python3 scripts/statements/historical_backfill_apply.py capture.json
python3 scripts/statements/historical_backfill_apply.py capture.json --apply
python3 -m unittest discover -s .github/scripts/tests -p 'test_historical_backfill_apply.py' -v
```

Token and target environment (values are never printed):
`OPENBANK_BACKFILL_TOKEN_INTEREST` and `OPENBANK_BACKFILL_TOKEN_BILLING` hold
the interest and billing service-account tokens; `OPENBANK_BACKFILL_BASE_URL`
(or `--base-url`) names the transaction-service base URL. `--private-details`
adds the plan finding row to each printed request — run only where those values
can be handled privately. `--timeout-seconds` bounds each request.

The producer is the authenticated client id, never a body field. The recorded
type follows the producer (interest `INTEREST`, billing `FEE`), matching each
producer's own record-only outbox dispatcher. Descriptions are reconstructed
only from producer receipts by the merged plan tool's `producer_description`
convention — `Fee charge: {feeName}` for billing, `Interest capitalization
{start} to {end}` for interest. The owner sees the exact description in the
dry-run before any apply. Booking and value dates are derived by the service
from the journal, so a backfilled row lands in its own period; the tool never
calls the ledger and never posts anything but the record-only endpoint.

Idempotency and stop semantics:

| HTTP result | Behavior |
| --- | --- |
| 201 | Recorded |
| 200 | Already recorded (replay of identical facts) |
| 409 or 422 | Terminal: printed state, remainder aborted |
| other 4xx | Terminal: auth and validation faults do not retry |
| 5xx or network | Up to 3 attempts (2s, 4s backoff), then aborted |

A second `--apply` run records nothing: every already-recorded transaction
replays as 200. Exit codes: 0 completed; 2 capture rejected; 3 apply refused;
4 terminal HTTP refusal aborted the remainder; 5 retries exhausted.

Before any request is produced, the apply side re-enforces two gates of its
own, independently of the classification: a COMPLETED transaction id seen
anywhere in the capture vetoes recording in both modes (nothing is printed as
a request, the run refuses), and an incomplete-coverage capture refuses
`--apply` while the dry-run stays readable for inspection, carrying an
`applyRefused` note. FX legs are excluded — the
read-time representation fix #19052 covers historical rows, nothing is
recorded for them. `completed_movement_mismatch_review` findings are excluded
and stay manual review.

Precondition and hard timing coupling: the apply targets the existing endpoint
while `openbank.transaction.record-only.require-journal-origin=false`. Check
the value in gitops AND in the running pod's resolved config before applying.
The coupling is absolute: once the flag flips true, origin-less historical
journals are terminally refused with 422 `journal_not_owned` forever, so the
apply must precede the flip. The flip itself is separately gated (seven quiet
days of the `RecordOnlyJournalOriginMissing` alert, deployed ledger #17855,
producers sending origin) and is out of this tool's scope.

Producing the real capture (the owner-export SQL extracts plus service reads),
executing `--apply` and collecting the close-run evidence are owner-run
against the deployed environment. They are not part of this repository change
and CI never exercises them.
