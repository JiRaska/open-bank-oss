<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-card-issuance-service

- **Date:** 2026-06-30
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). Payment-instrument data context.
- **Service ADR:** [ADR-0113](../adr/0113-card-issuance-bounded-context.md) (card issuance bounded context — virtual-first, no external processor); money-path since [ADR-0283](../adr/0283-card-platform-scheme-agnostic-capability-ports.md) phase 0 (#8808)

## 1. Scope & purpose

Card registry and lifecycle manager: issue virtual/physical cards (debit, credit, prepaid),
enforce lifecycle transitions (PENDING→ACTIVE→SUSPENDED/BLOCKED→CANCELLED), store reference
spending limits. **Not** a card processor — no real-time authorisation, no PIN management, no 3DS,
no external network connection in sandbox. Sandbox `maskedPan` is synthetic (no real PAN stored).

## 2. Data flow (DFD)

```
[Operator / Admin UI] --OIDC--> (REST /api/v1/cards*) --> [card-issuance-service] --> [(Postgres: cards)]
                                                                   |
                                                                   +--> [(card_outbox)] --outbox--> [Kafka card events]
                                                                              card.issued.v1
                                                                              card.status_changed.v1
```

- **External entities:** operators/admins (human, OIDC via Keycloak), compliance officers
  (`ROLE_COMPLIANCE` on block); downstream event consumers (fraud-service, analytics).
- **Trust boundaries:** UI↔service (mTLS + OIDC + OPA authz, ADR-0034);
  service↔Postgres (connection pool, credentials from Vault/ExternalSecret);
  service↔Kafka (outbox relay, ADR-0050).
- **Assets:** card identity (`id`, `maskedPan`), cardholder PII (`cardholderName`,
  `embossedName`), lifecycle state, spending limits, `partyId`/`accountId` linkage.

## 3. Authn/Authz

| Endpoint | Allowed roles |
|---|---|
| `POST /api/v1/cards` (issue) | `ROLE_OPERATOR`, `ROLE_ADMIN` |
| `GET /api/v1/cards`, `GET /{id}`, `GET /account/{id}`, `GET /party/{id}` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN` |
| `POST /{id}/activate`, `/{id}/suspend`, `/{id}/resume` | `ROLE_OPERATOR`, `ROLE_ADMIN` |
| `POST /{id}/block` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_COMPLIANCE` |
| `GET /{id}/secure-details` (synthetic PAN/CVV) | `ROLE_OPERATOR`, and only the verified `service-account-openbank-edge` principal (named-caller check + OPA rule) |

All mutations require `Idempotency-Key` or `X-Operator-Id` header; resource-level
`@Authorize` enforces OPA policy (ADR-0034); the advisory window has ended and the deployed manifest sets `AUTHZ_ENFORCE=true`.

### Customer-facing masked card reads

The verified customer-edge machine identity may list cards by party and read a card by ID.
The edge derives the party from the authenticated customer and checks card ownership or a
valid delegation before disclosing a card. A caller-supplied party is not accepted by the
customer list route. The resource guard and OPA policy both bind the allow-list entry to
the verified client; an unrelated client using the edge's display name remains denied.
These grants do not add write permissions or change the separate holder-only, SCA-bound
secure-details path. Tests cover allowed reads, a spoofed client, unrelated service
accounts, and denial of writes. Rollback restores the previous named-caller sets and
regenerates the policy bundle; no stored data changes.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Caller impersonates operator to issue or block a card | OIDC bearer + mTLS; no anonymous mutation; `ROLE_COMPLIANCE` scoped to block only |
| **T**ampering | Forced lifecycle skip (e.g. PENDING→BLOCKED direct), limit mutation | Domain state-machine guards (`Card.activate/block/suspend/resume`) enforce legal transitions; DB constraints; `lifecycle_version` for optimistic locking (V14, §5) |
| **R**epudiation | Operator denies issuing or changing card status | `card.issued.v1` + `card.status_changed.v1` emitted for every mutation through transactional outbox (ADR-0050); `changedBy` field on status-change event carries operator identity |
| **I**nfo disclosure | Cardholder name / maskedPan / limits leaked via list endpoint | `ROLE_VIEWER` read access; OPA `card.read/list` policy gates on operator; no PII in event subjects; sandbox: maskedPan is synthetic — not a mask of a real PAN |
| **I**nfo disclosure | Card enumeration via `GET /party/{partyId}` returns another party's cards | OPA `card.list` resource policy scoped to `#partyId` — operators see all; customer-facing access requires a customer-edge ownership check (see §5) |
| **I**nfo disclosure | `cardholderName` / `embossedName` in Kafka events observed by unauthorized consumer | Kafka topic ACLs restrict consumption to authorized services; outbox events carry only `partyId`, `accountId`, `cardType`, `network`, `maskedPan`, `previousStatus`/`newStatus`, `changedBy` — no full name in event payload |
| **D**oS | Mass card issuance churn | Idempotency on `issueCard` (duplicate `idempotencyKey` returns existing card, no second DB write); gateway rate limits; outbox decouples event load |
| **E**oP | Viewer escalates to issue or block | Distinct roles enforced at JAX-RS layer (`@RolesAllowed`) + OPA; deny-by-default |
| **T**ampering | Race between `suspend` and `block` on same card | Domain `require` guards throw `IllegalArgumentException` on illegal state; a concurrent block on a SUSPENDED card is valid by design; concurrent suspend+block both succeed on ACTIVE → last writer wins idempotently (both move toward frozen state) — acceptable; optimistic locking would make this exact (see §5) |

## 4a. Card authorization decision point (D3) — STRIDE supplement

Three new surfaces: `GET /api/v1/cards/category-taxonomy`, `GET|PUT /api/v1/cards/{id}/category-limits`,
and `POST /api/v1/cards/{id}/authorizations` — the decision that answers whether one card
authorisation is approved.

**The pre-existing defect this closes.** The channel controls (`contactlessEnabled`,
`onlineEnabled`, `atmEnabled`, `abroadEnabled`) have been stored on `cards` and returned by the API
since V5, and **no code anywhere read them to decide anything**. A customer who switched off
"payments abroad" changed a boolean, got a 200, and their card kept working abroad. That is worse
than not offering the control: a security control that reports success without acting invites the
customer to stop taking other precautions. Everything below exists to make those toggles real.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **E**oP | A caller obtains approvals for a card it does not own | `@RolesAllowed(ROLE_API, ROLE_OPERATOR, ROLE_ADMIN)` and `@Authorize(action = "card.authorization.decide", resource = "#id")`. The OPA rule grants this action only to the verified card-processing issuer identity, and the deployed manifest runs `AUTHZ_ENFORCE=true`, so the OPA decision is binding on top of the role gate. |
| **T**ampering | The caller supplies its own spend totals, so a compromised caller could under-report and slip past a limit | Accepted and explicit: the totals are inputs, because this service holds no authorisation history. The trust boundary is that only trusted rails may call it (no `ROLE_CUSTOMER`). When spend tracking lands, the totals become server-derived and this row narrows — flagged in the response today as `spendTracking: false` so no client presents them as measured |
| **S**poofing | An unknown card id is used to fish for a permissive default | An unknown card **declines** (`CARD_NOT_ACTIVE`) rather than 404s. The acquirer needs an answer, and the safe answer to "may this unknown card spend" is no; it also avoids an existence oracle on card ids |
| **D**oS | A customer locks themselves out of every rail | `CHIP_AND_PIN` deliberately has no toggle. A customer able to disable every channel could not pay at any terminal and could not recover from one either |
| **T**ampering | A category block is bypassed by sending an MCC the taxonomy does not know | Unknown, malformed and absent MCCs all resolve to `OTHER`, which is **limitable but never blockable**. That asymmetry is deliberate: making OTHER blockable would let one unclassified code decline arbitrary legitimate spend as the acquirer estate changes, while leaving it unblockable means a customer's gambling block cannot be dodged by a merchant miscoding — because a miscoded gambling merchant is not in the gambling range for any control, including ours |
| **R**epudiation | A decline cannot be explained to the customer | The decision returns a specific `declineReason`, and the evaluation order is card state, then customer switches, then amounts — so the reason shown is the one the customer can act on ("you turned gambling off"), not a downstream limit they never set |
| **I**nfo disclosure | The taxonomy leaks something sensitive | It is public bank policy — category ids, labels and MCC ranges. Serving it is the point: a client that hardcoded MCC sets would keep enforcing a stale policy on every installed build |

**DFD update:** adds `acquirer rail → POST /cards/{id}/authorizations → decision` and
`customer (via edge) → PUT /cards/{id}/category-limits`. No new downstream dependency; the decision
reads only this service's own tables.
**Risk class:** integrity of a money-path control (an authorisation approve/decline).
**Rollback:** revert. Card behaviour returns to what it is today — controls stored and unenforced —
which is the defect, so a rollback should be paired with disabling the customer-facing toggles
rather than leaving them visibly ineffective.

## 4b. Single-use card lifecycle (D1) — STRIDE supplement

Adds the terminal status `CONSUMED`, a `closedReason`, and an `expiresAt` validity window for
SINGLE_USE cards. No new endpoint: the card list and detail responses carry the new fields.

**Why a distinct status rather than reusing CANCELLED.** Until now "cancelled" covered a customer
closing a card, a card reported lost, and a disposable card doing exactly what it promised. Those
are three different things a customer is owed three different sentences about — and one of them is
a security signal. "Your disposable card was just used" is the fraud alarm for this product; it
cannot be distinguished from routine closure if the status is the same.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **E**oP | A consumed card is re-provisioned with a live PAN and spends again | `CONSUMED` is in `TERMINAL_STATUSES`, which the PAN-vault backfill excludes. A pinned test asserts the exact contents of that set, so growing it silently is not possible — that assertion caught this change and had to be updated deliberately |
| **T**ampering | A card is marked CONSUMED without having been used, hiding a decline or a failure | `consume()` requires `cardType == SINGLE_USE` **and** `status == ACTIVE`, and is driven by the processor's lifecycle event rather than by a customer or operator request. Any other type or status throws |
| **R**epudiation | The customer cannot tell why their card stopped working | `closedReason` distinguishes `SINGLE_USE_CONSUMED` from `VALIDITY_EXPIRED`, `LOST_OR_STOLEN` and `CUSTOMER_CANCEL`; an unused card that times out becomes EXPIRED, never CONSUMED, because nothing was spent |
| **I**nfo disclosure | Revealing the PAN of a card that already spent | Unchanged and still correct: `CONSUMED` is terminal, so the existing "card not live" guard on secure details refuses it |
| **D**oS | A disposable card issued and forgotten stays a live PAN indefinitely | `expiresAt` bounds the window even if the card is never presented; a partial index supports finding those cards without weighing on the hot path |

**Not in this change, and load-bearing:** the authorize-once guarantee itself lives at the card
processor. This models the outcome so the customer can see it; it does not enforce single use. Until
the processor is configured, a SINGLE_USE card is a virtual card with a validity window — the status
machine is ready, the guarantee is not. Anything that presents it to customers as "authorises once"
before the processor side lands would be claiming a control the bank does not yet have.

## 4c. Envelope encryption for the PAN vault (ADR-0262) — STRIDE supplement

Replaces the flat AES-256-GCM key `AesGcmCardSecretCipher` read from a Kubernetes Secret with
envelope encryption: a locally-held data-encryption key (DEK) does the actual PAN/CVV
encrypt/decrypt exactly as before, but the DEK itself is wrapped by an OpenBao Transit
key-encryption key (KEK, `transit/keys/card-pan`) and never leaves OpenBao unencrypted
(`OpenBaoEnvelopeCardSecretCipher`, opt-in via `openbank.card.key-source=openbao-transit`;
unconfigured deployments keep the flat key unchanged). Two follow-ups land in the same slice:
`OpenBaoTransitDekUnwrapper` (the shared login/retry client) and `CardPanKeyReencrypt` (the batch
job that migrates existing rows off a rotated-out DEK).

**The pre-existing defect this closes.** The flat key had no rotation path at all — the wire
format (`base64(IV ‖ ciphertext ‖ tag)`) carries no key identifier, so replacing the configured key
made every previously-written row permanently undecryptable. And the key itself sat in a
Kubernetes Secret with no split-knowledge or dual-control boundary: anyone who could read the
`payments` namespace's secrets could read the raw AES key and, offline, decrypt every stored PAN.
Both are structural gaps PCI DSS 3.5/3.6/3.6.4 expect closed even though this service's PAN data is
synthetic today (see §1) — closed now, before that stops being true, rather than as a migration on
live data later.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **I**nfo disclosure | Reading the raw encryption key from a compromised pod/namespace and decrypting the vault offline | The KEK never leaves OpenBao; the service only ever holds an unwrapped DEK in memory (never persisted, never logged) after a Transit `decrypt` call. Compromising the pod exposes the same blast radius as before (the in-memory DEK) but no longer exposes a key an operator can read directly from a Secret — access to unwrap now requires OpenBao's own Kubernetes-auth role + ACL policy, a boundary this service does not itself control |
| **T**ampering | A rotated-out key can never be retired, so a leaked historical key stays valid forever | `vault write -f transit/keys/card-pan/rotate` versions the KEK; `CardPanKeyReencrypt` re-encrypts existing rows onto the new DEK (compare-and-swap on the old ciphertext, so a concurrent write is skipped, never clobbered — same idempotent shape as `CardPanVaultBackfill`, §4). Once every row has migrated, the old KEK version can be disabled in Transit |
| **R**epudiation | No record of when a key rotation happened or who triggered it | Not closed by this change — see Residual risks below |
| **I**nfo disclosure | The re-encrypt job's logs leak a PAN/CVV or a ciphertext while explaining why a row could not be migrated | `CardPanKeyReencrypt` logs counts and card ids only, never a decrypted value or a ciphertext — same discipline as `CardPanVaultBackfill` |
| **D**oS | A card-issuance pod cannot start because OpenBao is briefly unavailable at boot | `OpenBaoTransitDekUnwrapper` retries the whole (login, decrypt) pair with exponential backoff (4 attempts, ~3.5s worst case), well inside the Deployment's `startupProbe` budget. Does not help a sustained OpenBao outage — see Residual risks |
| **S**poofing | A workload other than card-issuance obtains a token for the `card-issuance-pan-dek` OpenBao role | Kubernetes-auth login binds the role to this service's ServiceAccount; OpenBao issues no token to a pod that cannot present that SA's projected JWT |

**DFD update:** adds `[card-issuance-service] --Kubernetes-auth + Transit decrypt--> [OpenBao]`
(`openbank.card.envelope.bao-addr`, declared in the gitops Deployment env so
`gen-network-policies.py`/`check-network-policy-code-edges.py` can see the egress — ADR-0262's own
delivery caught this as a code-only edge before the gitops declaration landed). No change to the
Postgres or Kafka trust boundaries.
**Risk class:** confidentiality and integrity of the PAN/CVV vault's encryption key material.
**Rollback:** revert to `flat-key` mode (the default) — existing rows encrypted under an unwrapped
DEK stay decryptable only as long as that DEK is still derivable, so a rollback must happen before
retiring the corresponding KEK version in Transit, not after.

## 5. Residual risks / assumptions

- **Concurrent lifecycle changes.** V14 and Hibernate optimistic locking reject conflicting
  status changes. Older binaries can still write without a revision predicate while rolling out.
  Keep operator review disabled until every writer uses the revision guard.
- **Customer-edge ownership gap.** `GET /party/{partyId}` returns all cards for that party to
  any role. A customer-facing edge would need to validate that the requesting customer IS that
  party before proxying — this service does not enforce customer-identity binding.
- **`ROLE_COMPLIANCE` can block any card.** Compliance-initiated block has no four-eyes check.
  Consider MakerChecker (ADR-0034) for BLOCKED→permanent transitions in production.
- **Spending limits are reference data only.** `dailyLimitMinorUnits` / `monthlyLimitMinorUnits`
  are stored but not enforced in real time. A future authorisation component must consume them
  and be the enforcement point.
- **Relies on Keycloak realm integrity and OPA policy correctness.**
- **GDPR erasure.** `cardholderName` and `embossedName` are PII. The PARTY_ERASED event
  (ADR-0117) must trigger erasure of these fields from the `cards` table; until that subscriber
  is implemented, erasure is manual.
- **OpenBao runs as a single replica (ADR-0262).** No raft HA on the OpenBao side today. A
  sustained OpenBao outage blocks every NEW card-issuance pod start when `key-source=openbao-transit`
  (retry/backoff covers a brief blip, not a real outage) and blocks any in-flight key rotation or
  re-encrypt pass. Already-running pods are unaffected — the DEK is unwrapped once at boot and kept
  in memory. Fixing this is HA on OpenBao itself, out of scope for this service.
- **No audit trail for a KEK rotation.** `vault write -f transit/keys/card-pan/rotate` and setting
  `openbank.card.envelope.previous-wrapped-dek` are both manual operator actions today, and neither
  is logged anywhere queryable — `CardPanKeyReencrypt`'s own log line reports migration counts, not
  that a rotation was initiated or by whom. Acceptable while PAN data is synthetic; a real rotation
  process would need this before card data does.

## 6. Change log

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `card_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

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

- **2026-09-05** — Money-path classification (ADR-0283 phase 0, #8808). No code change. The
  service joins `rules.yaml: money_path_services` because the authorisation decision point (§4a)
  and the SCA-gated limit/control changes (ADR-0194) decide whether money may move. Measured
  before the change: `POST /cards/{id}/authorizations` has **no caller** anywhere in the fleet and
  `openbank.cards.events` never reaches the ledger — the decision exists, the traffic does not.
  That is the phase 1 defect (#8809), not a residual risk of this service. New governance tails:
  SLO pair (Pyrra), journey accountability (`journeys.yaml`, ADR-0252), four-eyes assessed in
  place (no operator verb gated today; see the `money_path_services` entry for why).

- **2026-08-17** — Envelope encryption for the PAN vault (ADR-0262). Adds
  `OpenBaoEnvelopeCardSecretCipher` (opt-in via `openbank.card.key-source=openbao-transit`),
  `OpenBaoTransitDekUnwrapper`, and the `CardPanKeyReencrypt` post-rotation batch job. STRIDE
  supplement in §4c. Closes the flat key's two structural gaps — no rotation path, no
  split-knowledge/dual-control boundary — before this service's PAN data stops being synthetic.
  New residual risks: OpenBao's own single-replica deployment, and no audit trail for a rotation
  (§5). Rollback: revert to `flat-key` mode, but only before retiring the KEK version a rollback
  would need.

- **2026-08-07** — Single-use card lifecycle (D1 server preparation). New terminal status `CONSUMED`, `CardClosedReason` (`SINGLE_USE_CONSUMED | VALIDITY_EXPIRED | LOST_OR_STOLEN | CUSTOMER_CANCEL`), and `expiresAt`; `consume()` and `expireUnused()` transitions; migration V9. STRIDE supplement in §4b. `CONSUMED` joins `TERMINAL_STATUSES`, which excludes a card from PAN-vault backfill — the pinned assertion on that set failed on this change, which is the change-detector working, and was updated deliberately rather than relaxed. **The authorize-once guarantee is NOT in this change:** it lives at the card processor, and until it is configured a SINGLE_USE card is a virtual card with a validity window. Do not present it to customers as "authorises once" before then. Rollback: revert; a card sitting in CONSUMED must be remapped to CANCELLED first, or it becomes a status no older build understands.

- **2026-08-07** — Card authorization decision point (D3). New `CardAuthorizationPolicy` (pure, 15 unit tests) plus `POST /cards/{id}/authorizations`, `GET|PUT /cards/{id}/category-limits` and `GET /cards/category-taxonomy`; new `card_category_rules` table. STRIDE supplement in §4a. **This closes a live defect, not just a missing feature:** the channel controls stored since V5 were read by nothing, so a customer switching off "payments abroad" got a 200 and no protection. The policy is deliberately pure — no repository, no clock — so every branch of a money-path decision is reachable in a unit test rather than only against a live acquirer. Per-category spend is not yet tracked; the response says `spendTracking: false` so a client shows "no data" instead of a progress ring against a zero that looks measured. Rollback: revert, but pair it with hiding the customer-facing toggles rather than leaving controls that visibly do nothing.

- **2026-06-30** — Initial threat model authored (ADR-0113 delivery gate).
  Sandbox: maskedPan synthetic, no real PAN stored, PCI DSS CHD scope not triggered.
- **2026-08-01** — Card delegation-grant enforcement projection (ADR-0232 D3, issue #2990):
  `card_delegation_projection` fed by `CardDelegationEventConsumer` from
  `openbank.delegation.events` (CARD-scoped events only), and a `CardDelegationGuard` answering
  holder OR an ACTIVE in-window grant for VIEW / MANAGE_LIMITS intents, exposed as
  `GET /api/v1/cards/{id}/delegation/check` (reuses the existing `card.read` OPA action — no rego
  change). **Risk class = elevation of privilege** (a delegate seeing card metadata they should
  not; PAN/secure-details stay outside delegation scope entirely — no CARD capability maps to
  `secure-details`). Same structural properties as the account slice: local-only enforcement (no
  synchronous call to delegation-service, tripwire test), additive guard (holder path untouched),
  DLQ so a close event is never destroyed, idempotent upsert per grant id. Residual: seconds-level
  revoke propagation per ADR-0232; customer-edge adoption of the check endpoint is its own slice.
  Rollback: revert; the projection tables are droppable without touching `cards`.
- **2026-09-21** — **Two card reads admit named machine identities (#10486 batch 6).** `GET /api/v1/cards/{id}` (`card.read`) and `GET /api/v1/cards/party/{partyId}` (`card.list`) add `ROLE_API` to `@RolesAllowed`, so delegation-service (ownership check) and party-service (GDPR Art. 15) keep reading once the shared `openbank-services` client loses `ROLE_OPERATOR`. **STRIDE-E/I:** `ROLE_API` is held by every service account and this is cardholder data, so it is narrowed twice: identity rules in `card_issuance_rest_ext.rego` (`service-delegation-card-read`, `service-party-card-list`) and, because card-issuance runs `AUTHZ_ENFORCE=false`, a Kotlin named-caller check (`requireNamedCardReader`) with one list per endpoint. `CardReadCallerGuardTest` pins the Kotlin lists to the rego and asserts only these two endpoints admit `ROLE_API`; `card_issuance_rest_ext_test.rego` denies another service account and the shared client (negative case run: widening a rule to a `service-account-` prefix turned two tests red). The secure-details endpoint (PAN/CVV) is unchanged. Rollback: revert the commit.
- **2026-10-15** — **secure-details is machine-only.** `GET /api/v1/cards/{id}/secure-details` (`card.details.read`) is admitted for customer-edge's own principal only — the caller that reaches it after its holder-only check and a card-bound SCA challenge. **STRIDE-I/E:** no staff role is admitted (no back-office screen renders a PAN), so `@RolesAllowed` is `ROLE_OPERATOR` and, because card-issuance runs `AUTHZ_ENFORCE=false`, a Kotlin named-caller check (`requireCardDetailsReader`, no staff exemption) enforces it; in policy, `card.details.read` is listed in `rules.yaml: authz.operator_read_any_excluded_actions` so no generic read grant reaches it, and `service-edge-card-details-read` names the one principal. `CardReadCallerGuardTest` pins the Kotlin list to the rego; `card_issuance_rest_ext_test.rego` denies every staff role and other service accounts (negative case run: emptying the exclusion or deleting the rule turns the tests red). The rego rule uses `machine_named`: a current PEP must supply the verified service-account marker and matching `client_id`; explicit person markers and mismatched or missing current-client claims are denied. The shared helper retains its existing compatibility branch for legacy PEPs whose marker is absent. Rollback: revert the commit.
## Delegation lifecycle ordering

The card enforcement projection uses a durable monotonic cursor before changing access or blocking
a supplementary card. Revisionless opens are ignored and revisionless closes install permanent
legacy tombstones. A delayed lower revision cannot reopen a closed grant or trigger irreversible
card blocking after a newer lifecycle decision. Consumers must be deployed and verified before the
revisioned delegation producer.

- **2026-09-25 — Bounded party-card read for Customer 360.** The existing
  `GET /api/v1/cards/party/{partyId}` accepts an optional `limit` of 1–200. A supplied
  limit is applied in the database to the newest `(createdAt, id)` rows; omitting it
  preserves the complete list required by the existing subject-access flow. This
  changes response size, not authority: `card.list` still receives the party resource,
  role checks still run, and the named machine-caller guard runs before either read.
  **Disclosure/DoS boundary:** a caller authorized for the wrong party could still
  enumerate that party's masked card metadata, and the legacy unbounded read can
  still be expensive. Customer-facing callers must establish party ownership; the
  Customer 360 BFF requires its compliance permission and caps the source response.
  The bounded route exposes no PAN or CVV. Rollback omits the new parameter and
  disables the graph feed if its source volume exceeds the UI budget; it does not
  weaken the source's party and caller checks.
- **2026-09-26** — **`sanitizeForLog` de-duplication (#10937), no behavior change.**
  `CardOutboxAdminResource.kt` (inbound REST surface) drops its locally-copied
  `String?.sanitizeForLog()` helper for the single shared implementation in
  `openbank-libs-domain`, identical in behavior to the copy it replaces. **Risk class:** none — the
  admin resource's authorization checks and outbox-replay logic are unchanged; only the log-sanitizer
  helper's defining class moves. Rollback: restore the service-local `sanitizeForLog` copy.

## Machine-caller identity binding (#12448)

The ROLE_API card reads (`card.read` for delegation, `card.list` for party) name their machine callers. `requireNamedCardReader` recognises each one through `ServiceAccountIdentity` (openbank-libs-runtime): a verified JWT whose `azp` is the caller's client and whose `preferred_username` is `service-account-<azp>`. It never uses the principal name, which Quarkus takes from a username claim, so a token whose username matches a listed service account but was issued to another client is refused.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-11-04** — **Own M2M identity for the product-catalog read.** The pod now mounts the secret of a new Keycloak client, `openbank-card-issuance` (ROLE_API plus the narrow `catalog:read` scope), through the `card-issuance-service-m2m-oidc` ExternalSecret. Before, `ProductCatalogClient.getByCode` rode the shared `openbank-services` principal, which product-catalog's policy deliberately does not admit on `catalog.read` (it logged would-DENY in advisory mode). product-catalog's `service-named-catalog-read` admits this named identity only for `catalog.read`; `catalog.list` and all writes stay closed. **STRIDE-S/E:** shrinks the shared principal's reach and attributes catalog reads to this service. **Residual:** a new static client secret (rotation deadline declared on the ExternalSecret). The env ref is `optional: false`, so an unseeded Vault entry stops the pod loudly instead of running without a credential. **Rollback:** revert. Note that the gitops change needs the live client and Vault entry first (runbook 0009, "Catalog readers").

- **2026-11-04** — **Product-catalog read moves to this service's own M2M identity.** `ProductCatalogClient.getByCode` (service side: the client switch; the new Keycloak client, its ExternalSecret and the grant land in the infra PR) now authenticates with the named OIDC client `m2m` (`openbank-card-issuance`, ROLE_API plus the narrow `catalog:read` scope) instead of the shared `openbank-services` principal. product-catalog admits it by name on `catalog.read` only (`service-named-catalog-read`); `catalog.list` and all writes stay closed. **STRIDE-S/E:** narrows the shared principal's reach and attributes catalog reads to this service. The edge and its payload are unchanged; the credential is the NEW `OIDC_M2M_CLIENT_SECRET` (`card-issuance-service-m2m-oidc`, provisioned with the infra PR). **Residual:** if the live client or its Vault entry is missing, or lacks `catalog:read`, the read is denied once product-catalog enforces authorization (it is advisory today). **Rollback:** revert.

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

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For card-issuance-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied card references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-12 — OpenBao Transit leg moves to TLS (#18710)

The ADR-0262 DEK unwrap (`OpenBaoTransitDekUnwrapper`) carried the Kubernetes-auth service-account JWT, the
OpenBao client token and the unwrapped data-encryption key over plaintext `http://openbao.vault.svc:8200`. It now
calls OpenBao's TLS listener `https://openbao.vault.svc:8203` (certificate from ClusterIssuer `openbank-ca`), and
`openbank.card.envelope.bao-ca-file` names the PEM trust anchor (`ca.crt` projected from the new
`card-issuance-openbao-client-tls` Certificate). That CA alone is trusted for this leg, not the JVM's public roots
(**S/I/T**). No new caller, route, role or authority. **Residual:** OpenBao re-reads its listener certificate only on
restart or SIGHUP, so a pod outliving the 90-day certificate serves an expired one; and the plaintext 8200 listener
stays until the second #18710 change removes it. Rollback: revert; 8200 still answers until then.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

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

## Independent staff review for card transitions (#20857)

The operator form sends a staff access token to the fixed `/api/v1/cards/{id}/lifecycle-proposals`
routes for block or cancel. The assistant can draft the typed fields. It receives no bearer token
or approval-store key. The server requires the native staff role and authorization for the selected
transition on each vote. Both participants need an interactive login, a signed person identifier,
strong authentication and a passkey step-up at most five minutes old.

| Threat | Control |
|---|---|
| Spoofing or elevated privileges | The service reads both identities from the verified staff principal. A different username for the same person cannot sign off. A maker POST can only create a pending request. |
| Tampering and replay | The service compares the stored action, resource, source state, target, revision, reason, nonce, maker and fingerprint. The checker supplies a vote and the reviewed fingerprint. The operator branch refuses generic dispositions and consumes a successful vote once. |
| Repudiation | The proposal ID links the maker, checker and decision. The service uses the checker subject for the native command. Keep only a short case reference in the reason. |
| Disclosure | The native review returns the reason and maker reference to an eligible reviewer. Queue entries identify targets. Treat both as staff data and exclude them from model prompts and application logs. |
| Availability | Pending proposals expire after fifteen minutes. Redis failure blocks disposition. A crash between execution reservation and aggregate commit requires human reconciliation before any new proposal. |

A card can return to ACTIVE between review and dispatch. Flyway V14 adds an optimistic revision
and advances it on every update, including an older writer during a rolling upgrade. A stale write
must abort the transaction containing the status event. Deploy V14 before deploying version-aware
writers. Removing the application feature can leave the additive column and trigger in place.
A full schema rollback requires all version-aware writers stopped and outstanding proposals expired.
The inbox exposes proposal IDs, resource IDs and action names. It omits audit reasons and card details.
The existing staff and service flows keep their native controls.

Evidence: `CardLifecycleProposalContractTest`, `CardServiceTest` and `CardOutboxAtomicityIT`.
