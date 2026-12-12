<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-sdd-service

- **Date:** 2026-06-19
- **Status:** Lightweight STRIDE (ADR-0030 D2). **Money-path-adjacent** (mandate management, collection initiation).
- **Purpose:** SEPA Direct Debit — mandate lifecycle (B2C Core/B2B) and collection file generation.

## 1. Scope & purpose

The SDD service manages Direct Debit mandates (creation, amendment, cancellation) and generates
PAIN.008 collection instruction files for submission to the scheme. A mandate authorises the creditor
to debit the debtor's account. The actual fund movement is initiated via `transaction-service` (a
gated money-path service); SDD is **money-path-adjacent** — it authorises and shapes the collection
instruction, but the irreversible debit lives downstream.

## 2. Data flow (DFD)

```
[Customer Edge / Admin-UI] --HTTPS--> [openbank-sdd-service]
                                           |
                     mandate validation ---|---> [party-service] (debtor identity)
                     collection trigger ---|---> [transaction-service] (debit, money-path)
                     outbox events     ---|---> [Kafka: sdd.mandate.created, sdd.collection.initiated]
```

- **External entities:** customer-edge (authenticated), admin-UI (ROLE_OPERATOR).
- **Trust boundaries:** edge → service (OIDC + OPA); service → transaction-service (mTLS + OIDC, fail-closed);
  service → `opa` PDP sidecar over loopback (`localhost:8181`, no cross-namespace ingress — the port name
  `opa` is in `gen-network-policies.py`'s `SIDECAR_LOCAL_ONLY_PORT_NAMES`, so it is not published to sdd's
  caller set). Residual, and shared with every service that runs this sidecar: the unconditional
  same-namespace NetworkPolicy rule still reaches 8181 from co-tenant pods, because NetworkPolicy cannot
  express "loopback only".
- **Assets:** mandate data (IBAN, BIC, mandate reference, signed mandate PDF), collection schedule, debit amounts.

## 3. Authn/Authz

- All REST endpoints: `@RolesAllowed` (ROLE_OPERATOR, ROLE_ADMIN, ROLE_PAYMENTS, ROLE_API; reads also
  ROLE_VIEWER), verified by `SddSecurityTest`.
- Fine-grained authorization: ten `@Authorize` sites over seven actions (`sdd.create`, `.list`, `.read`,
  `.approve`, `.update`, `.delete`, `.authorise`), evaluated by the `opa` PDP sidecar against
  `data.openbank.rest.allow` — base `rest.rego` plus `sdd_rest_ext.rego`.
- **`AUTHZ_ENFORCE` is `false` — advisory. Decisions are evaluated and logged; none are blocked.** Until it
  is flipped, the `@Authorize` layer is evidence, not a control, and `@RolesAllowed` plus the customer-edge
  ownership (IDOR) check are the only enforcing gates. Tracked in #3679; the flip needs the live advisory
  decision log to show an empty would-DENY population for real callers.
- Policy shape (`sdd_rest_ext.rego`): `operator-sdd-write` excludes `service-account-*` identities outright
  — the shared `openbank-services` client carries ROLE_OPERATOR and every `client_credentials` JWT is
  classified HUMAN, so a role-only write rule would be a fleet-wide mandate-write primitive.
  `edge-service-sdd` names `service-account-openbank-edge` and enumerates only the five actions the customer
  app has a route for; `sdd.approve` (bank-side B2B verification) and `sdd.authorise` (the decision that
  books the debit) are withheld from it. `sdd.authorise` has no M2M rule at all — no caller for it exists.
- Collection initiation calls to `transaction-service` are service-to-service (OIDC client credentials, OPA policy).
- Mandate amendments require re-confirmation (SCA) for customer-initiated changes.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Rogue service initiates collection without valid mandate | Mandate reference validated before every collection; OIDC service identity on downstream calls; `@RolesAllowed` gate |
| **T**ampering | Alter collection amount or IBAN in flight | TLS in transit; amount/creditor stored in mandate record (immutable after signing); `X-Request-ID` idempotency on collection initiation |
| **R**epudiation | Debtor denies authorising mandate | Mandate signed at creation and stored; AuditEvent per mandate action; SCA evidence (ADR-0021) for customer-initiated mandates |
| **I**nfo disclosure | Expose mandate IBANs via error bodies or metrics | Error bodies contain codes only (no IBAN); metrics are low-cardinality (no IBAN/amount labels, ADR-0077/0079) |
| **D**oS | Flood mandate creation or collection trigger | `@RolesAllowed` gate; idempotency key guards duplicate collection; rate limit at ingress |
| **E**oP | Use mandate to debit more than authorised amount | Amount validated against mandate ceiling before collection; downstream transaction-service is authoritative amount boundary |

