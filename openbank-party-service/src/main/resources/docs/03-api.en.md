# API & contracts

The REST contract is described in [`openapi.yaml`](../openapi.yaml) (`info.version` 1.3.0; API major version `1` ⇒ URL prefix `/api/v1`). Where the OpenAPI document and the implementation diverge, this page documents the **code as the source of truth** and flags the divergence.

## Base path

- **In-cluster base:** `http://openbank-party-service:8111/api/v1`
- **OpenAPI spec:** `/q/openapi` (management port 8085) — the static contract is also bundled at `src/main/resources/openapi.yaml`
- **Swagger UI:** `/api/docs` (always included per `quarkus.swagger-ui`)

## Authentication & authorization

All endpoints require a **Keycloak Bearer token** (realm `openbank`). Per-endpoint roles (`@RolesAllowed`):

In production, `/api/*` selects the bearer authentication mechanism on both the HTTP and mTLS listeners. A trusted client certificate is required to establish the TLS connection on port 8443, but it does not identify an API caller by itself: a certificate without a bearer receives 401. A client needs both its certificate and a valid bearer on that listener; the existing HTTP listener still requires the bearer. This prevents a workload holding a trusted transport certificate from gaining an API identity without a token (#12511). `PartyListenerAuthParityIT` checks both listeners using real HTTP requests. This mechanism selection does not change the per-endpoint role and policy checks below.

| Endpoint | Roles |
|---|---|
| `GET /parties`, `GET /parties/{id}/documents` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_KYC`, `ROLE_API` |
| `GET /parties/search` | Verified service account, or `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_KYC` |
| `GET /parties/{id}` | Same roles as list, plus `ROLE_RISK` (obligor name) and `ROLE_COMPLIANCE` (AML case subject name) |
| `POST /parties/{id}/pii-reveal` | Interactive `ROLE_ADMIN` or `ROLE_KYC`, with `party.pii.reveal` authorization |
| `POST /parties/directory/lookup` | Only customer-edge (`ROLE_OPERATOR` or `ROLE_API` on its own verified service account), with `party.directory.lookup` authorization. Staff are refused. |
| `POST /parties`, `POST /parties/{id}/documents` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_KYC` |
| `PATCH /parties/{id}` | `ROLE_OPERATOR`, `ROLE_ADMIN` (+ `@Authorize(action="party.update")` via OPA, advisory) |
| `PUT /parties/{id}/kyc-status` | `ROLE_ADMIN`, `ROLE_KYC` |
| `DELETE /parties/{id}` | `ROLE_ADMIN` |

OPA authorization (ADR-0034) checks the action declared by `@Authorize`. The sandbox uses `AUTHZ_ENFORCE=true`.

### Staff directory and personal data

The directory masks contact details and withholds other personal fields. Viewers see name
initials and use the paginated list. Operators, admins and KYC staff can search legal and trading
names. Contact and identifier fields do not participate in staff search. A risk officer can see
the obligor's legal name on a single party record. Verified service-account calls retain their
existing profile contract.

A permitted staff member can submit `POST /parties/{id}/pii-reveal` with a reason of `KYC_REVIEW`,
`CUSTOMER_SUPPORT` or `DATA_CORRECTION`. The service waits for `openbank.party.audit` to acknowledge a disclosure record before returning the full response.
The record contains the party ID, staff subject, reason and timestamp. Only audit-service reads that topic. Directory
and reveal responses carry `Cache-Control: no-store`.

## Idempotency & de-duplication

- `POST /api/v1/parties` **requires** the header `Idempotency-Key`. The key is carried into the create command.
- Independently, **email is unique** (DB constraint + `findByEmail`). Creating a party with an email that already exists returns **409 Conflict** (`PartyAlreadyExistsException`). This is the primary replay/duplicate guard.

## Endpoints

### Create party

```http
POST /api/v1/parties
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: <client-uuid-v4>

{
  "partyType": "INDIVIDUAL",
  "legalName": "Jan Novák",
  "tradingName": null,
  "dateOfBirth": "1985-03-21",
  "nationality": "CZE",
  "taxId": null,
  "registrationNumber": null,
  "email": "jan.novak@example.com",
  "phone": "+420777123456",
  "address": { "line1": "Wenceslas Sq 1", "line2": null, "city": "Praha", "postalCode": "11000", "countryCode": "CZ" }
}
```

```http
201 Created
Location: /api/v1/parties/{uuid}

{
  "id": "…", "partyType": "INDIVIDUAL", "status": "PENDING_KYC",
  "legalName": "Jan Novák", "email": "j*******k@example.com",
  "kycStatus": "NOT_STARTED", "createdAt": "…", "updatedAt": "…"
}
```

- `partyType` ∈ INDIVIDUAL / SOLE_TRADER / COMPANY / TRUST.
- `email` is **required**; omitting it returns `400` (`"email is required"`).
- New parties start `status=PENDING_KYC`, `kycStatus=NOT_STARTED`, `amlStatus=NOT_SCREENED`.
- Side-effect: a `party_outbox` row with `PARTY_CREATED`, dispatched to Kafka within ~5 s.

### Get / list / search

```http
GET /api/v1/parties/{id}
GET /api/v1/parties?page=0&size=20&status=PENDING_KYC
GET /api/v1/parties/search?q=Novak&limit=20&cursor=<opaque>
```

- **List** is page/size paginated (size clamped to `[1,100]`); optional `status` filter (PENDING_KYC / ACTIVE / SUSPENDED / CLOSED) powers the onboarding cockpit funnel (ADR-0068). Response echoes `statusFilter`. The handler sets a cosmetic `X-Party-List-Mode: enriched|standard` header driven by the `party-list-enriched` flag.
- **Search** (ADR-0055) is keyset-cursor paginated and gated by the `party-search` feature flag (`@FeatureFlag`). A blank/`*`/sub-2-char term returns an empty page (no full-table enumeration). It is country-agnostic and answers what an operator actually holds:
  - **Name / surname** — accent- and case-insensitive, per word and partial (`novak ja` finds `Jan Novák`; every word must match). Backed by `party_fold()` + trigram indexes (Flyway `V27`).
  - **National / personal identifier** of any country (birth number, PESEL, SSN, NINO, tax id…) — an **exact** match after stripping separators, never a substring, so identifiers cannot be enumerated by prefix. A CZ/SK birth number also resolves through the RČ blind index; the raw birth number is never compared in SQL. A phone number matches on its last 9 digits.
  - **Name + date of birth** (`Novák 15.6.1985`, `Smith 1985-06-15`, `Doe 12/31/1985`; an ambiguous d/m vs m/d matches both) — the date narrows the name match; a bare date returns nothing.
  - Returns a **data-minimised** summary including `dateOfBirth`, so namesakes can be told apart.

### Update party

```http
PATCH /api/v1/parties/{id}
{ "email": "...", "phone": "...", "tradingName": "...", "address": { ... } }
```

Partial update — only provided fields change. Emits `PARTY_UPDATED`.

### Documents

```http
POST /api/v1/parties/{id}/documents
{ "documentType": "PASSPORT", "documentNumber": "...", "issuingCountry": "CZ", "expiryDate": "2030-01-01" }

GET  /api/v1/parties/{id}/documents
```

`documentType` (code enum) ∈ NATIONAL_ID / PASSPORT / DRIVING_LICENCE / COMPANY_REGISTRATION / TAX_ID.

### KYC status

```http
PUT /api/v1/parties/{id}/kyc-status
{ "kycStatus": "APPROVED" }
```

`kycStatus` ∈ NOT_STARTED / IN_PROGRESS / APPROVED / REJECTED / EXPIRED. Recomputes party `status` via the two-key gate and emits `KYC_STATUS_CHANGED`.

### Merge a duplicate party (ADR-0179)

```http
POST /api/v1/parties/{id}/merge
{ "mergedIntoPartyId": "...", "reason": "duplicate identity" }
```

Sets `{id}` to `MERGED`, keeps its data and emits `PARTY_MERGED`. Before that, account-service is asked two questions, and the merge is refused with 409 when either answer is yes:

- Does the duplicate still own an open account? Sweep the balance and close the account first.
- Does it have an unfinished protected-account request? account-service keeps such a request on the party it was filed for, so after a merge neither the customer nor staff looking at the surviving party would see it. The request must be finished or withdrawn first. The error does not say what kind of request it is, because not everyone who may merge may read the protection status.

When account-service cannot answer, or answers without the expected field, the merge fails and changes nothing.

### Erase party (GDPR Art. 17)

```http
DELETE /api/v1/parties/{id}
→ 204 No Content
```

Clears the direct identifiers of the party (legal name → `ANONYMIZED`, email → random `erased-<uuid>@erased.invalid` tombstone, phone/address/dob/nationality/taxId/registrationNumber/marketing consent → cleared), sets `status=CLOSED`, and emits `PARTY_ERASED`. The tombstone email preserves the unique constraint without being correlatable back to the subject. An erased duplicate whose surviving party is still in use is refused with 409 until the request names that party: `?survivorId=<id>`. KYC, AML, risk, sanctions, PEP, FATCA and CRS facts stay, because no retention period is decided; see [Data](04-data.en.md).

Answers **409** and erases nothing while the party has an open account, open credit, an unfinished protected-account
request or a legal hold. An answer that cannot be established refuses the erasure as well.

| Endpoint | Role | Purpose |
|---|---|---|
| `GET /api/v1/parties/{id}/erasure` | ADMIN, DPO, COMPLIANCE | What each service erased or kept, which have not answered, and in `notCovered` the modules the answer says nothing about. `allExpectedAnswered` does not mean that the person is erased everywhere |
| `GET`, `POST /api/v1/parties/{id}/erasure-holds` | COMPLIANCE | List or place a legal hold |
| `POST /api/v1/parties/{id}/erasure-holds/{holdId}/release` | COMPLIANCE | Release a hold |

## Error model

Unified via `openbank-libs.api.error.ApiError`, mapped in `ExceptionMappers`.

| HTTP | Cause |
|---|---|
| 400 | validation error (e.g. missing `email`, invalid enum value) |
| 401 | missing / invalid token |
| 403 | role missing for the endpoint; or feature flag disabled (`@FeatureFlag` maps to a "feature disabled" error) |
| 404 | `PartyNotFoundException` — id does not exist |
| 409 | `PartyAlreadyExistsException` — email already registered; `PartyMergeRejectedException` — a merge precondition is not met |
| 429 | per-token rate limit (`openbank.rate-limit`, 150 concurrent) |
| 500 | unexpected error |

> OpenAPI note: the divergence between the bundled `openapi.yaml` (DELETE erase not listed; `documentType`/`kycStatus` enum names differ; server URL shows port 8126) and the running service (port 8111, the enums and DELETE above) is a known contract-drift to reconcile. The code is authoritative.

## Events

Outgoing topic: `openbank.party.events` (JSON, string serializer).

| Event type | Trigger | Payload (key fields) |
|---|---|---|
| `PARTY_CREATED` | create party | partyId, partyType, status, kycStatus, legalName, email, occurredAt |
| `PARTY_UPDATED` | update party | partyId, partyType, status, kycStatus, legalName, email, occurredAt |
| `KYC_STATUS_CHANGED` | KYC or AML outcome recorded (incl. ACTIVE flip) | partyId, partyType, status, kycStatus, legalName, email, occurredAt |
| `PARTY_ERASED` | GDPR erasure | partyId, erasedAt |

Incoming topics consumed (group `openbank-party-service`, `auto.offset.reset=earliest`):

| Topic | Handled event types | Effect |
|---|---|---|
| `openbank.kyc.events` | `KYC_CASE_APPROVED`, `KYC_CASE_REJECTED` | set `kycStatus`, recompute status |
| `openbank.aml.events` | `newStatus/status` ∈ `CLEARED`, `BLOCKED` | set `amlStatus`, recompute status |

## Versioning & backward compatibility

- **API version in URL** (`/api/v1/...`); `openbank.api.version=1`. Breaking changes ⇒ `/api/v2`.
- **OpenAPI contract axis** is independent of the release `version.txt` (ADR-0048).
- **Events** are additive-only on `openbank.party.events`; breaking changes would use a new topic.

## Party caller identity

Party creation admits the named KYB and customer-edge service accounts through a verified JWT client id, subject and matching Keycloak service-account username; staff roles require a verified interactive user session. The customer AML declaration accepts only the configured customer-edge service account. A generic `ROLE_API` token, even when granted to another workload, cannot submit a declaration for a customer.

## Payer name (#15016)

`GET /parties/{id}/payer-name` returns `{"legalName": "…"}` and nothing else. Only psd2-service
(`service-account-openbank-psd2`, `ROLE_API`) may call it, to name the payer of a payment that a third party
initiates. A party that is not `ACTIVE`, and any party that is not an individual, answers 404.
