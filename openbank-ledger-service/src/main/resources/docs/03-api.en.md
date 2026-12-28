# API

REST contract served at `/api/v1/journals` and `/api/v1/ledger/fx-revaluation`. The OpenAPI document is bundled at `src/main/resources/openapi.yaml` (`info.version: 1.1.0`) and exposed at `/q/openapi` (Swagger UI at `/q/swagger-ui` in dev).

> **Contract note:** the bundled `openapi.yaml` currently documents only the read endpoints (`GET /journals`, `GET /journals/{journalId}`, `GET /journals/sub-ledger-balances`, `GET /journals/transaction/{transactionId}`). The `GET /journals/trial-balance`, `POST /journals`, `POST /journals/{journalId}/reverse` and `POST /ledger/fx-revaluation` endpoints exist in `LedgerResource` / `FxRevaluationResource` but are **not yet reflected in the OpenAPI file** — closing that gap is a tracked follow-up (the resource classes are the source of truth below).

Regulatory period reads under `/api/v1/ledger/periods/MONTH/{date}` distinguish balances from flows. `frozen-closing-balance` and `closing-balance` provide cumulative stock for F01/COREP. `frozen-year-to-date-trial-balance` provides January-through-report-month F02 flow only after every monthly close is attested and reconciled to the same-year journal; it rejects dates before month end. `year-to-date-trial-balance` provides a mutable working preview through the exact date. These routes do not substitute for a monthly movement read or for each other's evidence level.

## Versioning (ADR-0048)

- URL prefix `/api/v1` — `v{major}` == `openbank.api.version` (`"1"`) == `openapi.yaml:info.version` major.
- The **release** version (`version.txt` = `1.2.0`) is an independent axis from the **API contract** version (`openapi.yaml:info.version` = `1.1.0`). Do not force them equal.
- `X-API-Version` / `X-Service-Version` response headers and `/api/v1/info` are served by `openbank-libs`.

## Authentication & authorization

Keycloak OIDC, RS256 bearer JWT. No endpoint is `@PermitAll` — the general ledger is the book of record (ADR-0018). Roles from `libs.security.Roles`:

| Operation | Required role(s) |
|---|---|
| All reads (list/get/trial-balance/sub-ledger/by-transaction) | `ROLE_API`, `ROLE_AUDITOR`, `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN` |
| `POST /journals` (post) | `ROLE_OPERATOR` |
| `POST /journals/{id}/reverse` | `ROLE_OPERATOR` |
| `POST /ledger/fx-revaluation` | `ROLE_OPERATOR` |

The role matrix is locked by `LedgerSecurityContractTest`.

## Endpoints

### `GET /api/v1/journals` — list journal entries (cursor-paginated)

Query params: `fromDate` (default `2020-01-01`), `toDate` (default today), `limit` (default 20), `cursor`.
Returns a `CursorPage<JournalEntryResponse>`: `{ data: [...], pagination: { nextCursor, hasMore } }`.
Journals are ordered by entry date, creation timestamp, and journal ID, all descending. Use the returned cursor with
the same date range. PostgreSQL limits each page before the service loads its journal lines.

### `GET /api/v1/journals/{journalId}` — get one entry

`404` (ApiError) if not found.

Since API 1.36.0 the body carries `origin {kind, submitter}` when the poster sent an origin (ADR-0392). `submitter` is the authenticated principal the ledger stamped at posting time, never a request value; the field is omitted (not `null`) when there is no origin, so older bodies are unchanged. transaction-service's record-only check reads it to confirm which producer posted a journal.

### `GET /api/v1/journals/transaction/{transactionId}` — entries for a transaction

Returns an array of `JournalEntryResponse` (a transaction may have multiple postings, e.g. original + reversal).

### `GET /api/v1/journals/trial-balance` — trial balance

Query param: `asOf` (default today). Returns debit/credit totals per GL account plus an overall `balanced` flag (must net to zero). Used for SOX/DORA evidence and end-of-day reconciliation.

### `GET /api/v1/journals/sub-ledger-balances` — per-customer sub-ledger (ADR-0039 Phase B)

Query params: `asOf` (default today), `subAccountId` (optional filter). Aggregates POSTED journal lines that carry a `sub_account_id`, grouped by `(subAccountId, currency)`, with `totalDebit`, `totalCredit`, and `net` (credit − debit; deposit-control is credit-normal). Ties the GL deposit-control account out against the per-account read-model (CNB 563/1991 + 501/2002).

### `POST /api/v1/journals` — post a balanced journal entry

Body (`PostJournalRequest`):

```json
{
  "idempotencyKey": "txn-9f2c-post",
  "transactionId": "…uuid…",
  "entryDate": "2026-06-09",
  "valueDate": "2026-06-09",
  "description": "Customer transfer settlement",
  "createdBy": "…operator uuid…",
  "lines": [
    { "glAccountId": "…", "side": "DEBIT",  "amount": 100.00, "currencyCode": "CZK",
      "baseAmount": 100.00, "baseCurrencyCode": "CZK", "subAccountId": "…", "fxRate": null },
    { "glAccountId": "…", "side": "CREDIT", "amount": 100.00, "currencyCode": "CZK",
      "baseAmount": 100.00, "baseCurrencyCode": "CZK" }
  ]
}
```

