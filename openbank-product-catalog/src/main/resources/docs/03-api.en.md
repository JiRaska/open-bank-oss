# API & contracts

## Base path

- **In-cluster bases:** `http://openbank-product-catalog:8104/api/v1` and `/api/v2`
- **Local dev:** `http://localhost:8104/api/v1` and `/api/v2`
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8085/q/openapi) on the management port (source of truth: `openapi.yaml`, `info.version` 2.0.0, OpenAPI 3.1.0)
- **Swagger UI:** `http://localhost:8085/api/docs` (configured via `quarkus.swagger-ui.path`, `always-include: true`)

The newest served major of `openapi.yaml:info.version` equals `openbank.api.version` and `/api/v2`.
The same contract preserves `/api/v1`; the response filter reports the major of the actual request
path. The release version (`version.txt`) is a separate axis ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).
OpenAPI Generator 7.24.0 produces the coroutine JAX-RS v2 resource interfaces during compilation;
the runtime resources implement those interfaces. Product Studio generates its operation-typed
TypeScript client from the same contract before build, type-check and contract tests.

## File-defined savings deposits

Add fixed-rate savings definitions to `catalog-seeds/banking/deposits.json` in
Product Catalog. The definition includes the code, display name, effective date
at midnight UTC, deposit v3 attributes and explicit price components. The banking
pack creates a draft only. A checker publishes it through the usual catalog
workflow. Removing or editing a seed entry does not change an existing revision.

An entry may carry `behaviour`, a product IR document (ADR-0352). Its product code,
currency, interest rate and day count must match the entry, or the service refuses to start. The
draft is then publishable only through `publish-ir`, with its simulation and signature.
Its fees must equal the entry's `FEE` price components in code, amount and cadence.
`openbank.catalog.deposit-definitions` selects the file. `deposits-sandbox.json` holds
two synthetic products for a sandbox, one with interest and one with a monthly fee, and is
not loaded by default.

Use the specification UUID as the account product ID. This also holds for a deposit
authored in Product Studio, provided that it uses the deposit v3 schema, is a `SAVINGS`
product and has a `FIXED` rate. Any other deposit authored there answers 404 on these two
reads, so no account can be opened on it.

Publishing a deposit under a v3 specification is refused with 422 when its offering has
another code than the specification, or when the revision does not start at
midnight UTC (`effectiveFrom` must be set) or ends at another time than midnight UTC.
Interest accrues whole days at one rate per specification and would otherwise accrue
nothing. It is also refused when the annual rate is 100 or more or has more than 18
decimals, when an `AMOUNT` price has no `role`, when a `FEE` is in another currency than
the deposit, or when the product IR states another rate, day count or fee than the
attributes and prices. The v1 get-by-ID endpoint
exposes a read-only view only when a revision is effective. The v2 published
revision lookup uses that same ID for Billing. Interest resolves the offering's
specification ID from the published event. These definitions do not use the v1
write endpoints.

## Authentication

The service is an OIDC resource server. Reads require an authenticated bearer token. OpenBank
deployments may use `ROLE_OPERATOR` / `ROLE_ADMIN`; provider-neutral deployments map configurable
OAuth scopes (defaults `catalog:read`, `catalog:author`, `catalog:publish`) to the same core
permissions. The service itself enforces maker != checker; OPA is defense in depth. Browser traffic
still goes through the authenticated BFF (ADR-0056).

CORS origins are restricted to the configured admin UI origins and expose `ETag`; `If-Match` is allowed for optimistic writes.

## Idempotency

No `Idempotency-Key` mechanism is implemented. Create is guarded by unique codes. v1 keeps its
optional legacy revision and 409 behavior for compatibility. v2 draft updates and publication require
a strong numeric `If-Match`: missing is 428 and stale/concurrent is 412.

## Endpoints

### Products

