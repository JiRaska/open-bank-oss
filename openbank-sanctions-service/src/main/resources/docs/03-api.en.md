# API & contracts

## Base path

- **Production base for checks:** `http://openbank-sanctions-service:8123/api/v3` (in-cluster)
- **List administration and approvals:** remain under `/api/v1` and `/api/v2` as documented below
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8123/q/openapi)
- **Swagger UI (dev):** [`/q/swagger-ui`](http://localhost:8123/q/swagger-ui)

### Migrating checks from v1 to v3

`CZ_TERRORISTS` is a new value in screening requests and responses, so the six operations that
return `SanctionsCheck` have parallel `/api/v3` contracts: list checks, screen, review, hits,
pending and get by ID. Migrate those calls to v3; list administration, refresh and approval URLs
are not affected.

The superseded v1 operations return `Deprecation: true`, an RFC 8594 `Sunset` header and a v3
`Link` with `rel="successor-version"`. Their contract remains fixed during the migration window:

- omitted, null or empty `listTypes` means the original seven lists, excluding `CZ_TERRORISTS`;
  v3 means all eight lists;
- v1 rejects an explicit `CZ_TERRORISTS` request and a cross-major idempotent replay with 400;
- checks containing the new list are hidden from v1 collections, and v1 get/review answers 404
  before changing them. Use the same operation under v3 to read or review them.

## Authentication

All endpoints require a **Keycloak Bearer token** with realm `openbank`. Mutating operations additionally require `ROLE_OPERATOR`:

| Role | Rights |
|---|---|
| `ROLE_VIEWER` | GET only (list checks, hits, pending, lists) |
| `ROLE_OPERATOR` | GET + screen + review + list management |
| `ROLE_COMPLIANCE` | GET + screen + review (primary compliance-officer role) |
| `ROLE_ADMIN` | everything |

## Idempotency

All **POST** screening requests require an `idempotencyKey` in the request body (not a header, unlike other services):

```json
{
  "idempotencyKey": "5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b",
  ...
}
```

Rules:
- Client generates a UUID v4 per logical screening request.
- Same key → returns the original `SanctionsCheck` result (replay-safe, cached in Redis).
- The key is stored in `sanctions_checks.idempotency_key` (UNIQUE constraint).

## Key endpoints

### Screen an entity

```http
POST /api/v3/sanctions/screen
Content-Type: application/json
Authorization: Bearer <token>

{
  "idempotencyKey": "5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b",
  "entityType": "INDIVIDUAL",
  "name": "John Smith",
  "aliases": ["Johnny Smith", "J. Smith"],
  "dateOfBirth": "1975-03-14",
  "nationality": "RU",
  "identifiers": {
    "passport": "789012345",
    "taxId": "CZ1234567890"
  }
}
```

```http
201 Created
Content-Type: application/json

{
  "id": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "idempotencyKey": "5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b",
  "entityType": "INDIVIDUAL",
  "name": "John Smith",
  "aliases": ["Johnny Smith", "J. Smith"],
  "dateOfBirth": "1975-03-14",
  "nationality": "RU",
  "identifiers": { "passport": "789012345" },
  "status": "POTENTIAL_HIT",
  "overallScore": 0.91,
  "matches": [
    {
      "listType": "OFAC_SDN",
      "matchType": "FUZZY",
      "matchScore": 0.91,
      "matchedName": "JOHN SMYTH",
      "matchedId": "OFAC-12345",
      "listEntryDate": "2023-11-01",
      "programs": ["UKRAINE-EO13685"]
    }
  ],
  "checkedLists": ["OFAC_SDN", "EU_CONSOLIDATED", "UN_CONSOLIDATED", "HM_TREASURY", "FATF_HIGH_RISK", "PEP_GLOBAL", "CNB_DOMESTIC", "CZ_TERRORISTS"],
  "checkedAt": "2026-06-05T10:42:13Z"
}
```

**Decision logic for callers:**
- `CLEAR` or `WHITELISTED` → proceed with the payment/account operation
- `POTENTIAL_HIT` → block pending manual compliance review
- `HIT` or `ESCALATED` → block; do not proceed

**Subject-bound clearance (#11694):**
- Send the stable party identifier as optional `subjectId`, separately from the per-attempt
  `idempotencyKey`. A new account-opening attempt uses a new key and is screened against the
  current lists; only an identical key replays the original result.
- A `WHITELISTED` review is valid for 90 days (`clearanceExpiresAt`) and only for exactly the same
  `subjectId`, entity type, name, aliases, date of birth, nationality and identifiers.
- The clearance covers only the reviewed match identities: `(listType, matchedId)`, or
  `(listType, matchedName)` when the entry has no external id. A new uncovered hit, changed subject
  or expired clearance keeps the fresh blocking result.
- Every new result carries `truncated` (`null` on a check that does not record it).
- A result with `truncated: true` does not carry the complete match list. It is never `CLEAR` when
  the candidate search was bounded, no earlier clearance applies to it, and it cannot be reviewed to
  `WHITELISTED` or `CLEAR`. A name over 500 characters, or more than 50 aliases, is refused (400).
  A name of more than 64 parts is not filtered by name structure and the result is `truncated`.
- Legacy checks without `subjectId` cannot newly receive `WHITELISTED`. Screen the subject again
  with its explicit id and review that new check instead.

### Screening profiles, country and bank identifier (v3)

`POST /api/v3/sanctions/screen` accepts three optional inputs. A request carrying none of them
behaves and answers exactly as before.

| Field | Meaning |
|---|---|
| `profile` | `PAYMENT` or `CUSTOMER`. Fixes the list set; cannot be combined with `listTypes` (400). |
| `country` | ISO 3166-1 alpha-2 country of the counterparty. |
| `bankIdentifier` | BIC (8 or 11 characters) of the counterparty's bank; its country code is checked like `country`. |

| Profile | Lists consulted | PEP |
|---|---|---|
| `PAYMENT` | `OFAC_SDN`, `EU_CONSOLIDATED`, `UN_CONSOLIDATED`, `HM_TREASURY`, `CNB_DOMESTIC`, `CZ_TERRORISTS`, jurisdiction data | not consulted — a PEP name cannot stop a payment |
| `CUSTOMER` | the `PAYMENT` set plus `PEP_GLOBAL` | reported apart: `matchKind: PEP` and `pepStatus`; never raises `status` or `overallScore` |
| *(none)* | `listTypes`, or every enabled list | counts toward `status`, as before |

On a profiled check every match carries `matchKind` (`SANCTIONS`, `TERRORIST`, `PEP`,
`JURISDICTION`).

**Jurisdictions.** A `country` (or the country inside `bankIdentifier`) present in the
jurisdiction reference data matches whatever the name is: an `EMBARGO` entry yields `HIT`, a
`HIGH_RISK` entry `POTENTIAL_HIT` scored 0.65, which callers applying the shared screening policy
route to manual review. The match's `programs` carry the measure with the data version and the
publication the row comes from (for example `HIGH_RISK:v1`, `EU_HIGH_RISK_THIRD_COUNTRIES`).
`matchedId` is `country:<code>:<source list>:<measure>:v<version>`. An analyst's clearance
(`WHITELISTED`) never covers a jurisdiction match: it can clear the name matches of the same
check, and the status is then the one the jurisdiction match alone gives.
This data has **no automated feed** — see `04-data` for what is loaded — and a country that is
not in it never matches. The BIC is not matched against listed entities, because the imported
sources carry no bank identifiers.

**Fuzzy names.** A name scoring at least 0.85 against a list entry is a `HIT` under every
profile. Only the `CUSTOMER` profile also returns names scoring 0.65–0.85, as `POTENTIAL_HIT`
(or `pepStatus: POTENTIAL_HIT` for a PEP entry): onboarding has a reviewer to send a near-miss
spelling to. `PAYMENT` and profile-less screens do not search below 0.85, so such a name screens
`CLEAR` there — a payment has no held state to wait for a review in yet (#15724).

Below 0.85 a per-part name comparison also prunes candidates that share only one name part (for example a common given name with a different surname). It never lowers a whole-name score of 0.85 or more: such a candidate stays a `HIT` on every profile, including `CUSTOMER` and the monitoring delta (#16284).

`/api/v1` is frozen: it rejects all three inputs with 400, and a check created with them is not
readable through `/api/v1`.

### Submit a manual review decision

```http
POST /api/v3/sanctions/review
Content-Type: application/json
Authorization: Bearer <token>

{
  "checkId": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "note": "Different person confirmed by passport check — cleared.",
  "newStatus": "CLEAR"
}
```

`newStatus` ∈ `CLEAR | HIT | POTENTIAL_HIT | WHITELISTED | ESCALATED`

The reviewer recorded on the decision is the authenticated principal (the token's `preferred_username`). Do not send a reviewer in the body: a `reviewedBy` field is accepted for compatibility but ignored.

**Agent identity (four-eyes maker).** `service-account-openbank-agent` (agent-service's
`sanctions_review_check` MCP tool) may call this endpoint, and only with `newStatus: CLEAR`; any
other status answers 403. Four-eyes pauses its call (`202` + `approvalId`) until a human checker
approves it in `/api/v1/sanctions/approvals/{id}`; the agent then retries the identical request with
`X-Approval-Id`. The reviewer recorded is that human checker. While four-eyes is not enforced the
agent is refused outright. The agent identity is never granted `sanctions.approval.decide`. `/api/v1/.../review`
stays human-only.

**Binding of the approval (#16593).** The agent's retry is executed only with the approval that four-eyes consumed for that same request. `X-Approval-Id` is a header read from the request context, never part of the request fingerprint, and an approval consumed by an earlier call is refused (403) even if the policy no longer gates the action.

### Get a specific check

```http
GET /api/v3/sanctions/{id}
Authorization: Bearer <token>
```

### List all confirmed hits

```http
GET /api/v3/sanctions/hits
Authorization: Bearer <token>
```

### List pending reviews

```http
GET /api/v3/sanctions/pending
Authorization: Bearer <token>
```

### List sanctions list configurations

```http
GET /api/v1/sanctions/lists
Authorization: Bearer <token>
```

### Update a sanctions list configuration

```http
PUT /api/v1/sanctions/lists/{id}
Content-Type: application/json
Authorization: Bearer <token>

{
  "enabled": true,
  "sourceUrl": "https://www.treasury.gov/ofac/downloads/sdn.xml",
  "cronHour": 6,
  "cronMinute": 0,
  "cronDays": "MON,TUE,WED,THU,FRI"
}
```

### Trigger a manual list refresh

```http
POST /api/v1/sanctions/lists/{listType}/refresh
Authorization: Bearer <token>
```

`listType` ∈ `OFAC_SDN | EU_CONSOLIDATED | UN_CONSOLIDATED | HM_TREASURY | FATF_HIGH_RISK | CNB_DOMESTIC | CZ_TERRORISTS`

v1 imports the list inside the request and answers 200 with the refreshed list. If a refresh of the
same list is already running (another request or the scheduler), it does not queue a second import:
it answers **409** with `Retry-After: 30` at once.

```http
POST /api/v2/sanctions/lists/{listType}/refresh
Authorization: Bearer <token>
Idempotency-Key: <uuid>
```

v2 only flags the list and answers **202** `{"requested": "<listType>"}` without downloading
anything; the import runs on the next scheduler tick, through the same fenced refresh. Progress
shows as the list's `lastUpdatedAt` on `GET /api/v1/sanctions/lists`. A missing `Idempotency-Key`
is 400, an unknown list 404, and a disabled list 422. Same roles (`ROLE_OPERATOR`, `ROLE_ADMIN`)
and OPA action (`sanctions.trigger`) as v1. Prefer v2 for large feeds such as `PEP_GLOBAL`.

### Refresh all enabled lists

```http
POST /api/v1/sanctions/lists/refresh-all
Authorization: Bearer <token>
```

## Entity types

| EntityType | Description |
|---|---|
| `INDIVIDUAL` | Natural person |
| `ORGANIZATION` | Legal entity, company |
| `VESSEL` | Ship or maritime vessel |
| `AIRCRAFT` | Aircraft by tail number or ICAO designation |

## Sanctions list types

| ListType | Authority | Scope |
|---|---|---|
| `OFAC_SDN` | US Treasury OFAC | Specially Designated Nationals — global |
| `EU_CONSOLIDATED` | EU Council | Consolidated EU sanctions list |
| `UN_CONSOLIDATED` | UN Security Council | UN consolidated list |
| `HM_TREASURY` | UK HM Treasury | UK Financial Sanctions |
| `FATF_HIGH_RISK` | FATF | High-risk and monitored jurisdictions — no entity feed; countries are held as jurisdiction reference data |
| `CNB_DOMESTIC` | Czech Ministry of Foreign Affairs (MZV) | Czech national sanctions list (Act No. 1/2023 Coll.) |
| `CZ_TERRORISTS` | Czech e-Sbírka | Anti-terrorism designations (Regulation No. 210/2008 Coll.), imported from official SPARQL open data |

## Error model

```json
{
  "code": "sanctions-check-not-found",
  "message": "No sanctions check with ID 3fa85f64-..."
}
```

| HTTP | code | When |
|---|---|---|
| 400 | `validation-failed` | Missing required fields (idempotencyKey, name, entityType) |
| 401 | `unauthorized` | Missing / invalid Keycloak token |
| 403 | `forbidden` | Role missing for the endpoint |
| 404 | `sanctions-check-not-found` | Check ID does not exist |
| 404 | `sanctions-list-not-found` | List ID does not exist |
| 409 | `idempotency-key-conflict` | Same key, different payload |
| 500 | `internal-error` | Unexpected error |

## Events

Topic: `openbank.sanctions.screening.event` (CloudEvents binding, JSON).

| Event type | Trigger | Key payload fields |
|---|---|---|
| `sanctions.check.completed.v1` | POST /screen | id, entityType, name, status, overallScore, checkedLists, checkedAt |
| `sanctions.review.submitted.v1` | POST /review | checkId, reviewedBy, newStatus, reviewNote, reviewedAt |

Events are append-only; a subsequent review creates a new `sanctions.review.submitted.v1` event, it does not overwrite the original check event.

## Backward compatibility

- API version in URL. A breaking contract change gets a new parallel major; the six v1 check
  operations are superseded by `/api/v3/...` and remain available for the documented sunset window.
- Event version in type name (`...v1`). Schema evolution: additive only; breaking = new type + version suffix.

## Ongoing monitoring (ADR-0376)

Available from API contract 3.4.0. Protected like `POST /api/v3/sanctions/screen`: roles `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_API` and the `sanctions.create` action.

### Register or update a monitored subject

```
PUT /api/v3/sanctions/monitored-subjects/{subjectRef}
```

The owner of the registration is the calling service, identified by the client its service-account token was issued to (for example `openbank-kyb`); no request value names it, so a service registers, replaces and deletes only its own subjects. A service that still authenticates through the fleet's shared client `openbank-services` is refused and needs its own client first; kyc-service is in that position today. `subjectRef` is the value that service sends as `subjectId` when it screens the subject, and is scoped to the caller: the same reference under two callers is two subjects. The body carries `entityType`, `name` and optionally `aliases`, `dateOfBirth`, `nationality`, `country`: the same values as on the subject's live screen, and no document identifiers.

| Status | Meaning |
|---|---|
| 201 | The subject is now monitored |
| 200 | It was already registered; identical attributes change nothing, different ones replace the stored ones |
| 400 | Invalid path value or body (blank name, `null` alias, unknown country format, NUL character) |
| 403 | The caller is not a service under its own service account: a person's token, the fleet's shared client, or no verified token |
| 503 | Monitoring is not enabled in this environment; nothing was stored |

The response describes the registration (`ownerService`, `subjectRef`, `registeredAt`, `updatedAt`). It never says whether the subject matches anything.

### Deregister a monitored subject

```
DELETE /api/v3/sanctions/monitored-subjects/{subjectRef}
```

Deletes the caller's registry row and its findings. 204 whether or not the caller had registered the subject, and it works while monitoring is disabled; 403 as for registration. A subject another service registered under the same reference is not touched. Call it on offboarding and on erasure.

### Finding event

`MONITORED_SUBJECT_MATCHED` on `openbank.sanctions.screening.event` (type in the `ce-type` header), schema version 1: `findingId`, `ownerService`, `subjectRef`, `entityType`, `matchKind` (`SANCTIONS`, `TERRORIST`, `PEP`, `JURISDICTION`), `listType`, `listEntryRef`, `listEntryVersion`, `matchScore`, `matchStatus`, `detection` (`LIST_DELTA`, `BASELINE_SWEEP`, `PERIODIC_SWEEP`), `occurredAt`, `sourceService`. No customer name is carried. There is no REST operation that returns findings.
