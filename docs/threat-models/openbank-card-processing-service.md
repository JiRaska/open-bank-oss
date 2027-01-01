<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-card-processing-service

- **Date:** 2026-10-03
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). Money-path service from its first commit.
- **Service ADR:** [ADR-0283](../adr/0283-card-platform-scheme-agnostic-capability-ports.md) (card platform — scheme-agnostic capability ports and card-processing as a bounded context)

## 1. Scope & purpose

The card money path: it takes an authorisation from an acquirer, measures what the card has already
spent, asks card-issuance for the decision (ADR-0194 D3), holds the funds an approval implies,
applies clearing presentments against that hold, releases what is never presented, and posts cleared
spend to the books on the `CARD` rail (ADR-0103).

**Not** an issuer-processor: no 3-D Secure ACS, no PIN or HSM operation, no scheme connection. Those
stay behind the processor port (ADR-0283 D2, inherited from the superseded ADR-0190), whose only
binding in this repository is the sandbox acquirer.

**No PAN, no card credential, no CVV** is accepted, stored or logged. A card is referenced by its
card-issuance id. That is a security property, not an implementation detail: it is what keeps this
service outside the cardholder-data environment, and the migration says so where the table is
defined.

## 2. Data flow (DFD)

```
[Acquirer / sandbox]--OIDC-->(POST /api/v1/card-authorizations)-->[card-processing]
                                                                       |
       (1) counted spend  <---------------------------------- [(Postgres: card_authorizations)]
       (2) decision       --OIDC------> [card-issuance  POST /cards/{id}/authorizations]
       (3) shadow score   --OIDC------> [fraud-service  POST /fraud/score]        (verdict ignored)
       (4) on clearing    --OIDC------> [transaction-service POST /transactions]  (rail=CARD)
                                                                       |
                                                            [(card_outbox)]--outbox-->[Kafka]
                                                               card.authorised.v1
                                                               card.declined.v1
                                                               card.cleared.v1
                                                               card.hold_released.v1
```

## 3. Authn/Authz

- Every REST endpoint requires an OIDC bearer token and `ROLE_API`, `ROLE_OPERATOR` or `ROLE_ADMIN`,
  plus an `@Authorize` action evaluated by the OPA sidecar (ADR-0034): `cardprocessing.authorize`,
  `.clear`, `.reverse`, `.read`, and `.simulate` (ROLE_ADMIN only).
- Outbound calls authenticate as the service (`openbank-services` client credentials), because
  card-processing asks about a card the caller does not own.
- `AUTHZ_ENFORCE=false` today, joining the #3679 advisory cohort. Stated plainly: the OPA decision is
  currently advisory here, so the effective control is the role check.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | A caller impersonates an acquirer and authorises spend on someone's card | OIDC bearer + role + OPA action; the card's owner is resolved from card-issuance, never taken from the request |
