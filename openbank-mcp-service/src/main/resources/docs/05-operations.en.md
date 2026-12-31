# openbank-mcp-service — operations

## Container image

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## account-service client

The read ports call account-service through the client generated from its `openapi.yaml` (`openbank-client-account`, ADR-0319, #13169) instead of a hand-written REST client. `AccountDirectory` reads both lookups (`GET /api/v1/accounts/iban/{iban}` and `GET /api/v1/accounts/{accountId}`, each `@Authorize(account.read)` downstream) through the shared `AccountClient` facade. A 404 still raises a `NotFoundException`, so the tool call is denied and never answered with an empty account; any other status or a failed call is thrown unchanged. Reads stay blocking, as the previous client was. An account answer without an `id` (IBAN lookup) or without an `accountNumber` (debtor lookup for a domestic payment) is treated as malformed and fails the call.

`get_payment_confirmation` gets a payment id without a rail. It asks sepa-payment first and goes on to domestic-payment only when the first answer is HTTP 404. The payment is reported as not found only when both answer 404. Any other status, or a failed call, fails the tool call and is never read as "not found". The caller sees the generic `tool error` in both cases; the service log tells them apart.

In the cluster, domestic-payment is called at `https://domestic-payment.payments.svc:8443`, its private-CA mTLS listener, which requires a client certificate. mcp-service presents `mcp-service-internal-tls`. The TLS bucket `domestic-payment-authority` is defined only in the `mcp-bound-read-tls` ConfigMap and named by `MCP_DOMESTIC_TLS_CONFIGURATION`. Locally and in tests that variable is empty and the client speaks plain HTTP to `localhost:8116`. statement-service and sepa-payment have no 8443 listener, so those two clients stay on in-cluster HTTP (`:8136` and `:8115`).

## Test profile configuration

`application.yaml` has a `%test` section that turns off the OIDC resource server (`quarkus.oidc.tenant-enabled`) and the outbound `oidc-client`, because `@QuarkusTest` classes run without Keycloak. It applies only under the test profile and does not change deployed behaviour.

## Test task forks

The `test` task runs on two forks (`maxParallelForks = 2` in `build.gradle.kts`). Each `@QuarkusTest` profile boots its own application and dev services, and on a four-vCPU CI runner those boots were serial. Every Quarkus test port is ephemeral and each fork owns its containers, so the forks do not share state. The one file the tests used to share, the RSA key pair `OidcItKeys` writes under `build/customer-tenant-it-keys`, is now kept per Gradle test worker: with one shared directory, two forks overwrote each other's keys and a fork signed tokens its own configuration did not trust. Forks can also log `409 a prune operation is already running` as they exit. That comes from a Testcontainers shutdown hook cleaning up while the other fork is doing the same, and it does not change any test's result. This changes how long the build takes, not what any test asserts or what the service does when deployed.

## Business ownership advertised by tools/list

The tool `service` identity is unchanged. Its `domain` is the canonical English display
label from the taxonomy and service governance declarations packaged with this image
(ADR-0364), rather than an independently maintained MCP category. Account, balance and
statement reads therefore report **Accounts & deposits**; transaction reads report
**Financial accounting**, and consent reads report **Open banking**. The local proposal
orchestration belongs to **Channels**; this label does not make the proposal executable. The three
`markets.*` tools read product-catalog, whose declared data domain is `products`, so they
report **Products & pricing**; the taxonomy has no separate markets domain.

Payment confirmation spans the SEPA and domestic rails. It retains a null single-service
identity and reports **Payments** only while both source owners agree. Missing, unknown
or conflicting owners report **Unclassified**. The canonical taxonomy is a required build
resource; an image missing it is invalid and must not be promoted.

Both MCP registries copy the same authoritative ownership inputs during resource
processing. CI and deployment equivalence include those inputs, so a governance change
rebuilds each reader. Inspect the reviewed source and packaged `business-domains/`
resources when investigating metadata drift; do not replace the image metadata with
another hand-written domain map. Redeploy or roll back through the normal signed-image
and GitOps workflow. No database migration, consent grant, event replay, capability
change or payment execution is part of this ownership correction.

## Markets read tools and the product-catalog client (#16327)

Three read-only tools serve the `market-analyst` charter: `markets.list_grants`
(`GET /api/v2/passport-grants`), `markets.get_grant` (`GET /api/v2/passport-grants/{grantId}`) and
`markets.simulate_admission` (`POST /api/v2/passport-grants/simulate`). The simulate call is a POST
only because it carries a structured question; product-catalog documents it as a pure read that
writes no permit, refusal, outbox or audit row. There is no approve, activate or revoke tool, and
`agents.yaml` keeps those names in `tool_tiers.deny`.

**Transport.** In the cluster the client calls `https://product-catalog.accounts.svc:8443`, the
catalog's private-CA mTLS listener, which requires a client certificate. mcp-service presents
`mcp-service-internal-tls` (mounted at `/mnt/internal-tls`; the Certificate carries both
`server auth` and `client auth` usages). The TLS bucket `product-catalog-authority` (client pair,
fleet CA trust, TLSv1.3, 1h reload) is defined only in the `mcp-bound-read-tls` ConfigMap's
`runtime.properties`, which the pod mounts as `/app/config/application.properties`. The rest-client
names it through `MCP_CATALOG_TLS_CONFIGURATION`, which the gitops Deployment sets. Locally and in
tests that variable is empty and the client speaks plain HTTP to `localhost:8104`. Keep the bucket
out of `application.yaml`: every named bucket there is validated at a production-mode boot, and
`CustomerChannelBootGuardIT` starts the production jar without the certificate files.

**Identity.** The client mints its token from the named `m2m` OIDC client `openbank-mcp`, so the
catalog sees `service-account-openbank-mcp`. That client needs the `catalog:read` default client
scope. product-catalog maps the scope to `CATALOG_SCOPE_READ`, which both its `@RolesAllowed` check
and its OPA grant require. The realm templates declare it, but a realm is imported only on a cold
start: on a running Keycloak, add `catalog:read` as a **Default** client scope of `openbank-mcp` in
the `openbank` realm by hand. Its OPA grant (`service-mcp-catalog-read`) covers only
`catalog.passportGrant.list` and `catalog.passportGrant.read`, never the rest of the catalog.

**Symptoms.** A 403 from the catalog on every markets call means the token lacks `catalog:read`
(decode it and read the `scope` claim). A TLS handshake failure means the client pair is missing or
the bucket is not named: check that `MCP_CATALOG_TLS_CONFIGURATION` is set and `/mnt/internal-tls`
is mounted. A 401 means the `openbank-mcp` client secret is not seeded.

## Tool-result sanitisation (ADR-0383 D7)

Staff tool results and customer balance and transaction reads pass through `McpPiiMasker`
(field-name and whole-value masking), `McpToolResultSanitiser` (D7), and finally `McpUntrustedData.wrap`.
For example, transaction categories use a single space between words, while numeric amounts retain
their JSON type. Customer account discovery projects identifiers according to the account grant.
Draft payment receipts keep the full instructions for reviewing and signing in OpenBank.
The masker replaces the entire value of Transaction’s `sourceBookingContext` and
`targetBookingContext` fields with `***` before returning tool results. The fields are used
for ledger reconciliation, and MCP tools do not receive their nested identifiers or attributes.
Account standing's `restrictionReason` (#18548) passes only as its closed code (`ACCOUNT_RESTRICTED`,
`ACCOUNT_RESTRICTION_UNKNOWN`). Any free-text value in that field is masked to `***`.
Transaction's `exchangeLegs` (#19052) passes the amount, currency and `DBIT`/`CRDT` direction of both
legs of a currency exchange between pockets. Any free-text `direction` is masked to `***`.
The sanitiser walks every string value and every object key in the result. A key the sanitiser had
to change is dropped when its cleaned form names another entry, so it can never shadow one. It does not use a list
of free-text field names, so a field a new tool adds is covered without an edit here. For each
string it:

- removes invisible code points and cuts the input to 560 surviving code points (4 x the cap) in one
  linear pass, so padding cannot push a payload past the bound, and every pattern is linear;
- applies Unicode NFKC normalisation;
- removes control, format (zero-width, bidi, word joiner, BOM), Unicode tag, private-use and
  line/paragraph separator code points (a line break becomes a space);
- decodes percent-encoded ASCII and HTML entities to a fixpoint (at most 3 rounds), then repeats
  the step above;
- replaces markdown image and link syntax, reference definitions, HTML tags, autolinks, URLs
  (scheme, `www.` and protocol-relative `//host`) and `javascript:`/`data:`-style schemes with a
  placeholder, and again on the text with combining marks removed when markup only shows there;
