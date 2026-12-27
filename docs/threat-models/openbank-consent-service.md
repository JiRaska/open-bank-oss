<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — consent-service

- **Date:** 2026-05-30
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path / PSD2 trust boundary.**
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034. PSD2/RTS relevant.

## 1. Scope & purpose

Data-sharing consent lifecycle (PSD2 AIS/PIS): create, activate, reject, revoke, validate.
Consent is the **authorization root** that lets TPPs access account/payment data — forging or
escalating a consent is a direct path to unauthorized data access or payment initiation.

## 2. Data flow (DFD)

```
[PSD2/TPP layer, Party] --> (REST /api/v1/consents*) --> [consent-service] --> [(Postgres: consents)]
                                                              |
                                                              +--> [(consent_outbox)] --> [Kafka consent events]
   validate() <-- [psd2-service / resource servers checking a consent before serving data]
   hasActiveConsent() <-- [engagement-service: ContactPolicyGate's live per-call consent check]
```

- **External entities:** PSD2/TPP-facing layer, party-service, resource servers calling `validate`.
- **engagement-service** (new caller, 2026-08-07): reads `hasActiveConsent` for the
  `MARKETING_COMMS_INAPP` scope before resolving a surface (ADR-0220, ADR-0219 D1). Read-only,
  same shape as campaign-service's own consent check — no new mutation path.
- **Trust boundaries:** TPP edge (highest scrutiny); service↔Postgres; service↔Kafka.
- **Assets:** consent grants, scopes, party↔grantee linkage, consent state.

## 3. Authn/Authz

- Mutations must be bound to an authenticated party + SCA (sca-service) per PSD2 RTS.
- OPA enforce; consent issuance/activation should not be `@PermitAll`.
- The suppression resource requires an authenticated `ROLE_API`, `ROLE_OPERATOR`, or `ROLE_ADMIN`
  caller at the JAX-RS boundary. Create and revoke additionally require `ROLE_OPERATOR` or
  `ROLE_ADMIN`; the read path retains `ROLE_API` for the contact-policy service. OPA checks remain
  separate and narrower, including the human-operator restriction on writes.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | TPP impersonates party to create consent | OIDC + SCA binding; party identity verified upstream |
| **T**ampering | Scope/grantee escalation after creation | Immutable scope post-activation; state machine; audit |
| **T**ampering | A `tppTransactionId` / `X-Request-ID` reused with a different create body is answered with the first consent, so the TPP acts on a consent with other scopes or accounts than it asked for (#10946) | The key is claimed atomically in Redis (`reserve`) together with a SHA-256 fingerprint of method, path and the canonical request body (libs `RequestFingerprints`: sorted keys, null == absent) BEFORE the consent is created. A different body under the key is 409 `IDEMPOTENCY_KEY_REUSED`, a concurrent duplicate is 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`; neither creates anything. A failed create releases its marker. Residual: records stored before the fingerprint existed replay without a check until their TTL lapses; there is no DB-level check, so the binding lasts only as long as the Redis record |
| **R**epudiation | Party denies granting consent | AuditEvent per transition; SCA evidence retained |
| **I**nfo disclosure | `validate` leaks consent details to wrong caller | Caller authz (`@Authorize consent.validate` + `@RolesAllowed`); response is a consent-scoped projection (scopes / covered IBANs / frequencyPerDay) to an already-authenticated resource server — no party PII |
| **D**oS | Consent spam / validate flooding | Rate limit; cache validate decisions briefly |
| **E**oP | Revoked consent still validates | Revocation is synchronous + event; validate reads live state, deny-by-default |

## 5. Residual risks / assumptions

- **SCA linkage** (sca-service) must gate activation — see `sca.md`.
- Revocation propagation latency to resource servers must be bounded; the event is now durably
  enqueued in the transactional outbox within the revocation's own transaction (at-least-once via
  `ConsentOutboxDispatcher`), closing the prior dual-write that could drop it entirely.

## 6. Change log