| Method | Path | Purpose | Success | Errors |
|---|---|---|---|---|
| GET | `/api/v1/products` | List products; optional `?type=&status=&currency=` filters | 200 array | — |
| GET | `/api/v1/products/{id}` | Get one product | 200 | 404 |
| POST | `/api/v1/products` | Create a product (`ProductRequest`) | 201 + ETag | 400 validation, 409 duplicate code |
| PUT | `/api/v1/products/{id}` | Update a product (`ProductRequest`, optional `If-Match`) | 200 + ETag | 400, 404, 409 stale revision |
| POST | `/api/v1/products/{id}/activate` | Legal transition to ACTIVE | 200 + ETag | 404, 409, 422 |
| POST | `/api/v1/products/{id}/deactivate` | Legal transition to INACTIVE | 200 + ETag | 404, 409, 422 |
| GET | `/api/v1/products/{id}/fees` | Fees attached to one product; for a deposit defined only in v2, its `FEE` prices | 200 array | 404 |

### Fees

| Method | Path | Purpose | Success |
|---|---|---|---|
| GET | `/api/v1/fees` | Bank-wide flattened fee schedule; optional `?type=&currency=&productCode=` | 200 array |

### Generic governed catalog (v2)

The exact product-type schema can declare an `approvalPolicy` for revision approval.
It exposes the required role codes, whether `effectiveFrom` is required, and required
attributes; it does not expose the internal authority used to authorize the caller.
Clients use the generic revision-approval endpoints for such schemas. The deprecated
`pension-approvals` aliases remain available during the client transition and must
not be removed until deployed consumers have moved to the generic endpoints.

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/v2/product-types` | List immutable trusted schemas |
| GET | `/api/v2/product-types/{id}/versions/{version}` | Get one exact schema |
| POST | `/api/v2/product-types/{id}/versions/{version}/validate` | Validate attributes with ordered violations |
| POST / GET | `/api/v2/specifications[/{id}]` | Create/list/read canonical product identity |
| POST / GET | `/api/v2/offerings[/{id}]` | Create/list/read a market context |
| POST | `/api/v2/offerings/{id}/revisions` | Author a DRAFT revision |
| GET | `/api/v2/offerings/{id}/revisions` | List immutable revision history |
| GET / PUT | `/api/v2/offerings/{id}/revisions/{revisionId}` | Read/update a draft; PUT requires `If-Match` |
| POST | `/api/v2/offerings/{id}/revisions/{revisionId}/publish` | Four-eyes publish with reason and `If-Match` (refuses a revision that carries product IR) |
| POST | `/api/v2/offerings/{id}/revisions/{revisionId}/publish-ir` | Four-eyes publish of an IR-bearing revision: validates the IR, signs its canonical `revisionHash`, returns `irSignature` (ADR-0352) |
| POST | `/api/v2/offerings/{id}/revisions/{revisionId}/backtest` | Repricing backtest: canonical behavioural diff of this revision against the published one over a caller-supplied recorded portfolio (ADR-0352 §11.4); read-only |
| POST | `/api/v2/offerings/{id}/revisions/{revisionId}/explain` | Per-rule explain: the rule trace (instruction, `ruleId`, IR pointer) of one account of a caller-supplied recorded portfolio under this revision (ADR-0352 phase 5); read-only |
| POST | `/api/v2/offerings/{id}/revisions/{revisionId}/publish-simulation` | Preview of the publish-ir simulation gate verdict (ADR-0352 §11.4); read-only |
| GET | `/api/v2/offerings/{id}/revisions/{revisionId}/simulation-evidence` | The simulation evidence recorded when the revision was published through publish-ir |
| GET | `/api/v2/products/{offeringId}?effectiveAt=` | Resolve published effective content for one deterministic offering |
| GET | `/api/v2/events?after=&limit=` | Poll ordered durable change envelopes with an opaque cursor |

### Example — create a product

```http
POST /api/v1/products
Content-Type: application/json

{
  "code": "SAVINGS_FLEX",
  "name": "Flexible Savings",
  "type": "SAVINGS",
  "currency": "EUR",
  "status": "DRAFT",
  "baseRate": 0.03,
  "fees": [
    { "name": "Account Maintenance", "type": "MONTHLY", "amount": 0.0,
      "currency": "EUR", "frequency": "MONTHLY", "waivable": false }
  ]
}
```

```http
201 Created
Content-Type: application/json
ETag: "0"