| **S**poofing | A shared backend credential impersonates the card-processing issuer client | The card issuance REST client uses a dedicated confidential OIDC client. The issuer identifies it by verified service-account and client claims. Other card-processing clients retain the default credentials. |
| **T**ampering | Replaying an authorisation to take a second hold | `idempotency_key` is UNIQUE in the database, and the use case returns the first authorisation unchanged |
| **T**ampering | A repeated presentment of the same clearing (acquirer retry, duplicated network delivery, or a deliberate replay) applied again while it still fits inside the remaining hold — a second debit of the cardholder | Each applied clearing is recorded in `card_clearings` under UNIQUE `(authorization_id, idempotency_key)`, in the same transaction as the hold decrement and the event; concurrent clearings under different keys are serialised by an optimistic lock (`version`) and re-evaluated against the remaining hold; the ledger key is scoped per authorisation. Same key + same body replays (no second decrement, event or ledger posting); same key + different body is 409 `IDEMPOTENCY_KEY_REUSED`; concurrent duplicates are decided by the constraint, so exactly one commits (§6, 2026-10-03) |
| **T**ampering | A clearing for more than was authorised | Refused by `AuthorizationLifecycle.clear` **and** by a CHECK constraint on the table — the application rule alone can be forgotten by a future writer |
| **R**epudiation | "I was charged twice for one purchase" — a duplicate presentment that cannot be told apart from two real ones | Every applied clearing is a row keyed by the acquirer's clearing key with its amount, currency, request fingerprint and `applied_at`, so "one presentment delivered twice" and "two presentments" are distinguishable after the fact |
| **R**epudiation | "I never made that purchase" / "my card was refused and I was not told why" | Every decision is a row and an event, including declines, carrying the issuer's own reason name verbatim |
| **I**nformation disclosure | Card data leaking into logs or events | No PAN/CVV is accepted or stored; events carry the card id, amount, merchant and category only |
| **D**enial of service | An acquirer floods the authorisation endpoint | Short client timeouts (3 s issuer, 2 s fraud), bulkheads on the dispatcher; the endpoint itself is not rate limited today — see §5 |
| **E**levation of privilege | The sandbox acquirer used in a real environment to move money | Disabled by default, ROLE_ADMIN only, and answers **404** when disabled, so it is indistinguishable from an endpoint that was never deployed |

## 4a. The two ways card spend can go missing (D1) — STRIDE supplement

This is the failure the service exists to prevent, and both halves are silent by nature.

