# Operations

## Build & run

```bash
# Build (locally)
./gradlew :openbank-product-catalog:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-product-catalog:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

### Container image

`:openbank-product-catalog:quarkusBuild` (fast-jar) runs host-side from the **full repo root context** (the root `settings.gradle.kts` `include`s every module), and `.github/workflows/Dockerfile.deploy` copies the resulting `quarkus-app/` into an `openbank-golden-runtime` image (Temurin 25 jlink + CDS on distroless/cc, glibc, #3354; ADR-0410). It runs as a non-root `openbank` user (uid 100 / gid 101), `EXPOSE`s 8104, and starts with ZGC. `openbank-product-catalog/Dockerfile` builds nothing (#3016) — the pipeline reads exactly one thing from it, the `EXPOSE` line.

> Platform rule: **always fast-jar, never uber-jar** — Dockerfile.deploy copies `quarkus-app/` onto the golden runtime. Build host-side, not in-Docker Gradle. Generic build helper: `openbank-infra/scripts/build-push-service.sh openbank-product-catalog`.

### Native build and smoke (#19349)

The separate Mandrel native build uses `Dockerfile.native` and a compatible UBI 9 runtime. Its native executable embeds `catalog-packs/**`, `legal-packs/**` and `catalog-seeds/**`, including the default and sandbox deposit definitions and retirement offerings that are read from the classpath. Seed validation still fails startup when a configured definition is missing or invalid. `ProductReflectionRegistration` registers the shared service information, error envelope and startup warm-up payload for Jackson in native mode.

The native smoke workflow boots against disposable PostgreSQL and checks readiness on port 8085. It also checks `/api/v1/info` returns HTTP 200 with service metadata, the non-existent warm-up probe returns HTTP 404 with the structured `NOT_FOUND` envelope, JSON round-trips and the reactive `select 1` succeed, and the scheduler pauses during graceful shutdown. OPA is not provisioned in this fixture; the smoke does not establish deployed authorization health. The normal deployment continues to use the JVM fast-jar.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/products/...` | 8104 | product master REST API |
| `/api/v1/fees` | 8104 | bank-wide fee schedule |
| `/api/v2/product-types/...` | 8104 | trusted schema discovery and validation |
| `/api/v2/specifications`, `/offerings`, `/products/...` | 8104 | governed generic catalog |
| `/api/v2/events` | 8104 | durable standalone event cursor |
| `/api/v1/info` | 8104 | `ServiceInfoResource` (build metadata, from openbank-libs) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/api/docs` | 8085 | Swagger UI |
| `/q/health` | 8085 | SmallRye Health (liveness + readiness, management port) |

## Configuration

The service is configured via `application.yaml`. PostgreSQL and OIDC are required in the bank profile; Kafka and Redis are not wired today:

| Setting | Value | Purpose |
|---|---|---|
| `quarkus.http.port` | `8104` | app port |
| `quarkus.management.port` | `8085` | health and metrics port |
| `REACTIVE_URL` / `JDBC_URL` | local PostgreSQL defaults | application and Flyway database URLs |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` | local development defaults | database credentials |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | local OpenBank realm | OIDC issuer/discovery URL |
| `CATALOG_SCOPE_CLAIM` | `scope` | claim containing space-separated or array OAuth scopes |
| `CATALOG_READ_SCOPE` / `CATALOG_AUTHOR_SCOPE` / `CATALOG_PUBLISH_SCOPE` | `catalog:*` | provider-neutral permission mapping |
| `OPENBANK_CATALOG_PACKS` | `banking,insurance,retirement` in bank; empty standalone | explicit trusted-pack selection |
| `OPENBANK_CATALOG_HOME_COUNTRY` (`openbank.catalog.home-country`) | `CZ` | licensed entity's ISO 3166-1 alpha-2 home country, recorded on every passport grant; the service refuses to start unless it is two uppercase letters (ADR-0394 D3) |
| `CATALOG_PENSION_LEGAL_SCOPE` / `CATALOG_PENSION_PRODUCT_SCOPE` | `pension:legal-approve` / `pension:product-approve` | scope that, together with the realm role, grants an approval authority (`openbank.catalog.approval.authorities.*`) |
| `OPENBANK_BANK_V1_COMPATIBILITY_ENABLED` | `true` in bank; `false` standalone | explicit legacy banking API, seed and projection opt-in |
| `quarkus.http.cors.origins` | `localhost:3000`, `openbank-admin-ui:3000` | CORS allowlist |
| `quarkus.http.header.*` | security headers | CSP, HSTS, X-Frame-Options, nosniff, etc. |
| `quarkus.log.level` | `INFO` | log level |
| `openbank.api.version` | `2` | newest contract major; path-aware headers preserve v1 |
| `quarkus.smallrye-openapi.path` | `/q/openapi` | OpenAPI endpoint |
| `quarkus.swagger-ui.path` | `/api/docs` | Swagger UI |

Production database credentials are secrets and must be supplied by the deployment; the checked-in password is a local-development default, not a production value.
Standalone rejects a plaintext OIDC issuer at boot. Legacy `/api/v1` additionally requires both the
trusted banking pack and the explicit compatibility flag.

### Production listener authentication

In the production profile, the TLS listener on port 8443 requires a trusted client certificate;
the plain HTTP application listener remains available for its configured in-cluster callers.
For `/api/*` on either listener, the caller must also present an OIDC bearer token. A client
certificate establishes the TLS connection but does not authenticate an API request by itself.
The bearer-only route permission selects the authentication mechanism; endpoint roles, scopes
and any separately configured authorization checks still apply. Do not treat successful mTLS
handshake or this route setting as evidence that a particular authorization policy was enforced.

### OPA authorization decision point (ADR-0034)

`openbank.authz.opa-pdp-producer.enabled: true` opts the service in to the libs-runtime OPA
sidecar `PolicyDecisionPoint`, so `@Authorize` endpoints (the AI-agent read bridge,
`query.catalog.readonly`) consult the sidecar at `OPA_URL` + `OPA_PATH`. The GitOps Deployment
runs the sidecar with the `product-catalog-opa-bundle` policy. `AUTHZ_ENFORCE` defaults to
`false` (advisory): a denied or unreachable decision is logged at WARN and the request proceeds.
Only with `AUTHZ_ENFORCE=true` does a deny reject the request.

The decision and management API listens only on pod loopback (`127.0.0.1:8181`). Kubelet probes use the separate read-only diagnostic listener on port 8282; that listener exposes health/metrics, not policy or data APIs. Same-namespace network access does not expose the decision listener.

Under enforced OPA, `ROLE_API` alone does not grant `catalog.read` or `catalog.list`,
including the banking product/fee compatibility endpoints. These actions also protect the
generic catalog: API clients relying on `ROLE_API` alone need an existing named/scoped grant
(such as the pension service with `CATALOG_SCOPE_READ`). Inherited main operator/admin read
grants are unchanged. Human `ROLE_VIEWER` reads remain
available; a machine or unknown identity cannot use that staff grant. The synthetic catalog
reader retains only its named, scoped read grant. This intentionally rejects generic API
clients rather than broadening the main policy's scope boundary.

The passport-grant reads have their own actions: `GET /api/v2/passport-grants` is
`catalog.passportGrant.list`, and `GET /api/v2/passport-grants/{grantId}` and
`POST /api/v2/passport-grants/simulate` are `catalog.passportGrant.read`. They exist so a caller
can be granted these reads without the rest of the catalog. Every grant on `catalog.read` or
`catalog.list` extends to its passport counterpart (`catalog_read_actions` in the service policy,
`catalog_read_equiv` in `rest.rego`), so no existing reader lost access when they were split out.
The one grant written for the new actions alone is `service-mcp-catalog-read`: it admits
`service-account-openbank-mcp`, named by identity, holding both `ROLE_API` and `CATALOG_SCOPE_READ`
(the `catalog:read` client scope of the `openbank-mcp` Keycloak client), for the two passport-grant
actions only. It reaches no product, fee, offering or revision read and no write. mcp-service calls
these endpoints over the 8443 mTLS listener.

## Health checks

- **Liveness:** `:8085/q/health/live` — JVM + ArC up.
- **Readiness:** `:8085/q/health/ready` — includes extension-provided datasource readiness.

## FinOps workload tier (ADR-0057)

The catalog is a **stateful service with stateless application replicas**: PostgreSQL owns durable state. It is eligible for HTTP scale-to-zero in principle, but direct bank callers currently keep the deployed minimum at one replica; ADR-0083 records that operational constraint. Any change must be based on measured traffic and dependency behavior, not this document.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Notes |
|---|---|---|
| Availability | 99.5% | reference-data service, not money-path |
| Latency p95 GET | < 50 ms | design target; PostgreSQL I/O included |
| Cold start | within caller timeout budgets | must be measured with the KEDA proxy path |
| Error rate | < 0.1% 5xx | |

## Runbooks

- **Stale or wrong pricing in the admin UI** — the UI must read `GET /api/v1/fees`; confirm it is not falling back to a hardcoded list. Verify the product's `fees[]` and `status` via `GET /api/v1/products/{id}`.
- **Customer-facing listing requested** — there is no public projection in v1. Do not expose the authenticated operator list; use the v2 published projection once available.
- **State missing after restart** — treat as an incident: product state is PostgreSQL-backed. Verify database target, Flyway history and restore procedure; the seeder never overwrites a non-empty store.
- **Certificate accepted but API returns 401** — send a valid OIDC bearer token as well. Check the
  token and issuer separately from the TLS certificate; a certificate alone is not an API identity.
- **Duplicate code on create** — `409`; pick a unique `code`.
- **Stale v2 author** — reload the draft after 412; never retry with the old ETag.
- **Publication rejected** — verify the checker differs from the stored maker, the reason is present,
  the exact schema still validates and the effective interval does not overlap.
- **Outbox insert fails** — the accepted change did not commit. Repair PostgreSQL and retry the
  authoring operation; never manufacture audit or outbox evidence by hand.
- **Standalone consumer is behind** — resume `GET /api/v2/events` from its last committed cursor;
  process every page in order and persist `nextCursor` only after the page succeeds.
- **A rollback-era v1 binary changed a banking product** — the current binary reconciles
  `products.row_version` against its watermark at startup and every 30 seconds, creating or
  refreshing the v2 draft. It rejects changes made independently on both sides; resolve those
  through the normal author/publish flow and never edit audit or outbox evidence by hand.

## Release

Released component (has `version.txt`). Versioning/changelog are owned by release-please from Conventional Commits ([ADR 0029](../../../../docs/adr/0029-versioning-release-and-governance-as-code.md)). Do not hand-edit `version.txt` in a feature PR. API-contract changes bump `openapi.yaml:info.version` independently ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

### Release with Flyway V24 (#18049)

V24 records the lock version each pre-#18049 role approval was computed at. Roll it out with no old pod left
serving draft writes: deploy with strategy `Recreate` or `maxSurge: 0`, or freeze draft edits until the rollout
completes. An old pod's draft write would orphan the legacy approvals of that draft, as before the fix. A draft
whose approvals end up under two different digests answers 409 ("split across digest bindings") to approve and
publish, stating how many digests carry approvals (the roles stay in the approvals listing, for evidence readers). Rewriting it unchanged keeps the split, and so
does restoring content that was approved on it before: change its content to a value never approved on this
draft, then collect the approvals again.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).
