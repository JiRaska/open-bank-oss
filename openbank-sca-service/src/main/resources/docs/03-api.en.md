# API

REST contract under the base path `/api/v1/sca`. The URL major version (`v1`) maps to `openbank.api.version = "1"` (ADR-0048). `X-API-Version` / `X-Service-Version` headers and `/api/v1/info` are served by `openbank-libs`.

> **Contract note:** an `openapi.yaml` is present in the service but is **stale** relative to the implementation (it lists a different dev port, different challenge-type/purpose enums, and slightly different request bodies). The authoritative contract below is taken from the actual `ScaResource` and domain code; the `openapi.yaml` should be regenerated to match (tracked as a follow-up). Where the two disagree, the code wins.

## Endpoints

| Method | Path | Auth (`@Authorize`) | Purpose |
|---|---|---|---|
| `POST` | `/api/v1/sca/challenges` | — (authenticated) | Initiate an SCA challenge |
| `POST` | `/api/v1/sca/challenges/{id}/verify` | `scaChallenge.verify` | Verify (OTP) or poll decoupled status |
| `GET` | `/api/v1/sca/challenges/{id}` | — (authenticated) | Get challenge status |
| `POST` | `/api/v1/sca/parties/{partyId}/devices` | `device.enroll` | Enrol a device credential |
| `GET` | `/api/v1/sca/parties/{partyId}/devices` | `device.list` | List a party's enrolled devices |
| `POST` | `/api/v1/sca/challenges/{id}/decision` | `scaChallenge.decide` | Record out-of-band device approval/denial |

`@Authorize` is evaluated against the OPA sidecar (ADR-0034, advisory by default — `authz.enforce=false`). The `parties/{partyId}/devices` endpoints additionally enforce ownership in code: a principal whose name is a UUID (a party, not an operator) may only act on its **own** `partyId`; `ROLE_OPERATOR` / `ROLE_ADMIN` may act on behalf of a party.

## Initiate — `POST /api/v1/sca/challenges`

Request:
```json
{
  "partyId": "uuid",
  "purpose": "PAYMENT_INITIATION | CONSENT_GRANT | LOGIN | AGENT_ACTION | SENSITIVE_DATA_ACCESS",
  "preferredMethod": "PUSH_NOTIFICATION | TOTP | BIOMETRIC",
  "dynamicLinkingData": {
    "amount": "100.00", "currency": "EUR",
    "creditorIban": "…", "creditorName": "…", "reference": "…"
  },
  "redirectUrl": "https://…"
}
```
`preferredMethod`, `dynamicLinkingData`, `redirectUrl` are optional (method defaults to `PUSH_NOTIFICATION`). Response `201` with the challenge body (below). TTL is 300 s.

A challenge carries only the linking fields its purpose signs, otherwise the answer is `400`: `approvalRequestId` and `payloadSha256` belong to `APPROVAL` and `MCP_CLIENT_CONNECT` (a `CONSENT_GRANT` may repeat its `reference` as `approvalRequestId`), and an `APPROVAL` carries no document or card field. A payment `APPROVAL` names `amount`, `currency` and `creditorIban` together. `amount` has at most 30 characters; for a payment `APPROVAL` at most 18 integer and two fractional digits. An `APPROVAL` is stored, listed and signed in one form: the amount as a plain decimal with exactly two fractional digits in every currency (`1284` is `1284.00`), currency and IBAN in upper case without spaces, the hash in lower case. Every other purpose signs the text as it was sent. Test vectors for signers: `openbank-contracts/openbank-sca-service/approval-linking-vectors.json`.

When an operation names a creditor, the challenge must have signed the same creditor. A challenge that signed no linking data is spent only on an operation that states none; only `reference` may be stated in addition.

`linking` in the challenge body states what the device signed: `amount`, `currency`, `creditorIban`, `approvalRequestId` and `payloadSha256`. It is `null` when the challenge links nothing.

### Idempotency
Send `Idempotency-Key` (preferred) or `X-Request-ID`. A replay returns the cached `201` body with header `X-Idempotency-Replayed: true`. The REST cache key is `sca:initiate:{partyId}:{key}` (Redis, 300 s). Independently, the use case derives an idempotency key from the full command (party + purpose + method + dynamic-linking fields + redirectUrl) and returns the same challenge for identical re-initiations.

## Verify — `POST /api/v1/sca/challenges/{id}/verify`

Request: `{ "partyId": "uuid", "otp": "123456" }` (`otp` required for TOTP).
- **OTP methods**: a correct OTP ⇒ `COMPLETED`; a wrong OTP increments `attemptCount` and, once `maxAttempts` (3) is reached, the challenge becomes `FAILED` and the call returns `401`.
- **Decoupled methods (PUSH/BIOMETRIC)**: returns the current challenge. `COMPLETED` only if the enrolled device already posted an APPROVED decision; a DENIED one makes it `FAILED` at once (`401` here, `400` with `VALIDATION_ERROR` on consume); otherwise it stays `PENDING` (no attempt consumed) — never auto-approved (ADR-0021).

