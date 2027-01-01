# Data

## Storage posture

`openbank-psd2-service` owns **no business data**. Accounts and balances are read from `account-service`, transactions from `transaction-service` and consents from `consent-service`, on demand. Its database `openbank_psd2` (PostgreSQL, `dataClassification: confidential`) holds only what it needs to keep the AIS access limit and to find the approval of a consent; Redis holds the idempotency store.

## Schema

```mermaid
erDiagram
  AIS_ACCESS {
    uuid id PK
    uuid consent_id
    varchar tpp_id
    varchar resource "accounts, balances:id, transactions:id"
    boolean psu_present
    timestamptz accessed_at "database clock"
  }
  AIS_TRANSACTION_PAGE {
    uuid cursor PK
    uuid consent_id
    varchar tpp_id
    uuid account_id
    date date_from
    date date_to
    varchar booking_status
    integer page_size
    integer next_offset
    timestamptz not_after
    timestamptz expires_at "15 minutes"
  }
  CONSENT_AUTHORISATION {
    uuid id PK
    varchar tpp_id
    varchar party_id
    uuid consent_id
    uuid challenge_id
    timestamptz created_at
  }
```

- `ais_access`: one row per AIS access. At most four rows without the PSU present may fall into any 24 hours for one consent and one resource, and at most 100 with the PSU present. The count and the insert happen in one transaction under an advisory lock, so parallel requests cannot exceed the limit. A read that fails removes its row.
- `ais_transaction_page`: where a transaction list continues. A cursor works once, and only for the consent, TPP and account it was issued for. Its expiry is set when the list is opened and copied to later pages. `not_after` keeps entries that arrive later out of the list. A continuation is not a new access.
- `consent_authorisation`: one row each time a third party has a PSU asked, with the `sca-service` challenge that was raised. At most three rows per consent and ten per TPP and PSU may fall into any 24 hours; the row is counted and written in one transaction, before the PSU is asked, and removed only when no approval was requested. A lost answer still counts per TPP and PSU, but not per consent, because the row then names no consent. The decision itself stays in `sca-service`.
- `payment_initiation`: a payment a TPP asked for, frozen before the PSU is asked, with its state and the id it got from the payment service. Unique per TPP, product and request id. At most ten payments of one TPP that one payer has not approved may fall into any 24 hours.
- `funds_check_window`: one row per consent for the 24 hours from its first question about funds: the start, the number of questions, the number of answers "no" to a smaller amount than before, and the smallest refused amount. Checks and counts share one transaction under an advisory lock. Neither the questions nor the answers nor the balance are kept. An hourly job deletes the row once its 24 hours are over. Who asked and when is a row in `ais_access` with the resource `funds`.
- `payment_event_outbox`: the steps of these payments on their way to audit-service. No payer, payee or amount.

## Migrations

Flyway, immutable forward-only scripts. `V1` to `V4` built a transactional outbox that `V5` removed again (#8510); `V6__ais_access_ledger.sql` creates the two AIS tables, `V7__ais_transaction_page_expiry_index.sql` an index for the purge of expired cursors in place of the one by consent, and `V8__consent_authorisation.sql` the third table, and `V9__payment_initiation.sql` the payment tables with their audit trail and outbox. `V10__funds_check_window.sql` adds the limits on questions about funds, `V11__retention_indexes.sql` the indexes of the retention job. Rollback is in the script header.

## Retention

- **Governance retention policy:** 5 years (`retentionPolicy: 5 years`), reflecting the PSD2/AML evidentiary horizon for the events this facade emits.
- **Requests to the PSU** (`consent_authorisation`): only the last 24 hours decide anything; older rows are evidence of who asked whom and fall under the 5 years above and are deleted by the [retention job](./05-operations.md#retention-job), which is off by default.
- **Limits on questions about funds** (`funds_check_window`): deleted by an hourly job after the 24 hours they cover, so an amount is kept for about 25 hours at most.
- **Access rows:** only the last 24 hours decide anything; older rows are evidence of access and fall under the 5 years above and are deleted by the [retention job](./05-operations.md#retention-job), which is off by default. Expired cursors are deleted in small batches whenever a transaction list continues, for all consents.

## PII handling

`payment_initiation` stores the payer's name and account, the payee's name and account, the amount and the message of each third-party payment: it is the evidence of what the PSU approved. Other PII only transits the service in flight while serving AIS reads and PIS initiations:

| Data in flight | Classification | Handling |
|---|---|---|
| IBAN (debtor / creditor) | PII (direct identifier) | never logged |
| `creditorName`, address | PII | not logged at INFO |
| `Consent-ID`, `tppId` | identifiers | logged for traceability |
| account/balance/transaction payloads | confidential | passed through, not persisted |

## GDPR note

Data-subject requests about accounts and consents are served by the **owning** services (`account-service`, `consent-service`, `party-service`). A third-party payment order kept here follows the 5-year retention, counted from its last step, and is deleted by the [retention job](./05-operations.md#retention-job), which is off by default; payment initiation stays off until the job deletes. Only final orders are deleted. The audit trail (`payment_initiation_audit`) stays: it holds ids, no names, accounts or amounts. See [06 — Compliance](./06-compliance.md).