- masks IBANs inside free text (country code with its ISO 13616 registry length, any case,
  separated by space, dot, hyphen or slash) and phone numbers (3-3-3 or 3-2-2-2, optional
  `+CC`/`00CC`, separated by space, dot or hyphen). When the input was cut, a trailing IBAN fragment
  is masked too. Masking is skipped only for an allow-listed system id field (`id`, `accountId`,
  `paymentId`, `consentId`, `transactionId`, `statementId`, `proposalId`, `partyId`, `fromAccountId`,
  `debtorAccountId`, `sessionId`) whose value is a UUID, and for an amount field whose value is a
  plain decimal. A payer-controlled field such as `endToEndId` is never exempt;
- neutralises look-alikes of the untrusted-data markers, matched on a skeleton (NFD, combining marks
  dropped, case folded, Cyrillic/Greek/Armenian/Cherokee/Lisu/small-capital confusables mapped to
  Latin, any run of non-letters between the words). The confusables table is vendored because
  ICU4J is not on the runtime classpath; a look-alike outside it is a known residual;
- caps the result at 140 characters (the SEPA unstructured remittance maximum) and ends a cut
  value with `…`.

IBANs are checked by country and length, not by the ISO 7064 mod-97 checksum. An RF creditor
reference passes mod-97 and is not an account, and a mistyped IBAN fails it and still identifies
one. `McpPiiMasker` uses the same check for whole values, so it no longer masks an RF reference.

A `logoUrl` field is the only URL kept. It survives only as `https` on a host in
`McpToolResultSanitiser.CDN_HOSTS`, with no query, fragment or userinfo. Any other value removes the
field. There is no configuration toggle.

The red-team pack (`src/test/resources/redteam/`) measures these properties, and `known-gaps.json`
lists what is still open. Today that is one item: a natural-person name inside free text, which has
no shape to match on.

## Account handles for tool chaining (#16678)

Staff tool results mask every IBAN to its last four characters (ADR-0383 D7), so a model cannot pass an
IBAN from `list_accounts` back as `accountId`. Every result object with an `iban` therefore also
carries `accountRef`: `acr_` followed by an unpadded base64url HMAC-SHA256 over the caller scope
(`agentId`, `consentId`, session `sid`) and the IBAN. The ref is attached after the masker and
sanitiser have run, so it needs no sanitiser exemption, and an upstream field named `accountRef`
is sanitised like any other (a ref-shaped string can carry an IBAN after a `-`).

A caller whose token has no `sid` gets no `accountRef` at all, and every ref it presents is refused.
Without a session the scope would be one agent under one consent, shared by all its sessions, so
the service fails closed rather than issue a weaker handle. Such a caller can still pass the full
IBAN as `accountId`. Each withheld or refused handle increments
`openbank_mcp_account_ref_unavailable_total{reason="no_session",op="issue"|"resolve"}`, so callers
that lose chaining this way are visible. `issue` counts only results that carried an account.

Which callers have a session id today: the staff OBO path sets it to the exchanged token's `jti`,
which is bound to a live `agent_session` row (ADR-0224), so OBO callers always get refs. Neither realm
template in this repo issues the `agent:` subject or the `consent_id` claim that the agent path
requires, so no agent token from them reaches this path yet. Whoever issues those tokens must also
emit `sid`, or those callers fall back to full IBANs and the counter above shows it. `get_balance`, `list_transactions` and
`get_statement` take `accountRef` (preferred) or a full `accountId` IBAN, but not both.

A ref is never decoded. The server reads the caller's own consent-scoped `list_accounts`, computes
the ref of each IBAN for the caller's own scope and compares them in constant time. A ref from
another agent, consent or session, or a tampered one, matches nothing and is refused with JSON-RPC
`-32602` (`accountRef is not valid for this caller`) before the read port is called. Resolving a ref
costs one extra `list_accounts` read.

The key is `openbank.mcp.account-ref.secret` (env `OPENBANK_MCP_ACCOUNT_REF_SECRET`, from the
`mcp-service-account-ref` ExternalSecret, `secretKeyRef` optional). Every replica must share it, and
the value is never logged. A value that is set but shorter than 32 bytes refuses boot. When it is
absent the service generates a per-process random key, logs one WARN and reports
`openbank_mcp_account_ref_ephemeral_key` = 1. Refs then stop working across a restart or between
pods, and a ref that does not resolve is refused, so the only cost is an extra `list_accounts`.

Nobody seeds the key. An ESO `Password` generator (`mcp-service-account-ref-key`, 48 characters,
`refreshPolicy: CreatedOnce`) draws it in-cluster, and it is declared under `generated:` in
`.github/config-inventory.yaml`. After the first sync, restart the pods and confirm the gauge reads
0; alert `McpAccountRefEphemeralKey` (warning) fires when a pod reports 1 for 15m. Rotation: delete Secret `platform/mcp-service-account-ref` (ESO regenerates it) and restart the
pods; outstanding refs are then refused and a model re-reads `list_accounts`. Only the `%dev` and
`%test` profiles carry a fixed non-secret value. Rotating the key invalidates every outstanding ref,
and a model recovers by calling `list_accounts` again.

## Conformance and fuzz test layers