## Get — `GET /api/v1/sca/challenges/{id}`

Response `200` with the challenge body, `404` if unknown.

## Enrol device — `POST /api/v1/sca/parties/{partyId}/devices`

Request:
```json
{ "credentialId": "stable-credential-id",
  "publicKey": "<base64 X.509 SubjectPublicKeyInfo>",
  "algorithm": "ES256 | ED25519" }
```
Response `201` with the enrolled-device body. Emits a `DEVICE_ENROLLED` outbox event.

## Record decision — `POST /api/v1/sca/challenges/{id}/decision`

Authenticated as the enrolled device/party (a *different* principal from the verify caller).
```json
{ "credentialId": "…", "decision": "APPROVED | DENIED",
  "signature": "<base64 signature over the dynamic-linking payload>" }
```
The service verifies the signature against the device public key over `id | decision | amount | currency | creditorIban | reference` (RTS Art. 5 dynamic linking) before recording it. A decision is **write-once** (a second call is rejected so a DENIED cannot be overwritten with APPROVED).

A `CONSENT_GRANT` that a third party asked for (`approvalRequestId` starts with `psd2-`) is signed, approved or denied, as `id | decision | CONSENT_GRANT | approvalRequestId | ` with an empty last segment. Fixed vectors: `openbank-contracts/openbank-sca-service/approval-linking-vectors.json`.

A `DEVICE_REVOCATION` challenge is signed as `id | decision | DEVICE_REVOCATION | deviceId`.

## Revoke device — `DELETE /api/v1/sca/parties/{partyId}/devices/{deviceId}`

customer-edge, relaying a customer's request, sends `X-SCA-Challenge-Id` with the `DEVICE_REVOCATION` challenge that customer approved for this device. For staff the header is ignored. Customer tokens and all other machine identities are refused (`403`). `204` on success and for an already revoked device (the challenge then stays unspent). Refusals: `400` header missing or malformed, or challenge not approved (`SCA_CHALLENGE_PENDING` while undecided); `404` unknown or foreign device or challenge; `409` challenge already used or approved for something else; `422` expired.

## Response bodies

**ScaChallengeResponse**: `id`, `partyId`, `purpose`, `method`, `status` (PENDING/COMPLETED/FAILED/EXPIRED/CANCELLED), `expiresAt`, `completedAt`, `attemptCount`, `maxAttempts`.

**EnrolledDeviceResponse**: `id`, `partyId`, `credentialId`, `algorithm`, `enrolledAt`.

## Error model

Errors use the shared `ApiError` (libs): `{ traceId, status, code, message }`.

| Domain condition | HTTP | `code` |
|---|---|---|
| Challenge / device not found | `404` | `NOT_FOUND` |
| Challenge expired | `422` | `VALIDATION_ERROR` |
| Max attempts exceeded | `429` | `VALIDATION_ERROR` |
| OTP verification failed (terminal) | `401` | `UNAUTHORIZED` |
| Challenge not awaiting a decision / decision exists | `409` | `VALIDATION_ERROR` |
| Device does not belong to challenge party | `403` | `FORBIDDEN` |
| Invalid device assertion (bad signature) | `401` | `UNAUTHORIZED` |
| Caller acting on another party's devices | `403` | `FORBIDDEN` |

## Versioning

API changes follow the OpenAPI-diff (`oasdiff`) classification, independent of the release version (ADR-0048). The release version lives in `version.txt` (currently `0.4.0`); the API-contract version lives in `openapi.yaml:info.version` and must be brought back in sync with the code as part of the contract-regeneration follow-up.


## Operator approvals (four-eyes)

`GET /api/v1/sca/approvals` and `GET /api/v1/sca/approvals/{id}` (operator/admin) return each approval with `decidedAt` and a `summary` of what it binds, rendered by `ScaApprovalSummaryRenderer` when the approval is created and stored with it: for `device.enroll` the credential handle, algorithm and the first 8 hex of the public key SHA-256 (never the key); for `device.revoke` the device and credential handles, algorithm and enrolment date; for `scaChallenge.consume` the purpose, amount, currency and the creditor masked to its last 4 characters. The summary is informational; the request fingerprint decides which retry an approval unlocks.

### Statutory delegation approval

The named Delegation service consumes an APPROVAL challenge in the
`delegation-statutory-(issue|accept):<operation-id>` namespace. The stored device approval must
match the human signer, company, exact operation identifier and frozen payload hash. Repeating the
identical scoped consume can read its persisted receipt after an interrupted response. General
consumers cannot spend these receipts. The statutory operation screen presents the terms and starts
the device approval, so these challenges stay out of the generic pending SCA inbox.

## MCP connect receipt

Delegation can retrieve the receipt for an already consumed customer MCP connection
challenge over the private authenticated SCA endpoint. The receipt binds the customer,
purpose, approval request and context digest to the consumed challenge. The lookup
does not create or consume a challenge.