{
  "id": "5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b",
  "code": "SAVINGS_FLEX",
  "name": "Flexible Savings",
  "type": "SAVINGS",
  "currency": "EUR",
  "status": "DRAFT",
  "revision": 0,
  "fees": [ … ],
  "updatedAt": "2026-06-09T10:00:00Z"
}
```

Only `code`, `name`, `type`, `currency` are required on `ProductRequest`; the rich configuration blocks (`cardConfig`, `multiCurrencyConfig`, `overdraftConfig`, `termDepositConfig`, `savingsConfig`) are optional. On create, an unspecified `status` defaults to `DRAFT` and `isPublic` to `true`.

### Example — fee schedule item

```http
GET /api/v1/fees?productCode=CURRENT_PERSONAL
```

```json
[
  {
    "id": "<canonical-product-uuid>:<feeId>",
    "code": "CURRENT_PERSONAL_FX_CONVERSION",
    "name": "FX Conversion",
    "type": "TRANSACTION",
    "amount": 1.5,
    "currency": "EUR",
    "frequency": "PERCENTAGE",
    "productId": "<canonical-product-uuid>",
    "productCode": "CURRENT_PERSONAL",
    "productName": "Personal Current Account",
    "status": "ACTIVE",
    "updatedAt": "2024-11-01T09:00:00Z"
  }
]
```

## Error model

Product-not-found and duplicate-product-code failures use the shared `DomainExceptionMapper`.
Their 404 and 409 responses retain the required legacy `error` member with the established message
and add the typed `ProblemDetail`/`ApiError` members. Their stable codes are `PRODUCT_NOT_FOUND`
and `PRODUCT_CODE_ALREADY_EXISTS`; clients can therefore migrate to `code` without losing the
legacy member during the compatibility window. Other catalog validation, lifecycle, precondition
and conflict failures keep their existing shared mappings. V2 schema validation uses 422 with
ordered `{instancePath,schemaPath,keyword,message}` violations.

## Versioning

- URL versioning: preserved `/api/v1`, newest `/api/v2`.
- The OpenAPI contract version (`openapi.yaml:info.version`) is the API-contract axis; any breaking change must bump it per `oasdiff` classification and update the contract + a contract test ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

## Published revision of a legacy product (ADR-0341)

`GET /api/v2/legacy-products/{productId}/published-revision` resolves the published catalog revision of a v1 banking product from its v1 product id, for callers that still know a product only by an account's `productId`. An optional `effectiveAt` query parameter selects the instant; without it the revision effective now is returned. The caller pins the returned revision `id`, and later reads use the pin, not this lookup. It answers 404 when the product is unknown or none of its revisions is published yet. It needs the catalog read role. The API contract version is 2.5.0; the change is additive.

## Product IR and the signed publish (ADR-0352)

A revision's content may carry `behaviour`: the product's executable behaviour as a Product IR v1
document (interest, bonus predicate over the account's event history, fees with waivers, term
deposit maturity and early-withdrawal penalty). The IR is validated on every draft write by the
shared parser in `openbank-libs-domain`; an invalid document never becomes a draft (400), and
`behaviour` is covered by `contentHash` and `approvalDigest` like the rest of the content.

Publishing an IR-bearing revision is its own four-eyes action, `catalog.publish-ir`:
`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/publish-ir` validates the IR, computes
its canonical `revisionHash`, obtains the publish-path signature over the revision identity
envelope and stores the detached signature with the revision in the same transaction. The envelope
is canonical JSON of `productCode`, `revisionId`, `revisionNumber`, `irVersion` and `revisionHash`
under the domain tag `openbank.product-revision-signature.v1`, so a signature for one product or
one revision can never verify under another's pin, even when two revisions carry identical IR. A single-revision read
(`GET /api/v2/revisions/{id}`, `GET /api/v2/products/{offeringId}`) returns it as `irSignature`
(`revisionHash`, `keyId`, `algorithm`, `signature`, `signedAt`), and so does every list of revisions; `null` means unsigned.
The plain `publish` refuses a revision that carries `behaviour` (409), and `publish-ir` refuses one
that does not, so an IR-bearing revision is never published unsigned. Maker and checker must
differ, as for every publication.

The signer is selected by `openbank.catalog.ir-signing.mode`: `disabled` (the default; `publish-ir`
answers 409 and nothing is signed), `openbao` (OpenBao Transit `sign` on a dedicated key; the only
deployment shape) or `hmac` (a shared-secret adapter accepted only in the dev and test launch modes;
a production launch with it refuses to boot). Only a verified human may call `publish-ir`; the
service checks this itself, independently of the OPA decision. A request by the draft author is
refused before simulation or signing. A consumer verifies the signature with its own pinned-revision
loader before evaluating a revision: it pins all five envelope fields, and any mismatch, missing
copy or invalid signature fails closed (no evaluation, no posting), each counted as its own
`outcome` of `openbank_product_revision_load_total` (`identity_mismatch` for a substituted
revision); the catalog is a publication authority, never a dependency on
the posting path. The API contract version is 2.9.0; the change is additive.

In `openbao` mode the catalog logs in with Kubernetes auth role `product-catalog-ir-signing` as
its own ServiceAccount `product-catalog`, and reaches OpenBao only over TLS
(`https://openbao.vault.svc:8203`). `openbank.catalog.ir-signing.openbao.ca-file` names the PEM
CA it trusts for that connection (the deployment points it at the private CA of `internal-tls`);
unset, the JVM default trust store applies. The Transit key, policy and role are provisioned by
runbook 0027, section "Product IR signing".

