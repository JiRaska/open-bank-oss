# Architecture

`openbank-sca-service` follows the hexagonal (ports & adapters) architecture mandated by [ADR 0002](../../../../docs/adr/0002-hexagonal-architecture.md). The domain layer has **zero** framework imports.

## C4 — container view

```
        ┌──────────────────────────────────────────────────────────┐
        │                   openbank-sca-service                    │
        │                                                           │
  REST  │  ┌────────────┐   ┌────────────────┐   ┌──────────────┐  │
 ──────►│  │ ScaResource│──►│  ScaService    │──►│  domain model│  │
 (8110) │  │ (adapter)  │   │ (application)  │   │ ScaChallenge │  │
        │  └────────────┘   └──────┬─────────┘   │ EnrolledDevice│ │
        │                          │              └──────────────┘  │
        │        ┌─────────────────┼───────────────────┐           │
        │        ▼                 ▼                   ▼           │
        │  ┌───────────┐   ┌──────────────┐   ┌────────────────┐  │
        │  │ Postgres  │   │ Redis        │   │ sca_outbox →   │  │
        │  │ (Panache  │   │ OTP /        │   │ ScaOutbox      │  │
        │  │ repos)    │   │ idempotency /│   │ Dispatcher →   │  │
        │  │           │   │ decisions    │   │ Kafka          │  │
        │  └───────────┘   └──────────────┘   └────────────────┘  │
        └──────────────────────────────────────────────────────────┘
```

## Hexagonal layers

### Domain (`com.openbank.sca.domain.model`)
Pure Kotlin, no framework. Holds the invariants:
- `ScaChallenge` — state machine helpers `isExpired()`, `canAttempt()`, `complete()`, `fail(reason)`, `deny()`. `deny` (the customer refused on their device) is `FAILED` at once. `fail` only flips to `FAILED` (and records `failedAt`/`failureReason`) once `attemptCount + 1 >= maxAttempts` (default 3); earlier failures stay `PENDING`.
- `EnrolledDevice`, `DeviceApprovalDecision`, `SignatureAlgorithm` (ES256 / ED25519), `DeviceDecisionType` (APPROVED / DENIED).
- `ScaChallenge.dynamicLinkingPayload(decision)` — the exact bytes the device must sign (RTS Art. 5 dynamic linking): `id | decision | amount | currency | creditorIban | reference`. Null linking fields collapse to empty segments so login/consent challenges keep a stable format.

### Application (`com.openbank.sca.application`)
- **Inbound ports** (`port.in`): `InitiateScaUseCase`, `VerifyScaUseCase`, `GetScaUseCase`, `EnrollDeviceUseCase`, `RecordDeviceDecisionUseCase`, `ListDevicesUseCase` with their command/query records.
- **Outbound ports** (`port.out`): `ScaChallengeRepository`, `OtpGenerator`, `OtpStore`, `ScaIdempotencyStore`, `NotificationSender`, `EnrolledDeviceRepository`, `ScaDecisionStore`, `DeviceAssertionVerifier`, `ScaOutboxRepository` (extends `OutboxRepository` from libs; publisher is `OutboxEventPublisher` from libs).
- **`ScaService`** implements all inbound ports. Key logic:
  - `initiate` — picks the method (default `PUSH_NOTIFICATION`), 300 s TTL, persists the challenge, stores a command-derived idempotency key, then either generates+stores an OTP (SMS/TOTP) or dispatches a push (PUSH/BIOMETRIC).
  - `verify` — OTP methods check the Redis OTP store; **decoupled methods consult the recorded device decision and never auto-approve** (ADR-0021). No decision yet ⇒ challenge stays `PENDING`, no attempt consumed.
  - `recordDecision` — fails fast if expired / not PENDING / a decision already exists (write-once), checks device ownership against the challenge party, verifies the signature over `dynamicLinkingPayload`, then stores the decision with a TTL bounded by the challenge expiry.