The module carries two test layers for the MCP surface (issue #16617). Protocol
conformance (`McpSpecConformanceTest` in process, `McpHttpConformanceIT` over HTTP) checks
the JSON-RPC envelope, `initialize`, `tools/list` and tool error semantics against the MCP
specification. Fuzzing (`McpToolCallFuzzTest`, `McpDownstreamFuzzTest` and the wire-level
`McpToolCallWireFuzzIT`) replays a fixed hostile corpus over every `tools/call` argument:
NUL, lone surrogates, megabyte strings, deep nesting, wrong JSON types, huge numbers and
IBAN-shaped garbage. The invariants are no HTTP 500, no stack trace or internal class name,
a bounded response, and no downstream call for invalid input.

The test JVM heap is set to 2g in the module build because the corpus sends 1 MiB and
11 MiB bodies; the default worker heap runs out of memory inside the HTTP test client. This
affects test execution only, not the service image.

Input hardening (NUL handling, reflected input, argument bounds) is tracked in #16628.

## Protocol revisions: 2025-06-18 and 2026-07-28 (#16629)

The server speaks both revisions. `McpProtocolProfile` holds every behaviour that differs, so
the endpoint only dispatches. A request's revision is taken from the `MCP-Protocol-Version`
header, else from `params._meta.protocolVersion`, else, for `initialize` only, from
negotiation on the proposed version. If none of these is present, the request is treated as
2025-06-18. A header naming any other revision gets HTTP 400 and is never silently downgraded.
The 400 is decided after authentication. The legacy profile is not byte-for-byte frozen: it also
gains the empty `resources/list`, tool `annotations`, `additionalProperties: false` on parameterless
tools, and the -32700 parse error — all additive.

`initialize` echoes a supported proposal. For any other proposal it answers the newest
supported revision that is not newer than the proposal. If no supported revision is that old,
or the proposal is not a date, it answers the newest supported revision.

| Behaviour | 2025-06-18 (legacy) | 2026-07-28 |
|---|---|---|
| Notification | 204 | 202; any request without an `id` is a notification and is not answered |
| Envelope (`jsonrpc`, string `method`, non-null `id`) | not validated | -32600 Invalid Request |
| `ping` | `{"pong":true}` | `{}` |
| Unknown method | HTTP 200 + -32601 | HTTP 404 + -32601 |
| Unknown tool / `tools/call` without a string `name` | `isError` result | -32602 (an unknown tool is decided after caller resolution and audit, so it does not let an unauthenticated caller tell an unknown tool from a denied one) |
| Invalid tool arguments | -32602 | `isError` result the model can correct |

Both revisions get: `resources/list` (empty, which backs the advertised capability), tool
`annotations` (`readOnlyHint`; `propose_payment` is not read-only and not destructive),
`additionalProperties: false` on parameterless tools, JSON-RPC -32700 in a 400 for a body
that is not JSON, and the `Origin` guard. The guard refuses a request that carries an `Origin`
not listed in `mcp.http.allowed-origins` (env `MCP_HTTP_ALLOWED_ORIGINS`) with 403. A request
without an `Origin` is not affected, and server-side clients do not send one.

**Deprecation.** 2025-06-18 may be removed after **2027-06-30**
(`McpProtocolProfile.LEGACY_DEPRECATED_AFTER`).
`openbank_mcp_protocol_requests_total{protocol_version}` counts requests by revision. The tag
is a supported revision string or `unsupported`, never a value the caller sent. Remove the
legacy profile only once that series has read zero for `2025-06-18` long enough to be sure.

The staff root's unauthenticated posture (200 with an empty tool list) is deliberate. The
RFC 9728 401 challenge and metadata document belong to the customer root (ADR-0383 D1), so
`McpHttpConformanceIT` keeps H1/H2 disabled on `/mcp`.

## Token audience on /mcp

`/mcp` accepts a bearer token only when its `aud` claim contains `openbank-mcp-service` (RFC 8707, ADR-0383 D1, #16622). A token issued for any other resource, or one with no audience, is refused with HTTP 401 and `WWW-Authenticate: Bearer error="invalid_token"` on every JSON-RPC method, before tools are listed or called. A refused `tools/call` is still audited as DENIED with reason `token audience mismatch`, and the `caller_identity` meter counts it as a resolution failure. A call with no token at all is unchanged: it is answered without tools, as before.

The check lives in `McpEndpoint` and again in `CallerContextResolver`, not in `quarkus.oidc.token.audience`. That setting applies to the whole tenant, and `/api/v1/mcp/sessions` is called with the operator's own token, whose audience is not this server.

The only caller in the tree today is admin-ui's OBO route, which exchanges for `audience=openbank-mcp-service` and so already carries it. No realm client mints `agent:` tokens yet; an issuer that starts to must add an audience mapper for `openbank-mcp-service`, or its tokens will get 401.

If the OIDC issuer cannot be reached, Quarkus OIDC fails a presented token with HTTP 500 rather than 401. That is fail-closed (nothing reaches the endpoint) and is left as is here.

## Token signature algorithm (#17700)

`QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM` pins the algorithm Quarkus accepts on the default tenant and on the `customers` tenant. Unset, a token verifies under any algorithm its `kid` key supports, so a realm that still publishes its RSA key keeps accepting RS256 after its default moves to ES256. GitOps sets `ES256` only after both realms sign with it.

`customers-hosted` is pinned too, because it shares the customers issuer and has no path restriction, so leaving it unpinned would keep an RS256 route open. Bank-hosted clients still receive RS256 access tokens, so before hosted OAuth is enabled, move them to EC custody pins and drop their per-client RS256 pin.

## Customer-tenant token audience (#17835)

The `customers` and `customers-hosted` tenants set `quarkus.oidc.<tenant>.token.audience: openbank-mcp-service` (RFC 8707). The OIDC tenant itself then refuses a validly-signed customers-realm token whose `aud` does not name this service — for example a plain `openbank-app` customer token, which carries only `aud: openbank-edge`/`openbank-rum` — with HTTP 401 **before** any customer-branch or policy logic runs. This is the rejected-before-the-policy-call property customer-edge pinned in #19056/#19151, applied to the MCP customer channel.

This is the tenant-layer complement to the endpoint-layer `/mcp` audience check above: that one guards the staff/default tenant in `McpEndpoint`/`CallerContextResolver` (it cannot live in `quarkus.oidc.token.audience` because `/api/v1/mcp/sessions` uses the operator's own token); this one guards the customer tenants at the OIDC layer, where every token on those tenants is minted for this service.

No realm change is needed: all six active MCP clients in the customers realm already carry the `mcp-service-audience` mapper (#16664); the disabled read-delegation client mints nothing. The inbound-audience gate baseline drops 69 → 67 (both MCP tenants now enforced rather than baselined).

**Deploy precondition (owner step):** observe the LIVE `openbank-customers` realm actually issuing `aud: openbank-mcp-service` before this key reaches pods. The realm import runs only on Keycloak cold start (#3246) and the realm-drift CronJob compares roles, not mappers — if the live mapper is absent, enforcing the audience would 401 every genuine customer token. Reconcile per runbook 0009 if needed.

## Staff-root Authorization allowlist (#16590, #17099)

On the staff root `/mcp`, an `Authorization` header is optional, but if it is present it must be exactly
**one** header whose whole value is `Bearer <b64token>` (RFC 6750 §2.1). The scheme is case-insensitive,
followed by a single space and `[A-Za-z0-9-._~+/]+=*`, with nothing else. Staff Keycloak JWTs fit this.

| Request | Answer |
|---|---|
| No `Authorization` header, or one valid `Bearer <b64token>` | Normal handling (audience check, then dispatch) |
| A value starting with the `DPoP` scheme (any case, any whitespace), or a valid Bearer issued by the customers realm | 401 `invalid_token`, pointing the client at `/customer/mcp` |
| Anything else: comma lists, tabs, extra or non-ASCII spaces, other schemes such as `Basic`, an empty token | 400 `invalid_request` |
| More than one `Authorization` header, an unreadable header, or no injected request | 400 `invalid_request` (fail closed) |

The check runs before the audience check and the rate limiter. A 400 here means the client sent a malformed
credential, not that the token was rejected.

## Throttling and request bounds (ADR-0383)

`McpRateLimiter` runs BEFORE the policy decision, so a flood of calls that would be denied anyway costs no PDP round trip.

- **Order for `tools/call`:** resolve the caller, spend the rate window, take an in-flight slot, then the PDP gate and the tool. A refusal returns a throttled tool error; the slot is released on every exit path, including a PDP or tool failure.
- **Resolved callers** are keyed by caller identity: a per-minute and a per-day window (`openbank.mcp.rate-limit.calls-per-minute`, default 60; `calls-per-day`, default 1000) plus a concurrent in-flight cap (`max-in-flight`, default 4).
- **Anonymous callers** (no resolvable identity) share ONE small bucket (`anonymous-calls-per-minute`, default 10), spent before any audit row or identity meter is written, so an unauthenticated flood is bounded too.
- **`tools/list`** goes through the same limiter before any PDP call (resolved caller: its own window; otherwise the anonymous bucket). A refusal is a JSON-RPC error with code -32029.
- **Observability:** every throttled request increments `openbank.mcp.throttled{surface,caller}` (and the tool-call meter as a DENY), but the audit trail gets at most one row per caller, or per anonymous bucket, per minute window. During a flood the meters therefore exceed the audit row count by design.
- **Request body cap:** `quarkus.http.limits.max-body-size` (`MCP_MAX_BODY_SIZE`, default 64K) rejects oversize bodies with HTTP 413 before parsing. It is service-wide.
- **Config keys** (env override in parentheses): `openbank.mcp.rate-limit.enabled` (`MCP_RATE_LIMIT_ENABLED`), `calls-per-minute` (`MCP_RATE_LIMIT_PER_MINUTE`), `calls-per-day` (`MCP_RATE_LIMIT_PER_DAY`), `anonymous-calls-per-minute` (`MCP_RATE_LIMIT_ANON_PER_MINUTE`), `max-in-flight` (`MCP_RATE_LIMIT_MAX_IN_FLIGHT`).
- **State is in-process** (replicas: 1), so the caps multiply by the replica count and reset on a pod roll until the shared-store slice lands.

## MCP client allowlist (ADR-0385 D1)

`src/main/resources/mcp-client-allowlist.yaml` is the one declaration of which third-party MCP clients may connect, and in which tier. The tier is assigned by how the client registers, never by product name, and never from a token claim or client-supplied metadata.

- **Tier H (hosted):** a confidential client with a fixed HTTPS redirect and client authentication at the token and refresh endpoints. The default is `private_key_jwt`, whose key set is committed under `mcp-clients/` and pinned by its sha256 in the declaration. Keycloak receives it inline, so it never fetches keys. A client secret is allowed only under a recorded `secret_exception` of at most six months, and it fails CI after its `expires` date.
- **Tier L (local):** a public client with loopback redirects (`http://127.0.0.1/…`, `http://[::1]/…`, any port; `localhost` is not accepted). Its tokens must be DPoP-bound.

The declaration currently drives the customers-realm client config. `.github/scripts/gen-mcp-realm-clients.py` writes each client into `customers-realm-template.json`. Every client gets PAR, PKCE S256, exact redirects, no direct, implicit, device or token-exchange grant, `offline_access` as its only role, the `openbank-mcp-service` audience, and the cookie-free fresh-passkey browser flow by default. A reviewed Tier H registration can declare `browser_flow: native-passkey` to use the dedicated mobile handoff and withheld-code flow. The app verifies a passkey bound to the authorization request, and Keycloak withholds the code until separate SCA completes. The `mcp-client-realm-parity` gate verifies the client-specific binding and the required flow steps.

While the customer channel is on, this service also reads the file at boot and admits by `azp` against it (see *Customer channel admission* below). Every declared client stays `enabled: false` in line with ADR-0383's exposure order. The ChatGPT and Claude registrations select the native flow in the generated template. Activation in an existing sandbox realm requires a separate, targeted runtime reconciliation and a readback of the client bindings before enabling either registration.

## Customer channel admission (ADR-0385)

The customer MCP channel is admitted only when `openbank.mcp.customer.enabled` is on and an
allowlisted client presents a customer-realm token bound to a DPoP proof. Discovery follows
RFC 9728: `GET /.well-known/oauth-protected-resource` and its path-suffixed form
`/.well-known/oauth-protected-resource/mcp` answer the resource metadata (issuer,
`authorization_servers`, DPoP signing algorithms) built from the allowlist and the configured
issuer only, never from request headers. While the channel is off both endpoints answer 404 —
nothing advertises a channel that does not admit anyone.

`McpEndpoint` receives the customer-branch collaborators through the CDI bean
`CustomerChannelDeps`. The dependency bundle supplies grant lookup, read tools, auditing,
metrics, throttling and client-address resolution. The endpoint creates the customer branch only
when the channel supplies an admission policy. Direct endpoint tests leave the customer branch off without
injected customer dependencies or an HTTP request. Client-address lookup remains deferred until a
subject-less refusal needs an audit key.

## Customer accounts, balances and payment drafts (ADR-0383)

A customer chooses which accounts and permissions to share when connecting an assistant in OpenBank.
The hosted endpoint exposes tools for that connection:

| Tool | What the customer can do | Access required |
| --- | --- | --- |
| `list_accounts` | Find shared accounts before checking a balance or drafting a transfer. Account-details permission adds the account type and verified IBAN/BBAN when available. | An active details grant, or an active balance grant for a limited account selector. |
| `get_balance` | Read the balance of a shared account. | Hosted OAuth scope `mcp:balance:read`, balance reads enabled, and `ACCOUNT_READ_BALANCES` on that account. |
| `propose_payment` | Draft a payment or a transfer between the customer's own accounts. | Hosted OAuth scope `mcp:payment:propose` in addition to the read scope, proposals enabled, and `ACCOUNT_PROPOSE_PAYMENT` on the source account. |

A draft remains pending until the customer reviews the amount and destination and signs it with
strong customer authentication in the OpenBank app. Granting access to create proposals does
not sign a payment. ChatGPT can show the proposal tool to offer a scope upgrade. A customer
with a read-only connection must explicitly approve the additional access before a draft can be created.
The bank-side tool contract is shared across hosted assistants. Each host's login, tool discovery
and mobile approval journey needs separate verification. The ChatGPT sandbox exercise provides
evidence for ChatGPT only.

### Bank-side grant checks

- **Connection-bound customers.** With `mcp.customer.connection-binding.enabled`, the verified
  token must carry the bank-issued `openbank_mcp_connection_id`. Each grant lookup includes that
  connection, party, client and proof key. A balance read requires the certificate-bound balance
  feature. Drafts require `mcp.customer.connection-binding.propose-enabled` and the proposal
  store checks the same connection. Enable connection binding only when the realm issues the
  claim and the grant store enforces it. The legacy profile refuses a token that carries a
  connection ID. Transaction history is outside the connection-bound profile.
- **Legacy direct customer clients.** A session without connection binding can additionally offer
  `list_transactions` for `ACCOUNT_READ_TRANSACTIONS`. Its balance and transaction calls exchange
  the customer's token for a token lasting at most 60 seconds with a single downstream audience
  and matching read scope. The requester is configured by `mcp.customer.exchange.client-id`
  and `MCP_CUSTOMER_EXCHANGE_CLIENT_SECRET`. The `exchange:` block of the client allowlist
  configures the realm audience clients and scopes. An exchange failure refuses the requested read.
- **Revocation.** The bank service calls delegation-service's
  `POST /api/v1/delegations/mcp-client/resolve` on discovery and invocation. Keep
  `mcp.customer.grant-cache-ttl` at its default `PT0S` so the next call sees a committed
  revocation. A downstream 401 or 403 invalidates any diagnostic cache entry.
- **Audit.** The durable record uses separate keyed references for the customer and the grant. An
  allowed account read includes the grant's consent reference.

## Staff/agent rate limiter on Valkey (scaling)

`McpRateLimiter` (per-caller minute/day windows, the anonymous bucket and the in-flight cap on the
staff `/mcp` path) counts in `mcp-valkey` when `MCP_RATE_LIMIT_STORE=valkey`. Keys are
HMAC'd with the customer-store key secret (`mcp:staff:rl:*`). The configured limits are therefore
totals at any replica count in shared mode. The sandbox Deployment starts with two fixed replicas
and the existing reduced per-pod limits: 30/minute, 500/day, 5/minute for the anonymous bucket and
2 in-flight calls per caller. The application release adds Valkey support while keeping those settings.

**Enable the shared limiter in a separate GitOps change.**

1. Verify the pinned image includes shared-limiter support and every serving replica runs that image.
   Keep two fixed replicas and the existing four overrides.
2. Set `MCP_RATE_LIMIT_STORE=valkey` with those overrides still in place. During the roll, each
   old in-process pod and the shared limiter use the reduced limits. Wait for rollout completion
   and verify calls through both replicas consume the same window and use the same in-flight cap.
   Monitor the store failure counters and the two staff limiter alerts below.
3. After that verification, remove the four overrides to use the fleet totals of 60/minute,
   1000/day, 10/minute anonymous and four in flight. Add any HPA in that follow-up or later. If an
   HPA takes replica ownership, update both the password rotation drain procedure below and the
   Argo replica ownership settings in the same change.

**Rollback after adopting shared mode.** Remove any HPA and restore GitOps ownership of the fixed
replica count. Restore and verify two replicas with the reduced overrides while the shared store
is still selected. Then roll back to `memory` or to the previous image. Keep the reduced overrides
throughout any rollout containing an in-process limiter.

- **Store outage:** staff tool calls are refused ("rate limit store unavailable") rather than
  admitted unthrottled. Same fail-closed rule as the customer channel. `McpCustomerReplayStoreDown`
  fires for the same Valkey.
- **In-flight slots are leases:** a sorted set per caller, scored by expiry (`mcp:staff:rl:f:*`). Each
  slot is a token generated before the store call. It is renewed every 10 s while the call runs
  (`openbank.mcp.rate-limit.in-flight-lease-ms`, 30 s), and released by token in `finally`, also when
  the store's reply was lost after it acquired. A slot whose holder died stops being renewed and frees
  at most 30 s later, regardless of other traffic on the same caller. If a renewal fails while the
  store is down, a long call's slot can lapse, so the concurrency cap is briefly loose (never the rate
  windows).
- **Max hold** (`openbank.mcp.rate-limit.in-flight-max-hold-ms`, 120 s): past it a slot is no longer
  renewed and is released, even if its call has not returned. Every tool call is bounded by its
  downstream timeouts (seconds), so a call still holding a slot after 120 s is stuck by definition;
  the max hold only stops such a call from pinning its caller's cap.
- **Releases off the request path** (a lost acquire reply, a max-hold expiry) are queued and returned
  in one batched call on the next renewal tick. The queue is bounded (1024): past it the oldest is
  dropped and metered as `slot_release_dropped`; the slot is not leaked, it expires with its lease.
  A renewal tick never stops: each stage is guarded, so a failing release cannot cancel renewals.
- **Same Valkey client as the customer channel** (`quarkus.redis.*`, backed by Sentinel). The
  limiter keys carry no replay epoch fence, deliberately. A failover can forget a window or a slot,
  which loosens a rate limit for at most one window; it never admits a replayed credential.
- **Bounded keys:** customer budgets are keyed by allowlisted client ids only (admission refuses an
  unlisted `azp` before any budget), staff keys by the resolved agent id, all HMAC'd.
- **`memory`** keeps the existing in-process limits. A production launch in this mode logs a WARN.
- **Store failures** are refused (fail closed). On the staff path the refusal is a throttled tool
  error; on the customer path it is `503` with `Retry-After: 5` (one breaker pause), never a `429`, so
  a client does not read a store outage as "over budget". They are metered as
  `openbank_mcp_rate_limit_store_unavailable_total{operation}` (window, slot_acquire, slot_renew,
  slot_release, slot_release_dropped), not as `openbank_mcp_throttled`. Alerts: `McpRateLimitStoreUnavailable` (critical,
  window/acquire failures for 5m) and `McpRateLimitLeaseRenewalFailing` (warning, 10m). The WARN log
  is at most once a minute per operation.
- **Brownout breaker:** after 3 consecutive failures of caller-facing calls (window, acquire) the
  store is not called for 5 s, and every call is refused at once, so a slow Valkey cannot hold
  JAX-RS workers for the 250 ms timeout each. Background work (releases, renewals) never counts toward
  it and never takes the half-open probe; it is refused fast while the breaker is open. A release
  refused that way leaves its slot held for at most one lease (30 s), after which it expires. An
  acquire refused by the open breaker never touched the store, so it queues no release. One call
  probes after the pause; a success closes the breaker (only the state that call observed).
- **Windows use the store's clock** (server TIME inside the script), never a pod clock.
- **Lease renewal is batched:** one Lua call per 500 held slots per tick (every 10 s), on one daemon
  thread with a fixed delay.
- **Keyspace sizing** (`mcp:staff:rl:*`). Each active staff/agent caller has up to 2 window counters
  (minute, day) and one in-flight sorted set (at most `max-in-flight` members). The anonymous bucket
  and each refusing subject's audit window add one short-lived counter (70 s). At roughly 150 B per
  key, 10 000 active callers come to about 30 000 keys, around 5 MB against `maxmemory 128mb`.
  The customer channel's own budgets were already in Valkey (`mcp:customer:rl:*`, #16791). This
  limiter adds only the refusal audit-window counters on that path.

## Customer-channel Valkey (`mcp-valkey`)

The customer MCP channel's shared DPoP replay store and D5.3 budgets live in `mcp-valkey`
(namespace `platform`, `openbank-infra/gitops/components/mcp/valkey.yaml`): a StatefulSet of three
Valkey nodes (one primary, two replicas) with a Sentinel beside each (master name `mcp`, quorum 2,
`down-after` 5 s). mcp-service connects through `mcp-valkey-sentinel:26379`
(`quarkus.redis.client-type=sentinel`, `role=master`) and follows a failover by itself.

- **Replay stays closed across failover: the epoch fence.** Every claim is one Lua call. It reads
  the store's epoch (`mcp:customer:dpop-epoch`, bound to the primary's `master_replid`). When the
  primary changed or was emptied, it starts a new epoch at
  `max(primary TIME, pod clock, high-water mark) + mcp.customer.replay-epoch-margin-ms` (5 s).
  Inside `iat <= epoch + futureSkew` a proof needs a server nonce of the current epoch; otherwise the
  answer is 401 `error="use_dpop_nonce"` with a `DPoP-Nonce`, and the client retries once. Never
  delete the epoch or high-water key by hand: deleting either only starts a new epoch (safe), but
  every client then takes the nonce round trip. `WAIT 1` (`mcp.customer.shared-store-replica-acks=1`,
  required in prod) and `min-replicas-to-write 1` are a best effort on top.
- **Clock drift is the fence's one assumption, and it is MEASURED, not assumed.**
  - Each mcp-service pod samples its own offset against the store's clock every 30 s:
    `openbank_mcp_customer_replay_clock_offset_seconds`, pod minus Valkey `TIME`, taken at the round-trip
    midpoint. `MCPReplayClockOffset` (critical) fires above 2.5 s.
  - The high-water mark's lead over the store clock (`openbank_mcp_customer_replay_high_water_lead_seconds`)
    is clamped to the margin in the claim script, so a fast pod cannot ratchet it.
  - `MCPReplayHighWaterAhead` fires if the lead ever exceeds the margin anyway.
  - The margin itself is refused at boot outside 2.5 s to 30 s.
- **Node clocks (chrony).** `MCPNodeClockDrift` (critical) fires when a node's
  kernel clock max-error (`node_timex_maxerror_seconds`) exceeds 2.5 s, or its clock is
  unsynchronised, for 10m. Do not alert on `node_timex_offset_seconds`: under chrony it reads 0
  on every node. `MCPNodeClockSignalMissing` warns if the timex metrics disappear. Fix chrony or
  cordon the node; raise the margin only with the threat model.
- **What a failover looks like:** ~5-15 s of 503 on the customer channel (primary gone, Sentinel
  electing, client reconnecting). Then, for up to `futureSkew` (60 s) after the new epoch, each
  client's first request gets `use_dpop_nonce`, and its retry with the nonce succeeds. No proof
  admitted before can be admitted again.
- **Still ephemeral (no persistence).** A node restarts empty and resyncs. A former primary that
  Sentinel still names waits up to 60 s for a failover to a replica holding the data instead of
  wiping it. Only when no other node answers does it start as an empty primary. Losing all three
  nodes at once is that case:
  - Replay stays closed, ON ONE PRECONDITION: the mcp-service pod clocks and the new primary's clock
    agree within the epoch margin (5 s). The empty primary has a new `master_replid` and no epoch
    key, so its first claim starts a new epoch, and every earlier proof falls inside the fence.
    But the high-water key `mcp:customer:dpop-hw` is lost with the data, so the new epoch rests
    only on the new primary's `TIME` and the clamped pod clock. A primary whose clock is behind by
    more than the margin could start the epoch early enough to admit a proof from before the
    loss. `MCPNodeClockDrift` and `MCPReplayClockOffset` watch exactly that. Proven (with agreeing
    clocks) by `ValkeyReplayFailoverIT` "an emptied primary starts a new epoch".
  - Clients get one `use_dpop_nonce` round trip.
  - What is lost is the D5.3 budgets, which restart from zero.
- **Which node is primary:**
  `kubectl -n platform exec mcp-valkey-0 -c sentinel -- sh -c 'REDISCLI_AUTH=$(cat /secrets/valkey/valkey_password) valkey-cli -p 26379 SENTINEL get-master-addr-by-name mcp'`.
- **Rolling it** (image bump, config): the StatefulSet rolls one pod at a time, highest ordinal first;
  each primary restart is one failover window above. The PDB allows one node down at a time.
- **Full store:** `--maxmemory 128mb` with `noeviction` makes writes fail rather than evict; the channel
  then answers 503 `replay_store_unavailable`. Never change the policy to an evicting one — eviction
  silently reopens replay.
- **Secrets:** generated in-cluster, nothing to provision. Three ESO `Password` generators
  (`refreshPolicy: CreatedOnce`, 48 letters/digits each) feed three Secrets: `mcp-customer-store-valkey`
  (`valkey_password`), `mcp-customer-store-hmac` (`key_hmac_secret`) and `mcp-customer-store-metrics`
  (`metrics_password`, the exporter's ACL user). No copy exists outside the
  cluster. Until ESO creates them the Valkey pod waits in `CreateContainerConfigError` (by design: it
  never starts unauthenticated) and mcp-service runs with the customer channel off; enabling the
  channel without them refuses to boot.
- **Auth:** the Valkey container reads its passwords from files mounted from the Secrets (tmpfs,
  mode 0440), validates them (`[A-Za-z0-9]+`, non-empty), renders them into a tmpfs config file and
  `exec`s `valkey-server`: they are in neither the process arguments, the container environment, nor
  the node's disk. The exporter's least-privilege `metrics` password is an env var in its own
  container (redis_exporter has no single-target password file).
- **Cut-over to Sentinel (2026-12-02):** the single-pod Deployment is replaced by the StatefulSet,
  so the store starts empty once (the 365 s window above) and mcp-service rolls onto the Sentinel
  client. Do it outside customer traffic.
- **Exporter:** the `redis_exporter` sidecar uses the `metrics` ACL user (own generated password in
  `mcp-customer-store-metrics`, introspection commands only, no `CONFIG GET`), its `/scrape`
  multi-target endpoint is disabled, and port 9121 admits only the Prometheus pods.
- **Alerts:** `MCPValkeyMemoryNearMax` (> 80% of maxmemory for 5m, warning),
  `MCPValkeyMemoryFull` (> 95% for 2m, critical), `MCPValkeyReplicaDegraded` (one replica attached
  for 10m, warning) and `MCPValkeyNoReplica` (none for 2m, critical: every claim is refused) from the
  redis_exporter sidecars.
- **Drain / undrain the customer channel** (every rotation below starts drained). Replica counts and
  env changes go through a git commit: Argo CD `selfHeal` reverts a `kubectl scale` or `kubectl set
  env` within minutes.
  - Drain: commit the `MCP_CUSTOMER_ENABLED` env value `"false"` in `gitops/components/mcp/mcp-service.yaml`. The
    pods roll, and with the channel off nothing under `/customer/*` is served and a customers-realm
    token is refused.
  - Verify drained, with a control reading first. Before committing, run
    `kubectl -n platform get pods -l app.kubernetes.io/name=mcp-service -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.containers[0].env[?(@.name=="MCP_CUSTOMER_ENABLED")].value}{"\n"}{end}'`
    and confirm it prints `true` for every pod (if it does not, the check cannot see the switch and
    proves nothing). After the commit, wait for `kubectl -n platform rollout status deploy/mcp-service`
    to succeed and the Argo app `mcp` to be Synced and Healthy, then run the same command: it must
    print `false` for every pod and list exactly the expected number of pods. Do not use a plain-HTTP
    request to `/customer/mcp` as the check: that path answers 404 off the mTLS listener whether or
    not the channel is enabled, so it cannot fail.
  - Undrain: revert that commit (`"true"`), then check the same command prints `true` for each pod.
- **Rotation** (customer channel drained, as above):
  - Valkey password: delete Secret `platform/mcp-customer-store-valkey` (ESO regenerates it), then
    restart every `mcp-valkey` pod at once (`kubectl -n platform delete pod -l app.kubernetes.io/name=mcp-valkey`) and every mcp-service pod: replication and Sentinel share the one password, so a rolling change cannot work. This empties the store: live replay
    entries and budgets reset.
  - Metrics password: delete Secret `platform/mcp-customer-store-metrics`, then restart `mcp-valkey`
    (same store-emptying effect).
  - Key HMAC secret. Pods on the old and the new secret must NEVER serve together: each derives a
    different epoch key version, so they would keep replacing each other's epoch (epoch thrash), and
    clients would loop on `use_dpop_nonce`. The procedure:
    1. Drain the customer channel (above).
    2. Scale mcp-service to 0 by commit: `replicas: 0` in `gitops/components/mcp/mcp-service.yaml`.
       Verify no pod remains (`kubectl -n platform get pods -l app.kubernetes.io/name=mcp-service`).
    3. Delete Secret `platform/mcp-customer-store-hmac` and wait for ESO to regenerate it.
    4. Delete the key `mcp:customer:dpop-epoch`; this forces a new replay epoch.
    5. Scale back by commit: restore `replicas`, and wait until every pod is Ready.
    6. Undrain (above).
    - What breaks: keys hashed with the old secret become unreachable. Replay claims live for
      `replayTtl` (365 s), the D5.3 budget windows for up to a day.
    - Why the replay window stays closed: the epoch is bound to a version derived from this secret,
      so the new pods start a NEW epoch even without the manual delete. Proofs claimed under the old
      secret are fenced, not replayable. Deleting the epoch key makes this explicit and immediate.
    - The epoch NONCE MAC uses the same secret, so outstanding `use_dpop_nonce` nonces (60 s life)
      also stop verifying. Clients get one more challenge and retry.

### McpCustomerReplayStoreDown

Each MCP replica using shared Valkey checks that its admission client can write an expiring
probe key every 30 seconds. The `openbank_mcp_customer_replay_store_up` gauge is 1 on
acknowledgement and 0 on timeout or refusal. The first sample is unknown until a probe
completes. Replicas using in-memory storage or with the customer channel disabled omit the gauge.

A replica reporting 0 for two minutes triggers a critical alert even during idle periods.
Check Valkey memory, connectivity and authentication from the affected replica. After repairs,
confirm that the replica reports 1. The probe operates independently of pod readiness.

## The edge hop: mTLS identity, not IP (#16847)

The edge is trusted by its client-certificate IDENTITY, never by source IP. No
`quarkus.http.proxy.*` switch and no trusted-proxies list is ever set; `ProxyForwardingGuard`
(`@Startup`) refuses to boot with any of them, so no listener rewrites scheme, host or address
from a peer header.

- **Listeners.** `:8443` is TLS 1.3 with client auth REQUIRED (`%prod` build-time
  `quarkus.http.ssl.client-auth=required`, certificate from `mcp-service-internal-tls`); `:8150`
  stays plain HTTP for in-cluster callers and probes. The customer root `/customer/mcp` (DPoP-only,
  `customers` tenant) and its RFC 9728 metadata are served ONLY on `:8443`; on `:8150` they answer
  404. Staff `/mcp` keeps Bearer on both listeners.
- **Customer credentials on the staff root.** `/mcp` answers 401 (`WWW-Authenticate: Bearer
  error="invalid_token"`, description naming `/customer/mcp`) to any customers-realm token or any
  `Authorization: DPoP` credential, whatever the channel state, before the audience check and the
  limiter. Counted as `openbank_mcp_customer_rejected_total{layer="token"}` with
  `reason="customer_channel_off"` (channel off) or `reason="customer_root_required"` (channel on);
  a refused `tools/call` is audited DENIED within the shared anonymous budget (beyond it, once per
  window). More than one `Authorization` header on `/mcp` answers 400 `invalid_request`. A steady rate of `customer_root_required` means a client
  is configured with the staff URL.
- **DPoP `htu`.** quarkus-oidc compares the proof's `htu` with `absoluteURI()`. On `:8443`, with the
  external Host passed through by the edge, that is `https://<published host>/customer/mcp`, so no
  forwarding is needed; a proof for another host, scheme or path answers 401 at the tenant.
- **Audit key.** `ClientAddressResolver` honours the ONE edge-set header named by
  `MCP_EDGE_CLIENT_ADDRESS_HEADER` (e.g. `X-Envoy-External-Address`) only over TLS, from a verified
  leaf whose DNS SAN equals `MCP_EDGE_GATEWAY_IDENTITY` (the CN is never consulted), and only when it
  occurs once as a single IP literal. Every other peer, and plain HTTP, keys on the raw TCP peer;
  `X-Forwarded-For` is never read. `ClientAddressKey` is an HMAC-SHA256 (per-boot random key) of
  IPv4 /32 or the IPv6 /64 prefix (`IpLiteral`, no DNS); anything else keys as `ip:unknown`.
  Distinct subject-less keys are capped at 4096 per minute, then share `ip:overflow`. The cap is
  tiered, because one party cheaply holds many networks: one allocation (IPv6 /48, IPv4 /24) may
  hold 64 distinct keys per minute, after which its further networks share one `net:` allocation
  key; one region (IPv6 /32) may hold 256 keys, allocation keys included, after which they share
  one `region:` key. So filling the 4096 budget, which would push other callers into `ip:overflow`
  and suppress their audit rows, needs at least 16 distinct /32s or a spread of IPv4 /24s. The
  first overflow of each minute logs one WARN, so that state is never silent. The guard refuses
  the header without the SAN pin or without client-auth REQUIRED.
- **Canonical paths only.** `McpPathCanonicalFilter` answers 400 to any raw path with `;`, `%`,
  `\`, an empty, `.` or `..` segment, before authentication, on both listeners — the HTTP
  permissions, the OIDC `tenant-paths` and the JAX-RS match must all see the same spelling.
- **Go-live blocker: who can mint the pinned SAN.** `openbank-ca` is a ClusterIssuer and the repo
  carries no cert-manager approver policy, so any namespace able to create a `Certificate` can obtain
  the `MCP_EDGE_GATEWAY_IDENTITY` SAN. The header it unlocks only feeds the subject-less audit /
  throttle window key (never authentication or authorization), so this is accepted until go-live;
  constrain issuance of that SAN (approver policy or a dedicated issuer) before the customer route
  is enabled.
- **Deployed state.** No route to mcp-service exists. The route PR must target `:8443`, add the
  BackendTLSPolicy (CA bundle + hostname `mcp-service.platform.svc`), set
  `MCP_EDGE_CLIENT_ADDRESS_HEADER` + `MCP_EDGE_GATEWAY_IDENTITY`, and admit only the gateway to
  `:8443` in the NetworkPolicy.
- **Symptoms:** every customer call 401 `invalid_dpop_proof` at the tenant means the edge did not
  pass the external Host through (or routed to `:8150`); every tokenless caller sharing one audit
  key means the SAN pin does not match the gateway certificate.

## Customer payment proposals (ADR-0383 D6)

The customer MCP channel offers `propose_payment` when an active account grant includes
`ACCOUNT_PROPOSE_PAYMENT`. The request names the debtor account and supplies the creditor,
amount, currency, and a stable `clientRequestId`. A verified customer token session is required.
Retry the same instruction with the same request ID in the same session to reuse its deduplication key.

A successful call returns a `PENDING` proposal ID. The customer reviews and authorizes the payment
with transaction-bound SCA in the banking app. The MCP service can create a proposal and has no
route to approve or execute it.

On an active hosted connection with proposal permission, `get_payment_proposal_status` takes
that same `proposalId` and returns the bank's proposal state and expiry. For a pending draft,
the customer can open Payment proposals from assistants in OpenBank independently of push
delivery. `EXECUTED` records execution on the proposal and does not attest settlement.

A grant denial or inaccessible account yields a tool error without creating a proposal.
For a store outage, investigate the delegation-service create route and its policy decision.
Match the bounded `propose_payment` tool-call counter and customer channel tag with the MCP audit
decision. Keep customer arguments and credentials out of diagnostic logs.

## Customer channel metrics and alerts (ADR-0384 slice 1)

Requests, caller identity, discovery, tool calls and latency share the `channel`, `client` and
`synthetic` labels. Admitted customer calls use the configured short client ID and the trusted
request filter's synthetic classification. Before admission, the customer route records
`client="unlisted"`. Staff requests carry `client="none"` and `synthetic="false"`; a resolved
operator has `channel="operator"`. Staff protocol requests that need no caller resolution use
`channel="agent"`. The aggregation uses the resolution already needed for the request.

For customer `tools/list`, `openbank_mcp_tools_list_total` distinguishes a nonempty result
(`ok`), a completed lookup with no permitted tools (`grant_denied`), and an unavailable
grant lookup (`grant_unavailable`). Admission refusals appear as `anonymous_denied`,
`throttled` or `admission_unavailable`. The client continues to receive its existing
fail-closed response. The Admin UI reads MCP metrics through the delegations MCP-channel view.
The fleet alerting rules define the thresholds.

### Why a tool call failed: `openbank_mcp_tool_call_failures_total`

The tool-call counter records `result="FAILURE"` without a reason, so a client's bad arguments
and a downstream fault look the same there. Every failed `tools/call` (and a PDP outage,
`decision=UNAVAILABLE`) also increments `openbank_mcp_tool_call_failures_total{tool,kind}`,
where `kind` is a closed set: `invalid_params` (client error), `unavailable` (an advertised tool
with nothing behind it yet) and `error` (a server-side fault, also the default for any unmapped
reason, and what a PDP outage maps to). Customer read SLOs use the customer dispatcher's own decisions.
Each read tool has separate series for real and synthetic traffic as classified by the trusted
request filter. Availability measures completed `ALLOW` and `UNAVAILABLE` decisions, including
an unavailable grant lookup. A policy denial does not consume that budget. The 30-day objectives
are 99.9% availability and 95% of observed reads within the 1.073741824-second histogram bucket.
Discover them under `openbank-mcp-customer-availability` and `openbank-mcp-customer-latency` in
Pyrra. With no observations for a tool and traffic class, there is no measured result yet.
The front-channel customer login alone does not authenticate a synthetic marker. Verify the
fixture’s trusted provenance and the `synthetic="true"` observations before reporting canary results.

### Certificate-bound customer balance delegation

When `MCP_BOUND_BALANCE_ENABLED` is true, the customer balance tool submits the original verified
DPoP proof and subject token to `MCP_BOUND_ISSUER_URL`. It checks that the returned token is for
the requested account and grant, then calls the dedicated balance route at `MCP_BOUND_BALANCE_URL`.
Both endpoints must use HTTPS and share the named client TLS configuration selected by
`MCP_BOUND_TLS_CONFIGURATION`. The balance reader refuses a failed bound delegation.

The resource issues a `DPoP-Nonce` challenge after validating a signed proof when its nonce is
missing or expired. The client retries with a fresh proof signed with the same DPoP key. The
resource and Keycloak must share the base64url-encoded `MCP_READ_NONCE_KEY`. The challenge binds
the exact resource and proof key and expires after 60 seconds. Proof replay claims remain
independent of the nonce.

## Private customer MCP sandbox

The synthetic sandbox uses a private HTTPS route with its own trust, a canonical customer
issuer and a certificate-bound Balance hop. Smoke-test connection approval, a scoped
balance read and revocation using the browser runner. Run the pending-proposal check
separately with valid synthetic accounts and the settlement boundary in place.

### Hosted customer credentials

The customer MCP endpoint accepts bearer tokens for enabled Tier H clients with a signed connection claim. Local clients still need DPoP. Hosted balance reads require the bank read issuer and its dedicated mTLS identity. The issuer checks the original access token and obtains an account-scoped permit from Delegation before issuing a certificate-bound read token.

`bankSigningKeys` in the `mcp-hosted-oauth-site` secret pins the customers realm keys by `kid`, as DER SubjectPublicKeyInfo. RSA (at least 2048 bits) and EC P-256 pins are both accepted, and each pin fixes its algorithm: RSA verifies RS256 only, EC verifies ES256 only. During a realm key rollover, carry both kids, then remove the old one (#17700).

### ChatGPT hosted client registration

The allowlist declares ChatGPT's exact published OAuth client ID and callback. The generated realm client pins the reviewed RS256 key set and uses private-key JWT authentication. The declaration stays disabled until sandbox deployment verifies the hosted authorization and refresh flow. Review key rotation against the vendor's published JWKS before updating the pin.

The separate Claude sandbox registration in the customers realm was removed when its 30-day exception ended on 2026-12-24. Claude uses the bank-owned registration `mcp-bank-hosted-claude`, which authenticates with `private_key_jwt`. In a realm where the removed client `mcp-claude-sandbox` still exists, revoke its token families and delete it.

### Hosted OAuth adapter

The adapter serves `/customer/hosted-mcp` and publishes its own authorization-server metadata. It starts a bank
PAR transaction for the registered client and returns through the existing native approval flow.
The issued session exposes account listing and balance reads. The bank token remains in encrypted
OpenBao-backed custody and the balance call uses the existing customer authorization boundary.
The adapter independently verifies the RS256 access token against the approved public keys.
Keycloak owns the online refresh credential and validates it at refresh. The adapter stores it
opaque in encrypted custody and takes its expiration from the authenticated token response.

The adapter's call to the bank MCP resource attaches its response-body handlers before it writes
the request. A fast resource can otherwise finish the whole response before those handlers are
registered, and the adapter then fails with an internal error instead of a mapped gateway
status. This mostly affects the `DPoP-Nonce` retry and empty responses.

Hosted OAuth starts disabled. To activate it in the shared sandbox, configure the customer channel,
its shared replay store and the approved projected site file. The site file selects explicit public
key pins and references the OpenBao CA, service account token, dedicated bank client TLS pair,
bank TLS CA and any confidential client secret. Mount those references read-only through the
site configuration. Register the bank-owned identities before enabling their corresponding hosted
vendor. Verify the issuer and token endpoint in discovery before testing the connector.

The site-managed Secret supplies the `vendors` selector and `site.json`. Deployments project
the service account token to `/mnt/mcp-hosted-oauth-identity/token` and the adapter client key
pair under `/mnt/mcp-hosted-oauth-client`. The JSON describes those absolute paths and the
approved CA and public key files. The `vendors` selector accepts `disabled`, `chatgpt`, `claude`,
or `chatgpt,claude`. Change the selector through GitOps and roll the pod to pick up the new
configuration.

Verify gateway access logs with a synthetic query marker before enabling real authorization.
Application events report the vendor and a derived correlation value for the PAR and callback stages.
Hosted MCP advertises tools only. Requests for unimplemented methods return JSON-RPC
`Method not found` after grant admission. Out-of-scope tool calls return HTTP 403. The
application records a fixed refusal category and omits request IDs, methods and arguments.
Confirm both ChatGPT and Claude can display the bank approval, return to the original session,
list the test account, read its known balance after token renewal, and lose access after revocation.
To roll back, disable hosted OAuth and revoke the hosted test grants through the supported
connection-management flow.

For a private ChatGPT MCP registration, add an optional `chatgpt-scoped.json` file next to
`site.json` in the projected Secret. It contains `clientId`, `callback`, `jwksBase64` and `jwksSha256`. Use the
exact HTTPS client identifier and single callback from the approved client metadata document.
Encode the exact reviewed JWKS bytes from the document as base64 and pin their SHA-256.
Startup reads the projected file and verifies the digest. The generic ChatGPT registration retains its
original client and key configuration.

Before rolling back to an older release, remove the scoped site registration. The additive
`scoped_client_id` database field remains in place. Tokens issued for the scoped client use a
separate format that the older runtime refuses. Re-enable the same registration to preserve its
unexpired sessions, or revoke the associated connections before changing the registration.


### Balance-only account selection

For a bound connection with balance permission, `list_accounts` returns the approved account IDs that
`get_balance` accepts. A balance-only grant exposes only that ID and the available balance tool.
The list neither reads account details nor requests a downstream token. The PDP authorizes the balance
selector separately from account-detail listing. Each balance read still requires its own active grant.

### Hosted proposal scope

The hosted facade defaults to balance-only. The proposal feature can advertise
`mcp:payment:propose` only when explicitly enabled and the bank-owned clients support the
matching optional scope. Protected-resource discovery and the initial HTTP OAuth challenge advertise both
scopes when proposals are enabled. The challenge advertises only the balance scope when proposals are
disabled. A read-only
token that attempts a proposal receives an insufficient-scope challenge. Enabling it requires the
mobile consent journey and the internal proposal store controls. The outer authorization must explicitly request the new scope and
the activated bank grant must already permit proposals on a selected account. Existing
families retain balance permission only. Refresh never adds a scope. The facade never
exposes approval or execution.

Keycloak also requires the bank-owned ChatGPT client to opt in to the optional proposal scope.
Existing realms receive that per-client change through Keycloak administration. Follow the
Keycloak operations guide to retain the client's existing authentication and mobile consent controls.

Draft creation uses a separate machine-only store route keyed by the exact active bank connection.
Approval of the resulting proposal requires the customer signature in the bank app.

When ChatGPT includes its connector selection field (`link_id`) in the hosted proposal call, the
facade discards it before forwarding. The access token determines the bank connection and scope.
The bank proposal contract continues to validate all business arguments.

To draft a transfer between the customer's own accounts, pass the source and destination account IDs returned by account discovery. The proposal tool returns a pending draft. The customer reviews and signs it in OpenBank.

Account discovery returns the bank's account type only for accounts the customer shared with account details permission. A balance-only share still returns the selector and its allowed balance tool. A verified IBAN and its BBAN are included only in account discovery under that same explicit consent.

### Durable audit for MCP tool calls

For each audited tool call or discovery request, MCP commits a hash-linked event before returning
the response. A single transaction advances the producer head and enqueues the event. While Kafka is
unavailable, the ordered relay retains the pending head and retries with backoff. The
`openbank_outbox_oldest_age_seconds{service="mcp"}` gauge tracks its age. The central audit
consumer deduplicates a redelivery using the event ID. The source relay requires its own Kafka mTLS
identity with write and describe access to the existing AI audit topic.

For the first deployment, roll out `OPENBANK_OUTBOX_DISPATCH_ENABLED=false` to every MCP pod
before applying Flyway V9. Keep delivery paused during the application rollout. Once every pod
is ready on V9, check the chain head, outbox, claim indexes and Kafka credentials. Enable delivery
through GitOps and confirm that a new audited request reaches central audit with the same event ID
and chain hash. A pause stops delivery while the writer continues to commit records.

The V10 rollout follows `docs/runbooks/mcp-service-outbox-v2-cutover.md`. First verify the
compatibility artifact and the literal `OPENBANK_OUTBOX_DISPATCH_ENABLED=false` on every serving
pod, then wait out the two-minute claim lease and confirm that no active dispatch claim remains.
Keep `MCP_TOOL_CALL_FACTS_ENABLED=false` while V10 creates `mcp_tool_call_outbox`: the migration
must neither persist raw party identifiers nor emit the raw party Kafka key. Enabling shared
dispatch and the customer fact stream is a separate reviewed change after the #17766 release
conditions and the #18438 consumer, pseudonymisation, erasure and warehouse-retention controls
are ready.

The test scheduler remains disabled. Dispatcher integration tests opt in to dispatch through their
own `QuarkusTestProfile`; there is no profile-wide `openbank.outbox.dispatch-enabled` override.
This keeps the application default and the GitOps pause unambiguous without running a dispatcher
in unrelated tests.

The envelope identifies the tool, decision and outcome. Actor, delegation and session references
use a keyed digest in an audit-specific domain. Discovery can include counts. Tool arguments,
results, device or network identifiers and free-text refusal reasons are excluded. Configure the
shared account reference key for stable pseudonyms across replicas and restarts. A verified
synthetic request carries its classification from the outbox row to the Kafka header. The same
audit controls and delivery path apply to synthetic and ordinary requests.

### Customer tool-call telemetry facts

For each admitted customer-channel `tools/call` that reaches a decision, the request offers a
bounded `mcp.customer.tool-call.v1` fact (ADR-0384 D2) to a 2,000-entry in-memory queue. A scheduled
worker writes at most 100 per second to `mcp_tool_call_outbox` (Flyway V10). This telemetry is not
sampled. A full queue or a failed database batch drops facts without delaying the response. The
separate hash-linked audit event remains the record of the action. The fact holds the client id,
party id, registered tool or unmapped marker, capability, outcome and reason enums, latency,
response text size in bytes and the synthetic flag. It never holds arguments or response text.

The code default for `openbank.mcp.tool-call-facts.enabled` is `true`, so GitOps explicitly pins
`MCP_TOOL_CALL_FACTS_ENABLED=false`. Do not enable the stream in this producer rollout. Activation
is a separate reviewed change only after the #18438 consumer is deployed with its Read ACL, nested
DLQ topic, per-party keyed reference and erasure controls verified. Those GDPR controls and the
bounded fact schema are activation prerequisites, not optional follow-up work.

- A separate relay publishes to `openbank.mcp.customer.tool-calls`. The party key routes each party
  to the same partition. Consumers that need call time use `occurredAt`. The topic and producer's
  Write ACL are in GitOps. The consumer provides its own Read ACL and dead-letter topic.
- `openbank_outbox_oldest_age_seconds{service="mcp-tool-call"}` tracks the relay backlog. A row
  becomes DEAD after the kernel's bounded attempts. The telemetry-only retention sweep expires
  undelivered and DEAD rows after seven days in bounded batches, skipping live claims. Published
  rows follow fleet SENT retention, and the topic also retains records for seven days.
- `openbank_mcp_tool_call_fact_dropped_total{reason}` reports `queue_full`, `write_failed`,
  `retention_expired` or `disabled`. On shutdown the in-memory queue is discarded; rely on the
  audit chain for evidence. Grant lookup refusals after admission are included. Admission
  denials are covered by the existing bounded audit and metrics paths.

### Independent hosted consent

With independent consent enabled, a customer can share balances or share balances and
allow payment drafts on selected accounts for up to 90 days from approval in OpenBank.
Each payment still requires its own review and signature in the app. A bank-only refresh
credential keeps the assistant connection separate from the customer's mobile sign-in.
New independent credentials require use within 30 days of issuance or the last refresh.
Every refresh keeps the original approval deadline. Revoking a connection in OpenBank
ends access immediately.

The bank issues different signed lifecycle claims for read-only access and access with
drafts. The facade verifies the claim against the profile sent to the bank when the
customer began connecting. It also checks the same bank identity, connection, proof key
and approved scope at renewal. Existing connections retain the terms issued to them.
A new mobile approval is required to change the scope or obtain an independent lifetime.

Verify the compatible Delegation and Keycloak issuers and the mobile disclosure before
enabling independent consent for new requests. The facade uses
`MCP_HOSTED_OAUTH_ABSOLUTE_LIFETIME_ENABLED` for balance-only requests and
`MCP_HOSTED_OAUTH_PROPOSAL_ABSOLUTE_LIFETIME_ENABLED` for combined requests.
The combined profile also requires `MCP_HOSTED_OAUTH_PROPOSALS_ENABLED`.
Turning off a facade switch stops it requesting the corresponding profile. Keep the
compatible issuer available for already approved connections, or revoke those
connections in OpenBank before rolling back the issuer.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Spending-mandate refusals (ADR-0400)

When delegation-service refuses a `propose_payment` with `422 PROPOSAL_MANDATE_REFUSED`, the tool
returns one fixed sentence per closed reason (`PER_PAYMENT_LIMIT`, `PERIOD_LIMIT`,
`CURRENCY_NOT_ALLOWED`, `PAYEE_NOT_ALLOWED`, `MANDATE_EXPIRED`, `MANDATE_REQUIRED`). A reason outside
that set is dropped and the generic sentence is used. The model never receives the limit, the
remaining room, the period total or any payee; the cached grant is kept, because the grant is
still valid — only this payment is outside the customer's mandate.
A `503 MANDATE_CHECK_UNAVAILABLE` (the store could not read a fact the mandate needs; nothing was
created) is relayed as "The bank could not check this payment against your limits right now; try
again later." Every other 5xx from the store remains a transport failure.

### Advertised capabilities and dev mode

`initialize` advertises exactly the method families the server dispatches: `tools`
(`tools/list`, `tools/call`) and `resources`, backed by a `resources/list` that returns an
empty list because this server exposes no resources. `McpSpecConformanceTest` probes every
known capability family both ways and fails if one is advertised without its method, or served
without being advertised. The hosted vendor path keeps narrowing the bank's handshake to `tools`.

The `business-domains/` resources (every module's `governance.yaml` and the domain taxonomy) are
staged into a generated resource root by `stageBusinessDomains`, never added to
`processResources` from the repository root: Quarkus treats the parent of every first-level
`processResources` entry as a resource root, so a repository-root source made `quarkusDev` copy
the whole repository, including this module's build output, and fail with a duplicate
`HostedOAuthConfiguration` synthetic bean. `verifyQuarkusResourceRoots` (part of `check`) fails
if any such root lies outside the module.

## Delegation transport cutover (ADR-0383 D3)

The first rollout provisions the delegation client certificate and TLS configuration and keeps the
existing Delegation REST client URL. Switch the client in a separate GitOps change after verifying
Delegation's HTTPS ingress for the MCP workload. That change mounts the certificate pair and
`mcp-delegation-tls` ConfigMap, keeps the existing bound-read configuration mounted, and selects
`delegation-mtls` for the HTTPS client on port 8443. The client trusts the fleet CA.

After enforcement, a 403 with code `MCP_TRANSPORT_REFUSED` signals a transport identity mismatch.
The rollout and verification steps are in `docs/runbooks/mcp-transport-mtls-cutover.md`.

## Staff session admission for Admin UI

Deploy the service and its OpenAPI 1.7 contract before enabling the console.
The console calls `GET /api/v1/mcp/sessions/current` with the exchanged
staff bearer at discovery, preparation, inspection and submission. A successful
response includes the bound session ID, client ID and effective roles. The
console compares the session ID with the exchange and intersects the roles
with its signed-in user before selecting a domain operation.

On refusal, check the operator profile, the exchange client, live grant and
staff role ceiling. A missing endpoint or unavailable lookup blocks the action.
Revoke the session to withdraw admission. Do not cache the response or log
credentials. The session check grants no authority to decide a case.
The domain service still authorizes the staff member and enforces any
independent review and transaction-specific authentication.

### Catalog and pension grants in the operator console

The staff console can request explicit catalog and pension projections.
Both session issuance and the current exchange must carry the corresponding
staff scope. A pension decision also needs the matching office and strong
human authentication. If a form is missing, compare the effective grant in
both legs under the client's configured ceiling. Never log the bearer. An
absent grant hides the operation. Domain services check the actor again.
The projections are confined to the console session view.