## 5. Residual risks / assumptions

- **Mandate PDF storage:** signed mandate PDFs stored in-cluster object store — access restricted to ROLE_OPERATOR/ADMIN; encryption at rest via CNPG volume encryption.
- **B2B mandate confirmation:** creditor-side B2B mandates skip the debtor pre-notification requirement — intentional per SEPA B2B rules; documented in the SDD operational runbook.
- **Collection file SFTP:** PAIN.008 files delivered to the scheme via SFTP; credentials in OpenBao. SFTP key rotation is a manual operational step.

## 6. Change log

- **2026-11-19** — **Idle-expiry sweep enabled per environment, with an event and per-item isolation (ADR-0036 §B).** `MandateExpiryScheduler` moves `ACTIVE`/`SUSPENDED` mandates idle for 36+ months to `EXPIRED`. The code default stays `false`; the sandbox manifest sets `OPENBANK_SDD_EXPIRY_ENABLED=true`, so the kill switch is a manifest change, not a revert. Each mandate is expired in its own transaction (`MandateExpiryWriter`, `@WithTransaction`) that also appends `sdd.mandate.expired.v1` to `sdd_outbox` (an additive event type, same envelope as the other `sdd.mandate.*.v1` events), so downstream consumers learn of every expiry and the status change cannot commit without its event. **STRIDE-R:** the expiry is no longer a silent state change: the outbox event and the `openbank.sdd.mandate.expiry.expired` / `.failed` counters record it. **STRIDE-D / integrity:** one failing row is logged and counted and the sweep continues; before, the first failure aborted the run and left every later mandate unswept. **STRIDE-T:** no new endpoint, caller, credential or privilege; the sweep runs in-process on the existing cron. The first sandbox run was measured read-only on 2026-11-19: 1 of 100 live mandates qualifies. **Residual:** expiry is not reversed by switching the flag off; an `EXPIRED` mandate stays expired and a new mandate is needed. Rollback: set the env var to `false`.
- **2026-10-17** — **`TransactionServiceClient` is now GENERATED from transaction-service's `openapi.yaml` (ADR-0319).** The hand-written interface and DTOs were replaced by a sub-interface of the client built in `openbank-client-transaction`; the collection debit keeps its fields and `dueDate` is parsed to a date before sending (a non-ISO date is dead-lettered instead of earning a 400). A non-2xx answer arrives as an exception: 409 is still an idempotent success and any other status still throws `SddDebitFailedException` for dead-lettering. **STRIDE-T/S (trust boundary):** the outbound call is the same route, the same NAMED oidc-client `m2m` (Keycloak client `openbank-sdd`) and the same `SyntheticTaintClientFilter` registration, pinned by the existing `M2mOidcClientIdentityWiringTest`-style wiring assertions and by the consumer pact (literal `/api/v1/transactions`, replayed by transaction-service's `@PactFolder` class). What changes is where the request/response types come from: the provider's own spec, so a spec change now fails this service's compile instead of production, and the request carries the spec's full optional field set serialised as `null` (transaction-service ignores them). No new credential, no new scope, no new network path. Rollback: revert the commit (the hand-written client returns).
- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `sdd_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; as a kernel (ADR-0327) repository since #11874 it is covered with no change of its own. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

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

- **2026-09-21** — Business multi-signature on mandate creation (#10281, ADR-0312 addendum). A
  mandate authorised under `X-Acting-For` on a legal entity's account gives a creditor a standing
  right to debit it, so customer-edge `createSddMandate` now asks delegation-service
  `signing/evaluate` (kind `SDD_MANDATE`) first. This service stores no per-mandate maximum, so
  the evaluation always takes the strictest rule; a client-stated maximum is not accepted, because
  nothing here would enforce it. When more than one signature is required the exact register body
  (server-minted UMR included) is held as an approval request (202) and posted here once, on the
  last co-signature, via the single-use `release-claim` with `Idempotency-Key = approvalId`; the
  UMR is frozen with it, so a replay is refused as a duplicate mandate. No new endpoint, caller or
  role on this service. Residual: the initiator's PAYMENT_INITIATION challenge for a mandate links
  the creditor identifier only (there is no amount), so a challenge with no linking data at all
  would also be accepted at consume — sca-service's rule for an amount-less consume; the payload
  hash co-signers sign binds the whole mandate.

- **2026-09-06** — Replay-safe collection authorisation (#8351, ADR-0289). `SddMandateService.authorise`
  now short-circuits when the instruction's `dueDate` equals the mandate's `lastCollectionDate`: a
  retried authorise of the same collection replays the stored policy decision with no `save` and no
  outbox append. The collection's downstream dedup key (`so-sdd-{mandateId}-{umr}-{dueDate}`) was
  already the natural idempotency key; this removes the double side effect upstream of it. No new
  caller, endpoint or privilege. Rollback: revert.
- **2026-09-03** — Four-eyes assessment (#8359, ADR-0034 D-criteria as applied in the #938 sweep).
  Per-verb caller audit over all seven actions: **`sdd.approve` (B2B mandate confirmation) is now
  four-eyes-gated** via `rules.yaml: four_eyes.actions` — the confirmation authorises every future
  collection against the debtor, and its caller set is human-only (the edge grant deliberately
  excludes it; `operator-sdd-write` excludes every `service-account-*`). Exact action, not the
  `approve` verb: the verb would also flag `lending.approve` (already maker-checker in-app) and pull
  non-money-path `dispatch.approve` into the grantable gate. **`sdd.authorise` assessed,
  NOT gated:** it is the bulk authorisation of inbound collections whose designed caller is clearing
  automation (not built yet — `sdd_rest_ext.rego` header), so gating it today covers no real caller
  and plants the trap the `four_eyes.verbs` guardrail describes. When that caller ships, the operator
  authorise-by-hand path gets its own distinct action and that is gated instead.
  `sdd.create/update/delete` are edge-reachable customer self-service with effect on future debits
  only — ungateable per the guardrail. Four-eyes enforcement itself remains off fleet-wide
  (`authz.four-eyes.enforce`, ADR-0155) — the wiring sets the decision flag, nothing pauses yet.
  Correction: §3's "`AUTHZ_ENFORCE` is `false` — advisory" was stale — flipped to `true` on
  2026-08-10 (#4427); the `@Authorize` layer is an enforcing control today.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal transaction REST edge through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or payment-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `accountId` on listMandates and `debitDate` on assessRefund. Both handlers are non-suspend and threw at the method boundary. `debitDate` is the input to the refund-window arithmetic (8-week / 13-month), so a request missing it must be rejected rather than defaulted — an UNPARSEABLE date is a different class and already 400 via `DateTimeExceptionMapper`. No new caller or boundary. Rollback: revert.
- **2026-06-19** — Initial lightweight threat model (ADR-0030 D2).
- **2026-08-06** — OPA PDP sidecar bootstrapped (#3679/#3807). Section 3 corrected: it had claimed
  `@RolesAllowed(ROLE_CUSTOMER, …)` (a role this resource never lists) and section 2 claimed an
  `edge → service (OIDC + OPA)` boundary while **no PDP sidecar and no policy bundle existed for this
  service at all** — so every `@Authorize` annotation was inert and there was not even a decision to log.
  The sidecar, the bundle and `sdd_rest_ext.rego` now exist; the loopback PDP boundary is recorded in
  section 2 and the authorization model in section 3. `AUTHZ_ENFORCE` remains `false`, deliberately.
- **2026-09-21** — **Own machine identity for the collection settlement (#10486 batch 1).** `TransactionServiceClient` now mints its bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-sdd` (`ROLE_API` only); transaction-service grants it exactly `transaction.create` (`service-sdd-transaction-create`). **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/sdd-service` (`client_secret`), projected by the `sdd-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-10-03** — Outbox moved onto the kernel outbox v2 repository (ADR-0327 phase 3, #11652):
  `SddOutboxRepositoryImpl` extends `AbstractPanacheOutboxRepository`, which claims by aggregate
  head (per-mandate event order now holds under any replica count, including the canary window),
  parks a failed head behind `next_attempt_at` backoff, and batches `markSent`.
  `V6__outbox_v2.sql` is additive only (`next_attempt_at` column + two partial indexes,
  `IF NOT EXISTS`). No new flow, surface, principal or data class: `append` still joins the
  mandate write's single `@WithTransaction` boundary (T on the mandate/event pair unchanged —
  `SddOutboxAtomicityIT`'s same-`xmin` proof still applies), and the publish bulkhead widens from
  1 to `OutboxDispatch.SEND_CONCURRENCY` (D), bounded per batch. Rollback: revert the commit; the
  additive column and indexes are inert under the v1 repository.


## Pension integration boundary (ADR-0334/0335, #12435)

**Pension mandate registration and cancellation.** This integration adds the `pension` namespace to `sdd-service-ingress-allow-list`.
That grants namespace-wide network reachability to the selected provider pods; it does not
restrict traffic to one workload and does not grant an application action. The pension REST
client uses its own `openbank-pension` client-credentials identity for `POST /api/v1/sdd/mandates and POST /api/v1/sdd/mandates/{id}/cancel`.

**Threat and required controls.** Registration or cancellation affects collection authority. The provider must verify the debtor party owns the stated account and must not let the caller cancel another party's mandate merely by knowing its id. Preserve mandate idempotency and lifecycle validation.
Compromise of any admitted namespace workload is therefore a network threat, while compromise
of the pension client credential reaches whichever actions its provider authorization permits.
Keep token validation, identity-scoped authorization and the provider's domain checks enabled.

**Rollout dependency and proof limits.** The integration depends on #12419 for scoped downstream
authorization; the allow-list change alone does not prove that grant is deployed or correct.
Review the corresponding provider grant and negative caller/ownership tests before enabling
this integration. Consumer contracts pin request/response shape; they do not prove a live token
or account entitlement. No live deployment verification is claimed by this documentation update.
## 2026-10-09 — Scoped mandate initiator: pension-service (ADR-0335 D6)

**2026-10-11 identity hardening (#12448):** Positive pension and edge machine matches now use
`ServiceAccountIdentity.isPrincipal`, requiring a Quarkus-verified JWT principal with nonblank
subject, `azp` equal to `openbank-pension` or `openbank-edge`, respectively, and the matching
`service-account-<azp>` preferred username. A matching principal name with another or absent
`azp` cannot gain either scope; an unrecognised `service-account-` principal remains denied even
with operator/admin roles. **STRIDE S/E:** this narrows the inbound mandate trust boundary;
creditor scoping, ownership proof, OPA actions and ordinary staff handling are otherwise
unchanged. Residual: compromise of a real authorised client credential still reaches its
declared scope. Rolling this back would restore username-only impersonation and is not a safe
fallback.

- **Elevation of privilege / Spoofing:** `service-account-openbank-pension` may `sdd.create` and
  `sdd.delete`, and nothing else; OPA's `service-scoped-payment-initiator` reads
  `rules.yaml: scoped_payment_initiators`. On top of that, `ScopedMandateService` applies three
  checks:
  - pension may register only mandates whose creditor identifier is its configured SEPA
    creditor identifier (`openbank.sdd.scoped-initiators.pension.creditor-identifier`). An
    unset value permits nothing;
  - pension must state the subject `partyId`. account-service's ownership projection, called as
    `service-account-openbank-sdd`, must confirm that the debtor IBAN is owned and active by
    that party, and that it is the very `accountId` being mandated;
  - pension may cancel only mandates whose creditor is its own.

  So pension can neither mandate a collection from another party's account, nor touch another
  creditor's mandates. Each refusal is a 403 raised before anything is persisted
  (`ScopedMandateServiceTest`).
- **Denial of service:** registration now depends on account-service for this one caller. An
  unreachable account-service fails the request. It never registers.
- **New egress:** sdd to account-service (`ACCOUNT_SERVICE_URL`; the accounts NetworkPolicy was
  regenerated).

### Declared mandate initiators

The pension service account receives its scoped mandate capability; the declared edge
service account and authenticated human operators retain their existing general capability.
An undeclared service account, anonymous principal or ordinary customer is denied before
ownership checks, mandate listing or mutation. Operator roles do not elevate undeclared
machine identities.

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
policy generation also admits the admin BFF (and the SDD KEDA interceptor) on the
new port; this does not grant a client certificate or bypass application policy.
Certificate issuance must precede workload rollout. Rollback removes the parallel
listener preparation while existing HTTP callers remain unchanged; after caller
cutover, revert caller URLs and policies before removing the listener.

## Verified mandate initiator identity (#12448, PR #12538)

- **Spoofing / Elevation of privilege:** `MandateInitiatorScopes` recognises the pension scoped
  initiator and customer-edge only through `ServiceAccountIdentity.isPrincipal` (verified JWT,
  `azp` = the client, `preferred_username` = `service-account-<azp>`), never the principal
  name, which Quarkus takes from a username claim.
- `ROLE_OPERATOR` / `ROLE_ADMIN` grant general mandate initiation only with a verified
  interactive human token (`ServiceAccountIdentity.isHumanStaff`); any other caller, including a
  machine token holding those roles, is `Denied`.
- **Rollback:** reverting the class restores name-based matching; no schema or data change.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-11-04** — **The TLS listener no longer accepts a client certificate as a login (#12511).** `client-auth: required` also registers Quarkus's mTLS authentication mechanism, so any certificate the private CA signed became an authenticated `SecurityIdentity` with no bearer. `%prod` now restricts `/api/*` to `auth-mechanism: bearer` with `policy: authenticated` (GET `/api/v1/info` and `/api/v1/config` stay public metadata), so the certificate is transport authentication only and the OIDC bearer is the only identity a route or OPA sees, identically on both listeners. **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every caller already sends its own bearer. Proven by `SddListenerAuthParityIT` (production listener shape, real HTTP) and gated by `mtls-bearer-only`. **Rollback:** revert the commit (re-opens the path).

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-14 - Sanctions screening before a collection is released (ADR-0032, ADR-0353 D4)

**Gap closed.** The service authorised a collection and emitted `sdd.collection.authorised.v1` (which
books the debtor-side debit) without screening anyone. Neither name on the mandate reached
sanctions-service, and no upstream screened it either. A mandate naming a listed creditor or debtor
moved money.

**Control.** `CollectionScreeningGate` runs after `CollectionAuthorisationPolicy` accepts, and before
the collection is stamped or the event is written. It screens the mandate's debtor and creditor names
through `POST /api/v1/sanctions/screen` and decides with the shared libs-fincrime `ScreeningPolicy`,
the same copy sepa-payment, domestic-payment and fx use:

- CLEAR / WHITELISTED: released as before.
- BLOCK (HIT, ESCALATED, or POTENTIAL_HIT above 0.85): `REJECT` with EPC reason `RR04`, CRITICAL AML case.
- REVIEW (POTENTIAL_HIT at or below 0.85): `REJECT` `RR04` ("held for sanctions review"), HIGH AML case.
- sanctions-service unreachable after retry / breaker: `REJECT` `RR04` (fail-closed hold), MEDIUM case.
  An unknown wire status parses as ESCALATED, never CLEAR.

A held collection is never stamped, so the replay guard (keyed on the stamped collection date) does
not swallow a re-presentation: it is screened again. Opening the AML case is best effort and never
changes the verdict (`CollectionScreeningGateTest` proves a case-store outage still blocks).

**New edges (STRIDE-S/E).** Two outbound calls on the existing named oidc-client `m2m`
(`service-account-openbank-sdd`, ROLE_API only): sanctions `screen` (already granted to any service
account by base `rest.rego`'s m2m sanctions screening), and `amlCase.create`, newly granted by identity
in `aml_rest_ext.rego` and in aml-service's `AML_CASE_CREATE_MOVEMENT_SERVICES` (the two are pinned
equal by `AmlCaseCreateCallerGuardTest`). aml-service is reached on its private-CA mTLS listener with
the existing `sdd-internal-tls` client certificate. The regenerated ingress allow-lists admit the
`sdd` namespace to sanctions-service (8123) and aml-service; sdd carries no egress policy. No new
listener, no new data at rest.

**Information disclosure.** The debtor and creditor names (already held here) are now sent to
sanctions-service, and the matched entity and score to aml-service. Both are in-cluster compliance
services that already receive the same data from the other rails.

**Residual risks.**
- The AML case's `partyId` carries the debtor ACCOUNT id, because sdd has no account-to-party lookup
  grant yet (the shape sepa-payment fixed in #8505). It is logged as `aml.case.party_unresolved` so
  those rows are identifiable. Follow-up: resolve the party through account-service.
- A held collection is reported to the creditor bank as a rejection. A REVIEW that compliance later
  clears needs the creditor to re-present the collection; there is no in-service release queue.
- Screening is name-based (ADR-0032 scope note); aliases, country and date of birth are not sent.

**Rollback.** Revert the commit. The gate disappears and collections release un-screened again.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-12 — Quarkus 4 and Jackson 3 platform port

Measured 2026-12-12 on the migration branch, merged with `main`.

- **Contract replay.** 4 pact classes, 10 interactions, 0 failed, 0 skipped (skips are broker-sourced classes that run only with a broker URL).
- **Served OpenAPI.** `oasdiff` of the generated `/q/openapi` against `main` shows no endpoint or schema change. The only difference is that Quarkus 4 no longer lists local `servers` entries in the generated document.
- **Exception types.** Jackson 3 parse failures are unchecked (`JacksonException` is no longer an `IOException`); the enforced `jackson3-ioexception-catch` gate fails any `IOException`-only catch around a Jackson 3 parse in `src/main`.
- **Logging.** Quarkus 4 ignores the scalar `quarkus.log.console.json`; the config uses `json.enabled`, enforced by `json-logging-extension-present`. No log field is added or removed.

Rollback: revert the platform port; no schema, topic or stored-data change is involved.