### Adapters (`com.openbank.sca.infrastructure`)
- **REST**: `ScaResource` (`@Path("/api/v1/sca")`) — coroutine handlers, `@Authorize` on mutating endpoints, per-party ownership enforcement via `SecurityIdentity`, and a set of `ExceptionMapper`s translating domain exceptions to the `ApiError` model.
- **Persistence**: Panache reactive repositories (`ScaChallengeRepositoryImpl`, `EnrolledDeviceRepositoryImpl`, `ScaOutboxRepositoryImpl`) + entities.
- **Redis adapters** (`ScaAdapters`): `SecureOtpGenerator`, `RedisOtpStore`, `RedisScaIdempotencyStore`, `LoggingNotificationSender`. Decoupled decisions and their audit events commit together in `PostgresScaDecisionStore`; signatures are checked by `JcaDeviceAssertionVerifier`. Redis continues to serve OTP and idempotency data.
- **Messaging/outbox**: `ScaOutboxDispatcher` + `KafkaScaOutboxEventPublisher`.
- **authz**: `AuthzProducer` (OPA client wiring, ADR-0034).

## Outbox → Kafka flow

```
enroll device ──► EnrolledDeviceRepository.saveWithOutbox(device, DEVICE_ENROLLED)
                    └─ ONE Panache.withTransaction: the device row and its outbox row
                       commit together or not at all (#8679; both rows share one `xmin`,
                       asserted by ScaEnrollOutboxAtomicityIT)

   every 5s (delayed 5s, SKIP if running):
   ScaOutboxDispatcher.dispatchScheduledBatch()
        └─ listProcessable(25)
             └─ publishWithResilience(payload)   ──► Kafka topic
                  @Bulkhead(1) @CircuitBreaker @Retry(2) @Timeout(3s)
             └─ markSent(eventId) | markFailed(eventId, error)
```

The outbox write for `DEVICE_ENROLLED` is intentionally a **separate transaction** from the device save: if it fails the device still exists and the read-model (onboarding cockpit, ADR-0068) merely stalls — acceptable for a projection, never a silent security bypass.

## Key ports & cross-cutting concerns

- **Idempotency** — two layers: the REST layer caches the initiate response in `IdempotencyStore` (libs) keyed by `sca:initiate:{partyId}:{key}` (300 s); the use case additionally derives an idempotency key from the full command so identical re-initiations return the same challenge.
- **Fail-closed verifier** — `DeviceAssertionVerifier` implementations must return `false` on any malformed key/signature, never throw through to a success path.
- **Resilience** — outbox publish is wrapped in MicroProfile Fault Tolerance (bulkhead, circuit breaker, retry, timeout).
- **Observability** — Micrometer/Prometheus metrics, OpenTelemetry traces (OTLP), structured JSON logs with `traceId`/`spanId`.

## Scoped consumers (ADR-0335 D1)

Every consume resolves a `ConsumerScope` from the VERIFIED service-account identity
(`ServiceAccountIdentity.verifiedPrincipalName`: `azp` bound to `preferred_username`), never from
the display name, and OPA's `service-sca-scoped-consumer` rule requires `service_account == true`
plus the bound `client_id` — a person or a marker-less caller named like a scoped consumer gets
nothing. `service-account-openbank-pension` is
`Reserved(PENSION)`: it may spend only an `APPROVAL` challenge whose device-signed
`approvalRequestId` starts with `pension-`. Every other principal is `General` and may spend
anything except that namespace. A refused attempt answers 403 before the compare-and-consume, so it
never burns the challenge. `rules.yaml: scoped_sca_consumers` declares the scope, and
`ConsumerScopesRulesParityTest` holds the code to it. Flyway V17 widens the approval id column.

## Third-party consents and payments (#15016)

`service-account-openbank-psd2` is `Reserved(PSD2)`. It raises and consumes challenges of its
own namespace and can touch no other: `psd2-consent:<id>` is a `CONSENT_GRANT` whose `reference`
repeats the id, so the device signature covers it; `psd2-payment:<id>` is an `APPROVAL` that carries
the amount. A mismatch of id and purpose is refused 403 at initiate, and nobody else may raise or
spend a `psd2-` challenge.

## MCP client connect (ADR-0385 D3)

`MCP_CLIENT_CONNECT` is the in-app approval that connects a customer MCP client. It is bound to one
PAR authorization request.

- **Namespace ownership.** `ReservedNamespace.MCP_CONNECT` owns the purpose outright: any challenge
  of this purpose belongs to the namespace, whatever id it was signed with. `General` and pension
  are refused (403), and the refusal does not burn the challenge. The `mcp-connect:` prefix is
  refused at initiate on every other purpose, so no existing purpose can enter the namespace.