- **Must contain ≥ 2 lines and balance within each base currency** — otherwise the aggregate `init` rejects it (mapped to a `400`-class error).
- Journals of the `openbank-factoring` client must be synthetic and stay within its configured accounts, otherwise `403`. While those accounts are not configured it gets a retryable `503` (see Operations, "Factoring journal accounts").
- `201 Created` with `Location: /api/v1/journals/{id}` and the `JournalEntryResponse` body.

### `POST /api/v1/journals/factoring` — reserve and post a Factoring journal

This opt-in endpoint accepts the same journal body from the verified `openbank-factoring` service
account with `x-openbank-synthetic: true` and the configured Factoring account bindings. The key must
start with `factoring:` and the transaction ID must be the name-based UUID of the UTF-8 bytes of that
key (`UUID.nameUUIDFromBytes`). The key and description must be valid UTF-8 Unicode. Entry and
value dates must match. Currency codes must be canonical
uppercase ISO 4217, and positive amounts and FX rates must fit the ledger's decimal columns without
rounding, and the description has a 500-character limit. The ledger validates deterministic journal
facts before reserving the key, transaction ID, exact financial facts and posting date. A matching historical journal
may be adopted only when its original Factoring identity and every journal fact agree.

An exact replay returns `201` and the original journal; inconsistent facts or a closed accounting day
return `409`. A historical mismatch may mean the original journal already posted; reconcile its
transaction rather than creating a replacement key. No operation moves the reserved posting date. The ordinary and synthetic journal routes
retain their existing contract, including their replay behavior.

### `POST /api/v1/journals/{journalId}/reverse` — reverse a posted entry

Body (`ReverseJournalRequest`): `{ "reason": "...", "reversedBy": "…uuid…" }`. Creates a new balanced entry with sides flipped, linked back via `reversal_of`. Only `POSTED` entries are reversible. Returns `200` with the reversal `JournalEntryResponse`.

### `POST /api/v1/ledger/fx-revaluation` — daily FX revaluation (ADR-0046)

Query param: `date` (default today, Europe/Prague). Re-runs the daily mark-to-ČNB revaluation for that business day. **Idempotent** — exactly one entry per day (`idempotencyKey = fx-reval-{date}`); a same-day re-run is a no-op. Returns the `FxRevaluationResult` (`posted`, `journalId`, per-currency `movements`).

## Idempotency

Posting is idempotent via the **`idempotencyKey` field on the request body** (not an HTTP header). A key maps to exactly one journal entry through the `ledger_idempotency` table; a replay with the same key returns the original entry instead of double-posting. This is the money-path safety net for at-least-once upstream retries.

## Error model

`ApiError`: `{ "code": "...", "message": "..." }`. Mapping is centralized in `ExceptionMappers` and deferred to `openbank-libs` for the generic fallback (ADR-0049 D4 — the service does not register a catch-all `Exception` mapper). Typical statuses: `400` (unbalanced / invalid posting), `401`/`403` (auth), `404` (unknown journal), `409` (idempotency-key conflict).

## Posting refusals that carry a machine code

A posting or reversal dated into a locked period answers `409`. Three locks exist and the body of each carries a stable `code` next to the unchanged `error` text, so a caller can tell them apart from any other 409 (an idempotency conflict, a mismatched replay) without parsing prose:

| Lock | `code` | Remedy |
|---|---|---|
| Accounting day no longer OPEN (ADR-0207 D3) | `ACCOUNTING_DAY_CLOSED` | Re-date into the current open day. |
| Statutory period FROZEN (ADR-0096 D1; refused only when `openbank.ledger.period-lock.mode=enforce`) | `ACCOUNTING_PERIOD_FROZEN` | Book the correction into the current open period. |
| Fiscal year ATTESTED (#869) | `ACCOUNTING_YEAR_CLOSED` | Book an adjustment in the current open period. |

The `code` field is additive; the `error` field is unchanged. These refusals are deterministic for the same entry date, so a caller must not retry the same payload unchanged. The two period-level codes are not yet handled specially by any caller; they are treated as a plain 409 today.

## Day-close participants (ADR-0342)

`GET /api/v1/ledger/accounting-days/{date}/participants` returns the day's completeness. A declared participant (for example `interest`) reports `RAN`, `SKIPPED` or `REFUSED` with `PUT .../participants/{participant}`; only the service-account declared for it may report. A participant that never reported is listed in `missing`; one whose latest report is `REFUSED` is listed in `refused` - its work (for example interest capitalization) was not posted. Either holds the day in `CUTOFF` (`complete=false`) until the participant reports `RAN` or an operator waives it.

`PUT .../participants/{participant}/waiver` (operator, mandatory reason) is allowed only for an existing `CUTOFF` day and only for a participant with no `RAN` report: `404` for a day that was never opened (so also any future day), `409` for a day that is not in `CUTOFF` or a participant that already ran. A waiver is appended, never overwriting an earlier row; it may supersede a `REFUSED` report.

`openbank.ledger.close.participants-mode` is `off`, `shadow` (default, counts would-hold decisions and still ties out) or `enforce`; any other value fails the service start.

In `enforce`, the accounting-day service applies the participant check to both scheduler and manual operator `CUTOFF → TIED_OUT` transitions, under the existing transactional day lock. A missing or REFUSED participant returns 409 until a valid report or an explicit reasoned operator waiver is recorded. A caller cannot omit this policy. The default remains `shadow`; this change does not authorize enabling enforcement.

A waiver requires a verified human JWT even when OPA authorization is advisory; a machine token is rejected with 403 despite an operator role. Audit attribution uses only the nonblank JWT `sub`; a missing, blank or unreadable subject is 401, without falling back to a display name.

## Accounting-class map (ADR-0341 D3)

Posters send an `accountingClass` and a role on each journal line and the ledger resolves the GL account from its own `accounting_class_gl_map` table (migration V31). The read side is `GET /api/v1/accounting-classes` and `GET /api/v1/accounting-classes/resolve`, for regulatory readers and reconciliations. There is deliberately no write endpoint: the map changes by reviewed migration, as the chart does.

## Raw journal history snapshots

`POST /api/v1/journals/history-snapshots` accepts an account, currency and inclusive booking-date window under the existing `ledger.list` read gate. It returns a fixed committed database view, an opening sum over attached journal lines, an ordered record count and SHA-256 digest. Stable pages use `GET /.../{snapshotId}/entries?afterOrdinal=...`; the digest covers exact `canonicalJson` strings joined by LF, not a client's reserialized JSON. A source-free result is inline (`persisted=false`), without a stored financial snapshot.

The call requires an `Idempotency-Key` header (1–128 characters of `[A-Za-z0-9._:-]`, scoped to the caller and operation). A PostgreSQL replay binding commits atomically with the snapshot and expires 86,400 seconds after creation. Within that lifetime, the same key and body return the original result with `X-Idempotency-Replayed: true`; another body returns 409. Replay does not renew expiry. If the original snapshot's sources are erased or unavailable, replay returns 410 and does not silently create a new observation. After expiry the key can identify a fresh capture.

The binding stores request/scope digests, result kind and an opaque source reference, not an independent financial response in Redis. An empty result retains only its original identifier, observation instant and database-view metadata. Expired bindings are removed on access and by minute maintenance; physical cleanup can lag while the service is stopped. Hashes and opaque identifiers are not asserted to be anonymous. These controls do not extend source-data retention or override legal holds.

Coverage is **attached ledger journals only**, never proof of account lifetime, classified economic history or the absence of cash/card/transfer events. Direct balance mutations, detached source partitions, legacy missing origins and unverified origin assertions remain explicit limitations. Optional journal `origin` is an authenticated writer's raw assertion; its submitter is assigned by the ledger, not a request field. No EventKind or new posting authority is accepted.

## Year-end result allocation (ADR-0096 D3)

`GET /api/v1/ledger/close/{fiscalYear}/result-allocation` previews the closing legs that zero the year's income and expense accounts into retained earnings (6020); it is read-only and `posted` is always false. `POST` on the same path posts that closing journal dated the last day of the fiscal year through the ordinary posting path, so the day, period and fiscal-year locks apply. It is operator-only (`ledger.close.draft`), the maker step of the year close; the checker reviews it through the attestation, whose fresh-hash re-verification covers the closing journal.

The POST takes no `Idempotency-Key`: it is carry-relative. A re-run over an unchanged ledger posts nothing (`posted=false`), and a later posting into the year leaves a residual that a re-run allocates. The journal's own idempotency key uses a reserved `year-end-result:` prefix that the generic posting API refuses. It is refused with 409 for a year that has not ended, an ATTESTED year close, or a non-CZK income or expense balance; no rate is invented. A DRAFT year close computed before the allocation must be refreshed before attestation.


### Billing fees

`POST /api/v1/journals/billing-fees` accepts a pocket ID, deposit accounting class, amount and
currency. `POST /api/v1/journals/billing-fees/{journalId}/reversal` reverses the confirmed fee
using its original accounts and amount. Each request carries the existing billing key in
`Idempotency-Key`. A successful exact replay returns the same journal.

## Synthetic forward close

In a dedicated sandbox an operator can request ADJUSTED from CUTOFF after
two independent reviews. The v1 response preserves the historical status
CUTOFF and adds `adjusted=true` to identify a terminal day. The original break
remains visible and tiedOutAt stays empty. The day refuses later transitions.
The outbox publishes the actual ADJUSTED target. See the [sandbox procedure](../../../../sandbox/adjusted-close/README.md).
Use the dedicated `POST /api/v1/ledger/accounting-days/{businessDate}/adjusted-close` with the operator role and `ledger.approve`.
Send `Idempotency-Key: adjusted-close:<ISO date>`. A replay returns the recorded resolution.
