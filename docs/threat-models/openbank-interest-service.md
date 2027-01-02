<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-interest-service

- **Date:** 2026-07-18
- **Status:** Lightweight STRIDE (ADR-0030 D2). **Money-path** (capitalization + write-off GL journals, withholding-tax remittance).
- **Purpose:** Interest accrual, capitalization, and withholding-tax remittance for customer accounts.

## 1. Scope & purpose

The interest service accrues interest on eligible accounts, capitalizes it into the customer's
balance (`capitalize()`), posts the corresponding write-off/capitalization journals to the ledger,
and remits withholding tax on interest paid to the tax authority. Both capitalization and
withholding-tax remittance move real value: capitalization credits the customer's balance via a
ledger posting, and remittance debits an amount owed to the state (#999). This is a direct
money-path service, not adjacent.

## 2. Data flow (DFD)

```
[Scheduler / Admin-UI] --HTTPS/internal--> [openbank-interest-service]
                                                |
                     account lookup        ---|---> [account-service] (AccountDirectoryAdapter)
                     account detail (party) ---|---> [account-service] (AccountServiceClient.getAccount)
                     party record + AML     ---|---> [party-service] (PartyServiceClient, PartyTaxProfileProvider)
                     published rate snapshot ---|---> [product-catalog] (immutable revision lookup)
                     capitalization journal ---|---> [ledger-service] (RestLedgerPostingAdapter, CapitalizationJournalFactory)
                     debit remittance       ---|---> [transaction-service] (TransactionServiceClient)
                     settlement ack         <---|--- [Kafka: withholding-remittance-settlement]
                     outbox events          ---|---> [Kafka: interest.capitalized, interest.withholding.remitted]
```

- **External entities:** scheduler (internal trigger, no external caller), admin-UI (ROLE_OPERATOR/ADMIN for read/ops endpoints).
- **Trust boundaries:** service → ledger-service (mTLS + OIDC, fail-closed via `LedgerCallGuard`); service → transaction-service (mTLS + OIDC); service → product-catalog (OIDC, immutable published-revision lookup only); service → account-service (OIDC M2M, read-only account detail for tax-profile resolution); service → party-service (private-CA mTLS 8443 + OIDC M2M, read-only: party record + declared residency countries, `party.amlProfile.read` only, identity-pinned in `party_rest_ext.rego`); service → Kafka (mTLS, consumer/producer ACLs).
- **Assets:** accrued/capitalized interest amounts, withholding tax rate and remittance amounts, account balances (indirectly, via the ledger postings this service issues).

## 3. Authn/Authz

- Operator-facing REST endpoints: `@RolesAllowed` (ROLE_OPERATOR/ADMIN).
- Capitalization and remittance runs are triggered internally (scheduled job), not by an external caller — no unauthenticated inbound trigger surface.
- Calls to `ledger-service` and `transaction-service` are service-to-service (OIDC client credentials, OPA policy, four-eyes verbs per `rules.yaml`).
- OPA enforcement is a property of the **service**, not of a manifest: `authz.enforce` defaults to
  `${AUTHZ_ENFORCE:true}` in `application.yaml` (#3679). The `%test` profile is the single
  documented exception — no OPA sidecar runs in the test JVM, and the interceptor fails closed
  (503) on an unreachable PDP.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Rogue caller triggers capitalization or remittance for an arbitrary account | Internal scheduler trigger only; `@RolesAllowed` gate on any manual/admin trigger endpoint; OIDC service identity on downstream calls |
| **T**ampering | Alter capitalized amount or withholding rate in flight | TLS in transit; journal amounts derived server-side from `WithholdingTaxPolicy`/`WithholdingRemittancePolicy`, never accepted as caller input; idempotency key on ledger posting |
| **R**epudiation | Dispute over whether interest was capitalized or tax remitted for a period | AuditEvent per capitalization/remittance action; outbox event (`interest.capitalized`, `interest.withholding.remitted`) is the durable record; ledger journal itself is the authoritative, immutable trail |
| **I**nfo disclosure | Expose per-account interest/withholding amounts via error bodies or metrics | Error bodies carry codes only; metrics are low-cardinality (no account-id/amount labels, ADR-0077/0079) |
| **D**oS | Flood the manual capitalization/remittance trigger, or replay settlement events | `@RolesAllowed` gate on manual triggers; idempotency key on both the ledger posting and the transaction-service debit guards duplicate runs |
| **E**oP | Use the withholding remittance path to move funds unrelated to actual accrued tax | Remittance amount computed solely from `WithholdingRemittancePolicy` against the service's own accrual ledger, not from caller-supplied input; downstream `transaction-service` is the authoritative amount boundary |
| **T**ampering | A catalog change makes historical or future accruals use an unintended rate | Consume only a maker-checker-published immutable revision; persist its content hash, effective interval and source revision locally; never resolve the latest catalog document during accrual; reject unsupported tiered profiles until their calculation is explicitly implemented |
| **T**ampering / **I**nfo disclosure | A forged or eavesdropped tax-profile resolution steers withholding to a wrong rate, or residency/TIN data leaks beyond its purpose | The profile is resolved server-side (`PartyTaxProfileProvider`) over OIDC M2M from party-service read-only endpoints — never from caller input; the consumer DTO has no `tin` field, so TINs on the wire are never deserialized or persisted (GDPR minimization, ADR-0339 A); any resolution failure (party-service down, undeclared profile) fails safe to the statutory default with a metric, never to a zero or guessed rate; the claim-time snapshot (V13) replays on retry, so a mid-flight profile change cannot diverge the withholding row from the replayed GL journal |
| **T**ampering / **I**nfo disclosure | The ADR-0352 product-IR **shadow** comparator is used to influence money, or as a channel that leaks per-account amounts | Shadow only: `openbank.interest.product-ir.decision-mode` accepts `shadow` alone and any other value fails the boot (`ProductIrModeGuard`). The comparator never posts, never calls the ledger, and never runs inside the accrual or capitalisation transaction: it enqueues committed rows afterwards, so it can neither change nor roll back a posting. The IR is evaluated only after `PinnedRevisionLoader` verifies the publish-path signature over the canonical hash; with verification `disabled` (the default) nothing is compared and that is counted (`verification_disabled`), never read as agreement. HMAC verification is refused in a production launch. The catalog is read once per revision into an immutable local copy (trigger-protected), off the posting path. Metric labels are `consumer`, `product`, `rule_id` and a closed `reason` set only; no account id or amount is a tag. Per-row amounts stay in the service's own database (`interest_product_shadow_input`), which already holds them in `interest_accruals` |

## 5. Residual risks / assumptions

- **Withholding-tax remittance to the tax authority is not yet wired to an external filing system** (#999 tracks actual remittance-to-authority; today the debit lands in an internal remittance-holding account). The money-path risk this threat model covers is the *internal* debit/capitalization flow, which is live.
- Catalog-projected rate snapshots are an additional inbound reference-data boundary. A missing, malformed, stale or unsupported snapshot must prevent accrual for its affected product/currency; it must never fall back to a different current rate.
- **First catalog pin and accrual atomicity.** The first catalog revision pin must not survive an unsuccessful accrual write. One accrual unit of work covers the natural-key replay lookup, rate and pin resolution, and accrual persistence; nested pin writes share that transaction, and a failed unique-key insert rolls back before the service reads the winner. Account-specific override precedence, lifetime pin selection and the V19/V20 backfill are unchanged. A native regression injects an accrual INSERT failure for one synthetic account and requires both the pin and the accrual to stay absent; once a newer revision arrives, the identical request must pin that revision. It runs in CI with the rest of the native suite.
- **Currency-constrained accrual versus currency-agnostic reads.** The two lookups use explicit query branches that keep the account-override over product-default precedence and the effective-date order. A native regression places a newer USD rate beside EUR terms: the unrestricted read must choose USD, while an EUR accrual must keep the EUR config and rate, which separates a working filter from a change that merely avoids a database error.
- **An unresolvable pin holds the day; it never accrues at a guessed rate.** If a pin row exists but its revision has no cached rate config, or an account has catalog accrual history but no pin, the account accrues nothing and counts as FAILED. The accrual run is then incomplete, the close-job record is REFUSED, and the ledger holds the accounting day instead of closing it without that interest. The counters `openbank.interest.accrual.catalog.revision.unresolved` and `...rate.unpinned` count each such account once, and the `InterestAccrualCatalogRevisionUnresolved` alert fires on the first. No catalog-sync activation, migration delivery or deployment is authorized by this document.
- **The product-IR shadow is evidence, not authority (ADR-0352 phase 3).** Withholding tax, VARIABLE (index + spread) rates, multi-band tiers (the legacy path applies one rate to the whole balance) and operator overrides are not expressed in IR v1 or not compared; the switch to IR is out of scope until zero divergence across a full monthly cadence at the scale-6 accrual and the currency-scale capitalisation, and until withholding has an IR construct or stays outside the IR by decision.
- **Settlement ack consumer** (`WithholdingRemittanceSettlementConsumer`) trusts the Kafka topic's mTLS/ACL boundary as its authentication; no additional payload-level signature.

### Synthetic capitalization recovery (ADR-0392)

Interest persists the verified synthetic classification on a capitalization claim at creation.
The recovery scheduler uses that persisted classification when it has no originating request
context. A retry with a conflicting classification fails before posting. Legacy claims with
unknown classification require reconciliation before automatic recovery.

A synthetic claim uses the named Ledger synthetic write route and requires an explicit synthetic
acknowledgement. Roll out claim persistence and recovery to all Interest replicas before allowing
the scoped synthetic Ledger writer. Quiesce and reconcile unresolved claims before changing
either trust or recovery configuration. The record-only function remains gated by its existing
feature setting.

## 6. Change log

- **2027-01-02** — **Two ways to lose a catalog rate are closed (#21211).** The snapshot boundary also accepts a
  SUPERSEDED revision, for the interval it still carries: publishing a successor supersedes its
  predecessor at once, so a rate read after that was dropped and accounts earned nothing until the
  successor started. Such a revision passed the same maker-checker publication and its content is
  immutable; only its end date can be shortened. A rate of 100 or more, or with more than 18 decimal
  places, is now rejected with a durable receipt. Before, the first failed the write and held the
  cursor, and with it every later catalog rate; the second would have been rounded silently.
  **Residual:** a successor that starts within a day also ends its predecessor within a day, and
  interest-service rejects both; the catalog has to refuse such a start. A rejected rate is visible
  only in its receipt and a log line, because the run itself succeeds: the earlier rate, if any,
  stays in force, and an alert is still to be added.
  **Tampering / denial of service:** narrower. No new caller, endpoint, privilege or stored data.
  Rollback: revert; receipts and rates already written stay valid.

- **2026-12-17** — **Received Catalog cursor responses are counted (#8481).**
  The existing authenticated read of `GET /api/v2/events` adds a response observer. It counts
  HTTP `401` and `403` on Interest's existing management metrics endpoint with two fixed
  status values. No bearer, identity, headers, query, response body or document data enters
  the metric. It does not read or change the OIDC client, transport, authorization or cursor
  behavior. Use it as evidence of a received response. Pre-dispatch failures and successful
  synchronization require their own evidence. Roll back by removing the observer and its
  registration. Both status series are registered at startup and read `0` on a cold pod, and the
  events path is matched by suffix so a prefixed base URL is counted; alert on growth, never on
  an absent series.

- **2026-12-17** — **ACTIVE account discovery uses the published cursor fields (#18989).**
  The generated Account client reads `hasNextPage` directly. `AccountDirectoryAdapter` follows
  `nextCursor` when another page is indicated, preventing an accrual sweep from silently stopping
  at the first page. The caller still uses the read-only Account edge and the same machine identity,
  authorization scopes and transport. A failed page read still propagates to the accrual run.

- **2026-12-15** — **Account leg rides the generated account-service client (ADR-0319, #13169).**
  The outbound edges to account-service — `AccountServiceClient` (account detail for tax-profile
  resolution) and `AccountDirectoryAdapter` (ACTIVE listing and balances used by the accrual run) —
  now call through the generated `openbank-client-account` facade instead of hand-written
  DTO-bound clients. The separate party-scoped page belongs to document-service, not this adapter.
  **No new trust boundary:** same account-service base URL, same named oidc-client `ledger`
  (Keycloak `openbank-interest`), same mTLS bucket, same read-only scopes; no new endpoint,
  credential, caller or data category crosses the edge. The provider serialises pagination as
  `hasNextPage`, which the facade maps to the generated/OpenAPI property `hasMore`;
  classification of raw Responses (404-as-answer for the single account read, body-truncation as
  `AccountBodyException`) moved into the shared facade. Failure semantics are unchanged: a balance
  failure still degrades to `null` (counted), a listing failure still propagates, and an unknown
  account still resolves the tax profile to the fail-safe default (ADR-0033 §C). Rollback: revert;
  no schema, ACL or config change.

- **2026-10-24** — **ADR-0352 phase 3, product-IR shadow (shadow only).** New read-only path: a
  scheduler enqueues committed accruals and capitalisations after their transaction and re-decides
  them with the signed IR of the account's pinned revision; new outbound read `GET /api/v2/revisions/{id}`
  (raw JSON) to product-catalog over the existing client and identity; optional OpenBao Transit
  `verify` (default `disabled`). Migration V21 adds the shadow queue and the immutable IR copy table.
  `InterestService` is unchanged and remains the only decision path.

- **2026-10-17** — **Interest is the first day-close participant (ADR-0342, #13167).** New outbound
  edge: `PUT /api/v1/ledger/accounting-days/{date}/participants/interest` to ledger-service, over the
  same base URL, TLS bucket and named oidc-client `ledger` (Keycloak `openbank-interest`) as the
  existing journal POST — no new credential, client or port. New table `interest_close_job_run`
  (V18) recording that the accrual / capitalization job ran for a day; a new hourly
  `InterestCloseParticipationScheduler` folds those rows into the report. **STRIDE-S:** the ledger
  accepts the report only from `service-account-openbank-interest`, so another service cannot report
  for interest and interest cannot report for another participant. **STRIDE-T/R:** the report is
  derived from the service's own persisted runs, never caller input; a due job with no recorded run
  produces NO report, so a failed or late run holds the ledger's close instead of reporting a false
  completion. **STRIDE-D:** a ledger outage only delays the report (re-offered every tick; the day
  waits). A capitalization the ledger refuses with `ACCOUNTING_DAY_CLOSED` is now counted and
  reported `REFUSED` instead of only logged; the claim semantics on a rejected post are unchanged.
  Rollback: revert the application while preserving additive V18 past-run evidence; schema removal needs a separate reviewed retention/rollback plan.

- **2026-10-17** — **`TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; the withholding-remittance debit keeps its fields and `dueDate` is now parsed to a date before sending (a non-ISO date fails in the consumer and is dead-lettered, where transaction-service used to answer 400). A non-2xx answer arrives as an exception: 409 is still treated as an idempotent settle and any other status still throws `WithholdingRemittanceBookingFailedException` for dead-lettering. **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same NAMED oidc-client `ledger` (Keycloak client `openbank-interest`) and the same `SyntheticTaintClientFilter` registration, pinned by the existing `M2mOidcClientIdentityWiringTest`-style wiring assertions and by the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class). What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-14** — **Tax-profile resolution now reads party attributes** (ADR-0339 B, #12811). The
  constant-only tax-profile stub is replaced by `PartyTaxProfileProvider`: account
  detail → owning party → taxpayer type (`INDIVIDUAL` vs legal entities) → declared residency
  countries, over two new read-only OIDC M2M edges (`AccountServiceClient.getAccount`,
  `PartyServiceClient` against party-service, granted `party.amlProfile.read` only by an
  identity-pinned rule in `party_rest_ext.rego`). This moves a trust boundary (new outbound
  edges + `application.yaml` client keys), so it lands here. Mitigations: resolution input is
  never caller-supplied; the consumer DTO carries no `tin` field (the wire has TINs, the service
  never sees them — contract-pinned in the party pact); legal entities resolve without the
  person-only AML-profile call; every failure mode (party-service unreachable, account without
  party, undeclared profile) fails safe to `TaxProfile.FAIL_SAFE_DEFAULT` with a warn log and
  the `openbank.interest.tax_profile_resolution.fail_safe.total` counter — withholding degrades
  to the statutory rate, never blocks an accrual, and never invents a rate. The 2026-07-24
  claim-time snapshot (V13) stops being dormant: a retry now replays the frozen profile instead
  of re-resolving against live party data. treatyRate/nonCooperatingState/exemptCode remain at
  the statutory default until a treaty/exemption source exists. Rollback: revert the commit
  (restores the constant stub; the V13 snapshot columns stay and simply freeze a constant).

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `interest_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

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

- **2026-09-24** — `interest.rate.changed.v1` and index terms (ADR-0314 D5, #10618). Every rate-config write (operator create, operator deactivate, catalog profile applied, catalog supersession cutting `effectiveTo`) now writes an outbox row in the SAME transaction, on the existing `openbank.interest.accrual.event` topic that audit-service already reads: no new topic, ACL, caller, endpoint or privilege. `InterestRateConfig` gains optional `rateIndex` (closed enum) and `spread`, accepted on the existing `POST /rates` under the existing `interest.create` authz; V17 adds the columns plus a CHECK that they appear only as a pair on VARIABLE rates, and the service rejects the same shapes as 400 first. **Tampering:** index terms do not change how accrual computes today — `annualRate` stays the rate applied — so a wrong index can mislead a downstream repricer but cannot move money here. **Info disclosure:** product rate terms, not personal data; the payload's `accountId` is set only for a per-account override and is an opaque id. **Repudiation:** outbox `event_id` plus the audit trail. Rollback: revert; V17 is additive, and dropping both columns is the down-migration.
- **2026-09-21** — Ledger capitalization call: late booking and refusal handling (#10404). A
  capitalization completed after its period end (the recovery sweep) sent `entryDate = periodTo`
  into an accounting day the ledger's day lock (ADR-0207 D3, enforce) had closed, so the ledger
  answered 409 on every attempt. `entryDate` is now `max(periodTo, today in Europe/Prague)` while
  `valueDate` stays `periodTo`. That follows the ledger's own remedy (book late activity forward)
  and does not get around the lock: the ledger still decides whether the day is open. The
  idempotency key and `transactionId` are unchanged and independent of either date, so a replay
  still returns the original journal and never books a second one. `LedgerCallGuard` no longer
  retries a deterministic 4xx (except 408/429) and no longer counts it toward the circuit breaker
  (`LedgerPostingRejectedException`, `abortOn` + `skipOn`). Before this, a single refused request
  held the breaker open and blocked every other capitalization's post, an availability risk to
  the money path. A refused claim is not released. It stays `CAPITALIZING` and is counted on
  `openbank_interest_capitalization_claims_recovery_rejected_total`. There is no new caller,
  endpoint, privilege or data flow, and the service still talks only to the same ledger client
  under the same M2M identity.

- **2026-09-07** — Natural-key idempotency on the creation POSTs (ADR-0291, burn-down #8351).
  `accrue` and `rates` gained check-first replay on their natural keys (accrual: V12's
  `(account, date, product, currency)`; rate config: `(product, account, currency,
  effectiveFrom)`), each with the unique constraint as race backstop and a constraint-name-scoped
  recovery that re-reads the winner's row. No new endpoint, caller, privilege or control bypass:
  the change only converts a retry's 500-on-constraint into a replay of the original row, and a
  retry's duplicate-active-config into a no-op. The trust boundaries are unchanged.
- **2026-09-03** — Four-eyes assessment (#8359, ADR-0034 D-criteria as applied in the #938 sweep).
  Per-verb caller audit: **`interest.create` and `interest.trigger` are now four-eyes-gated** via
  `rules.yaml: four_eyes.actions`. `interest.create` bundles every operator write on the money path
  (manual accrue, capitalize → real GL journals, rate-config create → shapes all future accrual
  amounts, withholding remittance assemble → triggers the real cash leg to the finanční úřad);
  `interest.trigger` (accrueAll) is the manual mass accrual. Both caller sets are human-only, twice
  over: `operator-interest-write` excludes `service-account-*` and the `interest_rest_ext.rego`
  prohibition vetoes the write set for any service account at the allow head; the fleet audit found
  no M2M writer (agent-service's client is read-only). The accrual/capitalization schedulers and the
  remittance settlement consumer call the use cases in-process, so the HTTP-layer gate can never
  pause automation. **`interest.delete` (deactivateRateConfig) NOT gated:** it stops future accrual
  — reduces money movement (standing-order pause/cancel precedent). `interest.read/list` are reads.
  Four-eyes enforcement itself remains off fleet-wide (`authz.four-eyes.enforce`, ADR-0155) — the
  wiring sets the decision flag, nothing pauses yet.

- **2026-09-03** — `authz.enforce` now defaults to **true** in `application.yaml` (#3679). Until
  now it read `${AUTHZ_ENFORCE:false}`, so enforcement was a property of one gitops manifest
  rather than of the service: the deployed Rollout sets the variable to `"true"` (since #3695), so
  the cluster was enforcing, but **any environment that does not set the variable ran this
  money-path service in advisory mode** — a new cluster, a local run, an ad-hoc container, a
  restored namespace. In advisory mode `AuthorizeInterceptor` evaluates every `@Authorize`
  decision, logs the deny at WARN and lets the request through, so the failure is silent: the
  `prohibition` on service-account writes recorded in the 2026-08-03 entry below is **inert** in
  any such environment, and so is every other reason in the bundle. This closes that gap at the
  source. **No new caller, endpoint, network edge or grant** — the change can only ever move a
  request from allowed-while-denied to denied. Grantability was measured before flipping, since
  enforcing an action that no reason grants turns it into a 403: all five gated actions
  (`interest.create/.trigger/.delete/.read/.list`) were evaluated with `opa eval` against the
  deployed bundle ConfigMap, each probe carrying a must-DENY and a must-ALLOW control, and every
  one resolves `allow=true` for at least one real principal. `four_eyes_required` is false for all
  five. Residual: an operator running this service with no OPA sidecar reachable now gets 503
  rather than an unauthorized success — the intended fail-closed direction, but it makes a missing
  sidecar a hard outage instead of a silent control bypass. Rollback: set `AUTHZ_ENFORCE=false` in
  the environment, which needs no code change.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-20** — Added catalog fixed-rate snapshot boundary. Only immutable maker-checker-published
  revisions with a content hash and UTC-day-aligned effective interval can materialize a local rate.
  Unsupported or malformed profiles are durably rejected; catalog outages do not advance the cursor.

- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `productId` on capitalize and effectiveRate — #3104's own reproduction case. Both handlers are non-suspend, so `POST /api/v1/interest/capitalize/{accountId}` without `?productId=` threw at the method boundary and rendered 500 before any authorization-independent work ran. No fund movement is reachable without the parameter in either the old or the new behaviour — the change is purely which status the rejected request carries, and 5xx here also burnt this service's SLO error budget. No new caller or boundary. Rollback: revert.
- **2026-08-03** — Prohibit service-account principals from interest writes (#3679 follow-up). The
  `#3695` `AUTHZ_ENFORCE=true` flip exposed a trust-boundary widening the ext file itself did not
  document: `operator-interest-write` was role-only, and the `rules.yaml` `role_action_matrix`
  grants `interest.create/trigger/delete` to `ROLE_OPERATOR`. Two realm service accounts carry
  that role — `service-account-openbank-edge` (customer-reachable via the edge namespace on 8125)
  and `service-account-openbank-services` (shared backend client) — so both could reach these
  writes via `matrix-allows`, even had the ext rule excluded them. Interest is money-path (posts
  real GL journals, #1478) and the writes are bank-side actions invoked by admin-ui operators
  only (fleet caller audit in the ext file). The tightening is two-layered: `operator-interest-
  write` now excludes every `service-account-*` principal (delegation idiom), AND a prohibition
  vetoes the three write actions for any service account at the allow head — so no reason,
  present or future, can admit a backend client to a bank-side write. Reads are untouched (the
  edge legitimately serves customer interest views). Falsified by
  `interest_rest_ext_test.rego` — stripping either layer turns five tests red — and a new
  `opa-policy.yml` step now runs every `*_rest_ext_test.rego` trio in CI, closing an existing
  gap (those tests previously ran only by hand; the same sweep found a stale aml test whose
  header cited a base-less invocation, corrected in this PR). Rollback: revert the ext file to
  the pre-#3679-follow-up shape (role-only `operator-interest-write`, no prohibition, heredoc in
  the generator) — the edge/M2M paths were never used, so revert loses no live caller.
- **2026-07-24** — Freeze the tax profile at claim time (issue #1355). `capitalize()`'s claim froze the
  accrual SET (gross) before the ledger post but re-called `taxProfilePort.resolve(accountId)` fresh on
  every attempt, including retries. The ledger idempotency key is amount-blind, so a retry after a
  crashed post replays the ORIGINAL journal (P1's amounts) while the withholding row was recomputed from
  a freshly-resolved profile (P2 if the account's tax attributes changed in between) — a row-vs-GL
  divergence on the **tax** axis (the same class #1316 fixed for gross). Dormant while the old
  provider returned a constant for every account; made reachable by the 2026-10-14 party-attribute
  resolution above, which is why the snapshot replay is the load-bearing mitigation and the new
  provider resolves once per claim. Fix: the resolved profile is now snapshotted with the claim (V13, five nullable columns
  on `interest_accruals`) and a retry replays it instead of re-resolving; a claim already in flight at
  deploy carries no snapshot and safely falls back to a fresh resolve while resolution is constant. No
  new trust boundary or external caller — an internal correctness hardening of an existing money path;
  a fabricated profile change cannot move money, only make a retry recompute from the frozen inputs.
  Rollback: revert the commit + V13 (reverts to re-resolving on retry, the pre-#1355 behaviour).
- **2026-07-24** — Bind currency to the rate config (issue #1265). Previously nothing tied a currency
  to `InterestRateConfig`, and `interest_accruals.currency` defaulted to `'EUR'` while the seeded
  product is CZK, so an account could accumulate a mixed-currency ACCRUING set (the scheduler reads
  each account's booked-balance currency). `capitalize()` correctly refuses to sum incommensurable
  currencies, but there was **no operator or API path to unwedge the set** — a permanent
  availability/correctness hole on the money path (interest silently never capitalized for that
  account). Fix: `InterestRateConfig` gains a `currency`; `accrue` resolves a rate only in the
  accrual's own currency and fails closed with `RateConfigNotFoundException` (HTTP 422) when the
  account has no rate in that currency; the `interest_accruals` UNIQUE key now includes `currency`
  (V12), so two same-date rows in different currencies can never collapse into one capitalize set.
  The `mixedCurrencyFailure` guard is retained as an unreachable defence-in-depth assertion — the
  last check before a GL journal is posted. No new trust boundary or external caller; the 422 is a
  fail-closed on a config gap, never a fund movement. Rollback: revert the commit + V12 (safe only
  before two currencies coexist for one account/product/date).
- **2026-07-22** — Activate monthly capitalization (issue #999). `capitalizeAll` was a stub returning 0,
  so the already-assessed `capitalize()` money-path (claims accruals, posts a GL journal via
  `LedgerPostingPort`, records withholding) had never run at scale. A new `InterestCapitalizationScheduler`
  now drives it monthly (cron `0 0 2 1 * ?`), over a work-list read from the accrual table
  (`findAccountsWithPendingCapitalization`). No new trust boundary or external caller — this activates
  existing money-path logic on a schedule; per-pair failures are recovered (a wedged account can't stop
  the batch) and each capitalization keeps its existing ledger idempotency key, so a retry is safe. The
  downstream effect is that withholding tax is now actually assembled and remitted (the §38d statutory
  filing owner is decided separately in ADR-0180). Rollback: revert the commit (the scheduler stops).
- **2026-07-18** — Initial lightweight threat model (ADR-0030 D2), added alongside `openbank-interest-service`'s addition to `money_path_services` (#1478).

- **2026-09-20** — **New outbound edge: interest-service → ledger-service over ledger's new
  private-CA mTLS listener** (8443, client auth REQUIRED, TLSv1.3; client cert
  `interest-internal-tls`, `%prod` TLS bucket `ledger-authority`). The ADR-0033 §D capitalization
  credit leg had no `LEDGER_SERVICE_URL` in this service's gitops manifest — the `application.yaml`
  comment already warned that a deployment MUST set it — so `LedgerRestClient` dialled the fallback
  `http://localhost:8101` inside its own pod and every capitalization journal (interest expense /
  deposit-control pocket / withholding-tax payable) was a connection refused. The action
  (`ledger.create`) and the identity (the shared `service-account-openbank-services` bearer) are
  unchanged — `ledger_rest_ext.rego`'s `service-ledger-post` already admits them, so no policy
  change. **Risk class:** integrity/availability of interest capitalization posting (a money-path
  write that has never landed now lands); the new material is a private-CA client key mounted
  read-only from a cert-manager Secret, scoped to this one upstream. No inbound surface, no new
  role, no new data class. The separate `TRANSACTION_SERVICE_URL` gap (the withholding-tax
  remittance leg) is NOT addressed here — it is its own change against transaction-service's own
  listener. Rollback: drop the env var and the `%prod` bucket.

- **2026-09-20** — **New outbound edge: interest-service → transaction-service over
  transaction-service's new private-CA mTLS listener** (8443, client auth REQUIRED, TLSv1.3; the
  existing `interest-internal-tls` client certificate, mounted a second time at
  `/mnt/transaction-tls`, `%prod` TLS bucket `transaction-authority`). One client identity and one
  private CA serve both upstreams; the separate bucket and mount path keep each one naming the
  service it authenticates to. This closes the transport half of the #999 withholding-tax
  remittance leg, whose `TransactionServiceClient` previously dialled `http://localhost:8102`
  inside this pod — `POST /api/v1/transactions` was a connection refused, retried three times and
  dead-lettered, so a due tax remittance never moved money.
  **It does not close the authorization half, and OPA is not the gate that decides it.**
  `POST /api/v1/transactions` carries `@RolesAllowed(Roles.OPERATOR)` as well as
  `@Authorize(transaction.create)`, and RBAC runs first — `AuthorizeInterceptor` is a CDI
  interceptor at `@Priority(PLATFORM_AFTER + 100)` while Quarkus's `@RolesAllowed` check runs at
  platform-before priority — so no rego rule can admit a principal RBAC has already rejected. At
  the inner layer, measured against the committed `transaction-opa-bundle`, the shared
  `service-account-openbank-services` is allowed `transaction.create` with `ROLE_OPERATOR` and
  denied with `ROLE_API`; the deployed realm template grants it `ROLE_API` only, but the
  `keycloak-realm-drift` job's parity finding covers realm roles and explicitly not client-role
  assignments, so the live role set is unresolved. Tracked in #10404. See the matching entry in
  `docs/threat-models/openbank-transaction-service.md`.
  **Risk class:** transport only — no new action, principal or role for this service; the new
  material is the same private-CA client key already mounted for ledger-service, scoped read-only.
  Rollback: drop `TRANSACTION_SERVICE_URL`, the second mount and the `transaction-authority` bucket.
- **2026-09-20** — **New outbound edge: product-catalog over private-CA mTLS (8443).** `CatalogInterestProfileSynchronizer`
  now reaches `product-catalog.accounts.svc:8443` with the client certificate `interest-internal-tls` (the same client
  certificate #10397 introduced, mounted a second time at `/mnt/catalog-tls`)
  (`%prod` TLS bucket `catalog-authority`, TLSv1.3). Previously `PRODUCT_CATALOG_URL` was unset in
  gitops and the client dialled `localhost:8104` inside this pod, so the scheduled catalog snapshot never reached the catalog (#10383).
  The calls are reads of the `/api/v2` catalog surface only; no mutation, no new principal, no money
  movement. **Risk class:** confidentiality and integrity of product/offering data in transit, now
  protected by mutual TLS rather than plaintext. Rollback: drop `PRODUCT_CATALOG_URL` and the
  `catalog-tls` volume.

- **2026-09-20** — **New scheduled job: capitalization-claim recovery** (`recoverStrandedClaims`,
  every 15 min, `openbank.interest.claim-recovery-interval`). It completes capitalization claims a
  previous attempt stranded, at **their own frozen period**, and starts no new capitalization.
  **The defect it closes.** A claim is committed `ACCRUING → CAPITALIZING` in its own transaction
  before the ledger post; if the post fails, the set stays claimed. `capitalize` documents the
  recovery — retry at the claimed period, the ledger collapses the replay — but the only automatic
  caller, `capitalizeAll`, always passes *today*, so a claim frozen for an earlier period took the
  `inFlightClaimFailure` branch on every tick, forever. Sandbox had 124 accruals across 7 pairs
  wedged since 2026-08-01, each tick refusing all 7 and logging `capitalized 0 pair(s)` — which
  reads as "no work to do" (#10404). Interest that had been claimed for credit was never credited.
  **Why completing and not releasing.** Releasing a stale claim back to `ACCRUING` and re-claiming
  under a later period is the obvious "reclaim" shape and is a double-credit: the ledger idempotency
  key is `(account, product, periodTo)`, so a later period mints a new key and books a SECOND
  journal for accruals the first attempt may already have credited. Recovery therefore replays the
  original period, which makes it idempotent by construction — same claimed set, same frozen tax
  profile, same derived gross/net/tax, same key.
  **Risk class:** integrity of interest credit — this *restores* money movement that was stuck
  mid-credit; it does not create a new payment path, principal, role, endpoint or external edge. The
  ledger call is the one `capitalize` already made, under the identity it already used. The new
  exposure is timing: journals that would have waited for the monthly run are now posted within
  15 minutes of a stranded claim being detected. Bounded by construction — the sweep can only touch
  sets a previous attempt already claimed.
  **Observability** (previously log-only, which is why this hid for seven weeks):
  `openbank_interest_capitalization_claims_recovered_total`,
  `openbank_interest_capitalization_claims_recovery_failed_total`, and the gauge
  `openbank_interest_capitalization_claims_outstanding`. Alert on the gauge sustained above zero
  across more than one sweep — recovery is meant to drive it to zero, so a persistent value means
  recovery is failing, not merely that a claim exists. A failed recovery logs at ERROR.
  Rollback: remove `claim-recovery-interval` handling / revert the commit; claims then simply
  remain stranded as before, which is the pre-change behaviour and loses nothing already recovered.
- **2026-09-21** — **Own machine identity for the ledger post (#10486 step 1).** `LedgerRestClient`
  now mints its bearer from the NAMED oidc-client `ledger` (`@OidcClientFilter("ledger")`),
  Keycloak client `openbank-interest`, whose service account holds realm role `ROLE_API` only.
  ledger-service grants that principal exactly `ledger.create` by identity
  (`service-interest-ledger-post`); `ledger.reverse`, `transaction.create` and every other action
  are denied to it (measured with `opa eval` on the ledger and transaction bundles). The other
  rest-clients (transaction remittance, account directory, product-catalog) stay on the shared
  `openbank-services` client until their own edges are migrated — asserted by
  `LedgerOidcClientIdentityWiringTest`. **STRIDE-S:** a new credential. Its secret is created by
  Keycloak in the live realm, stored by the owner at Vault KV `keycloak/interest-service`
  (`client_secret`), projected by the `interest-service-ledger-oidc` ExternalSecret and never
  seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod
  loudly rather than posting with an empty credential. Compromise of this secret reaches
  `ledger.create` only, against the shared secret's 54 money-path writes. **Repudiation improves:**
  ledger's OPA decision reason and principal now name interest-service instead of "some caller on
  the shared client". Rollback: revert the commit (the ledger client returns to the shared token).
- **2026-09-21** — **Remittance leg joins the existing own identity (#10486 batch 2).** `TransactionServiceClient` (the withholding-tax remittance debit, #999) now selects the NAMED oidc-client `ledger` — the same Keycloak client `openbank-interest` (`ROLE_API` only) the capitalization journal already uses — instead of the shared default. transaction-service grants that principal exactly `transaction.create` (`service-interest-transaction-create`). **No new credential, secret, ExternalSecret or env var:** the existing `OIDC_LEDGER_CLIENT_SECRET` is reused, so nothing needs provisioning for this service. The blast radius of the `openbank-interest` secret grows from `ledger.create` to `ledger.create` + `transaction.create`, still far short of the shared secret's 54 money-path writes. `AccountServiceClient` and `ProductCatalogClient` stay on the shared client (asserted by `LedgerOidcClientIdentityWiringTest`). Rollback: revert the commit.
- **2026-09-21** — **Accrual-run account reads move to the service's own machine identity (#10486 batch 5).** `AccountServiceClient` (`GET /api/v1/accounts/active`, `GET /api/v1/accounts/{id}/balance`) now mints its bearer from the NAMED oidc-client `ledger`, Keycloak client `openbank-interest` (`ROLE_API` only), which its ledger and remittance legs already use. account-service grants it `account.list` and `account.read` (`service-interest-account-read`). **STRIDE-S/E:** no new credential; the existing secret now also reaches those two reads. **Repudiation improves:** the reads name this service. Rollback: revert the commit.
- **2026-10-17** — **Catalog sync on by default; accounts pinned to a revision (ADR-0341 step 1b).**
  `interest.catalog-sync.enabled` now defaults true, so published rates reach `interest_rate_configs`
  as a local cache keyed by revision id (`catalog_interest_rate_snapshots`). New table
  `account_rate_revision_pins` (V19) pins an account to the revision it first accrues under; a later
  revision reprices NEW accounts only, so a catalog publish can no longer silently change an existing
  contract's rate (the integrity threat this closes: a maker-checker publish was previously an
  unreviewed repricing of every live account). Catalog-sourced rows are refused by
  `DELETE /api/v1/interest/rates/{id}` (409), so an operator cannot edit an immutable revision's cache.
  An operator's account-specific override still wins, by design, and stays an audited
  `interest.rate.changed` event. **Residual:** pinning happens at first accrual, not account opening
  (account-service carries no revision yet - the last adoption step); an account that opens and
  accrues under revision A before B is effective stays on A. Rollback: set
  `INTEREST_CATALOG_SYNC_ENABLED=false`; V19 is additive and is retained.
- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.
- **2026-10-17** — **Catalog reads move to the service's own machine identity (#8481, ADR-0341 step 1).**
  `ProductCatalogClient` now selects the NAMED oidc-client `ledger` (Keycloak client `openbank-interest`)
  instead of the shared `openbank-services` token, and that client gains the narrow `catalog:read` scope
  (mapped by product-catalog to `CATALOG_SCOPE_READ`). `account_rest_ext.rego` (the bundle product-catalog
  runs, `accounts` namespace) grants `service-account-openbank-interest` exactly `catalog.read` — events,
  revision by id, offering by id — and nothing on `catalog.author`/`catalog.publish`/approvals; the shared
  principal gets no catalog grant. **Risk class:** least privilege improves (a stolen interest credential
  reads published terms, cannot author or publish); a revoked scope fails the sync closed and the cursor
  does not advance. Rollback: remove `catalog:read` from the client and revert the rego rule; the sync
  then idles on 403 (catalog sync stays off by default until the follow-up PR).

- **2026-10-19** — New automatic day-close export boundaries store/report only counts and fixed failure categories, not raw account/product identifiers, exception text or closed-day response bodies. Their aggregate warnings follow the same rule; the newly added account-listing error message omits the throwable. Existing per-account capitalization/recovery logs are outside this correction and are not claimed anonymous. Ledger operator identity/free-text waiver reasons remain intentional audit personal data. Counts, REFUSED/RAN semantics, liveness and the default shadow rollout are unchanged.
- **2026-10-22** — **Unresolvable catalog pin now fails the account and holds the day (ADR-0341/0342).** The per-account handler used to map it to a skip, which left the run complete and let the ledger close the day without that interest. It now returns FAILED, keeps the WARN and the counter (each account counted on exactly one of `revision.unresolved` / `rate.unpinned`), and a new PrometheusRule alerts on it. No new credential, endpoint or data. Rollback: revert the commit.
- **2026-10-23** — **Interest's day-close report is authorized as `ledger.close.participate` (#13167).** The ledger gave the participation PUT its own action (no longer `ledger.create`); `ledger_rest_ext.rego` grants it to `service-account-openbank-interest` for the participant `interest` only. No change in this service: same client, route and identity. Interest keeps `ledger.create` for its journals. Rollback: revert the ledger change.

- **2026-10-24 — Capitalization receipt binding (#13741).** The existing capitalization row now retains the actual journal UUID returned by its ledger posting. The adapter requires `POSTED` plus exact deterministic transaction identity before accepting it; a mismatched or reversed receipt fails instead of binding unrelated evidence. The original posting key, accounting dates, amount calculation, authenticated caller and posting-before-local-commit order are unchanged. No new endpoint, permission or credential is introduced. A null reference remains unknown, including zero postings and historical rows. This is a posting-response link only: it does not authenticate a caller-supplied origin classification or certify complete history. Existing retention/source-erasure policy still applies; no new retention horizon. Rollback reverts receipt propagation while retaining the existing nullable schema field and original idempotent money path.

- **2026-11-07** — **OpenBao TLS leg and dedicated identity for product-IR signing (ADR-0352, #15113).** New transport, no new authority: the OpenBao Transit leg moves from `http://…:8200` (never reachable, the client refuses http) to OpenBao's TLS-only listener `https://openbao.vault.svc:8203`, certificate from ClusterIssuer `openbank-ca`; the client trusts ONLY the PEM CA named by `openbank.interest.product-shadow.verification.openbao.ca-file` (a mounted `ca.crt`), not the JVM's public roots, so a public CA cannot vouch for the OpenBao endpoint (**S/T**, `OpenBaoTransportTrustTest` holds both the accept and the reject case). The workload now runs as a dedicated ServiceAccount `interest/interest-service`, and OpenBao's kubernetes-auth role `interest-ir-verify` binds to that SA and namespace only, 10-minute tokens, policy `product-ir-verify` (`update` on `transit/verify/product-ir-publish`, nothing else) — so another pod in the namespace cannot log in as this service (**E**). The Transit key is ed25519, non-exportable, no plaintext backup, deletion disallowed, and no workload policy can create, rotate or read it (**T/R**). The mode stays `disabled`; enabling it is a separate change. **Residual:** the TLS listener terminates in-pod and OpenBao re-reads its certificate only on restart or SIGHUP, which nothing sends today — `renewBefore 720h` renews the Secret, not the running listener, so a pod that outlives the 90-day certificate serves an expired one; a reload (or an expiry alert on the served certificate) is required before any consumer leaves mode `disabled`; OpenBao does not require a client certificate on 8203 — authentication is the kubernetes-auth token. Rollback: revert; the key is left in place (inert without the roles).

- **2026-11-09 — Durable day-close source evidence (#13167, ADR-0342).**
  `LedgerCloseParticipationClient` transports exercised job names and an opaque stable source-run
  fingerprint alongside the existing daily counts. It keeps the named `ledger` OIDC client
  (`openbank-interest`) and the existing `ledger.close.participate` grant for participant `interest`
  only: no new credential, account-read endpoint or monetary write permission is introduced.
  **Tampering / repudiation:** the source identity derives from persisted job receipts; unchanged
  retransmission must not advance ledger work time, and a reused identity with different content is
  rejected. Missing or refused work remains incomplete. A cron change cannot erase a persisted
  refusal or the evidence of a completed job; it does not act as an operator waiver.
  **Data / availability:** the added values contain fixed job names, aggregate work and opaque
  fingerprints, not account/product identifiers or raw exceptions. The bounded export covers the
  preceding calendar month as well as a longer configured recovery window; unchanged reports are
  deduplicated. Measure scan/delivery cost at production volume and retain shadow/deployment holds
  until a complete representative live month and rollout review. The ledger still independently
  verifies its tie-out and freezes close evidence; this producer cannot authorize enforcement.
  Rollback retains job receipts and ledger evidence and reverts the producer transport while the
  deployment hold and shadow posture remain; never manufacture historical receipts for eligibility.

- **2026-11-09 — Missing-job obligation review correction (#13167).** A missing run cannot be erased by disabling its scheduler after REFUSED: observed `(business_date, job)` obligations are insert-only and retained independently of real run receipts. The observation transaction reads the retained union and all legacy run keys before reporting. It creates no completion, journal, or new authorization. Run completion or an attributable ledger waiver is still required; never infer unobserved historical schedules. Rollback retains both evidence tables. Existing holds and shadow/off defaults remain.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-11 — Product-IR decision mode (ADR-0352 §9 phase 3 switch)

**Tampering / elevation.** `openbank.interest.product-ir.decision-mode` now accepts `ir` beside the
default `shadow`. Under `ir`, for an account pinned to a catalog revision (ADR-0341) and accruing under
that revision's config, the accrual amount and the capitalised gross come from the signature-verified
IR (`InterestIrDecisionService` → `InterestIrDecider`, the same mapping the shadow comparator holds the
legacy path to). No new trust boundary: the same product-catalog read, the same immutable local copy,
the same OpenBao Transit `verify`-only role, now shared through `VerifiedRevisionResolver`. Verification
runs only in the preload (its own scheduler tick, first run at boot, each revision isolated), off the
event loop (`Dispatchers.IO`); the accrual and capitalisation transactions read an already verified,
identity-keyed in-memory IR, so a catalog or OpenBao outage can delay an accrual but cannot change an
amount. **Fail-closed:** a pinned decision the IR cannot make is never decided by the legacy arithmetic
and nothing is posted. **Availability:** the preload preflights every revision with a probe accrual and
capitalisation; a revision the IR cannot decide structurally is recorded as not eligible
(`openbank_interest_product_ir_preload_refusals_total{reason}`). Such deterministic refusals are counted
apart (`irRefused`, distinct from transient failures) and alerted (`InterestProductIrRefused`), and they
DO hold the accounting day: the close evidence reports them as refused (`PRODUCT_IR_REFUSED`) and
liveness records no success, because a refused account accrued nothing and a closed day cannot be
re-posted into. A retry cannot clear such a refusal, so the remediation is operator action: the preload
eligibility probe and the alert fire before the first refused run, the operator sets `decision-mode`
back to `shadow` and re-runs the business date (idempotent per account and day). Transient refusals
(not preloaded, identity mismatch) also hold the day and clear on a re-run.
**Spoofing (product identity):** interest holds no productId-to-productCode mapping, so a revision is
accepted only when its rate config was cached for the product being decided and its product code is
pinned under no other product (`PRODUCT_IR_IDENTITY_MISMATCH` otherwise). Operator overrides, unpinned
accounts, any capitalisation set containing an override accrual, and withholding tax stay legacy. The
boot guard refuses `ir` without verification or without the shadow scheduler. **Rollout:** default
unchanged (`shadow`); `ir` per environment is a separate gitops change gated on ADR-0352 §9/§10 evidence.
**Tampering (retry):** the decided gross is frozen with the capitalisation claim (`claimed_gross_amount`,
V23, nullable, additive) and replayed on retry, so a mode change or refusal between a crashed attempt and
its retry can neither change the amount the ledger idempotently replays nor stall the recovery. Rollback:
set `decision-mode` back to `shadow`; V23 can stay (rollback note in the migration).

## ADR-0392 — Record-only interest transactions

The capitalization commit queues the customer credit together with the ledger receipt. A separate
dispatcher calls transaction-service using the same named OIDC identity as the ledger post.
Transaction-service checks the authenticated producer, original journal, account, side, currency
and net amount before recording a completed transaction. Replays use the journal's deterministic
transaction ID. The endpoint records an existing credit and has no ledger write path.

Timeouts and transient refusals leave the command retryable with bounded backoff. Conflicting
facts reach the outbox DEAD state without retry. A dispatcher outage can delay statement
reconciliation after the ledger has already booked the credit. The outbox failure alert and the
unbacked-postings sweep surface this gap.

Enable `OPENBANK_INTEREST_RECORD_ONLY_ENABLED` only after every
interest dispatcher runs a version that handles this internal command and transaction-service
serves the record-only API with the authenticated synthetic classification preserved from the
ledger read to the transaction and its event. Stop enqueueing and drain outstanding commands
before rolling back to a version that routes all outbox rows to Kafka.

## 2026-12-18 — OpenBao listener certificate reload and TLS on 8200 (#18710 phase 2)

Closes the residual recorded for this service's OpenBao leg: OpenBao re-read its listener certificate only on
restart or SIGHUP, and nothing sent one, so a renewed Secret never reached the running listener. A `tls-reloader`
sidecar in the OpenBao pod now sends SIGHUP when the mounted certificate changes, and a blackbox probe measures
the certificate the listener actually serves on 8200 and 8203, with alerts before expiry, when it falls behind the
Secret, and when the measurement is missing (**D/S**: an expired listener certificate is a total outage of the leg
and would tempt an operator to skip verification). Both listeners now require TLS 1.3 and prefer the hybrid
X25519MLKEM768 group; the former plaintext 8200 listener is TLS as well (**I/T**). No new caller, route, role or
authority; this service's client, CA and port are unchanged. **Residual:** a reloader that stops working is caught
by the served-certificate alerts, not prevented; the operator reload is in runbook 0027. Rollback: revert and
restart the OpenBao pod.

## 2026-12-18 — Product-IR signatures: accept the dual-format key and enforce the ML-DSA-87 half (ADR-0403 D5, #18533)

The product-IR verifier now accepts a configured LIST of classical key ids (`openbank.interest.product-shadow.verification.accepted-key-ids`, default: the single `key-id` as before) and enforces the ML-DSA-87 half of a dual-signed revision through the shared `ConsumerIrSignatureVerifier` (openbank-libs-runtime, reusing product-catalog's `DualIrSignatureVerifier`). The half is stored with the immutable local copy (V25, two nullable columns covered by the existing immutability trigger, pair-or-neither CHECK). No new endpoint, caller, credential or event; the OpenBao role keeps `verify` only (`product-ir-verify` already grants `transit/verify/product-ir-publish-v2`), and the ML-DSA half is verified locally against public keys from configuration (`ml-dsa-trusted-keys`), never fetched from OpenBao or taken from the signature. **Spoofing/Tampering:** a signature under any key id outside the accepted list is invalid; a present ML-DSA half that does not verify under a trusted key is invalid even when the classical half verifies; a half-present pair from the catalog is refused before it is stored. **Downgrade:** a revision signed under a key listed in `dual-required-key-ids` (the fresh v2 key) and missing its ML-DSA half is invalid; a configuration that lists a dual-required key but no trusted ML-DSA key fails verifier construction rather than silently dropping the requirement. Legacy-key revisions stay valid classical-only. Evidence: `IrDualSignatureConsumerTest` (legacy-only, dual valid, tampered half, missing half, unknown key, half-present pair, misconfiguration) and `ConsumerIrSignatureVerifierTest`. **Residual:** until gitops sets the three keys (owner step: it needs the ML-DSA public key read from OpenBao), the service accepts only the legacy key, so product-catalog must not flip to `dual` before every consumer is configured. Rollback: revert the application first; the V25 columns are additive and ignored by earlier binaries.

## 2026-12-18 — Product-IR dual signatures: boot refusal and stored cutover (ADR-0403 D5, #18533)

**Downgrade by configuration.** An accepted key id, `key-id` included, that is neither listed in `dual-required-key-ids` (missing, blank or misspelled) nor declared classical-only in `legacy-key-ids` (default `product-ir-publish`) would let a revision signed under it and stripped of its ML-DSA-87 half verify as classical, with no signal. `IrVerificationKeys` is now a `@Startup` bean that builds the verifier's key set at boot, in every verification and decision mode, and the shared `ConsumerIrSignatureVerifier` refuses such a key, a key that is both, and trusted ML-DSA keys without any dual-required key. **Downgrade after cutover.** Before a revision without a half is verified, the lowest revision number of that product stored with a half (`firstDualRevisionNumber`, column added in V25) is read from the database and seeds the cutover, so a restart or another pod's first dual revision is not forgotten. It is sound because only the exact copy that verified is stored (the loader verifies the copy about to be written, also when the revision is already cached from another answer) and product-catalog numbers an offering's revisions in signing order (one open draft per offering, next number allocated under lock, only a draft is signed). **Residual:** (1) a database that holds no dual revision of a product cannot refuse a later legacy-key revision of it, so a forger holding the legacy key keeps that window until the first dual revision is loaded; removing the legacy key from `accepted-key-ids` closes it once no account is pinned to a legacy revision; (2) the check refuses only numbers GREATER than the first dual one, so that forger can also present a revision under a number at or below it; (3) a revision already verified in a running pod stays cached until restart; (4) the signed identity carries the IR's product code, not the offering, and product-catalog does not enforce one offering per IR product code, so two offerings sharing a code could have a genuine legacy revision refused. That fails closed, never open. (5) returning product-catalog from dual to classical makes every later revision of an already-dual product refused here (availability, documented in the operations page). Evidence: `IrDualSignatureConsumerTest`, `ProductShadowServiceTest`, `RevisionIrCopyMlDsaIT`.

## 2027-01-01 — A zero period without a capitalise rule (ADR-0352, #21046)

**Tampering / false evidence.** A signed revision with no `CAPITALISE_INTEREST` rule posts nothing at
period end. When the claimed set accrued exactly zero, the shadow comparator and the `ir` decision now
hold the capitalisation to zero instead of refusing it. Any other total, down to one unit in the sixth
decimal and of either sign, is still unmapped in the shadow and refused under `ir`, so accrued interest
can never be dropped because the product forgot to say what becomes of it. The preload accepts a
revision without the rule only when its signed rate is FIXED and zero; the rate is read from the
revision, because a probe accrual also rounds a tiny positive rate to zero. Such comparisons carry the
rule label `_no-capitalise-rule`, which no product can use as a rule id, so they can be told apart from
evidence about a real rule. A capitalise rule with a `when` condition is now unmapped and not eligible
for `ir`: a false condition would have posted nothing while the accruals were claimed as capitalised. No new
input, role, network call or stored data.

## 2027-01-01 — IR shapes that would under-pay without a refusal (ADR-0352, #21147)

**Tampering / silent under-payment.** Some signed shapes would have let `decision-mode: ir` pay too
little with no error: an accrue rule whose condition reads something interest does not supply, a
pay-out, fee or second interest rule on the same trigger that changes the amount first, a posting
rounded down to whole units, and the IR v2 `DOWN` rounding, whose remainder interest cannot carry. The
comparator now accepts only the shape the legacy path has: an unconditional accrue or capitalise rule,
alone on its trigger apart from notifications and schedules, at the legacy roundings. Anything else is
unmapped in the shadow, refused under `ir`, and makes the revision not eligible in the preflight. As a
second guard, a capitalisation that the IR answers with zero although the accrued total rounds to money
is refused before the claim. The signed rate and day count must also equal those of the pinned rate
config, checked in the preflight and again at each decision: the catalog does not hold the two together
on every publish path, and under `ir` the shadow would compare the IR with itself. **Detection.** Two new gauges carry only a time and a count: when a preload
last settled every pinned revision and every one a new account can be pinned to, and how many of them are
not eligible. `InterestProductIrRefused` now also
fires on the second one, because a refusal counter that first appears at 1 shows no increase. No new
input, role, network call or stored data.

## 2027-01-01 — Outbound results resume on the caller's context (#21108)

The account-service directory reads, the tax-profile lookup and the ledger capitalization post now deliver their
result on the Vert.x context that subscribed (`resumeOnCallerContext`, `infrastructure/client`). An HTTP error
status from account-service or party-service used to be delivered on a worker thread, so the ADR-0033 §C
fail-safe resolved the default profile and the claim that follows then failed: capitalization stopped (**D**)
for as long as the upstream answered with an error. It now proceeds with the fail-safe withholding, which is the
behaviour the model already assumes; the log line and the fail-safe counter still record it. No new caller,
endpoint, credential, route or data field, and no change to what is posted to the ledger. **Residual:** another
outbound call followed by persistence would need the same treatment; nothing enforces it. Rollback: revert.