- **Linking.** Initiate requires `approvalRequestId` = `mcp-connect:<PAR request id>` and
  `payloadSha256` over the canonical connect context (client_id, redirect host, resource URL,
  scopes, request_uri hash, expiry), and refuses payment, document and card fields (400). Both
  fields are part of the idempotency key, so two concurrent connects get two challenges.
- **Signed form.** The device signs
  `challengeId|decision|MCP_CLIENT_CONNECT|approvalRequestId|payloadSha256`, the `APPROVAL` form
  with the challenge's own purpose segment. Consume re-compares both fields and the party before the
  single-use compare-and-set.
- **72 h device floor.** A device enrolled less than 72 h ago cannot approve a connect (403 on
  decision; nothing is recorded). A denial is accepted. The passkey half of the rule lives in the
  Keycloak authenticator, not here.
- **One consumer: the authorization server.** `service-account-openbank-keycloak-mcp` (the
  Keycloak withheld-code authenticator, openbank realm, ROLE_API only) holds `MCP_CONNECT`; OPA
  admits it to `scaChallenge.initiate` and `scaChallenge.consume` only. An `MCP_CLIENT_CONNECT`
  initiate from ANY other caller (a `General` initiator such as the edge, or pension) is refused
  403 `ScaInitiateScopeViolationException`, and that consumer may initiate nothing but
  `MCP_CLIENT_CONNECT` in `mcp-connect:`. Shape errors are still 400 first.
- **Pending is its own answer.** A consume of a challenge the device has not decided yet answers
  400 with `code = SCA_CHALLENGE_PENDING`; a denied, failed or cancelled one keeps
  `VALIDATION_ERROR`. The authenticator polls on the first and ends the session on anything else.
- **Canonical context.** `McpConnectContext` specifies the bytes `payloadSha256` is computed over;
  it is held byte for byte to the fixture the Keycloak extension's tests read too.
### Assistant connection push delivery

An MCP connection challenge sends a `MCP_CONNECT_APPROVAL` security push.
For a canonical V2 request, its link identifies the exact request. The payload
carries neither the handoff token nor the signed approval context. The app
loads that context from the authenticated owner route. Deploy the compatible
Notification consumer before the SCA producer.

## Customer device revocation (step-up)

A customer reaches sca-service only through customer-edge, which calls with its own machine identity.
That identity says nothing about the customer, so a revocation from the edge carries the customer's
approved `DEVICE_REVOCATION` challenge in `X-SCA-Challenge-Id`.

- **Who.** The caller is classified from verified token claims. Staff (a verified person with an
  operator or admin role) revoke as before; their header is ignored, neither validated nor spent. The
  verified customer-edge identity must present the challenge. Everyone else, including customer
  tokens and other services, gets 403 from the service itself, also when policy enforcement is off.
- **Proof.** The party comes from the path. The challenge must have been raised for that party,
  approved by that party's own credential and bound to that device. The device signs
  `challengeId|decision|DEVICE_REVOCATION|deviceId`, so an approval for one device cannot revoke
  another. Initiate requires `dynamicLinkingData.deviceId` and nothing else; no other purpose accepts it.
- **One transaction.** The revocation locks the party's credentials in id order, then the challenge,
  re-checks it, spends it and revokes. If any part fails, nothing is revoked and nothing is spent.
  The device being revoked may sign its own revocation.
- **72 h device floor.** The `MCP_CLIENT_CONNECT` rule applies: a device enrolled less than 72 h ago
  cannot approve.
- **No staff checker.** Policy exempts the verified edge, for this action only, from four-eyes.
- **Evidence.** `DEVICE_REVOKED`, committed with the revocation, names the challenge and the approving
  credential (null for staff). audit-service subscribes to its topic,
  `openbank.sca.events`, but that it stores `DEVICE_REVOKED` is not covered by a test: the
  subscription test there uses `SCA_DEVICE_DECIDED` only.
- **No other consumer.** `POST /challenges/{id}/consume` refuses the purpose (403).

No edge route or app screen exists yet. When one is built, the edge must take the party from the
caller's verified token and never from the request.