**ML-DSA-87 half (ADR-0403 D5, contract 2.22.0).** `openbank.catalog.ir-signing.format` selects
`classical` (the default, unchanged behaviour) or `dual`. Under `dual`, `publish-ir` also signs
the same revision identity envelope with an OpenBao Transit `mldsa-87` key
(`openbank.catalog.ir-signing.ml-dsa.key-id`, OpenBao 2.7.0+). The response's `irSignature`
then carries `mlDsaKeyId` and `mlDsaSignature`: base64 of the raw 4627-byte pure ML-DSA-87
signature. The catalog verifies the half against the public key in
`openbank.catalog.ir-signing.ml-dsa.public-key` (base64, the raw key as Transit reports it or a
SubjectPublicKeyInfo, from configuration only) before it stores anything. If either half fails, the publication is refused.
Boot refuses `dual` in these cases:
- signing is `disabled`;
- `key-id` is not listed in `dual-required-key-ids` (the key marker for a fresh classical key);
- `key-id` is listed in `legacy-key-ids`;
- under `openbao`, the public key is missing or is not ML-DSA-87.

Under `openbao`, boot also signs a domain-separated probe and verifies it, which proves the
Transit key type. The library verifier (`DualIrSignatureVerifier`) treats a classical-only
signature under a marker key as broken. It also treats as broken any classical-only revision that
comes after a product's first dual revision. The catalog emits the dual signature; no consumer
enforces it yet, because billing, interest and simulation verify the classical half only (#18533).

### Linting a product IR (ADR-0352 phase 5b)

`POST /api/v2/product-ir/lint` is the server-side dry run behind the Studio IR editor. The body is `{"ir": {...}}`, a Product IR v1 document exactly as it would be sent as a revision's `behaviour`. The endpoint applies the same trusted-profile bound and the same shared `ProductIrParser` as a revision write, so the editor cannot accept an IR the write would refuse, nor refuse one it would accept. It stores, signs and publishes nothing.

- Roles: the same as any catalog authoring call (`@Authorize` action `catalog.author`): `OPERATOR`, `ADMIN`, or the catalog-scope role `CATALOG_SCOPE_AUTHOR`.
- `200`: an invalid IR is still a 200, with `valid=false` and the parser's `problems` (each a JSON pointer `path` and a `message`), so an editor can show every problem at once. A valid IR returns `valid=true` with `productCode`, `irVersion`, `revisionHash` (SHA-256 of the canonical IR, the hash approvals bind to) and `canonicalIr` (the canonical JSON).
- `400`: malformed request body, or a document that fails the trusted-profile bound.
- `401`: unauthenticated.
- `403`: the caller holds none of the roles above.

The API contract version is 2.10.0; the change is additive.

`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/backtest` is the repricing backtest (ADR-0352 §11.4). The body is `{"portfolio": {...}, "from": "yyyy-MM-dd", "to": "yyyy-MM-dd", "baselineRevisionId"?, "materialityThreshold"?}`. The portfolio is recorded history in the `obp simulate` fixture grammar (`zone`, `accounts[].id/state/steps`). Every step is exactly `{at, hook: "prePosting", posting: {kind, direction, amount}}` inside the range, because the replay fires `onOpen` and the schedules itself. The amount must be strictly positive (the direction carries the sign; a zero movement is refused), and the kind must be a customer movement (`DEPOSIT`, `WITHDRAWAL`, `CARD_PAYMENT`, `TRANSFER_OUT`, `TRANSFER_IN`). `INTEREST`, `FEE` and `PENALTY` are refused because the replayed revision posts them itself and they would count twice. Any other member, in the step, the posting or the request body, is refused rather than ignored. The endpoint replays the portfolio under the baseline (default: the currently effective published revision, i.e. the highest-numbered published revision whose effective interval contains now; a later-dated one is not chosen) and under this revision, and returns the canonical `openbank.product-behaviour-diff.v1` document, byte-identical to `obp diff --behavioural`. It is gated as `catalog.author`, not `catalog.read`, because the diff exposes the behaviour of an unpublished draft. Only verified human staff may call it: the service refuses a machine identity with 403 itself, not only through OPA. It stores, signs and publishes nothing. The only account data it sees is the request, and account ids are opaque caller strings. Budget, checked before any replay: portfolio up to 262 144 characters, 1 to 1 000 accounts, range up to 3 660 days, accounts × days up to 200 000, up to 1 000 steps per account; anything over is `400`. A revision without IR is `409`; a revision of another offering, or an offering with nothing published and no `baselineRevisionId`, is `404`. At most two backtests run at once per replica (the cap is in-process, not cluster-wide); a third on that replica is answered `429` with `Retry-After`. A stored revision whose IR no longer parses is `409`, never blamed on the request. A diff whose `valid` is `false` reports an interpreter defect and must be shown as an error.

`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/explain` answers why this revision emitted what it did for one account. The body is `{"portfolio": {...}, "accountId", "from", "to"}`, the portfolio in exactly the backtest grammar and budget. The service replays that one account under the revision through the same pure interpreter and returns the canonical `openbank.product-explain.v1` document: for every day that emitted anything, each instruction with its `ruleId` and `irPath` (the JSON pointer of that rule in the canonical IR), plus `rules`, every rule that fired mapped to its pointer. Studio renders this document and never evaluates IR itself. Same gate, identity check, error codes and two-permit cap as the backtest; an `accountId` absent from the portfolio is `400`.

**Simulation gate on `publish-ir` (ADR-0352 §11.4).** Before it signs, publish-ir replays a synthetic portfolio under the offering's effective published revision (the baseline) and under the candidate. The catalog generates that portfolio itself, and the caller cannot choose or shrink it: it has 250 holdings over one year from today (UTC), seeded from the offering id and both revision hashes, so the same inputs always give the same verdict. When the candidate or the baseline allocates repayments, the holdings are loans with fees, penalty, interest and principal due, repaid in part, in full and by more than is due; some still owe at the end, so a changed allocation order shows. Between two such revisions `thresholdCrossed` is always 0, because materiality counts deposit balances only; read `changedAccounts`. A deposit revision compared with a loan revision is replayed on loans too, which exercises it only weakly. The verdict kinds are:

- `FIRST_PUBLISH` (no IR baseline): the simulation must only be valid.
- `NEW_CONTRACTS`: an acknowledgement is required when outcomes differ or any holding crosses materiality (1.00).
- `REPRICE` (the candidate declares an `onParameterChange` hook): an acknowledgement is required whenever any holding changes.

Send `simulationAcknowledgement: {"reason"}` and copy the preview's `reviewSha256` to `simulationReviewSha256`. The authenticated checker is the acknowledging actor. The catalog checks the digest against its recomputed verdict before signing.

- 422 `PRODUCT_SIMULATION_INVALID`: money was not conserved. This is refused even when acknowledged.
- 422 `PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED`: the verdict required an acknowledgement and either the reason or the preview digest was missing.
- 409 `PRODUCT_SIMULATION_STALE`: the reviewed verdict no longer matches, or the effective published revision changed before the publishing transaction. Run a fresh preview and review it before publishing.

A refusal stores no publication or evidence. On success the verdict, the acknowledgement and the sha256 of the canonical diff are stored with the publication (V26). `POST .../publish-simulation` previews the same verdict without storing it (`catalog.author`, verified human staff), and `GET .../simulation-evidence` returns what was recorded.

Catalog request bodies are decoded strictly: a body that repeats a JSON object key is rejected with `400` instead of the last value silently winning. The 1 MiB size and nesting-depth bounds on the IR lint body are unchanged.

### Offering market scope (ADR-0380)

The legacy-product published-revision response may include `marketCountries` from the current
offering. Account-service uses the field to reject explicitly foreign-only offerings on the
Czech domestic route. An empty set is legacy unscoped metadata. The field can be null on other
revision responses. It is distribution metadata, separate from a passport grant.

### Governed country-pack manifests (ADR-0394 D7)

`POST /api/v2/country-pack-manifests` proposes an immutable canonical manifest for an exact bank,
establishment, host country, mode, offering, channel and customer segment. The response returns its
manifest id and governed RFC 8785 `envelopeHash`; that digest is the `packSetDigest` a passport grant
pins. `POST /api/v2/country-pack-manifests/{manifestId}/approve` requires the expected digest and an
independent checker, and `GET /api/v2/country-pack-manifests/{manifestId}` returns the canonical
snapshot and approval state. Proposal requires catalogue author authority, approval requires publish
authority, and both writes require a strongly authenticated Admin UI staff identity. A proposal carries
a detached Ed25519 signature over the lowercase governed `envelopeHash`; proposal and approval verify it
against `openbank.catalog.country-pack-signing.public-key` and resolve every exact pack id/version/hash
through `openbank.catalog.country-pack-registry`. Missing trust, a bad signature or an unknown reference
is refused; the service never trusts a key or pack id supplied by the request alone.

Approval alone does not activate a pack. Grant proposal, grant approval, permit issue, first permit
consumption and the admission dry run all require an approved snapshot for the grant's exact scope at
the applicable evaluation instant. The envelope's `effectiveFrom` is inclusive and `effectiveUntil`
exclusive. Approved evidence and its validity window are immutable. Null array elements are request
validation errors (`400`), and no ACTIVE country pack or legal VERIFIED evidence is seeded.

The additive country-pack API and passport check/refusal codes are published in OpenAPI contract
2.29.0.

### Passport grant changes

`GET /api/v2/events` publishes `com.openbank.catalog.passport-grant.changed` version 1 from the
transaction that writes the grant. Each event contains a full grant snapshot. The first snapshot
a replica receives can already be approved or revoked, including when bootstrapping existing
grants. Apply a snapshot only if its version is greater than the version stored for that grant.
Advance the cursor after all writes for its page commit. A replica is for discovery; the catalogue
database remains authoritative for new commitments.

Account-service can check an already-consumed permit with
`POST /api/v2/internal/passport-account-admissions/receipt`. The same bound request used for
admission returns 204 for an exact receipt and 404 otherwise. The lookup never creates a permit.

### Passport grant reads and admission dry run

`GET /api/v2/passport-grants` lists grants by grant id, filtered by `hostCountry`, `mode`,
`offeringId` and derived `state` (`PROPOSED`, `APPROVED`, `REVOKED`, `EXPIRED`), with `after` and
`limit` paging. `GET /api/v2/passport-grants/{grantId}` reads one grant. The state is computed from
the stored columns at the returned `stateEvaluatedAt`. Catalogue readers see the grant's scope and
window, and `decisionEvidenceIncluded` is false. Proposer, approver and revoker ids, both reasons
and the evidence reference are returned only to a strongly authenticated Admin UI staff member
holding catalogue PUBLISH or an approval authority.

`POST /api/v2/passport-grants/simulate` is a dry run of admission for a bank, establishment, host
country, mode, product revision, channel, segment and operation (OPEN or ACTIVATE for accounts, SIGN
or DISBURSE for commitments). It reads only grants, the offering market and the revision. It issues
no permit and writes no row. It takes no party and never reads subject evidence, so the best
answer is `ADMIT_IF_SUBJECT_EVIDENCE`. A refusal carries a stable `reasonCode` and lists each
check as passed, failed or not evaluated. A contract test runs the real admission functions
alongside the dry run and requires the same outcome.

The list is authorized as `catalog.passportGrant.list`, and the single read and the dry run as
`catalog.passportGrant.read` (see Operations for who holds them).

### Consumed account booking context (ADR-0380 B2)

POST `/api/v2/internal/passport-account-admissions/context` is restricted to the named account-service principal.
The exact grant, operation, operation ID, party, revision and digest must match a consumed permit, otherwise 404.
It returns bankId, establishmentId, hostCountry and mode; no customer identity evidence is exposed. Scope cannot
be edited after creation, so a consumed receipt remains stable after revocation. OPEN and ACTIVATE share the
revocation fence for FOS and BRANCH. The served branch admission path remains TEST-only until launch approval.
Deploy prerequisite Catalogue V19–V21 before the new V22 receipt-context function; retain evidence on rollback.

### Passport grant proposal (ADR-0394)

`POST /api/v2/passport-grants` stores the configured home country on the grant and records
`DIRECT` distribution. A proposal whose `hostCountry` equals the home country is rejected with
400 before any write; the V23 CHECK enforces the same rule in the database. `CZ` is now an
accepted host, so a deployment for another home country can passport into it. The service has
no grant read route; grants are read through the `passport-grant.changed` event feed on `GET /api/v2/events`.

### Statutory product terms (ADR-0405)

A pack schema can declare `legalBinding` in its `pack.json`. The banking
`org.openbank.banking.statutory-protection` v1 schema (the CZ protected account, o.s.r. s.304c) does:
every market country must have a jurisdiction pack carrying `protected-account-link`, and while the
pack carries `protected-account-fees`, a non-zero `FEE` price component (or an unclassified
`AMOUNT`) outside cadence `USAGE` is refused with `422` at draft create, draft update and publish.
While the pack list `protected-account-credit-facilities` carries `forbidden`, `features.overdraft`
set to true is refused the same way; a debit card is allowed. Publication is refused while any
market country's pack is still in state `design`. The jurisdiction packs are bundled at build time from `openbank-libs/governance/legal-process`.

`GET /api/v2/offerings/{id}/legal-terms` (`catalog.read`) returns the read-only terms for product
studio: `bound`, the binding, and per market country the pack revision, state, manifest SHA-256,
the selected requirements and the pack parameters. An unbound offering answers `bound: false`.
The reference seeder creates `CZ_PROTECTED_ACCOUNT` (CZK, no fees) as a draft only.

`GET /api/v2/qualifying-offerings?capability=&country=[&effectiveAt=]` (`catalog.read`) returns every
offering in the market whose revision published and effective at that instant (default now) declares
the capability, each with the revision itself. `capability` and `country` are required; a missing or
malformed value answers `400`. No match answers an empty list. The endpoint never picks one: the
caller decides what zero or several mean, and account-service refuses to open in both cases. An
offering that does not declare the capability cannot affect the answer. A stored offering that does
declare it but cannot be read fails the whole request, so the list is never silently shorter.
