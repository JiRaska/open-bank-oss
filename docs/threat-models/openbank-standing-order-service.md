<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-standing-order-service

- **Date:** 2026-08-03
- **Status:** Lightweight STRIDE (ADR-0030 D2). **Money-path-adjacent** (recurring payment instruction, execution initiation) — listed in `rules.yaml: money_path_services` (issue #2188).
- **Purpose:** Standing orders — recurring payment instruction lifecycle (create/amend/pause/resume/cancel) and the daily due-date sweep that initiates the actual transfers (ADR-0114).

## 1. Scope & purpose

The standing-order service stores a customer's recurring payment instruction and, once a day,
sweeps for due orders (`StandingOrderExecutionScheduler`), writes a transactional-outbox row per
due order, and dispatches `standing-order.due.v1` to Kafka. `StandingOrderDueConsumer` (#889)
picks each due event up and, for a `SEPA_CREDIT` order, initiates the real credit transfer via
`openbank-sepa-payment`'s `POST /api/v1/sepa-payments` — a gated money-path service that owns the
irreversible debit (sanctions/AML gate, Temporal workflow, ledger booking). For `DOMESTIC`/
`INTERNAL` orders, a creditor IBAN resolving to an account of the SAME party books directly via
`openbank-transaction-service` as a same-day `TRANSFER` (own-account move, no screening gap — see
§4); any other outcome (a different party's account, or no resolvable account) is recorded as a
failure, never silently dropped or mis-routed.

The service is **money-path-adjacent**: it authorises and schedules the instruction and triggers
the transfer, but the fund movement itself lives downstream — the same class as
openbank-sdd-service.

## 2. Data flow (DFD)

```
[Customer Edge / Admin-UI] --HTTPS--> [openbank-standing-order-service]
                                           |
                     daily sweep (Quarkus scheduler)
                                           |---> [outbox -> Kafka: standing-order.due.v1 / standing-order.failed.v1]
                                           |
                     SEPA execution   -----|---> [openbank-sepa-payment] (SCT, money-path)
                     DOMESTIC/INTERNAL -----|---> [openbank-account-service] (IBAN -> accountId/partyId lookup)
                     (own-account only) ----|---> [openbank-transaction-service] (TRANSFER, money-path)
                     outcome           --- |---> [confirmExecution / recordFailure -> order state + outbox]
```

- **External entities:** customer-edge (authenticated customer), admin-UI (ROLE_OPERATOR),
  sepa-payment / account-service / transaction-service (M2M callees).
- **Trust boundaries:** edge → service (OIDC + OPA sidecar; the GitOps manifest declares
  `AUTHZ_ENFORCE=true` for the `@Authorize` pause action); service → Kafka (mTLS via Strimzi);
  service → sepa-payment (OIDC client credentials,
  `openbank-services` client, ROLE_OPERATOR accepted by sepa-payment's createPayment); service →
  account-service (same client, ROLE_OPERATOR accepted by `account.read`, read-only IBAN lookup,
  new — #889 follow-up); service → transaction-service (same client, ROLE_OPERATOR accepted by
  `transaction.create`, new — #889 follow-up, see §4 for why this path is scope-limited).
- **Assets:** standing-order instructions (debtor/creditor IBAN, BIC, amount, currency, schedule,
  remittance info), execution history, idempotency keys.

## 3. Authn/Authz

- All REST endpoints: `@RolesAllowed` (ROLE_CUSTOMER for own orders, ROLE_OPERATOR/ROLE_ADMIN for
  operator surface), verified by `StandingOrderSecurityTest` and `StandingOrderSecurityContractTest`.
- OPA sidecar deployed (ADR-0034 Phase 5); the GitOps manifest declares
  `AUTHZ_ENFORCE=true` for `standingOrder.pause`, the only `@Authorize` method. The advisory
  observation window had no pause requests or authorization decisions, so a positive live
  customer-edge call and PDP availability still need verification after rollout (#12324).
- Execution calls to sepa-payment are service-to-service (OIDC client credentials via
  `OidcClientRequestReactiveFilter`), not ambient authority.
- **`standingOrder.pause` is identity-scoped, not role-only (GHSA-58jq-9hq3-66jr, #4228).**
  `standing_order_rest_ext.rego` grants it two ways and only two: `operator-standing-order-pause`
  for HUMANS holding ROLE_OPERATOR/ROLE_ADMIN, now carrying
  `not startswith(input.principal.id, "service-account-")`; and `m2m-standing-order-pause`, pinned
  to the single client id `service-account-openbank-edge`. Before this, the role branch was the
  ONLY reason and it admitted every backend service — measured against
  `standing-order-opa-bundle.yaml`, `service-account-openbank-services` + ROLE_OPERATOR resolved
  exactly `["operator-standing-order-pause"]`. The identity-scoped grant had to land in the same
  change rather than after it, because unlike vop/fx/ledger this action has a real M2M caller and
  an exclusion alone would have broken customer self-service pause. The pin is one client id
  rather than `startswith("service-account-")`: pausing mutates a customer's payment schedule and
  has exactly one legitimate caller, so any-service-account would re-create the exposure.
  OPA grants the action class only. Ownership is decided in the handler from the verified
  token (`CustomerContext`, #17843): customer-edge without `X-Customer-Party-Id` is refused,
  and a header cannot name a different party than the order. The previous sentence claimed
  the handler already enforced the header; it used the header only as an actor label and
  treated absence as `system`, so a direct call with the edge token could pause, resume or
  cancel any order. Customer-edge still checks ownership before it forwards, and that check
  is no longer the only one.
- The scheduler/consumer path has no human in the loop by design; there is no operator
  force-execute endpoint.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged `standing-order.due.v1` event initiates a transfer | Kafka mTLS (Strimzi) on the topic; consumer validates orderId shape and required debtor fields, records failure on malformed events; sepa-payment re-authenticates the M2M caller and applies its own sanctions/AML gate |
| **T**ampering | Alter amount or creditor IBAN on the stored instruction or in flight | Order mutations go through the authenticated REST surface with `@RolesAllowed`; TLS in transit; amount is carried in minor units with currency-explicit conversion (`CurrencyCode.defaultFractionDigits`) — no float path |
| **R**epudiation | Customer denies creating or amending the order | AuditEvent per order action; outbox-backed execution history (confirmExecution / recordFailure) ties every transfer attempt to the order and its deterministic `so-exec-{orderId}-{executionDate}` key |
| **I**nfo disclosure | Leak creditor/debtor IBANs via logs, errors, or metrics | Consumer logs truncate payloads (`%.300s`) and never log full request bodies; error bodies carry codes only; metrics are low-cardinality (ADR-0077/0079) |
| **D**oS | Duplicate execution from Kafka redelivery or scheduler re-run; poison-pill event wedges the group | Deterministic idempotency key `so-exec-{orderId}-{executionDate}` reused as sepa-payment's `Idempotency-Key` (SEPA) and as `InitiateTransactionRequest.idempotencyKey` (own-account transfer, #889 follow-up) — a redelivery replays the same outcome instead of double-paying either way; consumer swallows and acks any failure (parse, rail, DB) so one bad event cannot wedge the group |
| **E**oP | Abuse an operator role to redirect a standing order to an attacker's IBAN | Order amendment is an authenticated write on the customer's own order (customer) or a logged operator action; the SEPA execution step re-runs sepa-payment's sanctions/AML screening on every execution, so a redirected creditor is screened at debit time, not only at order-creation time. **The own-account transfer path (DOMESTIC/INTERNAL, #889 follow-up) has no screening of its own** — `transaction-service`'s raw TRANSFER carries none — so it is deliberately restricted to creditor accounts belonging to the SAME party as the order (`resolveOwnAccountCreditor` compares `creditorPartyId` from the account-service lookup against the order's own `partyId`); a creditor resolving to a DIFFERENT party is refused rather than silently auto-routed around the screening `domestic-payment`'s `INTERNAL_CLIENT` scope would otherwise apply |

## 5. Residual risks / assumptions

- **Enforcement rollout:** the GitOps manifest sets `AUTHZ_ENFORCE=true`, but this single-replica
  Deployment has no canary. OPA enforcement applies only to `standingOrder.pause`; the other REST
  actions remain `@RolesAllowed`-only. Verify the live edge pause path and PDP health before
  treating the manifest change as an effective authorization control (#12324).
- **Partially-wired rails (#889):** `DOMESTIC`/`INTERNAL` orders now execute when the creditor IBAN
  resolves to an account of the SAME party as the order (own-account move, transaction-service
  `TRANSFER`, no screening needed — the same case `domestic-payment` itself skips AML/sanctions for).
  A creditor IBAN that resolves to a DIFFERENT party, or to no internal account at all (genuinely
  external CZ payment), still records a failure each due day rather than being wired — the former
  because it would bypass `domestic-payment`'s `INTERNAL_CLIENT` screening, the latter because the
  external CZ clearing rail needs an IBAN→BBAN conversion this service does not implement. Both are
  visible as repeated failure events, never silent; tracked as a #889 follow-up.
- **Scheduler single-writer:** the daily sweep relies on the outbox claim protocol
  (`StandingOrderOutboxClaimIT`) to avoid double-dispatch across replicas; idempotency at
  sepa-payment is the backstop if that ever regresses.

## 6. Change log

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `standing_order_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-10-08** — **OPA authorization ENFORCED (`AUTHZ_ENFORCE=true`, #12324).** `standingOrder.pause`, the only `@Authorize` method, now blocks on a deny (403) and fails closed when the PDP is unreachable (503); before this the decision was advisory. Checked with `opa eval` against the deployed `standing-order-opa-bundle` ConfigMap (identical to the repo copy): customer-edge's self-service pause (`service-account-openbank-edge`) is allowed via `m2m-standing-order-pause`, staff `ROLE_OPERATOR`/`ROLE_ADMIN` via `operator-standing-order-pause`; the shared `openbank-services` account (in every realm's role set), every `ROLE_API` per-service account, compliance, viewer, a customer bearer, an AI agent and an anonymous caller are denied. With `standing_order_rest_ext.rego` removed from the bundle, the edge and operator cells turn DENY. Live evidence: zero `openbank_authz_decisions_total` series and zero `pause` requests for this service over the 8-day Prometheus window, so no observed caller is affected. Residual: the workload is a plain Deployment, so there is no canary analysis; resume/cancel/record-execution are still `@RolesAllowed`-only and never consult OPA. Rollback: set `AUTHZ_ENFORCE` back to `"false"` and restore the allowlist entry in `check-authz-enforce-money-path.py`.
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

- **2026-09-21** — Business multi-signature on creation (#10281, ADR-0312 addendum). A standing
  order created under `X-Acting-For` for a legal entity is no longer created on one person's word:
  customer-edge `createStandingOrder` asks delegation-service `signing/evaluate` (kind
  `STANDING_ORDER`, banded by the per-execution amount, never the trusted-payee shortcut) and, when
  more than one signature is required, holds the exact create body as an approval request (202)
  instead of calling this service. The last co-signature releases it here once, through the
  single-use `release-claim`, with `Idempotency-Key = approvalId`; the frozen body keeps the
  `idempotencyKey` minted at hold time, so a replayed release cannot create a second order. No new
  endpoint, caller or role on this service: the caller is still customer-edge, the body shape is
  unchanged, and the party is still the entity. Residual: pause/resume/cancel stay
  single-signature — none of them creates or enlarges an outflow. Proven by
  `BusinessRecurringApprovalIT` (edge) and `BusinessSigningApiIT` (delegation-service).
  **Edit is an atomic replace.** An edit used to be create-then-cancel from the client, so a
  held replacement released later would run alongside the original until someone cancelled it —
  a double debit. `POST /api/v1/standing-orders` now takes `replacesStandingOrderId`:
  `StandingOrderRepositoryImpl.replace` cancels the original with a conditional update (same party,
  ACTIVE or PAUSED) and inserts the replacement in ONE transaction; a mismatch writes nothing
  (422). A replay of the same `idempotencyKey` returns the order already created. The edge checks
  the replaced order belongs to the caller before any signing. Proven by `StandingOrderReplaceIT`
  (one ACTIVE order after replace, same `xmin` on both rows, replay no-op, refused replace
  unchanged).

- **2026-09-06** — Create DTO rejects a non-positive amount at the trust boundary (#8351
  burn-down). `CreateStandingOrderRequest.amountMinorUnits` is a Kotlin primitive, so Jackson
  silently substitutes 0 when the field is omitted — an undocumented bypass that would have
  created a zero-amount order; a new `init { require(amountMinorUnits > 0) }` turns the
  omission (and an explicit 0/negative) into a 400 via libs-runtime. Shipped split across two
  PRs (the api-contract gate requires a spec-only diff to reclassify a breaking document
  change as a correction, ADR-0048 D5): #8968 corrected the POST request schema in
  openapi.yaml (1.6.0) — it previously named fields the DTO never had (`debtorAccountId`,
  `amount`, `currencyCode`) and omitted five the DTO requires — and the follow-up code PR
  adds the `init` guard. No new endpoint, caller, role or network edge; the schema now
  understates nothing the code demands, so the change removes ambiguity rather than adding
  surface.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or payment-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-17** — DOMESTIC/INTERNAL execution routing + premature-completion fix (#889).
  **New trust boundaries added to §2:** service → account-service (`AccountServiceClient`,
  read-only IBAN lookup) and service → transaction-service (`TransactionServiceClient`, `TRANSFER`).
  Before this, every real standing order (the app only ever sends `DOMESTIC`/`INTERNAL`) fell to
  the unrouted `else` branch and failed on every due date, forever — accepted, shown ACTIVE,
  silently dead. Now: a creditor IBAN resolving to an account of the SAME party as the order books
  as a same-day `TRANSFER` (own-account move, no AML/sanctions gap — see §4 EoP row for why the
  same-party check is load-bearing, not incidental). A different party, or no resolvable account,
  still fails cleanly — the former needs `domestic-payment`'s screened `INTERNAL_CLIENT` path, the
  latter needs a BBAN-clearing rail this change does not build; neither is silently mis-routed.
  Independently, `StandingOrder.recordExecution` no longer completes a `ONCE` order at scheduling
  time (before the payment is even attempted) — only `confirmExecution` does, once the payment is
  actually confirmed, closing a gap where a failed one-off payment ended up `COMPLETED` with zero
  money moved and no failure ever recorded (`recordFailure`'s `ACTIVE`-only guard threw and was
  swallowed). Updated §2 (DFD, trust boundaries), §4 (DoS/EoP rows), §5 (residual risk reworded from
  "unwired" to "partially wired, and why the remaining gap is deliberate"). Rollback: revert the
  commit — the consumer falls back to recording a failure for every DOMESTIC/INTERNAL order, same
  as before this change, not a partial or inconsistent state.
- **2026-08-09** — `standingOrder.pause` narrowed from a role-only grant to an identity-scoped
  one (GHSA-58jq-9hq3-66jr, issue #4228): added `m2m-standing-order-pause` pinned to
  `service-account-openbank-edge`, then the `not startswith(input.principal.id,
  "service-account-")` exclusion on `operator-standing-order-pause`. Covered by
  `standing_order_rest_ext_test.rego` (9 cases; stripping either half reddens a disjoint subset).
- **2026-08-03** — Initial lightweight threat model (ADR-0030 D2), written for the
  `money_path_services` classification (issue #2188).
- **2026-09-21** — **Own machine identity for order execution (#10486 batch 1).** Both execution legs — `TransactionServiceClient` (DOMESTIC/INTERNAL) and `SepaPaymentClient` (SEPA) — now mint their bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-standing-order` (`ROLE_API` only). transaction-service grants it `transaction.create` (`service-standing-order-transaction-create`) and sepa-payment grants it `sepaPayment.create` (`service-standing-order-sepa-payment-create`), nothing else. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/standing-order-service` (`client_secret`), projected by the `standing-order-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create` and `sepaPayment.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-10-17** — **`TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; the outcome of the call is now explicit (`StandingOrderDueConsumer.submitTransfer`): only 400/422 are business rejections recorded as a failed execution; a normal return confirms; everything else - 401/403/404/409, other 4xx, 5xx, timeouts and a response body that does not bind (the 2xx status is then not proven) - is rethrown for retry/DLQ, never confirmed and never recorded (the idempotency key makes a retry converge). `TransactionClientOutcomeIT` drives real 422/503/429/2xx answers. **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same NAMED oidc-client `m2m` (Keycloak client `openbank-standing-order`) and the same `SyntheticTaintClientFilter` registration - `M2mOidcClientIdentityWiringTest`-style wiring assertions and the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class) pin that. What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-03** — **SEPA_CREDIT orders refused unless the currency is EUR (#11938).** A
  `SEPA_CREDIT` order executes as an SCT through sepa-payment, which is euro-only and (since #11931)
  refuses any other currency with 400. The order itself accepted any currency, so a non-EUR one was
  stored ACTIVE and then failed on every due date. **Tampering / input validation:**
  `StandingOrderService.create` now calls `SepaCreditSchemeRules.requireRailCurrency` first — before
  the idempotency lookup and before any row — so both a new order and an edit
  (`replacesStandingOrderId`) answer **400 `CURRENCY_NOT_ALLOWED`** (service-owned ADR-0326 code,
  same code and title as sepa-payment/sepa-instant), the violation names `currency` and never echoes
  the value, and nothing is created or cancelled. `DOMESTIC` / `INTERNAL` are unchanged. Sandbox data
  checked read-only before the change: no `SEPA_CREDIT` row exists at all (2 DOMESTIC/CZK, both
  CANCELLED), so no stored order is affected and the execution path needs no change — a hypothetical
  legacy row would still be refused by sepa-payment and recorded as a failure. No new endpoint,
  caller, privilege or event. Rollback: revert the commit.


## Pension integration boundary (ADR-0334/0335, #12435)

**Pension contribution scheduling.** This integration adds the `pension` namespace to `standing-order-service-ingress-allow-list`.
That grants namespace-wide network reachability to the selected provider pods; it does not
restrict traffic to one workload and does not grant an application action. The pension REST
client uses its own `openbank-pension` client-credentials identity for `POST /api/v1/standing-orders and DELETE /api/v1/standing-orders/{id}`.

**Threat and required controls.** Creation and cancellation change future payment execution. A supplied party or order id is not proof of ownership; providers must bind the requested action to the entitled party and account. Creation must retain durable idempotency, and cancellation must reject unrelated orders.
Compromise of any admitted namespace workload is therefore a network threat, while compromise
of the pension client credential reaches whichever actions its provider authorization permits.
Keep token validation, identity-scoped authorization and the provider's domain checks enabled.

**Rollout dependency and proof limits.** The integration depends on #12419 for scoped downstream
authorization; the allow-list change alone does not prove that grant is deployed or correct.
Review the corresponding provider grant and negative caller/ownership tests before enabling
this integration. Consumer contracts pin request/response shape; they do not prove a live token
or account entitlement. No live deployment verification is claimed by this documentation update.

### Provider TLS build and rollout

The production build requires client certificates for an HTTPS listener when its server
key material is configured. This property is fixed at build time; setting only a runtime
environment variable cannot upgrade an image built without it. Preserve the HTTP listener
during rollout. First publish a compatible signed provider image, then configure the
private-CA listener and certificate rotation, and finally switch pension callers to HTTPS.
OIDC and policy checks continue to authorize business operations independently of TLS trust.
Roll back caller URLs before removing the provider listener or reverting its image.

## Parallel private-CA listener preparation

The GitOps workload prepares an additional TLS 1.3 listener on port 8443 using a
separate server-auth Certificate signed by `openbank-ca`, DNS SANs matching the
Service name, and a read-only certificate/key/CA mount. Client certificates are
required; existing OIDC and business authorization remain required independently.
The HTTP listener remains for existing callers. Pension's HTTP URL is retained
until the reviewed listener rollout and client configuration are verified, after
which its HTTPS cutover must regenerate the port-scoped network policies. Current
policy generation also admits the admin BFF on the
new port; this does not grant a client certificate or bypass application policy.
Certificate issuance must precede workload rollout. Rollback removes the parallel
listener preparation while existing HTTP callers remain unchanged; after caller
cutover, revert caller URLs and policies before removing the listener.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-31** — **The creditor-IBAN lookup now uses the generated account-service client (#13169, ADR-0319).** The hand-written `GET /api/v1/accounts/iban/{iban}` interface is replaced by `AccountServiceClient : AccountsApi`, generated from account-service's own `openapi.yaml` (`openbank-client-account`), and the consumer reads the answer through its `AccountClient` facade. **No trust-boundary change:** same route, same config key and URL, same M2M OIDC filter, same synthetic-taint filter, no new header. The own-party boundary is preserved: only a found account whose `partyId` equals the order's party yields a transfer target; a 404, any other status, a failed or unreadable lookup, or another party's account still records the execution as failed. **Residual risk:** `id` and `partyId` now bind as UUIDs, as the spec declares; a non-UUID value fails the bind and reads as an unresolved creditor (failure recorded), never as a target. A coroutine cancellation during the lookup is now rethrown instead of being recorded as a failed execution. Rollback: revert the commit.

- **2026-11-04** — **The TLS listener no longer accepts a client certificate as a login (#12511).** `client-auth: required` also registers Quarkus's mTLS authentication mechanism, so any certificate the private CA signed became an authenticated `SecurityIdentity` with no bearer. `%prod` now restricts `/api/*` to `auth-mechanism: bearer` with `policy: authenticated` (GET `/api/v1/info` and `/api/v1/config` stay public metadata), so the certificate is transport authentication only and the OIDC bearer is the only identity a route or OPA sees, identically on both listeners. **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every caller already sends its own bearer. Proven by `StandingOrderListenerAuthParityIT` (production listener shape, real HTTP) and gated by `mtls-bearer-only`. **Rollback:** revert the commit (re-opens the path).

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

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For standing-order-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied standing-order references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-22 — Customer scope is decided from the verified token (#17843)

`StandingOrderResource` now resolves `CustomerContext` on every route. A customer-acting
caller (customer-edge) without `X-Customer-Party-Id` cannot list, read, create, pause,
resume or cancel. A customer-scoped call reaches only the named party's orders; the
unfiltered list and `record-execution` / `record-failure` refuse that caller. Staff and
other machine callers, including pension-service, that send no header stay unscoped.
No new endpoint, role, or network edge. Residual: resume and cancel still have no
`@Authorize`, so OPA is not consulted for those writes; the handler ownership check is
what stops a customer-acting token from changing another party's order.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

### Retained transaction workers (#20857)

Both retained transaction deployments in `transaction-temporal-workers.yaml`
set `AUTHZ_FOUR_EYES_NATIVE`. An older worker image might ignore that setting.
Before routing work, verify enforcement on the actual revision and keep the
service's own checks for scheduled standing-order execution independent of transaction review.
Check that a transaction retry cannot be interpreted as a second scheduled occurrence.
The worker setting changes neither this service's ingress nor its grants.
