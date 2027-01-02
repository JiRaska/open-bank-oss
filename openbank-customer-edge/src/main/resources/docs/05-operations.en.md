# Operations

## Build & run

```bash
# Build (locally, fast-jar — never uber-jar)
./gradlew :openbank-customer-edge:quarkusBuild -Dquarkus.package.jar.type=fast-jar

# Run dev mode (live reload)
./gradlew :openbank-customer-edge:quarkusDev

# Container image (from openbank-infra/)
openbank-infra/scripts/build-push-service.sh customer-edge
```

The image is built by `.github/workflows/Dockerfile.deploy` from a host-side fast-jar — runtime base `openbank-golden-runtime` (Temurin 25 jlink + CDS on distroless/cc, glibc, #3354; ADR-0410), non-root `openbank` user (uid 100 / gid 101), `-XX:+UseZGC`, port 8128. `openbank-customer-edge/Dockerfile` builds nothing (#3016); the pipeline reads exactly one thing from it, the `EXPOSE` line.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/customer/v1/...` | 8128 | customer-facing REST API (proxy) |
| `/api/v1/info` | 8128 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8128 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8128 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (management port) |
| `/q/metrics` | 8085 | Prometheus (management port) |

Note the **separate management port 8085** (`quarkus.management.port`), so probes and metrics are not exposed on the internet-facing 8128.

## Configuration

| Property / env var | Default | Purpose |
|---|---|---|
| `quarkus.http.port` | `8128` | app port |
| `quarkus.management.port` | `8085` | health/metrics port |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://keycloak.iam.svc:8080/realms/openbank-customers` | inbound JWT validation (JWKS fetch) |
| `QUARKUS_OIDC_TOKEN_ISSUER` | `https://kc.open-bank.tech/realms/openbank-customers` | **pinned public issuer** of customer tokens |
| `openbank.upstream.token-url` | `http://keycloak.iam.svc:8080/realms/openbank` | operator-realm token endpoint (M2M) |
| `openbank.upstream.client-id` | `openbank-edge` | M2M client id |
| `OPENBANK_UPSTREAM_CLIENT_SECRET` | *(none)* | **M2M client secret — supplied at runtime (Vault); must be set or every upstream call 401→502** |
| `openbank.upstream.connect-timeout-ms` | `5000` | upstream connect timeout |
| `openbank.upstream.request-timeout-ms` | `10000` | upstream per-request timeout |
| `ACCOUNT_SERVICE_URL` … `STATEMENT_SERVICE_URL` | in-cluster DNS | upstream base URLs (one per proxied service) |

> **Gotcha (from the source comments):** do **not** declare `client-secret` in `application.yaml` with a `${UPSTREAM_OIDC_CLIENT_SECRET:}` expansion — an ENV-form property name resolves unreliably and silently yields `""`, making every token fetch 401. Supply it via the env var `OPENBANK_UPSTREAM_CLIENT_SECRET` (standard ENV→dotted-property mapping).

## Shared ephemeral state

Nearby-payment sessions are stored in shared Redis rather than a pod's local memory, so any customer-edge replica can resolve the receiver's token. Each session expires after five minutes; keep Redis connectivity and TTL behavior consistent across replicas when changing this backend. The service's `check`/`build` lifecycle runs the cross-replica Redis test in its own JVM after the regular suite; running `:openbank-customer-edge:test` alone does not run that test.

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC running.
- **Readiness:** `/q/health/ready` (port 8085) — SmallRye Health. Being stateless, the edge has no DB/Kafka readiness gate; reachability of Keycloak/upstreams is observed at request time (degrades to 401/502) rather than failing readiness.

## FinOps workload tier (ADR-0057)

The edge is a **stateless HTTP request/response service** — the canonical candidate for **Tier T1 (HTTP → 0)**: scale from/to zero on inbound HTTP (KEDA HTTP add-on / Knative), since Quarkus fast-jar cold-starts in tens of milliseconds. It is **not** a money-path always-on (T0) service (see [06 — Compliance](./06-compliance.md)). Per ADR-0057 the tier is derived from measured traffic, not hand-assigned; T1 is the default for a pure HTTP edge.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="customer-edge"}` |
| Latency p95 GET (proxied read) | < 250 ms | `http_server_requests_seconds{quantile=0.95}` (includes one upstream hop) |
| Latency p95 POST (payment initiate, enriched) | < 600 ms | includes 1–2 upstream resolution hops + the initiate call |
| Error rate | < 0.5% 5xx | `http_server_requests_seconds_count{status=~"5.."}` (502 = upstream transport) |

## Runbooks

### All upstream calls return 502

Symptom: every proxied call returns `{"error":"upstream unavailable"}`.

1. **Check the M2M secret first** — a missing/blank `OPENBANK_UPSTREAM_CLIENT_SECRET` makes `client_credentials` return 401, which the edge surfaces as 502. Verify the env var/secret is mounted.
2. Check the token endpoint reachability: `openbank.upstream.token-url` (operator realm) resolves and responds 200 to a `client_credentials` POST.
3. Check upstream DNS/reachability for the affected `*_SERVICE_URL`.
4. Inspect logs: `kubectl logs -l app=customer-edge | grep "upstream call to"` — the failing URL + exception class are logged.

### 401 on every authenticated route

1. Confirm the inbound token is from `openbank-customers` realm and not expired.
2. Confirm `QUARKUS_OIDC_TOKEN_ISSUER` matches the token's `iss` (the public KC host) — issuer is pinned independently of the JWKS-fetch URL.
3. Confirm JWKS is reachable at `QUARKUS_OIDC_AUTH_SERVER_URL` (in-cluster KC).

### Public onboarding route returns 401

`POST /onboarding/start` must be anonymous. If it 401s, verify `quarkus.http.auth.proactive=false` and that the route is served by `OnboardingResource` (no class-level `@RolesAllowed`), not `CustomerEdgeResource`.

### 403 on a read the customer expects to own

This is the IDOR guard working as designed: the `accountId` did not resolve to the JWT party. Confirm the account belongs to the calling party in account-service; a 403 is returned (not 404) deliberately, to avoid an existence oracle.

### CustomerEdgeClosedPartyLookupFailing

The edge asks party-service for the status of a caller's party and refuses a closed one. The lookups have failed
for ten minutes. Requests go on without the check, so customers are not locked out, but a closed party can be
served until the lookups work again.

1. Check party-service: readiness, restarts, latency of `GET /api/v1/parties/{id}`. The edge gives up after one
   second, so a slow party-service is enough.
2. If it is healthy, check the path from the edge: network policy, the edge's service token, and the edge log line
   `party status could not be read`.
3. Nothing has to be repaired afterwards. A failed lookup is tried again after 30 seconds, and the alert ends
   when no lookup has failed for five minutes.

## Unified notification inbox timeouts

`GET` on the combined notification inbox is bounded by one 10-second aggregate deadline across all of the caller's party feeds. If any feed is slow or fails, or the deadline expires, the response is `502` with `{"code":"NOTIFICATIONS_UNAVAILABLE"}` and no partial inbox is returned; the cause is logged as `Unified notification feed unavailable`. Check notification-service latency first. Concurrency is capped per replica (16 in flight, 128 queued), so a saturated replica can also surface as this 502.

## Tracing

The edge carries `quarkus-opentelemetry`, so each inbound request opens a server span and the Redis client and outbound REST calls join that trace. The deployed manifest supplies the OTLP endpoint and the sampler argument. `CustomerEdgeTraceContractIT` pins one trace contract: a WebAuthn challenge request and its Redis `SET` share one trace and record no error span.

## Metric naming

Every custom Micrometer counter is registered with the `openbank.` prefix (the `metric-name-prefix` CI gate rejects a new unprefixed name). Prometheus scrapes dots as underscores and appends `_total` to counters: `openbank_onboarding_funnel_events_total{step,action}`, `openbank_credit_funnel_events_total{step,action}`, `openbank_feedback_submissions_total` and `openbank_feedback_emit_failures_total`. Older unprefixed names (`onboarding_funnel_events_total`, `credit_funnel_events_total`, `feedback_submissions_total`, `feedback_emit_failures_total`) are no longer emitted once this version is deployed, so dashboards and alerts must use the prefixed names; the in-repo PrometheusRules already do.

## Analytics event ids

The onboarding funnel, feedback and credit funnel events now carry a producer-minted UUIDv7 `eventId`. It is minted once per event and serialised into the single body that is sent, so a broker-level resend carries the same id. It is the analytics-sink dedup key: bronze deduplicates on `(aggregate_type, aggregate_id, event_id)`, so a redelivery no longer writes a second row. The field is optional and additive in the events AsyncAPI contract (version 1.1.0). A client-side HTTP retry is a new event and gets a new id. The customer audit event carries a producer-minted `eventId` as well (audit-service uses it as the entry id); it is a flat body described by the `AuditEvent` schema (contract version 1.3.0).

## Deploy / release

- Per-service path-scoped CI builds only when `openbank-customer-edge/src/main/**` changes; version is managed by release-please (`version.txt` = `0.9.0`; do not hand-edit).
- Image build → push to registry; ArgoCD picks up the new tag.
- The customer ingress applies a per-IP rate limit (`limit-rps`) as the first line of abuse defence (ADR-0065 / ADR-0069); deeper bot/spam hardening on `/onboarding/start` is an ADR-0069 Phase 2 follow-up.

## Consumer contract verification

The delegated-payment Pact test checks the authorization request sent to account-service. It constructs the edge with an in-memory payment-session store for the contract run; this is test-only, while the running service uses Redis. Run that contract with `./gradlew :openbank-customer-edge:consumerPactTest --tests '*CustomerEdgeDelegatedPaymentPactConsumerTest*'`.

The edge returns dispute answers unchanged. `CustomerDisputeViewTest` reads the contract that dispute-service publishes and checks that its customer view names no staff and gives no internal reason.

## Tech stack

| Component | Version |
|---|---|
| Kotlin | per `libs.versions.toml` (fleet-wide) |
| Quarkus | 3.x (RESTEasy Reactive, OIDC, SmallRye Health/OpenAPI, config-yaml) |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime, ZGC) |
| HTTP client (outbound) | JDK `java.net.http.HttpClient` (HTTP/1.1) |

The exact pinned versions are emitted in the `/api/v1/info` payload at runtime.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Notification inbox aggregate deadline

`GET` on the unified notification inbox fans out to the notification service once per party under a single aggregate deadline. The deadline is measured on a monotonic clock, and every wait (permit acquisition, completion polling, per-call HTTP timeout) shrinks with the budget that remains. When the budget is spent the endpoint answers `NOTIFICATIONS_UNAVAILABLE` instead of waiting out sequential timeouts. No configuration or wire contract changed.

## Native passkey age evidence

Customer Edge records when it first verifies the exact native credential. A new credential gets its timestamp after successful registration verification. An older record without a timestamp gets one only after a successful assertion. Later assertions preserve it. The timestamp is a lower bound for credential age and is independent of the account or device enrollment date.

## Diagnosing a failed passkey token exchange

When the token exchange that completes a passkey sign-in is rejected by the identity provider, the service logs a warning with the pseudonymous identity-provider user id and the HTTP status of the response (`impersonate: token-exchange failed for kcUserId=... status=...`). The identity provider's own error event and the exception raised by the service carry no user id, so this line is what ties a failed sign-in to the customer affected. The id is the opaque user UUID, never a username, and no token or credential is logged. A rise in these warnings with a `403` or `400` status usually points to a token-exchange permission or client-configuration problem rather than customer error.

## Diagnosing native MCP app session refusals

The Prometheus counter `openbank_edge_mcp_native_app_rejected_total` increments when the enabled
native Connect route rejects the first-party app session before calling Delegation. The response
remains a generic HTTP 403. Only the fixed `reason` label is added.

| Reason | Check |
| --- | --- |
| `ACTING_FOR` | A request included a nonblank acting-for header. Confirm the app is in the personal profile. |
| `ACTOR` | The token included an actor claim. Confirm the request uses the customer's own app session. |
| `CLIENT` | The authorized client did not match a first-party app client. Check the app's sign-in flow. |
| `AUDIENCE` | The token did not include `openbank-edge` in its audiences. Check the customer realm audience mapper and the flow issuing the app token. |
| `SUBJECT` | The first-party session had an absent, blank or oversized subject. Check the issued token shape using a synthetic account. |
| `PARTY` | The party claim was absent or did not use the canonical UUID format. Check the realm mapper and synthetic account attribute. |

Compare the increase by reason over the test window with the Customer Edge and Delegation HTTP
counts. This counter covers the first-party app session guard only. An HTTP 403 without a matching
increase needs separate investigation of earlier authorization or the downstream response.
Keep values of claims, tokens and headers out of diagnostic records.

## Synthetic own-account transfer fixture (#7284)

The dedicated customer route verifies the synthetic request and the `openbank-synthetic-transfer`
service-account token. Set `openbank.synthetic-transfer.party-id`,
`openbank.synthetic-transfer.source-account-id` and `openbank.synthetic-transfer.target-account-id`
only for its isolated sandbox fixture. The party must be active and classified SYNTHETIC in
Party, and it must own both accounts. `GET /customer/v1/synthetic/transfers` returns the current
Europe/Prague booking date for the authenticated fixture. Submit that date and the direction via
POST on the same path. The dedicated Transaction route requires the authenticated edge and the
same synthetic origin.

## Native MCP passkey proof refusals

Use `openbank_edge_mcp_native_proof_rejected_total` to check where native Connect stopped after
admitting the app session. The only added label is the fixed `reason`.

- `EXPIRED`, `CHALLENGE_INVALID`, `CHALLENGE_MISSING` and `CONTEXT_MISMATCH` indicate that the
  challenge was unusable for the current connection. Start a new connection in the assistant.
- `CREDENTIAL_UNKNOWN`, `OWNER_MISMATCH`, `ASSERTION_INVALID` and `ASSERTION_CONFLICT` indicate
  refusal during credential, ownership, assertion or credential-store verification.
- `AGE_MISSING`, `AGE_INVALID` and `AGE_TOO_YOUNG` indicate unusable or insufficient
  server-verified credential age. A successful ordinary passkey assertion records the initial
  timestamp on legacy credentials. A verified credential must reach 72 hours before use.

Confirm the counter increases in the same test interval as the HTTP 403. The public response
stays generic. The metric contains no credential identifiers, request references or token values.

## Sandbox native MCP passkey age exceptions

The sandbox-only control defaults off. Enabled Party and Customer Edge deployments use the
72-hour rule unless Party confirms that the current customer is an active synthetic individual
and has an unexpired exception. An interactive administrator can record or revoke a rule in the
admin console. The minimum is one minute and an exception expires within 24 hours. Party stores
the operator, timestamp, reason and change together with the effective policy. Turning either
deployment control off restores the ordinary rule. Existing credential evidence, ownership,
cryptographic verification and the separate SCA device-age control still apply.

### MCP passkey age in the shared sandbox

Customer Edge checks the rule for an active individual through Party. A valid per-party synthetic rule takes precedence. If the synthetic endpoint refuses a regular customer and the shared rule is enabled, Edge checks that customer independently with the shared endpoint. An unavailable, invalid, expired or revoked rule leaves the default in place. The default is 72 hours and the configurable floor is one minute. WebAuthn signature verification and the independent SCA policy still apply.

Enable `EDGE_SANDBOX_MCP_NATIVE_AGE_POLICY` only in the shared sandbox. It defaults to false.

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Inbound OIDC has no client-id

The inbound `quarkus.oidc` block (customer JWTs from the customers realm) names no `client-id`. A client-id makes Quarkus introspect any token it cannot verify against the JWKS as that client, and without a `credentials.secret` Keycloak answers `401 invalid_client`. Customer tokens are signed JWTs validated locally against the JWKS and the pinned issuer, so no client identity is needed. The tenant also requires `aud=openbank-edge`: the `openbank-app` and `openbank-synthetic-retail` clients receive that audience from the `openbank-customers` realm's existing audience mappers. Passkey sign-in exchanges back into the `openbank-app` client before returning the customer token. If a validly signed token is rejected with 401, check its issuer and audience and verify the corresponding realm client scope or mapper; do not broaden the accepted audience to work around a missing mapper. The `OIDC_CLIENT_ID` variable no longer exists. Guard: CI gate `oidc-inbound-introspection-secret`.

## Audit event identity

`EdgeAuditPublisher` mints one UUIDv7 `eventId` per audit event (`Ids.newId()`) and serialises it into the single body sent to `openbank.customer.audit`. audit-service uses a producer `eventId` as the immutable audit entry id (it wins over `ce-id` and over the Kafka topic/partition/offset address), so a broker redelivery or a body-only dead-letter replay lands on the same row instead of appending a duplicate to the append-only store. A `details` entry named `eventId` is ignored; the minted id cannot be overridden by a caller.

## Payee verification switch (#15759)

`PAYEE_VERIFICATION_ENFORCE` (default `false`) and `PAYEE_VERIFICATION_TIMEOUT_MS` (default `4000`). Turn it on only
after the customer app sends `payeeConfirmation` and signs the returned `scaLinking`: an older app cannot send a SEPA
payment while it is on. vop-service must count its limit per customer first. Watch the share of
`outcome="unavailable"` in `openbank_edge_payee_verification_total`. Turning the switch off restores the old flow.

## Signature on recurring instructions (#15759)

`RECURRING_SCA_ENFORCE` (default `false`) makes directly created standing orders and direct-debit mandates require the
customer's signature. The customer app supports it from v0.40.0; an older app shows a failed creation. Before turning
it on, read `openbank_edge_recurring_sca_total` by `operation` and `outcome`:

| Outcome | Meaning |
|---|---|
| `would_refuse` | switch off, no challenge was sent |
| `challenge_not_checked` | switch off, a challenge was sent and left unspent |
| `exempt` | payee is the customer's own account; no signature needed, in both positions |
| `authorised`, `refused` | switch on |

A current app sends its first request without a challenge, so `would_refuse` counts it too; it is the volume, not
the number of old apps. With the switch on, a current app adds one `refused` and one `authorised` per instruction, and
`refused` well above `authorised` means customers who cannot finish. Turning the switch off restores the old flow.

## Raising the minimum app version

The values behind `GET /customer/v1/app/version-policy` are environment variables of the `customer-edge` container in `openbank-infra/gitops/components/customer-edge/customer-edge.yaml`. All are optional. `ANDROID` takes the place of `IOS` for the other platform.

| Variable | Value |
|---|---|
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_MINIMUM_VERSION` | the lowest supported version, `x.y.z`; unset means no minimum |
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_LATEST_VERSION` | the version in the store, `x.y.z`; information only |
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_STORE_URL` | https address of the store page |

Quote the values in YAML. Raise a minimum only when that version is in the store for everybody: customers below it cannot use the app until they update. A minimum needs the latest version of the same platform, so that a mistyped minimum above it is caught. An empty value means the same as no value: no minimum.

A malformed version, a minimum without the latest version or above it, or a store address that is not https stops the new pod at startup. The rollout then does not proceed and the running pods keep the old values. A misspelled variable name is not detected; read the public route after the rollout.

The change takes effect after the merge, the Argo CD sync and the canary rollout, which pauses for five minutes with one new pod beside an old one. Until it ends, the answer depends on the pod. Clients may then keep a cached answer for five more minutes. Lowering or removing a minimum takes the same way. Installed app versions without this check are not affected by it.
