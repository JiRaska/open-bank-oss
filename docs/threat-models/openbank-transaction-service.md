<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — transaction-service

- **Date:** 2026-06-25
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path** bounded context.
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

Transaction lifecycle: initiation, status tracking, and BIAN-aligned history/search (by IBAN/BBAN/
reference/counterparty/amount/date). Holds customer financial movement data.

## 2. Data flow (DFD)

```
[Payment / saga callers] --> (REST POST /api/v1/transactions) --> [transaction-service] --> [(Postgres: transactions)]
[Operator] --------------> (initiate) ------------------------^                                  |
[Viewer / service] ------> (GET list/search/{id}) -----------^                                  +--> [(tx_outbox)] --> [Kafka]
```

- **External entities:** payment flows / service callers + operators (initiate), viewers/service (read history). Rail services settle through the REST initiate endpoint (ADR-0108).
- **Trust boundaries:** caller↔service (OIDC; OPA per ADR-0034 is a tracked follow-up); service↔Postgres; service↔Kafka (outbound `tx_outbox` only; the inbound `payment.scheme-accepted` boundary was removed 2026-10-17).
- **Assets:** transaction records, counterparty data, the searchable history index.

### Outbound reversal evidence for complaint investigations

Branch reversal status, durable counterpayment intent and both lifecycle events commit in one
database transaction. The original version/status check serialises competing reversal requests;
a failed insert/event rolls back every effect. Accounts and booking contexts are swapped from
the original immutable payment, so a current account/market outage cannot reroute a refund.
Reversal idempotency is bound to the original subject. Existing patient branch recovery and
bank/digest-bound Ledger receipts cover caller loss before dispatch and lost acknowledgements.
`REVERSED` is acceptance of the durable intent, not a claim of completed settlement; the linked
reversal's terminal event proves completion. Original synthetic origin is retained.