1. **A clearing that never reaches the books.** The posting happens after the clearing has committed
   and is deliberately not rolled back on failure — the acquirer has asserted the fact and refusing
   to record it would lose it. So a failed posting leaves money spent and unbooked. Mitigated by
   making the outcome a three-valued enum (`POSTED | SKIPPED_DISABLED | FAILED`), never a boolean,
   counted per value in `openbank_card_processing_ledger_postings_total`. The precedent is exact:
   the push-notification fan-out returned `success = true` for a skipped send and reported
   deliveries that never left the process (#4348). **The alert that matters is
   `SKIPPED_DISABLED > 0`, not an error rate** — the quiet outcome is the dangerous one.
2. **A hold that is never released.** An approved authorisation nobody presents against would freeze
   the customer's funds for ever, with no error anywhere. Mitigated by `expires_at` on every
   authorisation and a sweep that releases past it; the sweep is a `suspend fun` because a plain
   `@Scheduled` method has no Vert.x context and would abort silently (#2148), and its coverage is a
   profile that runs the real cron, not a direct call to the method.

## 4b. Spend counting (D2) — STRIDE supplement

The issuer endpoint takes the spend figures as arguments. Before this service existed it had no
caller, so those arguments were never anything; a limit evaluated against a number the requester
supplies is not a limit. The counters are therefore computed here, in the database, over the
authorisation rows — not held in a running-total column, because a stored counter that drifts from
the rows is invisible: both numbers look plausible.

Two consequences a reviewer should check:

- A hold counts in **full** until it clears, so the unpresented remainder cannot be spent twice.
- The windows are the **accounting** day and month (ADR-0207), not UTC midnight. A limit is a promise
  to a customer in a country; deriving it from UTC puts two hours of every summer evening in the
  wrong day.

## 4c. Failing closed (D3) — STRIDE supplement

If card-issuance cannot be reached, the authorisation is **declined**, under its own reason
`ISSUER_UNAVAILABLE`. Two properties matter. An issuer that cannot evaluate its controls must not let
spend through — otherwise "payments abroad off" holds only while the network is healthy. And the
unavailability reason is never one of the policy's own reasons: in a dispute, in a metric and in the
customer's app, "the issuer was down" and "you turned gambling off" must not look alike.

The card lookup happens first. A lookup that cannot complete cannot record a decline, because the
row needs the account card-issuance would have named. That case answers **503**
`ISSUER_UNAVAILABLE` and records nothing (`CardProcessingResource`, `SandboxAcquirerResource`). The same answer
covers an unreachable `card-issuer` token issuer: minting the token is part of reaching
card-issuance, and a failed mint must not become a 500.

A peer can accept the TCP connection and close it before sending HTTP response headers.
At lookup this gives the same 503 with no authorisation or outbox row. A disconnect at the
decision step records one decline with no hold. A replay with the same idempotency key returns
that decline. The client cannot infer from the disconnect whether the issuer received the request.
The two HTTP cases in `DisconnectedCardIssuanceIT` exercise the transport behaviour of the pinned
client and the adapter test checks that a directly thrown decoding error propagates.

This is the opposite of VoP's deliberate fail-open (ADR-0171) because the two answer different
questions — VoP warns, this authorises.

## 4d. Network tokens and chargebacks (ADR-0283 phase 3) — STRIDE supplement

`POST /api/v1/card-tokens`, `POST /api/v1/card-disputes` and `POST /api/v1/card-disputes/{id}/evidence`
each make a call to a card network that is NOT idempotent at the network: asking twice mints a second
wallet credential, opens a second chargeback or files the evidence twice.
`POST /api/v1/card-tokens/{tokenReference}/status` and `POST /api/v1/card-disputes/{id}/refresh` reach
the network too and take the same reservation: a replayed SUSPEND arriving after a RESUME would
silently re-suspend a credential the customer was just given back.

| Threat | STRIDE | Mitigation |
|---|---|---|
| Two concurrent requests with one `Idempotency-Key` both reach the network (duplicate credential / chargeback), the loser 500s | T, D | `LifecycleIdempotencyRepositoryImpl.reserve` — an `INSERT ... ON CONFLICT DO NOTHING` into `card_lifecycle_idempotency` committed BEFORE the network call; the loser replays the winner (`Reservation.Completed`) or gets 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`. Completion flips the row in the same transaction as the result row and its outbox event (`completeInTransaction`). Proven by `CardLifecycleIdempotencyIT` (two requests released by one latch, network held open). |
| A token status change or dispute refresh retried (or double-clicked) reaches the network twice | T, D | Both now require `Idempotency-Key` (absent → 400, before any lookup) and reserve it exactly like provisioning (`TOKEN_STATUS_CHANGE`, `DISPUTE_REFRESH`); a refresh that moved nothing, or of a CLOSED case, completes the reservation standalone (`LifecycleIdempotencyPort.complete`) so a retry replays the stored case. Proven by `CardLifecycleIdempotencyIT` (latch race, replay, reuse). |
| A crash after the network acted, then a retry, acts twice | T | A PENDING reservation never expires; it is released only when the network was provably not asked or refused. A stuck key answers 409 until an operator reconciles it (`ix_card_lifecycle_idempotency_pending`). |
| The same key replayed for a different request returns someone else's result | I, T | The reservation stores a SHA-256 request fingerprint; a mismatch is 409 `IDEMPOTENCY_KEY_REUSED`. |
| A network token minted for a blocked/suspended/expired card — a working credential for a card the bank stopped | E, S | `CardTokenService.refuseBeforeNetwork` refuses any card whose card-issuance `status` is not `ACTIVE` (an absent status counts as not active), 409 `CARD_NOT_ACTIVE`, before the network is asked. Pinned by the consumer pact (`status` type matcher). |
| card-issuance unreachable presented as "no such card" | R | `CardIssuerUnavailableException` → 503 `ISSUER_UNAVAILABLE`, fails closed like authorisation (§4c). An unreachable card-issuer token issuer is the same failure: `CardIssuanceAdapter` maps a failed token mint the same way as a refused connection. |
| A chargeback filed in a currency other than the transaction's, compared as raw minor units | T | `CardDisputeService.eligibility` compares `CurrencyCode` then `Money`; a mismatch is 409 `CURRENCY_MISMATCH` and the network is never asked. |
| A late or wrong network read flips a closed case's outcome (WON → LOST after funds moved) | T, R | Closed cases are terminal in `refreshStatus`: never mutated; a disagreement is counted on `openbank_card_dispute_terminal_mismatches_total` and logged for investigation. |
| Evidence silently overwritten, so the file a scheme ruled on cannot be reconstructed | R | `card_dispute_evidence` is append-only, one row per filing, written in the filing's transaction; `GET .../evidence` reads it. |
| A token the network holds never appears in the bank's record, or a token the network lost disappears from view | R | A NETWORK read adopts unknown tokens into the mirror (`adoptNetworkSeen`, `ON CONFLICT (token_reference) DO NOTHING`, stable id) and flags mirror-only tokens `absentAtNetwork` instead of dropping them. |

## 5. Residual risks / assumptions

- **No rate limit on the authorisation endpoint.** Acquirer traffic is authenticated and bounded by
  the scheme in reality; in this repository the sandbox is the only caller. A real processor binding
  should add one, and this line is what says it is missing rather than handled.
- **Fraud scoring is shadow only**, like every other rail (ADR-0084, #4403). No fraud verdict
  declines a card transaction today. Nothing here should be read as fraud enforcement. A shadow
  control fails open by design, so its failure must be *visible* rather than quiet: every attempt is
  counted on `openbank_card_processing_fraud_scores_total{outcome}` and a failure is logged at WARN
  (at most once a minute). `outcome="FAILED"` climbing while `SCORED` stays flat is the signal that
  scoring has stopped, which is exactly what went unseen until #12064.
- **`AUTHZ_ENFORCE=false`** — the OPA decision is advisory; the role check is the live control.
- **The ledger posting is not two-phase.** A posting that fails is visible and retriable by
  operations, but there is no automatic compensation. Adding one needs the processor binding's own
  reconciliation file, which does not exist yet.
- **A stuck PENDING idempotency reservation blocks its key indefinitely.** Deliberate (expiring it
  could repeat a network action); there is no automated reconciliation yet, only the partial index
  an operator query uses.
- **The authorisation path still answers an unreachable card-issuance lookup with a generic 500**;
  only token provisioning maps it to 503 today.
- **No PAN today, by design.** If a real processor is ever bound, the cardholder-data environment
  question reopens — HSM/P2PE and full PCI DSS 4.0.1 scope — and ADR-0283 D7 says that is a separate
  decision, not a config change.

## 6. Change log

- **2026-10-17** — **Ledger posting is recorded per clearing and re-driven (#13228, V5).** A cleared card transaction is posted to transaction-service AFTER the clearing commits; a FAILED or UNKNOWN (unreadable answer, cut connection) posting was never retried, so the debit could be absent from the books with only a counter to show it. **STRIDE-R/T/D:** `card_clearings` now carries `posting_status` (`PENDING` written in the clearing's own transaction, then `POSTED`/`FAILED`/`UNKNOWN`), the attempt count, the last error and the next-attempt time. `LedgerPostingRedriveSweep` (a `suspend fun` `@Scheduled`, liveness heartbeat) re-posts unposted rows with exponential backoff, claiming each by a short lease; every attempt presents the SAME derived ledger idempotency key and transaction-service dedupes on it, so a row posted twice, from two pods, or after a crash that lost the outcome books the debit once (`LedgerPostingRedriveIT` measures this on simulated books: three presentations, one debit). **Repudiation improves:** an unreadable answer is its own `UNKNOWN` outcome instead of FAILED or a silent success, and the per-row record answers "was this clearing posted, how often was it tried, why did it fail". **DoS / silent loss bounded:** after `posting-max-attempts` (12) a row is NOT dropped and NOT retried again: it stays FAILED/UNKNOWN and `openbank.card.processing.ledger.posting.exhausted` raises `CardLedgerPostingExhausted` (critical). A replay of a clearing still posts nothing; only the re-driver posts. No new credential, scope or network path: the re-driver uses the existing transaction-service client and token. Rows that existed before V5 default to POSTED (their state was never recorded; re-driving history would be a mass replay). **Concurrency (security review):** transaction-service's own duplicate detection is not race-safe (#13231), so the re-driver must never run two attempts on one row at once. Every attempt - the inline one (token stamped when the row is written) and each re-driver claim (fresh UUID) - records its outcome only `WHERE posting_claim_token = :token AND posting_status <> 'POSTED'`; POSTED is terminal and a superseded slow attempt neither overwrites a newer result nor increments the attempt count (`LedgerPostingRedriveIT` measures it). **A 2xx is not a booking:** for a duplicate key transaction-service returns the EXISTING transaction in any state, so only `COMPLETED` is POSTED, `FAILED`/`REVERSED` are FAILED and `PENDING`/`PROCESSING`/unknown are UNKNOWN. One bad row (exception, missing authorisation) is a counted failed attempt so it reaches the ceiling and the alert. Residual: a lease can expire mid-attempt; the token guard then discards the late result, and the HTTP client timeout (13 s) is far below the lease (60 s inline, 300 s re-driver); an attempt that exhausts is a human decision (runbook remedy, with a proof of no booking first); clearings from before V5 are marked POSTED and are reconciled once by the runbook query. Rollback: revert the commit and, if V5 has been applied, run its ROLLBACK note (additive columns; it discards the only record of unposted clearings, so check `posting_status <> 'POSTED'` is empty first).
- **2026-10-17** — **`TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; `valueDate` is now typed as a date and serialises to the identical ISO string. **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same default OIDC client (`@OidcClientFilter`) and the same `SyntheticTaintClientFilter` registration - `infrastructure/client/M2mOidcClientIdentityWiringTest` (asserts the bare default `@OidcClientFilter` and that `OidcClientRequestReactiveFilter` is not registered a second time) and the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class) pin that. What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them), and a response whose body does not bind is recorded as UNKNOWN (neither POSTED nor FAILED: the 2xx is not proven; the re-driver is tracked in #13228; `TransactionLedgerPostingHttpIT` drives real 2xx/422/503/403/409 answers). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-08** — **OPA authorization ENFORCED (`AUTHZ_ENFORCE=true`, #12325).** Every `@Authorize` method now blocks on a deny (403) and fails closed when the PDP is unreachable (503); before this the decisions were advisory. Checked with `opa eval` against the deployed `card-processing-opa-bundle` ConfigMap (identical to the repo copy): staff `ROLE_OPERATOR`/`ROLE_ADMIN` may authorise, clear, reverse, read and work the token and dispute desks; `cardprocessing.simulate` is `ROLE_ADMIN` only; `ROLE_VIEWER` and `ROLE_COMPLIANCE` read only; a customer bearer, an AI agent, an anonymous caller and every `ROLE_API` service account (including `openbank-services` as the deployed realm defines it) are denied. With `card_processing_rest_ext.rego` removed, the operator write and the viewer read cells turn DENY. Live evidence: no `openbank_authz_decisions_total` series for this service over the 8-day Prometheus window and no business-endpoint requests at all, and the NetworkPolicy admits only same-namespace pods (none calls this service) and admin-ui. Residual: the workload is a plain Deployment with no canary analysis. The acquirer/processor adapter the rego anticipates does not exist yet; when it lands as `service-account-openbank-services` holding only `ROLE_API` (the deployed realm), it will be DENIED and needs an identity-scoped rule naming its own client first. The write grant is still role-based: any identity holding `ROLE_OPERATOR` (including `service-account-openbank-edge` in the deployed realm, and `openbank-services` in the CI/docker realms) reaches `cardprocessing.authorize/clear/reverse`. Rollback: set `AUTHZ_ENFORCE` back to `"false"` and restore the allowlist entry in `check-authz-enforce-money-path.py`.
- **2026-09-05** — Initial threat model, authored with the service (ADR-0283 phase 1, #8809).
  Money-path from the first commit: `rules.yaml: money_path_services`, an SLO pair, a journey
  accountability entry and this document all land in the same PR as the code, rather than being
  retrofitted after the service is already carrying traffic.
- **2026-10-03** — Token and dispute lifecycle (#8864, before merge): §4d added. Idempotency keys are
  reserved in Postgres before any network call; tokens are refused for non-ACTIVE cards and fail
  closed (503) when card-issuance is unreachable; disputes must match the authorisation currency
  (compared as Money); closed cases are terminal on refresh; evidence history is append-only and
  idempotent; network-seen tokens are adopted into the mirror with stable ids and mirror-only ones
  are flagged `absentAtNetwork`.
- **2026-10-03** — Idempotency keys on token status change and dispute refresh (Refs #11996): the two
  POSTs #8864 left without a key now require `Idempotency-Key` and reuse the `card_lifecycle_idempotency`
  reservation (no new migration — `operation` is unconstrained `VARCHAR(32)`). Closes the gap the
  `idempotency-coverage-money-path` gate reports once the service is classified money-path.
- **2026-10-03** — Duplicate presentment (STRIDE-T/R). Found while documenting the service (#8858):
  the clearing request carried an `Idempotency-Key` that was never looked up, so a repeated
  presentment that still fitted inside the remaining hold was applied again — a second hold
  decrement, a second `card.cleared.v1` and a second debit of the cardholder; only the downstream
  ledger posting (`card-clearing:<key>`) was deduplicated. Fixed by V4 `card_clearings` (V3 is #8864's token and dispute lifecycle) with UNIQUE
  `(authorization_id, idempotency_key)` plus a fingerprinted lookup (libs `RequestFingerprint`,
  `IdempotencyKeyReusedException` → 409). Proven by `CardClearingIdempotencyIT` over real HTTP and
  Postgres; with the constraint removed, eight concurrent duplicates all applied. Same entry, same
  failure class, also fixed: (a) concurrent clearings under DIFFERENT keys on one authorisation were a
  lost update — both read one cleared amount and the second write overwrote the first, so the hold
  under-counted while every clearing still reached the ledger (with the lock removed, eight 10 000
  presentments on a 30 000 hold all applied and posted 80 000 while the hold recorded 10 000). Now an
  optimistic lock (`card_authorizations.version`, V4): the loser is re-evaluated once against the real
  remaining hold, then answers 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`; nothing applies past the
  authorised amount. (b) The ledger key `card-clearing:<key>` was not scoped per authorisation, so two
  authorisations sharing a clearing key collided in transaction-service and the second posting was
  deduplicated away; it is now `card-clearing:<authorizationId>:h:<base64url(SHA-256(key))>`. A
  security review of the first version of that fix found the remaining holes, all closed in the same
  PR: (c) the ledger key was verbatim when it fit and a `sha256-` digest otherwise — one namespace for
  two encodings, so a client could pick a clearing key spelling another key's digest; now ALWAYS the
  full 256-bit digest (fixed 96 chars, inside transaction-service's VARCHAR(100)). (d) Reversal and
  expiry wrote through a path with no version gate, so either could overwrite a concurrent clearing
  computed after its read; every write now carries the version, and the loser re-reads and
  re-evaluates once (reversal then 409, expiry skipped to the next sweep) — never a 500. (e) Only a
  `PersistenceException` was translated, so a commit-time optimistic-lock failure in another shape
  became a 500; the cause chain is now inspected for every write failure (proven by an IT that blocks
  the UPDATE on a row lock and moves the version underneath it). Residual: a replay does not re-attempt a `FAILED` ledger posting
  — operations re-drive it (§5, runbook). The 2026-09-05 entry says the service was listed in `rules.yaml: money_path_services`; it was
  not, and is added alongside this fix.
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `card_outbox` kept every SENT
  row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime
  `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than
  `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; the v1 repository opts in by
  delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are
  never touched. Information disclosure: shrinks the window in which a database read exposes past
  authorisation-event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now
  comes from the broker or audit-service, not this table.
- **2026-10-04** — Shadow fraud scoring had never scored a card authorisation (STRIDE-R, #12064).
  The fraud client sent `currencyCode` with no `rail`, both non-null in fraud-service's
  `ScoreFraudRequest`, so every call was refused with a 400; it also sent the amount in MINOR units
  and read `decision` where the provider answers `verdict`. The broad catch that keeps a shadow
  control from failing the authorisation logged it at debug level, so nothing surfaced. Fixed: the
  client mirrors the provider DTOs (`currency`, `rail = CARD`, major units, `verdict`), failures are
  WARN-logged with a rate limit, and consumer pacts to fraud-service and transaction-service (each
  with a recorded 401) are replayed by both providers on every PR — the CARD-rail ledger posting
  had no contract at all before this.

- **2026-10-17** — **OPA PolicyDecisionPoint now comes from libs-runtime (#13136).** The per-service AuthzProducer is removed and the service opts into the shared `OpaPolicyDecisionPointProducer` with `openbank.authz.opa-pdp-producer.enabled: true` (a build-time switch). `opa.url` and `opa.path` keep their keys and defaults. The timeout key `opa.timeout-ms` and its 500 ms default are unchanged. No change to policy, actions, roles, the sidecar edge or fail-closed behaviour; the PDP object is the same `OpaSidecarPolicyDecisionPoint`. Rollback: revert the PR.
- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-18** — The transaction-service outbound client now uses the shared status facade.
  HTTP 2xx proves receipt, not settlement: the provider can return FAILED or an in-progress
  idempotent replay. A ledger posting is reported POSTED only for a readable COMPLETED
  transaction. Missing, malformed or any other business state remains UNKNOWN; it does not
  prove that no ledger effect happened. The clearing-derived idempotency key is preserved for
  reconciliation; no retry creates a new key. HTTP 400/422 and 409 retain their existing
  classifications. This changes response interpretation, not the caller identity, permissions,
  endpoint, feature flag or image. Real broker settlement and a production rollout are not
  established by the client regression tests.


### Posting diagnostics data minimisation (#13228)

The durable posting error stores only controlled diagnostic codes, with null on success.
Upstream response bodies, exception messages and cause chains are excluded from the
posting record and the three changed application posting/re-drive loggers. Logs keep outcome, exception type
and opaque clearing/authorisation IDs for correlation; these IDs remain linkable, not
anonymised. The pre-existing disabled-adapter warning still reports amount, currency
and authorisation ID. Marker fixtures cover both captured logging parameters/throwables
and the real HTTP-clearing/database persistence path. This does not establish that every
other service log or upstream producer is free of personal data.

The shared TransactionClient response-close failure path uses its own System.Logger
and is outside these captured loggers; it can still log a throwable on close failure.
The marker fixtures do not establish a cause-free entire client call chain.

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


## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For card-processing-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied card references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

## 2026-12-22 — An unreachable card-issuer token fails closed (#19305)

**Denial of service / elevation.** Minting the outbound token happens before the card-issuance
request leaves. A token issuer that cannot be reached used to escape `CardIssuanceAdapter` and
answer 500. The adapter now treats that failure, and a refused connection, as card-issuance being
unreachable: a lookup that cannot complete is `CardIssuerUnavailableException`, answered by
`CardProcessingResource` and `SandboxAcquirerResource` as 503 `ISSUER_UNAVAILABLE` and records nothing; a decision
call that cannot complete is a recorded decline with `ISSUER_UNAVAILABLE`. No new endpoint, caller,
credential or privilege. The other outbound clients in this service already fail closed: fraud
scoring catches any failure and leaves the committed authorisation unchanged, and ledger posting
turns any failure after clearing into a visible posting outcome. Rollback: revert the change; an
unreachable token issuer then answers 500 again.

### Retained transaction workers (#20857)

Both retained transaction deployments in `transaction-temporal-workers.yaml`
set `AUTHZ_FOUR_EYES_NATIVE`. An older worker image might ignore that setting.
Before routing work, verify enforcement on the actual revision and keep the
service's own checks for card authorisation and capture independent of transaction review.
A transaction approval cannot replace a card decision or authorize a second capture.
The worker setting changes neither this service's ingress nor its grants.