- **2026-12-24** — **psd2-service runs the third-party consent ceremony with its own identity (#15016).** `service-account-openbank-psd2` may read, validate, create, revoke, activate and reject consents.
  - **E**oP: policy sees only the grantee id of a request, so the service confines this identity itself (`ThirdPartyConsentScope`): grantee type `TPP` and PSD2 scopes only, and a consent of any other kind answers as not found. `consent.list` and the per-party check are refused.
  - **T**ampering: the challenge names the consent it was signed for (`psd2-consent:<id>`), and activation by this identity requires exactly that id. A challenge naming a third-party consent is held to it for every caller.
  - **T**ampering: activation and rejection are possible only from `PENDING_SCA`. The status check and the write are one conditional update, so a decision made on an outdated read changes nothing and publishes nothing. Repeating the activation that succeeded returns its result.
  - **I**nfo disclosure: `/validate` answers `CONSENT_NOT_FOUND` to this identity for a consent of another kind, the same as for one that does not exist.
  - **Order of rollout:** the confinement is in the sca-service and consent-service images, the grant in the policy bundles. Create the `openbank-psd2` client only after both images containing this change are live; a client that already exists stays disabled until then, or the images go live before the policy. Before returning either service to an earlier image, disable the client. A full revert removes the grant first. Steps: `docs/runbooks/0009-keycloak-realm-import-reconcile.md`.
  - Trust assumption: this identity acts for every third party, and consent-service cannot tell them apart. psd2-service authenticates the third party by certificate and compares it with the consent's grantee before each call. As a second check, `/validate` and revoke by this identity must name the grantee; read, activate and reject do not.
  - **S**poofing: the grant needs the verified service-account marker and client id, not a matching user name.

- **2026-12-02** — `/validate` request schema corrected to the served DTO (#16877). The spec
  published a `scopes` array the endpoint never read; it now documents `granteeId`,
  `requiredScope` and the optional `accountIban`, including that a consent without an explicit
  account list covers no account. Spec-only: the served behaviour is unchanged. A contract test
  pins the schema to `ValidateConsentRequest` and the `ConsentScope` enum in both directions.
- **2026-10-11** — Suppression REST authentication is enforced independently of the OPA advisory
  setting (#12544). The existing `@Authorize` checks alone allowed an anonymous principal to
  reach the PDP; in advisory mode that could expose the active suppression list or allow writes.
  Class-level `@RolesAllowed` now rejects anonymous calls, while method-level roles restrict
  create/revoke to operators and admins. The M2M read role remains admitted; OPA still decides
  the fine-grained action. This closes a spoofing and information-disclosure gap at the inbound
  REST boundary without adding an endpoint or caller. Reverting the JAX-RS role gate would restore
  the advisory-mode exposure; retain the gate during rollback of unrelated changes.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `consent_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-26** — Consent creation binds its idempotency key to a request fingerprint
  (#10916, #10946). The key is reserved atomically before the consent is created. Same key + same
  body still replays; same key + different body is now 409 `IDEMPOTENCY_KEY_REUSED` instead of a
  replay of the first consent, and a concurrent duplicate is 409
  `IDEMPOTENCY_REQUEST_IN_PROGRESS`. No new endpoint, caller or privilege; the inbound surface
  gains one error response (409, two codes).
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

- **2026-09-07** — Suppression creation is now replay-safe (#8351, ADR-0293). A retried
  `POST /api/v1/suppressions` stacked a second identical active row; `SuppressionService.create`
  now checks the natural key (partyId, scope, value) over active rows and replays the original
  (no duplicate row, no second event), with `uq_suppressions_active_natural` (V8, partial over
  `revoked_at IS NULL`) as the race backstop. The consent-grant idempotency keys (Berlin Group
  `tppTransactionId` / `X-Request-ID`, already enforced) are now declared in openapi.yaml (1.9.1).
  No new caller, endpoint or privilege. Rollback: revert + `DROP INDEX uq_suppressions_active_natural`.
- **2026-08-26** — The operator approval inbox gains a bounded, read-only
  `GET /api/v1/consents/approvals` edge. It returns pending approval workflow metadata
  (random id, action, resource id, maker id and creation time) only to `ROLE_OPERATOR` or
  `ROLE_ADMIN` callers behind the existing OPA boundary. Results are capped at 200 and ordered
  oldest first; the endpoint cannot grant, revoke or decide a consent. Existing maker/checker
  separation, one-time execution and 24-hour Redis TTL controls remain unchanged. **Risk class:**
  confidentiality of operator workflow metadata and bounded Redis read load; no new caller,
  service edge or consent mutation. Rollback: remove the GET route and let the admin UI report this
  source unavailable; consent decisions and lifecycle flows are unaffected.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal SCA REST edge through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or SCA bypass: the synthetic journey must still satisfy the same controls. It prevents the marker from being lost before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-05** — Trust-boundary change (#3734): `operator-consent-write`'s M2M exclusion widened from `service-account-openbank-services` to the `service-account-` prefix. ADR-0206 D5 closed the backend M2M identity but left `service-account-openbank-edge` admitted to every `consent.*` write. The edge's legitimate consent access ({consent.list, consent.revoke} via base edge-service-consent, the customer's PSD2 consent screen) is preserved; no prohibition clause needed — the role_action_matrix grants no `consent.*` write to ROLE_OPERATOR.
- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. Four parameters on the consent lifecycle: `partyId` on revoke, `scaSessionId` on activate, `reason` on reject, `scope` on hasActiveConsent. `scaSessionId` is the evidence that SCA completed, so a null reaching activate is a state transition with no SCA reference attached — the request must be rejected, not half-processed. hasActiveConsent already answered 400 by accident (`runCatching` swallowed the NPE); it now says which parameter is missing. No new caller or boundary. Rollback: revert.
- **2026-08-03** — ADR-0219 D3 suppression store (#3656 slice 2): new inbound REST surface
  `/api/v1/suppressions` (create / list-active-by-party / revoke) over a new `suppressions` table,
  with `SuppressionCreated`/`SuppressionRevoked` events written in the same transaction (the
  gate's near-real-time invalidation signal). **Spoofing:** writes are `suppression.manage`,
  HUMAN-operator-only — the shared M2M client is explicitly excluded, because a role-only check
  would have granted every backend service the write (the same defect class `operator-consent-write`
  already fixed); reads (`suppression.read`) serve operators and the gate's M2M callers — a
  low-sensitivity stop-list (partyId + reason code, no content). **Tampering:** the ALL/SCOPE/TOPIC
  shape is validated by construction AND by a DB check constraint, so an ALL entry cannot carry a
  scoping value; revoke is a one-way transition with actor recorded. **Info disclosure:** the
  per-party list is the gate's read shape — it reveals only that a stop exists, never why the
  person is vulnerable; reason codes are coarse by design. **Repudiation:** every transition is an
  outbox event in the same commit (ADR-0126 §D3 pattern). Risk class = **integrity** (a forged
  suppression silences a customer; a deleted one re-enables contact the law forbids) — both need
  the write path above, which is why it stays operator-only. Verified by `SuppressionTest`
  (covers(), shape, one-way revoke) + the consent ext rego tests (4 new rules).
- **2026-07-17** — Completed ADR-0126 §D2: `/validate` response now carries `scopes`, `grantedAccounts`
  (covered IBANs; null = all of the party's accounts) and `frequencyPerDay` (PSD2 RTS Art. 10 AISP cap
  = 4) so a resource server can cache within that window. Additive optional fields (openapi
  `1.1.0`→`1.2.0`, non-breaking). **Info-disclosure surface widens** from `{valid, reason, code}` to
  the consent-scoped projection above — but only to an authenticated, `@Authorize consent.validate` +
  `@RolesAllowed`-gated resource server that already serves those accounts; no party PII
  (name / birth number / contact) is exposed and the trust boundary is unchanged. Risk class =
  **confidentiality** (bounded). No DB/event change. Verified by `ConsentTest` (frequencyPerDay) +
  `ConsentValidationResponseTest` (projection). Rollback: revert the commit.
- **2026-07-17** — Consent lifecycle events (grant/revoke/reject) and the expiration sweep now write
  their outbox row in the SAME transaction as the status change (ADR-0126 §D3/§D4). The prior
  direct-Kafka emit was a dual-write that silently dropped the event on a crash between the DB commit
  and the send, breaking the GDPR Art. 17 / PSD2 "cease processing" propagation guarantee for the
  notification / analytics / psd2 consumers (a **repudiation/integrity** risk). The same change fixed
  a latent persistence bug where lifecycle transitions used `persist` (INSERT) instead of `merge` on
  the assigned-`@Id` aggregate, so every revoke/reject/activate returned HTTP 500 against a real DB —
  masked because unit tests mocked the repository. No new external surface; the direct-emit
  `ConsentEventPublisher` / `KafkaConsentEventPublisher` are retired. Verified by
  `ConsentRevocationOutboxIT` (real Postgres: status change + outbox row commit together) plus the
  updated `ConsentServiceTest` / `ConsentExpirationJobTest`.
- **2026-05-30** — Added `consent_outbox_seq` (Hibernate fix). Additive DDL only — no new flow/
  surface/boundary. Risk class = **availability**, mitigated by the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`).
  Rollback: `DROP SEQUENCE`.
- **2026-08-06** — **Error-envelope disclosure: `ApiError.timestamp` now carries a real
  clock reading.** `#3874` — the shared `ApiError` envelope (openbank-libs-domain) defaulted
  `timestamp` to `Instant.EPOCH` and no call site passed it, so every error this service served
  carried `1970-01-01T00:00:00Z`. The field is now a required constructor argument, stamped
  `Instant.now()` at construction in this service's mappers. **Risk class = information
  disclosure**, and it is a deliberate, bounded increase: error responses now reveal the server's
  wall-clock time to any caller who can provoke an error, including an unauthenticated one on
  endpoints that answer 401/403 through this envelope. Assessed as acceptable — the value is
  second-resolution UTC already implied by the HTTP `Date` header on the same response, so it
  discloses nothing a caller could not already read, and it is what makes the envelope's own
  instruction ("contact support with traceId=…") actionable by letting support bind a trace to a
  moment. No new field, no new endpoint, no authorization or ingress change; the response SHAPE is
  unchanged (`string`/`date-time`), so no API-contract bump under ADR-0048. Not a timing oracle:
  the stamp is taken when the error object is built, not measured against request start, so it
  does not expose per-request processing duration. Rollback: revert; the field is
  serialisation-only and nothing persists it.
- **2026-08-07** — New caller: `engagement-service` reads `hasActiveConsent` for
  `MARKETING_COMMS_INAPP` (ADR-0220, ADR-0219 D1) before resolving an in-app surface. Read-only,
  network-policy-allowed ingress edge only (`openbank-infra/gitops/components/consent/network-policies.yaml`,
  via `gen-network-policies.py`) — no new mutation, no new scope, no schema change. Risk class =
  **information disclosure**, unchanged: the endpoint already returns only a boolean, and the
  caller authenticates as the shared `openbank-services` M2M client like every other consumer of
  this endpoint. Rollback: revert the network-policy edge; the code-level call fails closed
  (`ContactPolicyGate`'s D5 fail-closed-on-port-failure) if it cannot reach consent-service.

- **2026-09-20** — **New inbound edge: a parallel private-CA mTLS listener (8443, client auth REQUIRED,
  TLSv1.3; server cert `consent-service-internal-tls`), the same shape as account-service's and
  document-service's.** HTTP/8106 stays for existing callers (notification, psd2, customer-edge,
  campaign, engagement, agent). The callers on 8443 are lending-service
  (`RestCreditOffersConsentAdapter`, behind `CreditOfferEligibilityService`) and copilot-service
  (`CreditAiLevelResolver`, behind `CreditAffordabilityTool`), both reading
  `GET /api/v1/consents/party/{partyId}/grantee/{granteeId}/active` as the shared
  `service-account-openbank-services`. That method is
  `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_API")` + `@Authorize(action = "consent.validate")`,
  and `consent_rest_ext.rego`'s `service-consent-m2m` rule already admits that principal for
  `consent.validate` — no policy change. Before this neither caller had a `CONSENT_SERVICE_URL` in
  gitops, so both dialled `localhost:8107` and the edge existed in code but never reached this
  service (#10383). **Risk class:** confidentiality of consent state (whether a party has granted a
  scope to a grantee) to a lending and an AI service; read-only, no new action, no mutation.
  Rollback: drop the listener env and the two caller env vars.

- **2026-09-20** — **Correction, and the fix: the 8443 listener's client-certificate validation was
  declared but not in effect.** Earlier entries describe this listener as "client auth REQUIRED".
  That posture was expressed only as the container env `QUARKUS_HTTP_SSL_CLIENT_AUTH`, and
  `quarkus.http.ssl.client-auth` is a **build-time** property: Quarkus fixes it into the image at
  build time and ignores a differing runtime value (it says so in the boot log). The deployed
  listener therefore ran with the default, `none` — server-authenticated TLS, encrypted in transit,
  but the caller's certificate was not demanded or validated. The transport-confidentiality claims in
  the earlier entries hold; the caller-authentication half did not, and those entries should be read
  with this one. Completed here by setting `quarkus.http.ssl.client-auth: required` in this service's
  `application.yaml`, the file the image is built from, so the value is baked rather than injected;
  the gitops env is kept in the same spelling so manifest and image cannot disagree. Every declared
  caller of this listener already mounts a private-CA client certificate and names it on its
  rest-client, so no caller changes posture. **Risk class:** authentication of east-west callers —
  restored to what the design always stated. Rollback: revert the property (and expect the listener
  to return to server-only TLS).

- **2026-09-27** — **ApprovalResource migrated onto ApprovalEndpointSupport (#10917/#11031/#11061),
  no wire change.** The maker-checker four-eyes endpoints (`GET .../approvals`,
  `PATCH .../approvals/{id}`) now delegate their body — limit clamping, the null-body-is-400
  guard (#3029), unknown-id-is-404, checker-identity resolution and the self-approval refusal — to
  the shared `ApprovalEndpointSupport` (libs-runtime). Only the `@Path`/`@RolesAllowed`/
  `@Authorize` annotations and the Quarkus resource class stay per-service. Paths, roles, status
  codes and JSON field names are unchanged; ApprovalResourceMappingTest (since replaced by the shared `ApprovalEndpointConformance` suite) covers the mapping.
  **Risk class:** none — response-plumbing de-duplication only; the self-approval check (a maker
  cannot approve their own request) is preserved verbatim in the shared implementation, and a
  maker-cannot-approve-own test exists for this service. Rollback: revert to the inline
  implementation this PR replaces.
- **2026-09-27** — **Exception-mapper consolidation (#10911 phase 2, money-path), no wire change.**
  `ConsentNotFoundMapper`/`ConsentAlreadyActiveMapper` (deleted by this PR — no longer present in
  tracked source) are removed; `ConsentNotFoundException`/
  `ConsentAlreadyActiveException` now extend `com.openbank.libs.domain.error.ResourceNotFoundException`/
  `ResourceConflictException`, handled by libs-runtime's `ResourceNotFoundExceptionMapper`/
  `ResourceConflictExceptionMapper` (added, unused, by #10923). Status, `code`
  (`NOT_FOUND`/`CONFLICT`) and `message` are byte-identical to the deleted mappers' output —
  verified by `ConsentExceptionMapperEquivalenceTest`. Only `traceId`'s source changes (random UUID
  → the correlation MDC), which #10911 phase 1 established is not part of the wire contract.
  `ConsentScaChallengeNotFoundException` is DELIBERATELY left alone — it maps to 422
  `VALIDATION_ERROR`, not 404, so migrating it onto the 404 base would be a response change.
  This service is `rules.yaml: money_path_services` (consent grant/activate/revoke is on the
  pre-execution path of every SCA-gated action); the originating PR (#11051) was opened describing
  this migration as "non-money-path" and is corrected here — no endpoint, authorization or
  consent-lifecycle logic changes. **Risk class:** none — response-plumbing de-duplication only.
  Rollback: restore the deleted mapper classes and revert the exception base classes.
- **2026-10-11** — **The 8443 listener no longer accepts a client certificate as a login (#12511).**
  `client-auth: required` (2026-09-20 entries above) also registers Quarkus's mTLS authentication
  mechanism, which turned any certificate the private CA had signed into an authenticated
  `SecurityIdentity`: a workload holding a fleet-CA certificate and NO bearer reached `/api/*` as a
  logged-in principal (measured: 403 from authz instead of 401). `%prod` now restricts `/api/*` to
  `auth-mechanism: bearer` (the #12506 pattern), so the certificate is transport authentication only and
  the OIDC bearer is the only identity a route or OPA sees, identically on 8443 and the plain port.
  **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every 8443 caller
  already sends its own bearer. Proven by `ConsentListenerAuthParityIT` (production listener shape, real
  HTTP; 1 of 4 failing without the change, 4 of 4 with it) and gated fleet-wide by `mtls-bearer-only`.
  Rollback: revert the commit (re-opens the path).

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-17 - Account coverage only for explicitly listed accounts (#16590)

`Consent.coversAccount(iban)` is true only when the IBAN is in the consent's explicit account list. A
consent with no list, or an empty one, covers no account, so `POST /api/v1/consents/{id}/validate`
answers `CONSENT_ACCOUNT_NOT_COVERED` for any IBAN it is asked about. Storage already behaved this way:
the list is an element collection, and a consent created without one reads back with an empty list.
The domain default that treated "no list" as "every account" is removed, so the rule no longer depends
on that persistence detail.

- **Elevation of privilege / information disclosure:** no consent can be validated for an account it
  does not name. The per-account reads in mcp-service and psd2-service trust this answer, so the bound
  reaches them with no change on their side.
- **Not added:** an "all of the party's accounts" consent covers nothing until an ownership-verified
  lookup (does the consenting party hold the IBAN?) exists. That lookup would widen what existing
  consents grant, so it needs its own decision. A reference implementation is kept, unmerged, on branch
  `agent/consent-ownership-reference`.
- **No new egress, identity, listener or grant.** The openapi change is editorial (the `grantedAccounts`
  description); the response shape is unchanged.

Tests: `ConsentTest` (no list, empty list, listed), `ConsentWithoutAccountListIT` (real HTTP and
Postgres: a consent created without a list is not covered for an own or a foreign IBAN; an explicit
list covers its member).

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-24 — Four-eyes enforcement flipped on (#15748)

`AUTHZ_FOUR_EYES_ENFORCE=true` now ships on the consent-service workload (gitops `openbank-infra/gitops/components/consent/consent-service.yaml`), and the service's `four_eyes_enforcement.allowlist` waiver is deleted from rules.yaml (fleet burn-down 22 → 19). A human caller's `consent.grant` / `consent.revoke` request now PARKS: the `AuthorizeInterceptor` answers 202 with an approvalId against a durable `RedisApprovalStore` record; the call executes only after a DIFFERENT operator decides it (`PATCH /api/v1/consents/approvals/{id}`) and the maker retries the byte-identical request with `X-Approval-Id` — one-time use (`markExecuted`; a replay of a consumed approval is refused) and fingerprint-bound (a tampered body re-parks as a fresh 202). Self-approval is refused in the store itself (`SelfApprovalNotAllowedException` → 403, the shared libs-runtime mapper). Gate: `four-eyes-enforce-deployed` (`check-four-eyes-enforce.py`) requires the env on EVERY workload running the image and fails on a stale, expired or far-dated waiver.

**Machine exemptions (rules.yaml `four_eyes.exemptions`, #15748 PR-1):** `consent.grant` / `consent.revoke` are exempted for `service-account-openbank-edge` (the customer app's own credit-consent switch, ADR-0269 — no operator step exists in that path) and `service-account-openbank-services` (the shared M2M client forwarding the mobile app's marketing-consent toggle, ADR-0206). The dedicated PSD2 client (`service-account-openbank-psd2`, #15016) also needs these two actions during the third-party consent ceremony. Its exemption relies on the service-side TPP and scope checks described above. A compromised client could act for all third parties within that scope. Keep the rollout order from #15016. Without the exemptions these automated flows would park on approvals no human ever filed. Every human caller of the same actions stays FLAGGED (opa-eval matrix in the PR, AZ-03: edge revoke ALLOW-unflagged, shared marketing grant ALLOW-unflagged, human grant ALLOW-flagged, machine `consent.approval.decide` DENY).

**Residual shared-client blast radius (explicit for the money-path approvals):** the exemption is keyed on the IDENTITY `service-account-openbank-services`, so any holder of an `openbank-services` client-credentials token can grant/revoke consents WITHOUT four-eyes. Bounded by: the identity+resource-scoped rule `service-consent-m2m-marketing` (`consent_rest_ext.rego`) is that identity's ONLY door to these actions, and it fires only for `resource.id == "party-service:marketing-comms"` — a grant/revoke against a TPP-scoped resource stays DENY for the shared client even with the exemption in place (eval-verified both directions); the exemption removes only the dual-control park, never widens allow. The population sharing that identity shrinks as #10486 migrates callers to named per-service identities. Precedent: the `scaChallenge.consume` exemptions (ADR-0280).

**Residual edge revoke scope (unchanged by the flip):** the base rule `edge-service-consent` admits `consent.revoke` for the edge identity without a resource dimension (any consent id). The compensating controls are the ones that rule has always relied on and the exemption does not touch: the edge injects the authoritative partyId from the customer JWT, and `ConsentService` refuses to revoke a consent whose partyId does not match (`ConsentNotOwnedByPartyException`), so the edge can never revoke another party's consent even with a guessed id; the marketing path additionally cross-checks the passed granteeId against the loaded consent's actual granteeId.

**Rollback:** set `AUTHZ_FOUR_EYES_ENFORCE=false` on the workload (or remove the env — code default `false`, ADR-0155); flagged calls execute without parking again and pending approvals expire (TTL-bounded).
