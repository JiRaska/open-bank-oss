# API

The REST surface is defined in [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version: 1.0.0`). It is intentionally **minimal and read-only** — the audit trail has no write API; ingestion is exclusively via Kafka (see [02 — Architecture](./02-architecture.md)).

The major API version is `1` (`openbank.api.version`), so all paths live under `/api/v1` (ADR-0048 — the API-contract axis is independent of the release `version.txt`).

## Authorization

Both trail reads (`GET /entries/{aggregateId}`, `GET /entries/by-actor/{actorId}`) require `@RolesAllowed` AUDITOR / ADMIN / COMPLIANCE **and** the OPA action `audit.trail.inspect`. Integrity, verification-key and online anchor verification use `audit.verify`; the anchor list `GET /anchors` instead uses the separate `audit.anchors.export` action. None of these verbs is in base `rest.rego`'s `{list, read}` set. Human callers use `audit_rest_ext.rego`'s `auditor-audit-oversight-read`, which excludes machine identities. The only machine exception is `ci-audit-anchor-attestation`: it requires the exact `github-audit-anchor-attestation` client id, a verified service-account marker and `ROLE_AUDITOR`, and grants only `audit.anchors.export`. The customer privacy view (`/customer/{partyId}`) is a separate action, `audit.customerRead`.

### Anchor export

`GET /api/v1/audit/anchors?limit=200` returns at most the 200 most recent signed anchors. It retains the AUDITOR / ADMIN / COMPLIANCE role check, but its dedicated OPA action prevents the CI export identity from reaching integrity, verification-key, online-verify or trail endpoints. A client certificate authenticates the mTLS channel and does not replace the bearer token or OPA decision.

The weekly workflow verifies this bounded export with public keys fetched independently from AWS KMS. Provisioning and the initial and post-rotation live proofs are operational prerequisites described in [05 — Operations](./05-operations.md); offline tests and a workflow definition are not evidence that those live steps have completed.

## Endpoints

### `GET /api/v1/audit/evidence/{aggregateId}`

ADR-0214 D3 evidence bundle (#11900): every entry the chain holds about one aggregate — a loan application, a loan — **oldest first**, each with its own `record_hash` recomputed at read time.

- Roles: `ROLE_AUDITOR`, `ROLE_ADMIN`, `ROLE_COMPLIANCE`, `ROLE_CREDIT_RISK` (the only audit route credit-risk staff can read). `@Authorize(action = "audit.evidence.reconstruct")`; the OPA rule refuses every `service-account-*` identity. lending-service's `GET /applications/{id}/evidence` reaches this route with the **caller's own token**, never its service account.
- Response: `attestation` (`audit-chain`), `entryCount`, `truncated` (more than 1000 entries exist), `tampered` (any entry `MISMATCH`), `hashStatusCounts`, `fullChainVerification`, and `entries[]` with payload, `recordHash`, `prevHash` and `hashStatus` ∈ `VERIFIED` · `MISMATCH` (edited after it was written) · `LEGACY_UNVERIFIABLE` (pre-#3586 hash form) · `UNCHAINED` (pre-chain row).
- What it proves: each row is unaltered. What it does not: that no row was deleted or re-ordered — that is the full walk at `GET /api/v1/audit/integrity`.
- An aggregate with no history returns an empty bundle (200), not 404.

### `GET /api/v1/audit/customer/{partyId}`

The customer's own log, read through customer-edge only. Rows come from an allowlist of event types (`CustomerAccessLogView`), each shown as a neutral category with its time. The filter is part of the query. A new event type is absent until it is listed.

### `GET /api/v1/audit/entries/{aggregateId}`

Retrieve the audit trail for a single aggregate (an account, party, transaction, consent, KYC case, …), most recent first.

**Path parameters**

| Name | Type | Notes |
|---|---|---|
| `aggregateId` | string | The id whose history you want (e.g. an account id, party id, transaction id) |

**Query parameters**

| Name | Type | Default | Notes |
|---|---|---|---|
| `limit` | integer | 100 | Page size; clamped server-side to `1..500` |
| `eventType` | string | — | Declared in `openapi.yaml`; **filtering by event type is not yet implemented in `AuditResource`** (the resource currently accepts only `limit`). Treat as reserved. |
| `offset` | integer | 0 | Declared in `openapi.yaml`; not yet wired in the resource. Reserved. |

> Discrepancy note (grounded in code): `openapi.yaml` documents `eventType`/`offset`, but `AuditResource.getAuditTrail` currently binds only `aggregateId` and `limit`. The contract is ahead of the implementation here; the docs flag it rather than hiding it.

**Response `200`** — JSON array of `AuditEntryResponse`:

| Field | Type | Notes |
|---|---|---|
| `id` / `entryId` | uuid | Unique entry id (`entry_id` column) |
| `aggregateId` | string | The aggregate this event concerns |
| `aggregateType` | string | ACCOUNT / PARTY / TRANSACTION / CONSENT / KYC_CASE / UNKNOWN |
| `eventType` | string | The producer's event name |
| `actorId` | string \| null | Who triggered it (`requestedBy` / `actorId` from payload) |
| `payload` | object/string | The original event payload, verbatim |
| `occurredAt` | date-time | Business time of the event |
| `correlationId` | string \| null | Trace correlation id |

(The Kotlin domain `AuditEntry` additionally carries `actorType`, `sourceService` and `recordedAt`; the OpenAPI response schema is the published subset.)

## Authentication & authorization

- **AuthN:** Keycloak OIDC, RS256 bearer JWT (`bearerAuth` security scheme). OIDC is disabled in the `%dev` and `%test` profiles only.
- **AuthZ:** `@RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")`. The endpoint is **never** `@PermitAll` — an unauthenticated audit log is itself an audit finding (regression guard `AuditResourceSecurityTest`, control K7).

| Caller | Required role |
|---|---|
| Dedicated read-only auditor | `ROLE_AUDITOR` |
| Platform administrator | `ROLE_ADMIN` |
| Compliance investigator | `ROLE_COMPLIANCE` |

## Error model

| Status | When |
|---|---|
| `200` | Trail returned (possibly an empty array) |
| `401` | Missing/invalid bearer token |
| `403` | Token lacks any of the three audit-reading roles |
| `404` | Unknown path |

There is no `4xx` for an unknown `aggregateId` — an aggregate with no recorded events simply returns `200` with `[]`.

## Idempotency & versioning

- **Idempotency:** not applicable to the read API. The write path is event-driven and naturally idempotent at the row level via the unique `entry_id` UUID.
- **Versioning:** `X-API-Version` / `X-Service-Version` response headers and `/api/v1/info` are served by `openbank-libs` (`ServiceInfoResource`, `ApiVersionResponseFilter`). No paths are currently deprecated.

## Interactive docs

Swagger UI is served at `/api/docs` (`quarkus.swagger-ui`, always-include enabled).