Outside branch mode, `POST /{transactionId}/reverse` refuses a completed booking that has both a
source and a target account (#19362). The refusal is an `IllegalStateException` before the original
row is marked `REVERSED`, so the payer is not credited while the payee keeps the amount. A booking
with no target account, such as a rail debit of an external payee, still reverses. Branch reversals
keep their own path and debit the payee.

`TransactionInitiated` may now include `reversalOf`, copied from the persisted reversal row.
It is an internal transaction identifier, not a free-text reason or a claim that the reversal
completed. The existing transactional outbox publishes it on the already protected transaction
topic. Context accepts the link only when the event type is `REVERSAL`, both identifiers are valid,
and the original booking is already on an authorized complaint path; the bounded query cannot
use the identifier to traverse arbitrary transactions. Missing legacy fields stay unlinked.
Disclosure still requires the complaint case assignment, purpose, policy decision and read audit.

### 2a. Kafka inbound trust boundary — `payment.scheme-accepted` (REMOVED 2026-10-17)

Removed. SchemeAcceptedConsumer, its channel, the `payment.scheme-accepted` topic and its DLQ, the
rail Write ACLs and the transaction-service Read ACL no longer exist. No producer ever published to
the topic: the four rails settle over HTTP (sepa-payment `SettlementAdapter` -> transaction-service
REST, ADR-0108), which stays the only settlement path and is covered by §3 (OIDC + OPA) and the
initiate-endpoint threats above. Removing an unused consumer deletes the forged-event settlement
vector it opened (spoofing, tampering and elevation of privilege rows of the former table), so the
attack surface shrinks. Do not re-introduce an event path without a new threat analysis and ADR.

## 3. Authn/Authz

- **K7 closed (this change):** `listTransactions`, `searchTransactions`, `getTransaction` were
  `@PermitAll` — an unauthenticated disclosure of customer financial data (search exposes IBAN/amount/
  counterparty lookups). Now `@RolesAllowed(SERVICE, VIEWER, OPERATOR, ADMIN)`. Initiation stays `OPERATOR`.
- Enforced by Quarkus OIDC; locked declaratively by `TransactionSecurityContractTest`.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged initiate from unknown caller | OIDC; `OPERATOR`/service role required |
| **T**ampering | Alter amount/counterparty post-initiation | Status state-machine; immutable financial fields; audit |
| **T**ampering | Settlement posts the customer the **wrong direction** (an outbound payment credits the payer, or an internal transfer fails to debit the source) — silent money creation/loss in the booked balance | `PaymentJournalFactory` branches the same-currency journal on direction: outbound = DEBIT payer deposit-control / CREDIT cash-clearing; incoming = the mirror; internal transfer = DEBIT source / CREDIT target deposit-control (two sub-ledger legs). Ledger `validateBalance` enforces per-currency debits==credits; the credit-positive booked delta the projection derives (`bookedDeltas`) therefore moves each customer the right way. Pinned by `PaymentJournalFactoryTest` (outbound, incoming and internal-transfer journal shape, plus the cross-currency four-legged entry). **Corrected 2026-08-20:** this row also credited a `PaymentSagaLedgerIT`, which exists in no source tree here and never has; the coverage it was credited for is genuinely present in `PaymentJournalFactoryTest`, so the claim was over-attributed rather than unfounded |
| **R**epudiation | Deny initiating a transaction | AuditEvent with `initiatedBy`; idempotency key persisted |
| **I**nfo disclosure | Unauthenticated search by IBAN/amount | **Fixed**: reads role-gated (§3) |
| **I**nfo disclosure | Domain metrics leak PII / enable per-transaction inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077 / ADR-0079): the `openbank.outbox.backlog` gauge is tagged **only** by `service="transaction"` — never a transaction id, amount, IBAN, counterparty, party id, or reference. It exposes a single read-only count (PENDING + FAILED outbox rows), sampled off the Prometheus scrape thread from a cached `AtomicLong` refreshed by a scheduled `suspend` tick, so the scrape never runs a per-request DB query. `/q/metrics` is cluster-internal |
| **D**oS | Search flooding (expensive multi-criteria query) | `limit` coerced to ≤200; `offset` ≥0; pagination |
| **D**oS | (issue #17101) `transactions` partitions end 2026-12-31: from 2027-01-01 every booking lands in `transactions_default`, and once DEFAULT holds a 2027 row Postgres refuses to create `transactions_2027` — recovery becomes a data move under lock on the money-path table, and pruning on `booking_date` silently degrades meanwhile | V25 pre-creates 2027/2028 before any such row can exist and fails the migration with an explicit message (never moves data) if DEFAULT already holds rows for that range. `TransactionPartitionMaintainer` (`suspend` `@Scheduled`, cluster-locked) rolls the window to current year + `future-years` daily; retention is audited only, never executed. Every action is written to append-only `partition_lifecycle_audit`; a non-empty DEFAULT is logged and audited as `DEFAULT_NONEMPTY`. A dead maintainer surfaces through `openbank_workflow_*{workflow="transaction-partition-maintenance"}` and the generic `WorkflowLivenessStale` rule. Pinned by `TransactionPartitionHorizonIT` (horizon, 2027 routing, ≥12-month window from today, guard run from the real V25 file) and `TransactionPartitionSchedulerIT` (real cron tick) |
| **E**oP | Viewer initiates a transaction | Reads exclude write role; initiate = `OPERATOR` only, deny-by-default |
| **I**nfo disclosure | (issue #8699) An unparseable value on a search filter widens the result set instead of rejecting the request — `GET /api/v1/transactions?status=FAILDE` silently DROPPED the condition and answered 200 with every transaction the caller's role can read, while a malformed `dateFrom` three lines below correctly 400s. A caller probing filter values therefore learns more by spelling one wrong than by spelling it right | `parseEnumParam` distinguishes ABSENT (stays null, filter not applied) from UNPARSEABLE (`IllegalArgumentException`, mapped to 400 by libs-runtime — never a service-local mapper, #526). The same helper covers `rail` and `instructionType` on `POST /api/v1/transactions`, where a null rail had been persisted on a money-path debit under a 201. Note the role gate in §3 was never bypassed: this widens the set WITHIN the caller's authorisation, it does not cross it |
| **T**ampering | A persisted `rail`, `instructionType` or `actorId` that no longer parses is read back as null, so a settled transaction silently loses the field that says which rail moved the money — indistinguishable from a transaction that never had one | Read-back is strict (`strictPersisted`): an unparseable persisted value raises `IllegalStateException` naming the field and the transaction id rather than nulling it. This deliberately turns a silent read into a 500 — data corruption on a money-path row must be loud, and the enum name is not PII |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

`POST /{transactionId}/reverse` (`transaction.reverse`) is a money-path action OPA (`rest.rego`) can
flag `four_eyes_required`. New endpoint `PATCH /api/v1/transactions/approvals/{id}` lets a DIFFERENT
operator decide the resulting `PendingApproval`; the maker retries `POST /{transactionId}/reverse`
with an `X-Approval-Id` header. Unlike `account.freeze` (human-only maker), `transaction.reverse`
also permits M2M makers. `authz.four-eyes.enforce` was wired `false` in the rollout PR (mirroring
the account-service rollout, issue #413) with blocking as a deliberate follow-up flip (ADR-0155);
**that flip has landed** — `AUTHZ_FOUR_EYES_ENFORCE=true` ships on ALL THREE workloads running
the image (the API Rollout plus both Temporal worker Deployments), with the sepa-payment
exemption and the new `operator-transaction-approval-decide` checker door (see the 2026-12-24
change-log entry, #15748).

This service had **no Redis client wired before this change**. The `ApprovalStore` (Redis-backed)
is wired onto the payments namespace's existing shared Redis instance (`redis.payments.svc:6379`,
already used by sepa-payment/domestic-payment/sepa-instant for idempotency) rather than a new
dedicated instance — no new trust boundary or NetworkPolicy edge is introduced; the existing
`redis-ingress-allow-list` (same-namespace-only) already covers transaction-service as a caller.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` + OPA `@Authorize(action="transaction.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own reversal request (self-approval defeats maker-checker) — including an M2M (`Roles.SERVICE`) maker, since `transaction.reverse` permits SERVICE callers | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer; `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real caller |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different request | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **R**epudiation | No record of who approved a gated reversal | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see ADR-0155 Negative consequences: not yet a permanent audit trail) |
| **I**nfo disclosure | Approval id enumeration reveals transaction/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random id (`RedisApprovalStore`, not sequential) |
| **I**nfo disclosure | (issue #5679) `GET /api/v1/transactions/approvals` lists every pending four-eyes request with its `makerId` and age | Role-gated `Roles.OPERATOR`/`Roles.ADMIN` + `@Authorize(action = "transaction.approval.read")`; the payload carries approval metadata only — the action name, the resource id and who asked — never transaction amounts, counterparty or merchant data, which stay behind the existing read-role gate. Limit clamped to 200 (`MAX_PENDING_LIMIT`) — an unbounded query parameter over a Redis scan is a trivially reachable amplification, and this Redis is shared with three other services' idempotency traffic. Deliberately NOT filtered to exclude the caller's own requests: hiding a maker's request from them would not stop them attempting it (the guard is in `RedisApprovalStore.decide`, server-side) and would only make the queue lie about its own depth |
| **D**oS | Flooding `POST /{transactionId}/reverse` to exhaust the shared payments Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoint itself; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire; the Redis instance is already shared/sized for three other services' idempotency traffic |

**DFD update:** adds `Operator (checker) → GET /api/v1/transactions/approvals → Redis
(approval:*, redis.payments.svc)` and `Operator (checker) → PATCH
/api/v1/transactions/approvals/{id} → Redis (approval:*, redis.payments.svc)` alongside the
existing `POST /{transactionId}/reverse` edge; the maker's retry reuses the existing DFD edge.
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** set `AUTHZ_FOUR_EYES_ENFORCE=false` (or remove the env — the code default is
`false`, ADR-0155) on ALL THREE workloads running the image; flagged calls then execute without
parking again and pending approvals simply expire (TTL-bounded).

## 4b. Merge balance sweep (ADR-0179) — STRIDE supplement

`POST /api/v1/transactions/merge-sweep` (`transaction.sweep`) moves a duplicate party's pocket
balance to the surviving party's pocket during an identity merge. It posts through the existing
saga (`InitiateTransactionCommand`, `type = ADJUSTMENT`), so the money mechanics, cover hold and
ledger projection are unchanged — the new surface is the endpoint and its action.

**Why a separate endpoint rather than `transaction.create` with `type = ADJUSTMENT`.** Two
independent reasons, both structural:

1. `four_eyes_required` is computed from the action name alone, with no awareness of the caller
   (`rules.yaml: four_eyes` guardrail). `transaction.create` is on the M2M payment rails, so a
   verb matching it could never be gated without pausing every automated payment the moment
   enforcement flips. A distinct operator-only action is the pattern the guardrail prescribes —
   the same conclusion sca-service reached for `device.enroll`.
2. `PaymentJournalFactory` never reads `transaction.type`. Passing `ADJUSTMENT` to the ordinary
   endpoint yields a journal byte-identical to a customer payment, so the correction would be
   indistinguishable from a transfer of value between two persons in the trial balance and on a
   statement. The structured `MERGE-SWEEP <ref>: party <a> -> <b>` description minted server-side
   is what carries the distinction into the ledger, which has no entry-type or reason-code column.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **E**oP | An M2M caller uses the sweep to move funds between arbitrary accounts, bypassing the payment rails' SCA and rail controls | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` is only the outer gate: shared M2M identities also carry `ROLE_OPERATOR`. With `AUTHZ_ENFORCE=true`, `transaction_rest_ext.rego` grants `transaction.sweep` only to a HUMAN operator/admin whose id does not start with `service-account-`; its policy tests deny both shared M2M identities. The separate `sweep` verb is in `rules.yaml: four_eyes.verbs`, so it is maker-checker gated once `authz.four-eyes.enforce` flips (still `false`, as for `transaction.reverse` above). The OPA deny, not the dormant four-eyes check, is the current M2M boundary |
| **T**ampering | An operator sweeps to an account belonging to a third party, laundering a balance out of the duplicate under cover of a merge | `sourcePartyId`/`survivingPartyId` are recorded in the journal description, so the posting itself states the identity claim it was justified by; party-service's merge endpoint independently refuses to retire a party that still owns a non-CLOSED account, so a sweep to a wrong target cannot be completed into a merge without leaving the source account open and visible |
| **R**epudiation | The money movement cannot be tied back to the merge that authorised it | `mergeReference` is required and mint into the description; the party-service `party.merge` audit event carries the same reference in `approval_reference`, so either end resolves the other |
| **S**poofing | A caller forges `initiatedByPartyId` to make a bank correction look customer-initiated | The endpoint hard-codes `initiatedByPartyId = null` and drops any SCA fields — the request DTO has no such field to supply |
| **I**nfo disclosure | Party ids in a journal description leak into statements | The description carries party **ids**, never names, emails or RČ; it is already the field customer statements render, and an opaque UUID discloses nothing a statement holder does not already own |
| **D**oS | Repeated sweeps drain a pocket via replay | `idempotencyKey` is required and enforced by the existing transaction idempotency guard, identically to `POST /transactions` |

**DFD update:** adds `Operator → POST /api/v1/transactions/merge-sweep` alongside the existing
initiate edge; downstream (saga → ledger → balance projection) is unchanged.
**Risk class:** integrity (segregation of duties, auditability of a correction).
**Rollback:** revert the endpoint; the `sweep` verb is inert while `authz.four-eyes.enforce=false`,
and no existing request's outcome changes.

## 4c. Merchant enrichment (D5) — STRIDE supplement

`GET /api/v1/transactions` gained an optional `merchant` object: the public trading name, logo,
category and shop coordinates of the merchant behind a card transaction, resolved from a
`merchant_catalog` table keyed by the normalised acquirer descriptor. No new endpoint, no new
caller, no new role — the surface change is one additive, omitted-when-absent response field on an
already-authorised read.

**What the catalogue is, and what it must never become.** It holds PUBLIC BUSINESS data: where a
shop is. Nothing in it is keyed by customer, card or transaction, and no request writes to it. The
distinction matters because "merchant location" and "cardholder location" look alike in a schema
and are not alike at all under GDPR — the first is a business address, the second is tracking a
person's movements. A future change that keys a row by anything customer-specific crosses that
line and needs its own review.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **I**nfo disclosure | Enrichment leaks a *cardholder's* whereabouts rather than a shop's | The catalogue has no customer-, card- or transaction-scoped column; a row is per merchant descriptor and identical for every customer who shopped there. Nothing customer-derived is written back |
| **T**ampering | A wrong or planted catalogue row attributes a payment to the wrong business — a lever for social engineering ("your payment to X") or for hiding one | Rows arrive only by migration, never from a request. Lookup is an **exact** match on the normalised key: no fuzzy or prefix matching, so a near-name cannot inherit another merchant's identity. `description` is passed through unmodified, so the raw acquirer text remains available and authoritative |
| **R**epudiation | A dispute is raised against a prettified name that does not appear on the acquirer record | Enrichment is display-only and additive. Disputes and SPAYD consume `description`, which this change does not touch; `source: ENRICHED` labels anything the bank resolved |
| **S**poofing | `logoUrl` points at attacker-controlled content rendered inside the bank app | Since §4e the field is DERIVED and origin-relative — it can only ever address this service's own logo route, and the catalogue column an operator writes is provenance that customers never receive. The mitigation is now structural rather than an expectation about what operators type |
| **D**oS | Enrichment adds a per-row query to every statement page | One query per page: descriptors are normalised, de-duplicated and fetched together, so cost is bounded by distinct merchants on the page, not row count |

**DFD update:** none. Same caller, same endpoint, same authorisation; one additional read of a
local reference table inside the existing request.
**Risk class:** integrity of merchant attribution (display), with an explicit privacy boundary on
what the catalogue may hold.
**Rollback:** revert; absent the field, responses are byte-identical to before (the field is
`NON_NULL`, so an unenriched transaction never carried it).

## 4d. Merchant catalogue administration (#8573) — STRIDE supplement

`MerchantCatalogResource` (`/api/v1/merchants`) is a new inbound REST surface: an operator tool for
filling the catalogue that §4c reads. It writes no money and reads no cardholder data, but it is a
write path into a table the customer-facing statement renders from, so a bad row is a bank-attested
lie about who the customer paid.

| STRIDE | Threat | Mitigation |
| --- | --- | --- |
| **S**poofing | An unauthenticated or non-operator caller writes catalogue rows | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` plus OPA `@Authorize(action = "merchant.update")` / `"merchant.delete"` on the write endpoints; reads are `Roles.VIEWER`+ with `action = "merchant.list"`. Grants are declared in `openbank-libs/governance/rules-opa-data.yaml`, so `AUTHZ_ENFORCE=true` fails closed on an ungranted action rather than defaulting to allow |
| **T**ampering | Two spellings of one descriptor create two rows, and the statement renders whichever it hits | Every key — path parameter and worklist output alike — goes through `MerchantDescriptor.normalise`, the same function the read path keys on. A key that normalises away entirely is rejected rather than stored, so an empty key cannot become the row every unidentifiable descriptor collides on |
| **R**epudiation | No record of who renamed a merchant | `merchant_catalog.updated_at` is stamped on every upsert. **Not** a full audit trail: the row carries no editor identity, so who made a change is recoverable only from the access log. Recorded as a residual risk rather than claimed as a control |
| **I**nfo disclosure | The catalogue becomes a record of where a cardholder was | The table is keyed by acquirer descriptor and holds public business data only — nothing in it is keyed by customer, card or transaction, stated in both `V16__create_merchant_catalog.sql` and the entity KDoc. `GET /unmatched` returns raw descriptors and their counts, never the transactions or accounts they came from |
| **D**oS | `GET /unmatched` scans the whole transactions table on every operator refresh | `recentDescriptions` is a bounded, ordered window — `scan` is clamped to `MAX_SCAN` (20 000) and page size to `MAX_PAGE_SIZE`, both server-side via `coerceIn`, so a caller cannot widen the query. It lives in `TransactionDescriptorRepository` rather than the domain repository, keeping catalogue curation off the transaction persistence port |
| **E**oP | A viewer edits the catalogue | Read and write roles are separate: `list`/`unmatched` admit `VIEWER`, `upsert`/`delete` do not, and the OPA action differs too, so a viewer is denied at both layers |
## 4e. Self-hosted merchant logos — STRIDE supplement

`merchant_logo` stores the logo bitmaps and `GET|PUT|DELETE /api/v1/merchants/{descriptorKey}/logo`
serves and maintains them. Two boundaries move: an operator can now upload **binary content that a
customer's banking app renders**, and the statement response gained a URL that clients dereference.

**The privacy decision this exists to implement.** The obvious alternative — putting a logo CDN's
URL in the statement response — would make every render tell that host the customer's IP address
and which merchant they paid, at the moment they open their transaction list. That is a spending
profile reconstructable from a third party's access log, outside any consent or processor
agreement, and it needs no compromise of anything: it is what the feature would do while working
correctly. Serving the bytes from this origin removes the third party from the request path.

| STRIDE | Threat | Mitigation |
| --- | --- | --- |
| **I**nfo disclosure | A logo request tells an external host who a customer paid | `MerchantResponse.logoUrl` is derived and origin-relative; it cannot be set from a request and cannot address another host. `merchant_catalog.logo_url` keeps the upstream URL for licence evidence and is returned only on the operator API |
| **I**nfo disclosure | The stored image leaks whoever produced it — EXIF, GPS, embedded thumbnails | Only decoded pixels are kept. Re-encoding to a fresh PNG drops every metadata segment, because nothing but the raster is carried across |
| **T**ampering | An upload carries script into an app that renders it — an SVG, or a polyglot with a payload appended after a valid image | Format is sniffed by magic number, so SVG and HTML are refused as not raster; anything after the image data does not survive the decode/re-encode. `LogoImagesTest` asserts each refusal, not the happy path |
| **D**oS | A small upload declares an enormous canvas (a decompression bomb) and the decode allocates gigabytes, killing the pod | Dimensions are read from the header **before** any pixel buffer exists and refused above 4096 per side; uploads are capped at 512 kB; the served variants are pre-rendered, and `size` is an enumeration, so a caller cannot make the service resize on the request path |
| **S**poofing | A planted logo attributes a payment to the wrong business more convincingly than a name alone | Write requires `Roles.OPERATOR`/`ADMIN` and OPA `merchant.update`; the row records `uploaded_by`, `source_url` and `licence`, which the catalogue text rows still do not (§4d's residual repudiation gap is narrower here, not closed elsewhere) |
| **T**ampering | A cached wrong logo persists after correction, since the response is cached for a year | The URL carries a prefix of the content hash and the ETag is the hash, so replaced bytes are a different URL. Immutability is safe *because* of that, not despite it |
| **E**oP | A viewer replaces a logo | Read and write split as in §4d: `merchant.list` for the GET, `merchant.update` / `merchant.delete` for the writes, and `VIEWER` holds only the first |

**DFD update:** one new inbound binary write (operator → service) and one new authenticated read of
static content. No new outbound edge — this service fetches nothing from the internet; bytes arrive
only from an operator request.
**Risk class:** content integrity of what a banking app renders, plus the privacy boundary above.
**Rollback:** revert; `logoUrl` returns to null and the route disappears. The migration is additive,
so the previous release runs unchanged against the new schema.

## 4f. Per-town merchant locations (geo precision) — STRIDE supplement

`merchant_location` and `GET|PUT|DELETE /api/v1/merchants/{descriptorKey}/locations[/{cityToken}]`
let an operator record where a merchant trades town by town, and `MerchantGeo` gained a `precision`
field. The surface shape matches §4d — operator-only writes into a table the customer statement
renders from — so what is new here is a correctness-of-claim risk rather than a new kind of access.

**What was wrong before.** V16 seeded ONE coordinate per brand. `BILLA` sat at a Prague address, so
every Billa purchase in the country resolved there — on a screen captioned "where you spent". No
component was broken: the data answered exactly the question it was asked, and a chain has no single
location. A wrong location presented as a fact is worse than no location, and it was being presented
as a fact because nothing in the response said how much the pin was worth.

| STRIDE | Threat | Mitigation |
| --- | --- | --- |
| **T**ampering | A customer reads a purchase as having happened somewhere it did not — the basis for a false fraud report, or for dismissing a real one | `precision` is now part of the contract: `CITY` says the pin is representative and a client must caption a town rather than draw a street. `EXACT` is refused unless the row names the device that took the payment, in the API **and** in a table constraint, so it cannot be asserted by typing |
| **T**ampering | A location for the wrong town is substituted for a merchant with shops in many | The read matches on the PAIR (descriptor, town-from-this-transaction's-descriptor). Matching on the merchant alone would return whichever row came back first — the same defect one level down, which `a location for another town is never substituted` holds |
| **I**nfo disclosure | The location table becomes a record of where a CARDHOLDER was | Rows are keyed by (acquirer descriptor, town) and hold public business data. Nothing is keyed by customer, card or transaction; the town comes from the merchant's own descriptor, which is identical for every customer who shopped there |
| **S**poofing | A planted location moves a merchant somewhere plausible | Writes require `Roles.OPERATOR`/`ADMIN` and OPA `merchant.update`; `source` records where a coordinate came from |
| **D**oS | Locations add a per-row query to the statement page | One query per page, bounded by the distinct merchants on it, mirroring the catalogue read beside it |

**DFD update:** none beyond §4d — same callers, same roles, one more local reference read inside the
existing request.
**Risk class:** truthfulness of a location claim shown to a customer.
**Rollback:** revert; `precision` disappears and geo falls back to the catalogue pin. The migration is
additive and its rollback is in the file.

**Known gap, stated rather than papered over.** `EXACT` requires a terminal id and **no feed in this
fleet supplies one** — card authorisations carry MCC and country and nothing else. So today every row
is `CITY`, and the honest per-purchase location a POS or ATM identifier would give is not yet
reachable. The column exists so a fact can land without a schema change; it does not pretend one has.

## 4g. Logo ingest from an operator-named URL — STRIDE supplement

`POST /api/v1/merchants/{descriptorKey}/logo/fetch` downloads a logo instead of having an operator
upload the file, and `GET /api/v1/merchants/logo-sources` reports whether that is configured.

**This is the only place this service reaches out to the internet, and it is a server-side request
forgery primitive by construction.** An operator names a URL and the service fetches it, from inside
the cluster, with the cluster's network position. The URL an attacker wants is not a logo: it is the
cloud instance metadata service, an internal admin port, or something that trusts callers on the pod
network. **The response never has to come back** — a request that *reached* one of those has already
done the damage, and the 400 that follows reads as a rejected logo.

Why it exists at all: without it the catalogue is filled one file at a time, and a catalogue filled
by hand is one that stays at thirty rows. That is not a hypothetical — it is `merchant_catalog`'s
actual history (§4d, #8573).

| STRIDE | Threat | Mitigation |
| --- | --- | --- |
| **I**nfo disclosure | The service is made to fetch cloud metadata or an internal endpoint and the attacker learns credentials or internal state | Four fences, each load-bearing alone: a host **allowlist that is empty by default** (unconfigured, the endpoint refuses everything, so no deployment acquires this by upgrading); **https only**; **every resolved address must be publicly routable**, so an allowlisted name answering `127.0.0.1`, `169.254.169.254`, `10/8`, `100.64/10` or `fd00::/7` is refused; and **redirects refused, never followed** — the allowlisted host answering `302` to the metadata service is the standard bypass |
| **I**nfo disclosure | Even a refused fetch confirms whether an internal host exists (timing, error text) | Bounded: the allowlist is checked before any resolution, so an unlisted host produces no lookup and no connection at all. A listed host is one the bank chose |
| **T**ampering | Fetched bytes are trusted because the service fetched them itself | They are not. The body goes through exactly the same decode / dimension-check / re-encode as an upload (§4e): SVG and polyglots refused, metadata stripped, a declared oversize refused before allocation |
| **D**oS | A source streams gigabytes, or a slow-loris fetch holds the pod | Read capped at 512 kB and **streamed**, not trusted from `Content-Length` — a source that lies about the header is the one you least want to allocate for. Connect and request timeouts are 5 s and 10 s |
| **E**oP | A viewer triggers ingest | `Roles.OPERATOR`/`ADMIN` plus OPA `merchant.update`, the same gate as the upload it replaces |
| **R**epudiation | No record of where a trademark came from | `source_url` is stored **as fetched** rather than as typed, with `licence`, `attribution` and `uploaded_by` |

**Residual risk, stated rather than papered over.** Between the address check and the connection the
name is resolved again by the JDK's own connect, so an attacker who controls an **allowlisted** name
can still steer that second lookup (DNS rebinding). Closing it needs connecting to a pinned IP with
SNI and Host preserved, which `java.net.http.HttpClient` does not expose. The allowlist is what
bounds it: the attacker must already own a name this bank chose to trust, which is a materially
different position from "any URL an operator can be talked into pasting".

**DFD update:** one NEW outbound edge — transaction-service to a public host on 443, egress-limited
by the allowlist. Nothing else in this service makes an internet call, so a NetworkPolicy that
permits none is the environment-level backstop, and an environment that has not configured the
allowlist needs no policy change at all.
**Risk class:** SSRF, bounded by configuration that is absent by default.
**Rollback:** revert, or simply unset the allowlist — with no hosts configured the endpoint refuses
every URL and the upload path is unaffected.

## 4h. Customer-set spend categories (#8573) — STRIDE supplement

`TransactionCategoryResource` (`PUT`/`DELETE /api/v1/transactions/{id}/category`,
`GET /category-overrides`) is a new inbound REST surface. It writes no money and creates no
transaction, but it decides what a customer's own statement says their spending was, so a bad row
is the bank misdescribing where the money went.

Numbered 4h: #8874 took §4d, self-hosted merchant logos took §4e, and main has since taken §4f (per-town locations) and §4g (logo ingest) — both of which landed while this branch was open, so the section number it reserved was already spent twice over.

| STRIDE | Threat | Mitigation |
| --- | --- | --- |
| **S**poofing | An unauthenticated or under-privileged caller writes categories | `@RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)` plus OPA `@Authorize(action = "transaction.categorise")`, declared in `rules-opa-data.yaml` so `AUTHZ_ENFORCE=true` fails closed rather than defaulting to allow |
| **T**ampering | A caller forges a counterparty key and writes a row scoped to a counterparty the customer never dealt with | The key is never accepted as input. The caller names a transaction; the server derives the key through `CounterpartyKey.of`, which is also the only producer used on the read path, so a client cannot address a row it could not reach by reading |
| **T**ampering | The category is filed against the wrong account on an internal transfer, which touches two | `accountId` is required and checked against the transaction's `sourceAccountId`/`targetAccountId`; a mismatch is a 400. It is deliberately not inferred — only the caller knows which statement it is viewing |
| **R**epudiation | No record of who set a category | `created_at`/`updated_at` are stamped. **Not** an audit trail: the row carries no actor identity. Recorded as a gap, not claimed as a control |
| **I**nfo disclosure | One customer reads another's categorisation of their counterparties | Every repository method takes `accountId` and every query filters on it — the account is the only tenancy boundary this table has. `findFor` additionally scopes to the counterparty keys on the page being read |
| **I**nfo disclosure | The stored category leaks a retired or unrecognised value back to a client | The read path drops values failing `SpendCategory.isKnown`, so a category retired from the shared vocabulary renders as absent rather than as a name no client can display or undo |
| **D**oS | Unbounded override rows per account | Rows are keyed `(account_id, counterparty_key)`, so an account has at most one row per counterparty it has actually transacted with; there is no path that mints keys without a matching transaction |
| **E**oP | An M2M service account recategorises a customer's spending | **Not mitigated.** `transaction.categorise` sits in the `ROLE_OPERATOR` matrix, which the shared M2M service account holds, and is declared in `shared_m2m_matrix_write_grants` (#3765). Declaring is an acknowledgement, not a control. No money moves, but the statement's description of the customer's own spending can be changed by a non-human caller. The narrower fix is an identity-scoped rule naming the caller, which does not exist for operator writes fleet-wide |

## 4i. Record-only transactions (ADR-0392, #17821) — STRIDE supplement

`POST /api/v1/transactions/record-only` (`transaction.record`) creates a COMPLETED transaction for
a customer-pocket journal that interest-service, billing-service or the sandbox factoring
producer has **already posted** to the ledger. It is a new write path into the statement source of record (ADR-0035), so the property
that matters is that it can never create a transaction for money that did not move, and never
move money itself.

The verified Ledger read supplies the synthetic marker. The record-only endpoint ignores caller
classification and writes the transaction and completed outbox event with the same marker. An
exact replay uses the previously committed classification. The local HTTP/PostgreSQL test covers
both synthetic and ordinary journals.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing | Another service (or the customer edge) records a transaction under a producer's name | Two independent gates. OPA grants `transaction.record` only to `service-account-openbank-interest`, `-billing` and `-factoring` via `machine_named` (settlement deferred to #17837: one journal, two customer pockets under one transactionId; policy and code both refuse it) (which also binds `client_id`); policy tests deny the shared `openbank-services`/`openbank-edge` identities, every other per-service identity and human operators/admins. In code, always (OPA shadow mode included): the producer is derived from the verified client id and any other client is 403 before anything is read; the body carries no producer field. |
| **T**ampering | A producer records an amount, pocket, currency or direction the ledger did not book | The journal is read back by id (`GET /api/v1/journals/{journalId}`, transaction-service's own `ledger.read` identity). It must be `POSTED`, carry the same entry-level `transactionId`, and contain a line with the request's `subAccountId`, `side` and `amount` in `currencyCode` (never `baseAmount`). Any difference is a terminal 422 and nothing is written. Booking and value date come from the journal, not the caller. |
| **T**ampering | Re-attribution of a recorded row to another producer or journal | `record_only_producer` and `ledger_journal_id` are `updatable = false` and guarded by the V26 `BEFORE UPDATE` trigger; a CHECK keeps them both-or-neither and the producer within the closed set. |
| **R**epudiation | A producer denies having asserted a posting | The producer and journal id are stored on the row; the identity is the verified client id, not a body field. |
| **I**nformation disclosure | The 4xx/5xx body leaks journal content | Refusals are the shared typed error (ADR-0326): a fixed title per closed `RECORD_ONLY_*` code and `retryable`; the internal detail is logged, never returned; no amounts or account ids. |
| **D**enial of service | A producer double-books by replaying | Idempotent on the composite (producer from the authenticated identity, `transactionId`): global key `record-only:<producer>:<id>` in the V22 registry. An identical replay returns the existing row without touching the ledger. The same id from another producer is 409 `producer_conflict` and never overwrites: V26 `record_only_transaction_ids` claims the id across producers and partitions, so a concurrent cross-producer race loses at the database too. A `producer` body field is ignored. |
| **S**poofing | A producer records a journal another producer posted (billing recording an interest journal) | The ledger's `origin.submitter` (stamped from the authenticated poster, ledger API 1.36.0) must equal `service-account-openbank-<producer>`; any other submitter is a terminal 422 `journal_not_owned`, always. For interest and billing a journal with no origin is accepted and counted (`journal_origin_missing`, warning alert) until `require-journal-origin` is flipped after every producer sends origin; residual until then: a producer could record an origin-less journal it did not post, if the pocket line also matches. |
| **T**ampering | A producer books its posting as a misleading type (interest recorded as a fee, a fee reversal as interest) | Each producer is bound to its own types in code (`RecordOnlyProducer.allowedTypes`): interest `INTEREST`; billing `FEE`, `REVERSAL` (fee reversal); factoring `CREDIT`, `DEBIT`. Anything else is a terminal 422 `type_not_allowed`, checked before the ledger is read, and counted. TRANSFER and ADJUSTMENT are recordable by nobody. |
| **E**oP | The operation becomes a back door to post or to start a payment | `RecordOnlyTransactionService` depends on a read-only `LedgerJournalPort` and no posting client, guard or Temporal client (asserted by reflection in `LedgerJournalAdapterTest`, which also asserts zero journal POSTs). It emits `transaction.completed` only, never `transaction.initiated`, so fraud velocity and AML do not see interest or fees as customer initiations. |

### Billing transport and rollout

Billing reaches Transaction's internal HTTPS listener using its own client-auth certificate and a
network-policy grant scoped to the Billing workload. TLS authenticates the connection and protects
the journal reference and pocket facts in transit. The listener is shared with other internal
routes, so the ingress grant is workload-scoped and application authorization is operation-scoped.
The verified Billing OIDC client still supplies the producer identity, OPA authorizes
`transaction.record`, and the service verifies the journal against Ledger. The TLS identity and
network grant confer no new application permissions.

Issue and mount the Billing leaf and trust bundle before selecting its transport profile. Verify
the handshake and the named OIDC identity before enabling typed fee intents. Provider Pact tests
cover Billing's admitted request and rejection without a bearer token. The isolated packaged
fee and reversal drill covers journal ownership, amount, and durable replay. Sandbox mTLS needs
its own handshake evidence. To roll back, stop creating typed intents first. Keep transport and
verification available to drain the existing typed fee and reversal intents before retiring the
ingress grant or the client certificate.

Failure semantics (ADR-0392 3a): ledger 404, PENDING journal, ledger 5xx/timeout and a
missing or malformed producer configuration are 503 with `Retry-After` (the outbox of interest and billing retries with
capped attempts, factoring's workflow without a limit); mismatch is 422 and
producer conflict / fact mismatch 409 (terminal: interest and billing dead-letter the command, factoring marks
the operation as failed). Every refusal increments
`openbank_record_only_failures_total{producer,reason}` (closed labels, all series registered at
0 at boot); `RecordOnlyTransactionTerminalFailure` pages on any terminal increase and
`RecordOnlyTransactionRetrying` warns when retryable refusals persist 30 minutes.

Residual: the check proves the journal exists and matches, and the type is bound per producer; it cannot prove the customer-facing `description` is right (the text is the producer's). transaction-service is under deploy holds (#13231, #13888), so the code can merge
while deployment follows the holds' release conditions.

## 4j. Same-account currency exchange statement legs (#17824)

An authenticated transaction response can include both booked exchange legs for a same-account
transfer. The sell amount and currency come from the persisted base amount and the buy amount and
currency from the persisted transaction amount, matching the deposit-control journal. No input
can select or override a leg independently of the transaction, and no new account identifier,
write path, role or endpoint is introduced.

Deploy transaction-service before statement-service so the updated statements receive both legs.
The optional response field permits rolling deployment. Reconciliation against booked balance
continues to reject divergent statements during the rollout.

### Versioned Temporal worker synthetic Balance cover (ADR-0355)

The named Transaction M2M client places a synthetic reservation through the scoped Balance route only for persisted synthetic transactions. The worker requires the response to confirm synthetic origin before advancing to Ledger. Balance enforces the approved synthetic source scope and derives origin from the durable reservation when releasing it. The caller retains the established booking-context handling and workflow activity signatures.

A genuine outbound pilot also requires end-to-end proof that the synthetic Ledger posting and Balance booked projection preserve that classification.

## 5. Residual risks / assumptions

Outbox v2 acknowledges `transaction_outbox` rows only when a dispatcher owns the current claim token. A stale worker may still deliver an event, so downstream deduplication by event ID remains required. The compatibility rollout pauses all v1 dispatchers before v2 claims begin. The existing SENT retention and synthetic origin rules continue to apply.

- **Booked balance is now a ledger projection (ADR-0039 Phase D-2).** The saga no longer debits/credits
  balance-service directly; it posts the ledger journal and `placeHold`s the synchronous cover. The
  booked movement and the cover-hold release both land asynchronously in balance-service as it projects
  the ledger's `AccountBookedChanged` event (release keyed by `referenceId == transactionId`), so there
  is **no overspend window** between hold-release and the booked drop. `bookedAmount` is eventually
  consistent; overspend is still prevented synchronously by the hold. If the journal never posts the
  projection never fires, so the saga releases the hold during compensation (hold TTL is the final
  backstop). The cutover requires balance-service `openbank.balance.projection.enabled=true` to be
  deployed in lock-step — running with the saga debit still live would double-count the booked movement.
- Same-currency non-CZK incoming/outbound legs still route the bank side through the single CZK
  cash-clearing account; only CZK and the cross-currency (FX-routed) and internal-transfer (cash-clearing
  -free) shapes are exercised today. Per-currency cash-clearing is a tracked follow-up before a non-CZK
  rail settles.
- Initiation is idempotent (keyed by `idempotencyKey`) to prevent double-spend on retry.
- Search authorization is role-coarse — per-account/per-party scoping is OPA's job (ADR-0034 follow-up).
- A null security principal on initiate falls back to a zero-UUID actor — acceptable only while OIDC
  is mandatory at the gateway; revisit if the gateway becomes optional.
- Reversal now has the four-eyes *mechanism* wired (§4a) but not enforced
  (`authz.four-eyes.enforce=false`) — a candidate for a follow-up rollout under issue #413.
- **Temporal orchestration (ADR-0120 Phase 5: sole orchestrator).** `initiateTransaction` always
  drives the payment through the durable `PaymentWorkflow`; `PaymentSagaOrchestrator` and the
  orchestration enable flag were removed (`TransactionService.kt`
  records this). Activities wrap the same ports, so the §4 money-direction and the ADR-0039 D-2
  hold-release invariant are preserved (success path never releases the hold; balance projection
  does). Trust surface: the worker's gRPC connection to the Temporal frontend (`:7233`, namespace
  `openbank-payments`), which carries no transport authentication today (#6066). Workflow history is a
  second store of in-flight payment state and must be access-controlled. The ledger idempotency key
  is `workflow-<txid>-ledger`.

## 6. Change log

- **2026-12-01** — **New inbound write path: record-only transactions (ADR-0392, #17821), §4i.** A COMPLETED row for a journal interest or billing already posted; posts nothing, refuses any journal the ledger cannot confirm by id (transactionId, pocket line, side, amount in line currency), idempotent on (producer, transactionId) with the producer taken from the authenticated identity and stored immutably, cross-producer reuse of an id refused (V26). New action `transaction.record`, granted only to the two named producer identities; the code derives the producer from the verified client id independently of OPA. Rollback: revert the application; keep V26 once any record-only row exists (see the migration note).
- **2026-10-17** — **Dead `payment.scheme-accepted` event path removed** (ADR-0108 REST path unchanged). SchemeAcceptedConsumer consumed a topic no service ever produced to; the four rails settle over REST. Removed the consumer, channel, topic, DLQ, rail Write ACLs, transaction-service Read ACL and the msg-override ConfigMap. §2a is retired: the forged-event settlement vector no longer exists, the REST initiate path (OIDC + OPA, §3) is the sole settlement entry. Residual risk: none added.
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `transaction_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-10-03** — `transaction.sweep` gets an explicit human-only allow reason in
  `transaction_rest_ext.rego` (PR #11601). Shared M2M identities have `ROLE_OPERATOR`, so
  `@RolesAllowed` alone never excluded them; the enforced OPA rule now rejects their
  `service-account-` ids, with positive human and negative M2M policy tests. Four-eyes enforcement
  remains a separate, disabled rollout and must not be credited for this boundary (§4b).

- **2026-09-27** — `ApprovalResource`'s body (limit clamping, null-body 400, unknown-id 404,
  checker id resolution from `SecurityIdentity`, self-approval propagation, wire DTOs) now
  delegates to shared `com.openbank.libs.approval.web.ApprovalEndpointSupport` (libs-runtime,
  issue #10915/#11031). Paths, `@RolesAllowed`/`@Authorize` values, status codes, JSON field
  names and `openapi.yaml` are unchanged. Only the `@Path`/`@RolesAllowed`/`@Authorize`/`@Tag`
  annotations remain per-service, and `checkerId(identity)` is resolved AFTER the null-body check
  (same ordering `decide` documents in libs-runtime, fixed in #11033/#11047).

- **2026-09-26** — **AuthzProducer replaced by the shared libs-runtime OPA PDP producer** (PR
  #10952). The service-local a per-service AuthzProducer (since consolidated into libs-runtime `OpaPolicyDecisionPointProducer`) is deleted;
  `application.yaml` now sets `openbank.authz.opa-pdp-producer.enabled: true` to opt into
  `OpaPolicyDecisionPointProducer` (openbank-libs-runtime), gated by that build
  property (`enableIfMissing = false`), so the wiring stays off for any service that does not set
  it. The producer is NOT `@DefaultBean`: if this service's own `src/main` ever produces a second
  `PolicyDecisionPoint` bean, `quarkusBuild` fails loudly on an ambiguous CDI dependency instead of
  one silently displacing the other. Same `opa.url`/`opa.path`/`opa.timeout-ms` defaults as the deleted producer
  (`http://localhost:8181`, `/v1/data/openbank/rest/allow`, 500 ms) and the same fail-closed
  behaviour on OPA sidecar failure — `OpaSidecarPolicyDecisionPoint` itself is unchanged, only its
  construction site moved from a per-service copy to the shared producer. No new caller, endpoint,
  network edge or privilege; no new trust boundary.

- **2026-09-25** — **Transport control tightened: OIDC TLS verification is `required` outside `%dev` (#10865).** `quarkus.oidc(-client).tls.verification: none` sat at the top level of `application.yaml`, so it applied to `%prod` too; inert while the in-cluster Keycloak leg is plain http, it would have skipped certificate and hostname validation of the token issuer / JWKS the moment that leg moved to https (Spoofing of the IdP). It now lives under `"%dev":` only, and gate `oidc-tls-verification-profile-scoped` keeps it there.

- **2026-09-08** — Logo ingest from an operator-named URL (`POST …/logo/fetch`), plus `GET …/logo-sources` so the operator screen can tell "off by design" from "broken" (§4g). This is the service's only outbound internet call and an SSRF primitive by construction; it is fenced by an allowlist that is **empty by default**, https-only, a publicly-routable check on every resolved address, and refusal (not following) of redirects. Fetched bytes get the same re-encode as an upload. Residual DNS-rebinding risk is recorded in §4g rather than claimed closed. Rollback: unset the allowlist and the endpoint refuses everything.

- **2026-09-07** — Per-town merchant locations (`merchant_location`, `…/locations[/{cityToken}]`) and a `precision` field on `MerchantGeo` (§4f). The seeded catalogue pinned each chain at one Prague coordinate, so a Billa purchase in Brno rendered 185 km from where it happened; coordinates now say whether they are `EXACT` (the place the money was spent) or `CITY` (representative for the town), and `EXACT` is refused without the device id that would justify it — in the API and in a `CHECK` constraint. No new caller, role or network edge. Rollback: revert; geo falls back to the catalogue pin.

- **2026-09-07** — Merchant logos are stored and served by this service (`merchant_logo`, `GET|PUT|DELETE /api/v1/merchants/{descriptorKey}/logo`), and `merchant.logoUrl` became a derived origin-relative path instead of a catalogue-controlled URL (§4e). Two boundaries moved: operator-uploaded binary content that a customer app renders, and a URL clients dereference. The design point is privacy — an external logo host would have learned each customer's IP together with the merchant they paid, every statement render. Uploads are re-encoded rather than stored, which is what refuses SVG/polyglots and strips EXIF; header dimensions are checked before any pixel buffer is allocated. Rollback: revert; the field returns to null and the additive migration can stay or be dropped.

- **2026-09-06** — New inbound REST surface `TransactionCategoryResource`: a customer sets, clears and lists their own spend category, keyed by counterparty rather than by transaction (#8573). New trust boundary crossing, hence §4f. No money path touched and `merchantCategory` keeps its MCC meaning — the resolved value is a new additive field. Two gaps recorded rather than claimed away: the row has no actor identity, and the new action is reachable by the shared M2M service account. Rollback: revert the commit and drop the table (see the migration's Rollback note); the read path falls back to the merchant catalogue, which is what renders today.
- **2026-09-05** — New inbound REST surface `MerchantCatalogResource` (`/api/v1/merchants`): list, an unmatched-descriptor worklist, upsert and delete, so the D5 catalogue §4c reads can actually be filled (#8573). New trust boundary crossing, hence §4d. No money path touched and no cardholder data added — the table stays keyed by acquirer descriptor. Residual gap recorded rather than papered over: the row records `updated_at` but not who edited it. Rollback: revert the commit; §4c degrades to the empty catalogue it reads today, which already renders the raw descriptor.

- **2026-11-11** — Transaction initiation persists the authenticated synthetic classification before
  starting Temporal (ADR-0252, #7284). A worker loads the stored value when selecting the ledger
  route. Initiation, terminal and reversal events carry the same classification. An idempotency
  replay across classifications receives HTTP 409, including a concurrent duplicate. Existing
  rows default to ordinary origin. Trust-list activation and canary scheduling require review after
  the transaction workers and ledger route are deployed.

- **2026-12-17** — The `/api/v1/transactions/synthetic-transfer` method may accept taint only from
  the verified `openbank-edge` client when `openbank.synthetic-transfer.relay-enabled` is explicitly
  true. The flag is off when absent or false. This is a method-scoped relay; it does not add Edge to
  Transaction's service-wide synthetic trust list, and ordinary transaction initiation remains
  untainted by an Edge-supplied marker.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal balance, FX and ledger REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or transaction-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-19** — `ApprovalResource` served only `PATCH /{id}` (decide), so a
  `transaction.reverse` four-eyes decision parked at 202 was discoverable only by whoever had been
  handed its approval id out of band — the ceremony completed only if the two operators were
  already talking, and the 24h Redis TTL then expired the request silently otherwise (issue #5679,
  mirroring sanctions #3472). Added `GET /api/v1/transactions/approvals` (§4a new I row); no new
  trust boundary crossed — same `RedisApprovalStore`, same role gate shape as the existing decide
  endpoint, additive-only OpenAPI change (ADR-0048). Rollback: revert the commit — the decide
  endpoint and the store are untouched.

- **2026-08-17** — **New inbound trust edge: the `lending` namespace.** #3931 added `lending` as
  an allowed ingress peer in this component's `network-policies.yaml`, so `lending-service` can
  now reach `POST /api/v1/transactions` from inside the cluster — the disbursement's
  customer-facing credit leg (the loan book's own ledger journal only ever posts to internal GL
  accounts and cannot move a customer's balance; see
  `docs/threat-models/openbank-lending-service.md` §2 items 7-8 for the calling side and why it
  exists). Same M2M `openbank-services` client, `Roles.OPERATOR`, already the caller identity for
  every other `initiateTransaction` edge (welcome bonus, SEPA/SWIFT/domestic settlement legs) —
  this adds a caller, not a new grant shape. Risk class = **elevation of privilege**: a NetworkPolicy
  decides reach, not permission, so the actual control is unchanged (`@RolesAllowed(Roles.OPERATOR)`
  + idempotent posting, §3) — this edge widens who may attempt the call. `type=CREDIT` with no
  `rail` books same-day per `SettlementScope` (#5225); the amount and target account are entirely
  determined by lending-service's own disbursement flow, not caller-suppliable beyond that.
  Rollback: drop the `namespaceSelector` entry for `lending`.

- **2026-08-16** — Four-eyes approval bound to the request, not the maker (#4754). `transaction.reverse`
  and `transaction.sweep` are both `four_eyes_required` (rules.yaml `four_eyes.verbs`), and both carried
  `@Authorize(action = ..., resource = "")`. `AuthorizeInterceptor` stamps a `PendingApproval` with
  `query.resource?.id` — with an empty resource string every approval for that action was created and
  matched at `resourceId = null`, so a checker's approval to reverse transaction A satisfied a DIFFERENT
  reversal of transaction B by the same maker (and, for sweep, a different account pair for a different
  amount). This is exactly the "resourceId must match the CURRENT request" guarantee §4a documents for
  the approval-decide endpoint — the guarantee held there, and did not hold at the two endpoints that
  create the approval in the first place, since a wildcard resource never gave the interceptor a real
  resourceId to bind to. `transaction.reverse` -> `#transactionId`; `transaction.sweep` ->
  `#request.idempotencyKey` (not `mergeReference`: one merge reference covers every account pair swept in
  a merge, so binding to it would let an approval for one pocket satisfy the sweep of another; the
  idempotency key is per-request unique and is what the maker replays on the `X-Approval-Id` retry).
  Verified by `MergeSweepApprovalBindingIT` (real HTTP, `@TestSecurity`), asserting both that a
  mismatched approval is rejected and that the correct one still resolves. No behavior change while
  `authz.four-eyes.enforce=false` (default, per §4a and §4b above) — this corrects the binding the
  mechanism uses once enforcement is turned on, same rollout gate as the rest of §4a/§4b. Rollback: revert.

- **2026-08-07** — Merchant enrichment (D5). `GET /api/v1/transactions` answers an optional `merchant` object (clean name, logo, category, shop geo) resolved from the new `merchant_catalog` table via an exact match on the normalised acquirer descriptor. STRIDE supplement in §4c. No new endpoint, caller, role or Kafka topic. Three properties are load-bearing rather than incidental: matching is **exact** (fuzzy matching would hand one merchant's identity and coordinates to a similarly-named other, which is a fabrication with a trust cost, not a UX nicety); the field is `NON_NULL`, so a transaction with no catalogue entry produces a body byte-identical to before (serialising `"merchant": null` is a wire change for every existing consumer and did in fact fail the sepa-payment Pact verification); and `description` is passed through untouched, because disputes and SPAYD are built from the raw acquirer text and must never inherit a prettified name. Geo is null for card-not-present merchants, with a CHECK constraint keeping lat/lon both-or-neither so a half-filled row cannot render as a pin at 0°. Rollback: revert.

- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `accountId` on listTransactions. Listing "transactions for an account" with no account is a malformed request; the null reached `ListTransactionsQuery` and answered 500. The sibling searchTransactions endpoint already declares `accountId` nullable by design (search is deliberately multi-criteria) and is untouched. No new caller or boundary; `@RolesAllowed` and `@Authorize(action = "transaction.list")` are unchanged and still run first. Rollback: revert.
- **2026-07-12** — Wired the four-eyes (maker-checker) enforcement *mechanism* (ADR-0155) onto
  `transaction.reverse`, mirroring the account-service rollout (issue #413). New ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`)
  (`RedisApprovalStore` producer, wired onto this service's first-ever Redis client — reuses the
  payments namespace's existing shared Redis instance rather than a new dedicated one) and
  `PATCH /api/v1/transactions/approvals/{id}` checker-decide endpoint (`@RolesAllowed(Roles.OPERATOR,
  Roles.ADMIN)`, `@Authorize(action = "transaction.approval.decide")`); two new exception mappers
  (`SelfApprovalNotAllowedMapper` → 403, `InvalidApprovalStateMapper` → 409). STRIDE supplement added
  in §4a above. **`authz.four-eyes.enforce` stays `false`** — no behavior change to any existing
  request; this PR only wires the mechanism. Rollback: revert the commit (no DB/schema change;
  `ApprovalStore` records live in Redis with a TTL).
- **2026-07-11** — #747: `PaymentJournalFactory`'s cash-clearing leg (the bank-side leg of a
  one-sided inbound/outbound payment) was hardcoded to the CZK-only GL account regardless of the
  transaction's actual currency, so ledger-service rejected any non-CZK one-sided payment (422,
  currency mismatch) — confirmed live while building the issue #669 write benchmark. Added a
  per-currency `CASH_CLEARING` map (EUR/USD/GBP, mirroring the existing `DEPOSIT_CONTROL`/
  `FX_POSITION` pattern) and the corresponding `gl_accounts` seed
  (`V14__cash_clearing_accounts_per_currency.sql`, ledger-service). Purely additive reference
  data + a lookup-by-currency change; no new trust boundary, no change to the CZK path (same
  account id as before). Risk class = **integrity** (correct GL routing, not money-direction —
  the D-2 direction invariant from 2026-06-17 below is untouched). Mitigated by two new
  `PaymentJournalFactoryTest` cases asserting the EUR cash-clearing leg resolves to the new
  per-currency account, not the CZK one.
- **2026-06-28** — ADR-0120 Phase 1: Temporal payment orchestration scaffolding (flag-gated, default
  OFF). Additive `PaymentWorkflow` + activities mirroring `PaymentSagaOrchestrator`; no cutover, no saga
  removal. Risk class = **integrity** (must preserve the §4 money-direction + D-2 invariant) + new
  **gRPC trust boundary** to the Temporal frontend; mitigated by `PaymentWorkflowImplTest` (asserts the
  success path never releases/reverses and compensation unwinds correctly), `PaymentActivitiesImplTest`
  (port-args identical to the orchestrator), and the flag defaulting OFF. See §5.
- **2026-06-25** — ADR-0108 rail settlement consumer. Opens new Kafka inbound trust boundary (`payment.scheme-accepted`); threat analysis in §2a. Spoofing mitigated by Strimzi mTLS + per-service-account ACL. DLQ topic (payment.scheme-accepted.dlq) provisioned. `originatingPaymentId` stored for reconciliation audit trail.
- **2026-06-25** — #2013 mTLS + write-ACL hardening. **⚠️ PREMATURE — see 2026-06-29.** `KafkaUser` manifests (`authentication: tls`) were deployed in `openbank-infra/gitops/components/payments/kafka-scheme-accepted-acl.yaml`, but **no TLS-auth listener existed on the cluster** (only anonymous `plain:9092`), so no client could present those identities and the §2a gap was *not* actually closed. The ACLs only denied the legitimate (anonymous) consumer → settlements stuck in PROCESSING. The ACLs were removed in #2554 to unblock settlement.
- **2026-06-29** — ADR-0137 Kafka mTLS migration. §2a **genuinely enforced**, topic-scoped. Added a `tls:9093` mutual-TLS listener; re-introduced the five `KafkaUser`s (now named by service identity — one cert per service) and their ACLs; wired all five services to connect over mTLS using Strimzi-minted keystores projected `messaging`→`payments` by External Secrets. Spoofing mitigation now real: `payment.scheme-accepted` is deny-by-default via its ACLs (SimpleAuthorizer per-resource), so only the four rail principals may `Write` and only `transaction-service` may `Read`/commit on group `transaction-scheme-accepted-cg`; `User:ANONYMOUS` (anyone on the kept plaintext listener) is denied because ACLs bind to the principal, not the listener. The cluster-global `allow.everyone.if.no.acl.found` flag is deliberately left `true` (flipping it is a separate fleet-wide program); this topic does not depend on it. Note: the four rails still settle over HTTP today, so the producer `Write` grants are provisioned ahead of the ADR-0108 event path being wired.

- **2026-06-17** — ADR-0039 Phase D-2 settlement cutover. (1) **Direction fix:** `PaymentJournalFactory`
  same-currency journal now branches on payment direction — outbound DEBITs the payer's deposit-control
  (was an unconditional CREDIT that paid the payer), internal transfer posts two deposit-control
  sub-ledger legs (DEBIT source / CREDIT target). This is the latent **T — tampering** money-direction
  defect (§4) that had to be fixed before any payment rail settles through the engine. (2) **Dual-write
  removed:** the saga drops `balanceCoverPort.debit/credit` (and the compensation refund); booked balance
  is the ledger projection's sole mover, the cover hold released by the projection. Risk class =
  **integrity** (money direction + single booked source of truth), mitigated by `PaymentJournalFactoryTest`
  (real, still present) and — as written at the time — two classes that are not in the tree:
  `PaymentSagaOrchestratorTest` and a `PaymentSagaLedgerIT` that was never committed (the IT noted
  2026-08-20, the orchestrator test noted 2026-09-03; both left in place because a change log
  records what was claimed on the day, and correcting them silently would erase the evidence that
  they were). `PaymentSagaOrchestratorTest` went away with its subject: ADR-0120 Phase 5 made
  Temporal the sole orchestrator and removed `PaymentSagaOrchestrator` itself, so the surviving
  coverage of that path is `PaymentWorkflowImplTest`. Coupled
  balance-service change:
  `openbank.balance.projection.enabled=true`.
- **2026-05-30** — K7/ADR-0018: role-gated the previously `@PermitAll` read endpoints; raw-string
  role migrated to `Roles` constant. No DB/flow change. Risk class = **confidentiality**, mitigated
  by `TransactionSecurityContractTest`.
- **2026-06-11** — Outbox-backlog gauge (`TransactionOutboxBacklogGauge` + `countProcessable` on the
  outbox port, ADR-0077 / ADR-0079). Publishes `openbank.outbox.backlog{service="transaction"}` — a
  single low-cardinality count of un-drained (PENDING + FAILED) outbox rows. Touches the **I —
  information disclosure** row: no transaction id / amount / IBAN / counterparty / PII ever becomes a
  label; the count is read off the scrape thread from a cached `AtomicLong` (scheduled `suspend`
  refresh), so no per-scrape DB query. No new endpoint, DB change, data flow, or trust boundary
  (read-only count over the existing `tx_outbox` table). Risk class = **confidentiality** (metric
  cardinality), mitigated by `TransactionOutboxBacklogGaugeTest`.
- **2026-07-19** — ADR-0179 merge balance sweep: new `POST /api/v1/transactions/merge-sweep`
  (`transaction.sweep`, OPERATOR/ADMIN only) and a new `sweep` entry in `rules.yaml:
  four_eyes.verbs`. Posts through the existing saga with `type = ADJUSTMENT` and a structured,
  server-minted description — no change to the money mechanics, cover hold, or ledger projection.
  Touches the **E — elevation of privilege** and **T — tampering** rows (§4b): the action is
  deliberately distinct from `transaction.create` so it can be four-eyes gated without pausing the
  M2M payment rails, and so the resulting journal is distinguishable from a customer payment.
  Risk class = **integrity** (segregation of duties + auditability of a correction). The
  **auditability** half is mitigated by `MergeSweepDescriptionTest`, which pins the server-minted
  description's prefix, its merge reference and both party ids in survivor-last order, and asserts
  it names no PII — that string is the only thing distinguishing a merge correction from an ordinary
  transfer in the trial balance. The
  **segregation-of-duties** half is weaker than this entry claimed, in three separable ways, and
  only the first is a missing artifact. (1) `TransactionResourceMergeSweepTest`, named here as the
  mitigation, is in **no** file of any kind — `git grep -n TransactionResourceMergeSweepTest` finds
  nothing on any path, so the name resolves to nothing rather than to a renamed class. (2) What does
  cover `mergeSweep` is `TransactionSecurityContractTest`'s sweep-all assertion, which walks every
  HTTP endpoint on `TransactionResource` by reflection and requires each to be `@RolesAllowed` and
  never `@PermitAll` — so the endpoint cannot silently become permit-all, and that much of the claim
  does hold. Its **specific** role set is not pinned, unlike `listTransactions`, `searchTransactions`,
  `getTransaction` and `initiateTransaction`, which the same class pins by name: widening
  `mergeSweep` from OPERATOR/ADMIN to any other non-empty role set would pass every test in the
  module. (3) No test exercises the sweep endpoint over HTTP at all. What gates it today is therefore
  declarative — `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` plus
  `@Authorize(action = "transaction.sweep")` on `TransactionResource.mergeSweep` — with the
  never-permit-all half locked by test and the exact role set not.
  `authz.four-eyes.enforce` remains `false` (`AUTHZ_FOUR_EYES_ENFORCE:false`); the verb is inert
  until that flip, so the four-eyes leg of the segregation-of-duties claim is not enforced in any
  environment today.
- **2026-08-27** — Transaction-initiation trace contract. `TransactionService` emits the internal
  `transaction.initiate` span only with the terminal transaction status. It deliberately excludes
  amount, account/party identifiers, description, idempotency key and payment metadata. Risk class
  = **confidentiality** (telemetry data minimisation) and **availability** (a trace exporter must not
  alter initiation); the span is assertion-backed by `TransactionApiIT`, which drives the real HTTP
  endpoint against PostgreSQL/Redpanda Testcontainers and the test Temporal terminal-write workflow.
  The contract proves this service boundary only — it does not claim a distributed downstream trace.
- **2026-09-07** — Authentication-failure response shape. An unauthenticated call to a
  `@RolesAllowed` endpoint answered with Quarkus's bare `Not Authorized` string, while every other
  error from this service is an `ApiError` document: `io.quarkus.security.UnauthorizedException` is
  not a `WebApplicationException`, so `WebApplicationExceptionMapper` — which already maps status
  401 to `ErrorCode.UNAUTHORIZED` — never saw it. The service now registers the shared
  `UnauthorizedExceptionMapper` from `openbank-libs-runtime` via a thin `@Provider` subclass, so a
  401 carries the standard envelope. Risk class = **integrity of the client contract**, not
  confidentiality: the trust boundary itself is unchanged, the endpoint is refused exactly as
  before, and the envelope adds no detail about why — the message is a constant
  (`Authentication required`), never the exception's own text, so nothing about the token, the
  principal or the failure reason reaches the caller. What changes is that a caller parsing the
  error body no longer breaks on the one response it is most likely to receive. Assertion-backed by
  the swift, sdd and interest provider-replay interactions, which each require a 401 for a debit
  presented without a valid M2M identity and could not be verified at all until this landed
  (issues #8993, #8984).
- **2026-09-07** — The 401 envelope moves from a service-local registration to the shared provider.
  The entry above stands: the response shape, the constant message and the unchanged refusal are
  all as described there. What changes is only where the `@Provider` lives.
  `TransactionUnauthorizedExceptionMapper` now does not exist in this service's source;
  `openbank-libs-runtime`'s `UnauthorizedExceptionMapper` is annotated instead, so every service gets the envelope rather
  than the ones that remembered to opt in. Risk class = **unchanged**; no new trust boundary, no
  new data in the body, same status. The supply-chain note worth recording is the enabling change:
  `provider-type-classpath`'s `SAFE_ROOTS` gains `io.quarkus.security.`, which is a deliberate
  narrowing of that gate's coverage — a service dropping OIDC would no longer be caught there and
  would fail at its own ArC init. The evidence and the cost are written at the entry itself, and
  two self-test cases pin the allowance so it cannot silently widen (issue #8993).

- **2026-09-13** — The existing `TransactionInitiated` outbox payload adds optional
  `originatingPaymentId`, copied from the already persisted transaction field. This lets the isolated
  context projector correlate a rail payment to its booking transaction by an explicit source id.
  The field is absent for non-rail postings, carries no account, amount, party or counterparty data,
  and does not alter posting, workflow or authorization. Risk class = confidentiality of a stable
  financial reference; Kafka mTLS/ACLs and the context lens's assignment + OPA + audit boundary limit
  disclosure. Rollback: consumers ignore the additive field and the producer may stop emitting it.

- **2026-09-20** — **New inbound edge over a new private-CA mTLS listener** (8443, client auth
  REQUIRED, TLSv1.3; server cert `transaction-service-internal-tls`), the same shape as
  account-service and ledger-service. HTTP/8102 is unchanged for its existing callers
  (customer-edge, account, statement, sdd, lending, standing-order, agent, mcp), so this is
  additive, not a migration. The caller on 8443 is interest-service
  `WithholdingRemittanceSettlementConsumer` (#999, `TransactionServiceClient`) doing
  `POST /api/v1/transactions` (`transaction.create`) as the shared
  `service-account-openbank-services`. Before this, interest's gitops manifest set no
  `TRANSACTION_SERVICE_URL`, so it dialled `http://localhost:8102` inside its own pod and the
  withholding-tax remittance leg has never reached this service.
  **Authorization is NOT resolved by this change, and OPA is not the gate that decides it.**
  `TransactionResource.initiateTransaction` carries `@RolesAllowed(Roles.OPERATOR)` **as well as**
  `@Authorize(transaction.create)`, and RBAC is the OUTER gate: `AuthorizeInterceptor` is a CDI
  interceptor at `@Priority(Interceptor.Priority.PLATFORM_AFTER + 100)` while Quarkus's
  `@RolesAllowed` check runs at platform-before priority. So a principal RBAC rejects never reaches
  OPA, and no `*_rest_ext.rego` rule could admit one — such a rule would be a grant that can never
  fire. `LedgerResource.postJournal` carries the identical `@RolesAllowed`, so ledger is in the same
  position, not a safer one.
  At the inner layer, measured (not read) against the committed `transaction-opa-bundle` ConfigMap
  with `opa eval`, for `service-account-openbank-services`: `ROLE_OPERATOR` → `allow=true`
  (`reason: matrix-allows`), `ROLE_API` → `allow=false`. The deployed realm template
  (`openbank-infra/gitops/components/keycloak/realm-template.json`) grants that account `ROLE_API`
  **only** — the docker and CI realms also grant `ROLE_OPERATOR` — and this service runs
  `AUTHZ_ENFORCE=true`.
  The live role set is **unresolved**: the `keycloak-realm-drift` job reports template/live parity
  but its own `doesNotVerify` field excludes client-role assignments, which can carry
  `ROLE_OPERATOR` into the token; reading the token needs the client secret, not handled here; and
  the deployed pod's log carries no `transaction.create` traffic at all since its 2026-09-19 start,
  so the cluster neither confirms nor refutes it. Tracked with the affected-caller list in #10404. **Risk class:** transport only — this change adds
  an authenticated path where there was an unreachable one; it grants no action, adds no principal
  and widens no role, and the authorization question above is left open for a human decision rather
  than closed by widening a money-path grant. Rollback: drop the listener env block and
  interest's `TRANSACTION_SERVICE_URL`.

- **2026-09-20** — **New outbound edge: transaction-service → fx-service over fx-service's new
  private-CA mTLS listener** (8443, client auth REQUIRED, TLSv1.3; client cert
  `transaction-internal-tls`, `%prod` TLS bucket `fx-authority`). Without `FX_SERVICE_URL`,
  `FxRateClient` dialled `http://localhost:8119` inside this pod and every cross-currency rate
  lookup was a connection refused. Unlike the inbound entry above, this edge IS authorized today:
  `fx_rest_ext.rego`'s `service-fx-shared-client-m2m` is identity-gated with no role predicate, so
  `fx.read` resolves `allow=true` for `service-account-openbank-services` under the deployed
  realm's `ROLE_API`, measured against the committed `fx-opa-bundle` with `opa eval`.
  **This pod now mounts two distinct private-CA secrets and they must not be confused:**
  `transaction-service-internal-tls` is the SERVER certificate for its own 8443 listener, mounted
  at `/mnt/internal-tls`; `transaction-internal-tls` is the CLIENT identity for calling fx-service,
  mounted at `/mnt/fx-tls`. Presenting the server cert as a client identity would be a silent
  misconfiguration — both paths exist and both files parse — so `FxClientProdTlsWiringTest` asserts
  the `fx-authority` bucket never references the server mount. **Risk class:** read-only outbound
  edge; no new action, principal or role. Rollback: drop `FX_SERVICE_URL`, the `/mnt/fx-tls` mount
  and the `fx-authority` bucket.
- **2026-09-21** — **Per-service machine identities on the initiation path (#10486 batch 1).** `initiateTransaction`'s RBAC widens from `ROLE_OPERATOR` to `ROLE_API, ROLE_OPERATOR` (RBAC runs before OPA, so no rego rule could admit a ROLE_API-only caller otherwise). The transaction REST extension moves from an inline heredoc in `gen-transaction-opa-bundle.sh` to `transaction_rest_ext.rego` (bundle byte-identical before the rule change) so a unit suite runs in CI, and gains five identity rules: account, sdd, standing-order and lending get `transaction.create`; sepa-payment gets `transaction.create` + `transaction.reverse`. **STRIDE-E:** every ROLE_API holder now reaches OPA for `transaction.create`; OPA is the whole control for them and it is identity-gated — `transaction_rest_ext_test.rego` proves another ROLE_API service account and a no-role principal are DENIED, each identity is denied every action it was not granted, and no identity rule admits another principal. The operator path (`operator-transaction-write`) is untouched, so the shared client keeps working until #10486's final step. Rollback: revert the commit together with the callers.
- **2026-09-21** — **Batch 2 of #10486, both directions.** **Inbound:** four more identity rules on `transaction.create` in `transaction_rest_ext.rego` — `service-domestic-payment-transaction-create`, `service-sepa-instant-transaction-create`, `service-swift-transaction-create`, `service-interest-transaction-create` — each gated on `input.principal.id` and on that single action; no RBAC change (`initiateTransaction` already admits `ROLE_API` since batch 1). **Outbound:** `LedgerRestClient` and `BalanceCoverRestClient` now mint their bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-transaction` (`ROLE_API` only); ledger-service grants it `ledger.create` + `ledger.reverse` (`service-transaction-ledger-write`) and balance-service `balance.hold` + `balance.holdRelease` (`service-transaction-balance-hold`). The principal holds no grant on transaction-service itself (`test_transaction_service_own_identity_has_no_grant_here`). `FxServiceRestClient` stays on the shared client. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/transaction-service` (`client_secret`), projected by the `transaction-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `ledger.create`, `ledger.reverse`, `balance.hold` and `balance.holdRelease`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-09-21** — **Transaction reads admitted by named machine identity (#10486 batch 5).** `service-party-transaction-read` grants `service-account-openbank-party` (`ROLE_API` only) `transaction.list` for party-service's GDPR Art. 15 aggregation, which used to ride the shared client's `ROLE_OPERATOR`. RBAC already admitted `ROLE_API` on list/search/read, so OPA is the only control against every other `ROLE_API` holder; `transaction_rest_ext_test.rego` asserts another service account and the shared client with `ROLE_API` only are denied list, read and search. Rollback: revert the commit.
- **2026-09-21** — **Three more transaction-read identities (#10486 batch 7).** `service-statement-transaction-search` (statement-service, `transaction.search`), `service-agent-transaction-read` (agent-service, `transaction.list` and `transaction.read`) and `service-mcp-transaction-read` (mcp-service, `transaction.list`), each `ROLE_API` only. The two AI-agent identities get exactly what a charter can reach: `query.ledger.readonly` (compliance-officer, ui-assistant) for agent-service, and `query.transaction.readonly` (mcp-anonymous) for mcp-service. `transaction_rest_ext_test.rego` denies another service account and the shared client every read (negative case run: widening the mcp rule to a prefix turned two tests red). Rollback: revert the commit.

- **2026-09-28** — **`ApprovalEndpointSupport.decide()` now resolves the checker identity lazily,
  after the null-body check (#11047/#11061).** The prior parameter was a bare `SecurityIdentity`,
  which looked like it deferred `checkerId()` resolution past `requireNotNull(request)` but did
  not: Kotlin evaluates a call's argument expressions before the function body runs, so passing a
  caller's `lateinit var identity` as that argument threw UninitializedPropertyAccessException at
  the call site whenever the body was null — before `decide()` ever reached its own null-body
  guard, inverting the documented and tested "null body rejected before any identity is resolved"
  contract (`ApprovalNullBodyTest`, #3029). `decide()` now takes an
  `identityProvider: () -> SecurityIdentity` supplier; this service's call site (stranded on the
  older `support.decide(id, request, identity)` form by #11079 merging just ahead of this fix) is
  migrated to `support.decide(id, request) { identity }`, and the supplier is invoked only after
  `requireNotNull(request)` returns. **Risk class:** none — fixes an incorrect 500
  (uninitialized-property crash) on a malformed request back to the intended 400; no endpoint,
  authorization, self-approval or wire-shape change. Rollback: revert to the eager
  `SecurityIdentity` parameter.

## 2026-10-04 — Staged Envoy Gateway public edge (ADR-0324 Phase 4)

The `payments-api` HTTPRoute stages `/api/v1/transactions` beside the existing nginx
Ingress. The generated `transaction-service-ingress-allow-list` adds
`envoy-gateway-system` on TCP 8102 and keeps ingress-nginx. DNS still targets nginx, so
the staging change admits an internal proxy peer but does not yet switch public traffic.
The service's OIDC, OPA and transaction authorization checks remain the authority.

**D1 residual risk at cutover:** nginx's ten-connections-per-client-IP control has no
Envoy Gateway equivalent. The 20/s per-client request rate, per-backend circuit breaker
and separately staged listener-wide connection limit bound aggregate load, but a client
holding slow connections can take more than ten slots and reduce capacity for other
transaction callers. Verify the listener policy and 401/429 responses on the Gateway
address before DNS moves. Roll back the four `api.open-bank.tech` routes together to
nginx; its Ingress and network allowance remain until Phase 5.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## Global initiation key race (#13231)

A concurrent caller can submit the same key on different booking dates, bypassing
partition-local uniqueness and initiating two money movements. V22 serializes all
inserts through a nonpartitioned registry primary key before workflow execution;
the claim, aggregate and initiated outbox commit or roll back together. Database
triggers cover older application nodes and direct attached-partition writes. Exact
SQLSTATE 23505 plus the registry constraint identifies replay; unrelated database
errors propagate. Replay preserves the existing transaction status (HTTP 201 does
not establish settlement). Registry/row inconsistencies fail closed.

Residual operational controls: historical duplicates block migration and require
owner-led reconciliation without deleting financial history; keep writer and retry
barriers until V22 and its post-checks succeed. A registered `BEFORE_EACH_MIGRATE`
Flyway callback targets only V22 and sets a transaction-local 5s `lock_timeout`,
so contended lock acquisition aborts and rolls back instead of queueing old writes
indefinitely; this does not bound the subsequent historical scan/backfill. The
real-Flyway contention test proves SQLSTATE 55P03, rollback and post-release success,
while the
[V22 maintenance runbook](../runbooks/transaction-v22-global-idempotency-maintenance.md)
records the still-external barrier, reconciliation, window and rollback approvals.
Prepopulated partition attachment needs locked validation and claim backfill. Retain claims through
archival and application rollback. Disabling triggers or removing the registry
requires separate approval and full write/retry quiescence. The existing reversal
pre-action status update is outside this initiation race fix and is not an
all-endpoint exactly-once guarantee.

## Retained Temporal worker versions (ADR-0355)

A mixed unversioned SDK rollout can hand a new history to an old worker that cannot
interpret its SDK flags. Require versioned polling with an immutable identity before
starting a new payment worker, preserve original-history replay, and retain previous
workers independently of HTTP rollout completion. Payment executions are PINNED;
routing rollback affects new starts and does not authorize moving incompatible
histories or resetting completed financial effects.

The sandbox GitOps preparation retains one immutable unversioned SDK 1.25.1 worker
(`sandbox-9e765663`, digest `4098cd84…4305d1`) and adds one versioned SDK 1.40
worker (`sandbox-cb1141ed`, build ID `b776da75…f9c5ae`) while leaving the existing
mixed API/worker Rollout unchanged. A later separately reviewed compatible-v1 change
may introduce the API-only Rollout paused before its first weight change. Both worker Deployments copy the
reviewed API pod environment, secret references, volumes and workload identity.
They add no outbound call, credential, OIDC role, Kafka topic/ACL, event schema
or business listener; existing identity, authorization, TLS/OPA and egress
NetworkPolicies remain the controls for those copied dependencies.

Distinct selectors keep both workers out of API Service endpoints. Their only
worker-specific ingress admits observability to management port 8085. Schedulers
and outbox dispatch/retention are disabled; API replicas remain responsible for
dispatching committed outbox rows. The renderer writes no credentials and applies
no resources. Live routing activation, API promotion, connectivity checks,
management scraping, poller verification and drainage acceptance remain
owner-only; this environment preparation executes none of them.

Residual risk: manually deleting a retained image/Deployment can strand pinned
executions. Require server-side drainage evidence before retirement, retain artifacts
for recovery, and keep changes under the existing two-review money-path process.
No new payment command, retry policy, API contract or schema is introduced.

## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## Synthetic transfer admission (#7284)

Synthetic own-account transfers require a verified edge client and trusted taint on a dedicated route. The route fixes the amount and currency and derives the daily idempotency key. A retry preserves the original transaction and its journal classification.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-22 - Bounded lock wait in partition DDL (follow-up to #17101)

STRIDE-D (availability): partition roll-forward DDL needs ACCESS EXCLUSIVE on `transactions`; with no
`lock_timeout` a long transaction holding any lock on the parent made the DDL queue and every
one of the bookings queue behind it. The DDL now runs under a transaction-local `lock_timeout`
(`openbank.transaction.partition.lock-timeout`, default 5s, must be > 0) and fails instead of waiting. No new
caller, endpoint, data or privilege. Residual risk: a lock held longer than the next tick means
repeated failed passes; no success is recorded, so the existing liveness alert fires. Rollback:
revert the change.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## Account booking projection rollout — #16356

A forged, replayed or conflicting AccountCreated context can attribute a payment to
the wrong company, FOS perimeter or branch. The projection accepts the versioned
booking-context shape and retains its evidence. Conflicting evidence for an existing
account is rejected. The Kafka producer identity and its topic write ACL remain a
trust boundary; payload validation alone does not authenticate the source.

The initial rollout keeps account booking projection and attributed posting disabled.
Before enabling them, verify the trusted admission producer, account/catalog receipt
flow, projection reconciliation and historical backfill. Legacy accounts with unknown
attribution must remain explicit in the source controls.

A stopped consumer must remain observable and recoverable. The changed input channel
declares retry/dead-letter handling with its service topic and write ACL. Recovery
tests cover the Kafka projection; the reporting worker separately verifies the frozen
source digest and replays without querying customer services.

## ADR-0380 B2 — Ledger trusts Transaction as the synthetic-origin relay for branch payments

Ledger grants Transaction's verified service-account client synthetic-origin relay only on `/api/v1/journals/branch-payments/synthetic`. The branch-payment workflow forwards the origin persisted with the payment. The OPA action set and service-wide synthetic allowlist stay unchanged.

**Spoofing / tampering.** A stolen Transaction credential could mark a branch payment synthetic and so
drop it from Ledger's BUSINESS aggregates. The matched resource method checks the verified client, and
the receipt binds the origin so a retry with a different origin conflicts. Residual risk: the credential
remains the control for this route. Rotate it on suspicion. Rollback: removing the matched-method grant
makes the synthetic path refuse the claim.

## ADR-0380 B2: attributed cash and inter-branch clearing

Transaction pins the authoritative account contexts before starting its payment workflow. A known branch cannot be paired with an unknown account or another bank. The same Account response must supply a denomination matching the payment currency for each branch leg: missing or different currency refuses before persistence, including incoming credits that have no source hold. Real HTTP tests prove both refusals leave no transaction or Ledger request. The new Account reader uses the named Transaction M2M client; its OPA grant is read-only and the adapter exposes only the id and booking context. Recovered activities use the stored route. Branch FX and transfers to unattributed legacy/home accounts fail closed pending their own route evidence.

Only the named Transaction principal can call the Ledger branch-payment endpoint. A durable key binds the bank, both account/book legs, dates, currency, amount, actor and synthetic origin. A row lock serialises competing retries; both journals, booked events and receipt commit in one transaction. A failed second book leaves neither money nor receipt. Receipt bindings and final journal ids are immutable. Ledger book registration rejects another bank. Existing journal reversals preserve book provenance; a generic reversal of just one clearing side creates a detectable reconciliation break and is not an approved inter-branch reversal workflow.

Independent reconciliation checks every book and bank, native-currency clearing positions and each payment pair's elimination; opposite corrupt pairs cannot hide in the bank net. Synthetic journals are excluded from BUSINESS controls. Reader/schema deployment precedes writers, no historic attribution is inferred, existing projection and branch launch restrictions remain. Rollback stops new writers and retains contexts, receipts, journals and evidence.

The branch workflow is a new Temporal type: dispatch is asynchronous and recoverable from a persisted pending row. Its holds do not expire during an uncertain posting; hold/post/complete retries remain durable. This deliberately retains the reservation while operational stuck-saga controls report an unresolved operation, rather than returning funds that Ledger may already have booked.

ADR-0380 B2 accounting-capability admission uses the same `BranchPaymentCurrency` contract as Ledger. Valid but unbacked ISO denominations (for example PLN/HUF/CHF) refuse before persistence and before the non-expiring branch reservation. Ledger validates the capability before its receipt transaction and maps the closed capability exhaustively, so extending admission without implementing the posting mapping fails compilation. Real HTTP tests assert refusal, no durable transaction and no hold/Ledger request.

A confirmed `422 INSUFFICIENT_FUNDS` from Balance terminates branch payment cover and durably records the failed transaction. Temporary errors and uncertain outcomes keep retrying the same operation. This prevents a refused payment from settling when money arrives later.

## 2026-12-17 — Retire the redundant NGINX public API ingress path

The public API host is now served only through the shared Envoy Gateway HTTPRoute; this service's NGINX Ingress and its `ingress-nginx` namespace peer in the `transaction-service`-ingress-allow-list NetworkPolicy are removed. This narrows the trust boundary: one fewer namespace can reach the service port, and the Gateway path keeps the same TLS, authentication and OPA authorization controls, which are enforced in the service and not at the edge. No new inbound or outbound call, credential, role, topic or API listener is introduced.

Residual risk: the per-client connection cap that NGINX applied (`limit-connections`) has no Envoy Gateway equivalent, so only the per-client request rate limit remains at the edge. Rollback is a revert of the change, which restores the Ingress and the policy peer; it does not by itself restore DNS.

## Company verification and the factoring projection (#20757)

The additional destination in the factoring egress policy is KYB over TCP 8443. The transaction
peer and its port stay the same. A company lookup or a buyer limit approval must never produce a
customer transaction. A binding to a supplier facility or buyer registration is evidence for display
only. A record-only request still needs the authorised producer and a matching posted journal.
If the company view is empty or unavailable, investigate KYB. Replaying a record-only request
cannot restore that evidence and risks confusing an accounting retry with a staff inquiry.

## 2026-12-18 — Admit the factoring namespace on the network path

The `transaction-service` ingress policy admits the `factoring` namespace on both application ports: the
private-CA mTLS listener (8443) and plain HTTP (8102). The manifest in Git uses 8443; the running sandbox
pods still use 8102. The caller is the sandbox factoring proof of concept `openbank-factoring-service`,
which is in this tree and records transactions without moving balances.

Network access grants no action. The caller must present its own Keycloak identity (`openbank-factoring`), and OPA
decides. `transaction_rest_ext.rego` already grants that identity `transaction.record`. This slice
keeps `openbank-factoring-service` off `rules.yaml: money_path_services`.

Residual risk: the policy admits every pod in that namespace, not only `factoring-service`, and 8102 stays open to it, as
for the other callers. Rollback is a revert.

## 2026-12-18 — Factoring joins the record-only producers (sandbox)

**What changed.** `RecordOnlyProducer.FACTORING` (client `openbank-factoring`, types `CREDIT` and
`DEBIT`), the V30 CHECK that admits it, the OPA producer set, and an ingress peer for the caller's
pods. Transaction's own identity gains `ledger.read` at the Ledger, because the journal
read-back is made with it. Factoring is in this tree as `openbank-factoring-service`.
`gen-network-policies.py` admits the `factoring` namespace from that in-tree workload, and
`OUT_OF_TREE_CALLERS` is empty. The realm template declares its client (`ROLE_API`
only, no interactive login). The workload reads the client secret through
`factoring-service-m2m-oidc` in namespace `factoring`.

| Threat | Scenario | Mitigation / residual |
|---|---|---|
| **S**poofing | Another caller records as factoring | Same two gates as the other producers: `machine_named` in OPA and the verified client id in code. The realm template states the intended client. The in-tree workload reads `OIDC_M2M_CLIENT_SECRET` from `factoring-service-m2m-oidc`. |
| **T**ampering | Factoring records a posting of another producer | The journal's `origin.submitter` must be `service-account-openbank-factoring`; a journal without origin is refused always, unlike interest and billing, whatever `require-journal-origin` says (`RecordOnlyProducer.syntheticOnly`). |
| **T**ampering | Factoring records a real posting | The Ledger must mark the journal synthetic; otherwise a terminal 422 `ledger_mismatch` and nothing is written. |
| **T**ampering | Factoring records against an account outside its use | `openbank.transaction.record-only.factoring-bindings` is a closed set of (account, type) pairs, checked before the ledger is read: `CREDIT` on the synthetic seller account, `DEBIT` on the synthetic debtor account. Without a pair, or with one malformed pair, every new factoring record gets a retryable 503 (`producer_not_configured`), nothing is written, and the other producers go on; with valid pairs any other pair is a terminal 422 `type_not_allowed`. The pairs are configuration in `payments-services.yaml`, reviewed in Git (`RecordOnlyTransactionJournalOriginTest`). |
| **T**ampering | A pair is removed from the bindings after records were made with it | The bindings decide about new records only. An identical replay by factoring still returns the existing record and writes nothing, also with a missing or malformed setting; different facts under the same id are 409. A journal that was posted before the change and is not recorded yet is a terminal 422, so a pair is removed or changed only while no factoring accounting work is pending (Operations page). |
| **T**ampering | The label contradicts the direction (`CREDIT` on a debit line) | For factoring `type` must equal `side`, else a terminal 422 `type_not_allowed`; `side` is then verified against the journal line. |
| **T**ampering | The other lines of the journal | Out of scope here. This service checks the customer-pocket line only: a real journal also has general-ledger lines, which the Ledger owns. Rules for them belong to the account binding that follows in ledger-service. |
| **R**epudiation | Factoring facts pass for real customer money movements | The row and its event take the synthetic marker from the Ledger, never from the request, and a factoring row is always synthetic. |
| **E**oP | The network peer opens more than it needs | The peer is the `factoring` namespace, on 8102 and 8443. Authorization stays per operation. |
| **D**enial of service | A binary that predates `FACTORING` reads such a row | It refuses the unknown producer (`strictPersisted`), so reads that include the row fail. Every transaction-service pod must run this change wherever such rows can exist; do not roll back to an image without it. V30 is final; its rollback comment does not cover this case. |

## 2026-12-22 — A credit follows the account's published standing (#19363)

- **Decision:** booking honors account-service standing. `ACTIVE` and `DORMANT` may be credited. `CLOSED`, `FROZEN` and `PENDING_ACTIVATION` may not, and neither may an account whose restriction sets `mayCredit` false. Frozen incoming money is not accepted and held: the published contract already says `mayCredit: false`.
- **Tampering:** before this, initiate read only booking context, so a credit to a closed account could be booked and the customer could not use the money. Initiate now refuses that credit with `422` `TARGET_ACCOUNT_NOT_CREDITABLE` before persistence. A reverse reads the refund account before the original is marked `REVERSED`, so a known refusal cannot leave the original reversed and unrefunded. A branch reverse refuses a refund account whose standing is known to deny the credit.
- **Denial of service:** unreadable or missing standing is `503`, not a permanent closed-account refusal, so an account-service outage does not strand a credit as if the account were closed.
- **Residual:** there is no inbound external-credit intake yet (ADR-0374). When one is added it must return a payment whose target cannot be credited, not retry the `422`. Rails that submit to a scheme before booking must reject an uncreditable in-house payee before submission; domestic-payment does that for `mayCredit: false`. A branch reverse still follows the committed route when current standing cannot be read, so an account-service outage does not strand that refund.

## 2026-12-24 — Four-eyes enforcement flipped on (#15748)

`AUTHZ_FOUR_EYES_ENFORCE=true` now ships on ALL THREE workloads running the openbank-transaction-service image — the API Rollout (`openbank-infra/gitops/components/payments/payments-services.yaml`) and both Temporal worker Deployments (`transaction-temporal-workers.yaml`: legacy + versioned) — and the service's `four_eyes_enforcement.allowlist` waiver is deleted from rules.yaml (fleet burn-down 22 → 19). The gate `four-eyes-enforce-deployed` (`check-four-eyes-enforce.py`) requires the env on EVERY workload running the image; a flip on the Rollout alone fails it (falsification-verified in the PR). The workers run the same binary as the API tier, so they carry the same authz configuration even though the four-eyes interceptor fires on the HTTP path.

A human caller's `transaction.reverse` / `transaction.sweep` request now PARKS: the `AuthorizeInterceptor` answers 202 with an approvalId against a durable `RedisApprovalStore` record (the shared payments Redis); the call executes only after a DIFFERENT operator decides it (`PATCH /api/v1/transactions/approvals/{id}`) and the maker retries the byte-identical request with `X-Approval-Id` — one-time use (`markExecuted`; a replay of a consumed approval is refused) and fingerprint-bound (a tampered body re-parks as a fresh 202). Self-approval is refused in the store itself (`SelfApprovalNotAllowedException` → 403, the shared libs-runtime mapper).

**The checker door landed with the flip (it had to):** `transaction.approval.decide` had NO rego allow anywhere before #15748 PR-1 — eval-DENIED for human operators while `AUTHZ_ENFORCE=true`, so flipping without it would have parked makers at 202 and 403'd every checker (a jam, worse than the status quo). The PR adds `operator-transaction-approval-decide` (`transaction_rest_ext.rego`: HUMAN + ROLE_OPERATOR/ROLE_ADMIN + not-machine, exact action; the settlement pattern) and PROHIBITS `transaction.approval.decide`/`transaction.approval.read` for machine principals — the prohibition is checked at the allow head and beats every reason including a future `role_action_matrix` grant (AZ-02/AZ-03). Eval matrix in the PR: human decide ALLOW, shared-client decide DENY, edge decide DENY, machine queue-read DENY, human queue-read ALLOW (`operator-read-any`).

**Machine exemption (rules.yaml `four_eyes.exemptions`):** `transaction.reverse` is exempted for `service-account-openbank-sepa-payment` ONLY — the action's single identity-scoped machine door (`service-sepa-payment-transaction-write`), a NAMED single-purpose client, not the shared `openbank-services` client. This flip therefore adds NO shared-client residual risk (unlike balance/consent in the same PR). The shared client's role-admitted reverse path (`operator-transaction-write`) stays FLAGGED — such a call parks like any human one (eval-pinned); nobody operates that path as automation today. `transaction.sweep` is human-only (`operator-transaction-sweep`) and needs no exemption: sweeps now park and are released through the decide door.

**Rollback:** set `AUTHZ_FOUR_EYES_ENFORCE=false` (or remove the env — code default `false`, ADR-0155) on all THREE workloads; flagged calls execute without parking again and pending approvals expire (TTL-bounded).

## 2026-12-24 — psd2-service searches transactions for AIS (#15016)

A new named reader, `service-account-openbank-psd2` (`ROLE_API` only), gets `transaction.search` and nothing else; `transaction_rest_ext_test.rego` checks that it cannot read by id, list, initiate, reverse or record. The network allow-list admits the `psd2` namespace. **Information disclosure:** the search accepts more filters than an account id, and OPA does not see them. psd2-service always sends one account id, taken from an account it has already matched to the consent, and its contract test pins that query. The residual is a compromised psd2-service, which could search more widely but could not move money.

## 2026-12-24 — Refund of an unauthorised payment (#15759)

New Kafka trust boundary: `openbank.dispute.events` (written by dispute-service, ACL) asks for a refund, and `openbank.transactions.dispute-refund.outcome` reports what happened. The refund is an ordinary posting of this service, not a record-only one (ADR-0392).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S/E** | dispute-service, or whoever writes its topic, orders a payment to any account | The request can only return an existing payment: account, currency and amount are compared with the booked transaction, which must be a completed customer payment. Two different people must be named. Nothing in the event can choose another payee |
| **T** | A redelivered event, two disputes, a refund and a reversal, or a manual payment return the same money twice | The dispute id is the primary key, a partial unique index allows one live claim per payment (partial refunds and manual payments included), and the original is locked while the claim is decided. A reversal of a refunded payment is refused, also when it read the payment before the refund |
| **T** | A crash between two steps pays twice or not at all | Each step is one database transaction guarded by the row status. The workflow id and the ledger key derive from the refund transaction |
| **T** | A customer disputes a transfer to their own other account and gets the money twice | When both accounts have the same owner the refund goes to staff (`OWN_ACCOUNT_TRANSFER`), also while the switch is off |
| **T** | A corrected request replaces one that is being paid | Only a `REFUSED` row is decided again, and only by a higher attempt for the same payment, account and due date. In any other state a higher attempt is answered (`MANUAL_DUE` or `REFUSED`) and never booked, because the earlier one may already be paid |
| **D** | The ledger refuses the posting for good and the refund waits for ever | A 400, 404, 409 or 422 ends the workflow and hands the refund to staff, after the ledger confirmed that it holds no journal for it |
| **R** | Nobody can say why money moved | The row keeps both people, the due date and the reason; the refund names the original payment |
| **D** | An unreadable event stops the channel | It is dead-lettered on `openbank.dlq.transaction-service.dispute-refund-requests-in`; the deadline alert of dispute-service still sees the refund as late |

- **Ledger calls:** one posting attempt is one call of at most 2 s, which is not retried inside the attempt. For an account in branch mode the call is retried up to three times, so up to four calls, about 10 s together. The workflow repeats the attempt under the same key.
- **Switch:** `DISPUTE_REFUND_BOOKING_ENABLED`, default off. While it is off, requests are stored and handed to staff; no money moves and nothing waits to be paid later.
- **Closed account:** the refund is handed to staff (`MANUAL_DUE`), and the payment stays claimed.
- **Residual:** the topic ACL is the only proof that dispute-service wrote the event. The refund debits the same clearing account as a reversal; there is no separate loss account yet. A scheme return that arrives after a refund needs manual settlement.
- **Rollback:** switch off, then redeploy the previous image. Keep `dispute_refunds`.

## 2026-12-25 — The account list follows its cursor (#20454)

- **Decision:** `GET /api/v1/transactions` pages by (`initiatedAt`, id), newest first. No new route, role, field or migration.
- **Information disclosure:** the cursor is client input that names a transaction. The cursor row is read with the same account filter as the page, so a cursor of another account is refused with the same `400` as one that does not exist, and the page itself is always filtered by `accountId`. Who may ask for an account is decided by the caller and `@Authorize`, as before.
- **Denial of service:** a further page costs one additional lookup by id. The page query reads at most `limit + 1` rows, with `limit` capped at 200 and refused below 1, and its time bound can use the index on `initiated_at`.

## 2026-12-31 — A payment whose ledger answer was lost

- **Tampering / repudiation:** the ledger could commit a journal while every answer to the posting attempts was lost. The workflow then released the hold and recorded `FAILED` although the money had moved, and the customer could pay again. After a failed posting the workflow now asks the ledger for the journals of the transaction (`GET /api/v1/journals/transaction/{id}`, an existing call under the existing `ledger.read` grant) and acts on the answer.
- **Decision — complete, not reverse:** a standing journal completes the payment. The ledger is the golden source (ADR-0039), the customer asked for this payment, and only the answer was lost. Branch payments (retried until the ledger answers) and dispute refunds (a found journal counts as posted) already end the same way. An automatic reversal would add a second money movement that can itself lose its answer. The former `reverseJournal` branch in the workflow could never run and is removed.
- **A reversed journal** fails the payment and releases the hold. The ledger stores a reversal as a second `POSTED` entry of the same transaction, so a `REVERSED` original decides first.
- **Unknown stays unknown:** if the ledger cannot be asked, or answers with an unknown journal status or a foreign transaction, the question is retried without a limit. The payment stays `PENDING`, is counted by `openbank.transaction.sagas.stuck` after five minutes, and is never failed or unwound on a guess.
- **Denial of service:** a payment can now stay open as long as a ledger outage lasts. A request waits at most 60 seconds for its workflow, without holding a thread, and then answers with the stored `PENDING` row; a replay of the key returns the later outcome. Rails settle only on `COMPLETED`.
- **Residual:** an empty answer is accepted when it is repeated after 30 seconds. The ledger sets no upper bound on a posting in flight, which can wait for a lock, so a commit later than that would still be missed: `FAILED` with a standing journal stays possible, only much rarer. Closing this needs a bound on the posting transaction in the ledger (#20907).
- **Residual:** the posting activity is limited only as a whole (10 minutes). An attempt that hangs before its ledger call, for example on the database, is not stopped when that time ends, and can still post after the ledger answered twice that there is no journal. A limit inside the ledger does not cover this. It needs a limit on one attempt in this service (#20921).
- **Residual:** an ordinary hold expires after 25 minutes. If a committed journal is projected later than that, the customer can spend the money once more before the balance drops. Before this change the hold was released at once.
- **Cost:** a payment the ledger refuses for good fails about 30 seconds later than before, because an earlier attempt may have landed and the empty answer has to be repeated.
- **Residual:** a lost answer to `placeHold` leaves the hold in place; the workflow does not know its id. No money moves. Releasing expired holds is tracked in #19254.
- **Rollout:** running payments keep the behavior of the worker version they are pinned to (ADR-0355), and `Workflow.getVersion` keeps older histories replayable. The change takes effect only when new payments are routed to a worker built from it.
