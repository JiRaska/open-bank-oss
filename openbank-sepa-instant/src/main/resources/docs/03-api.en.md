# API

REST contract for `openbank-sepa-instant`. The formal contract lives in [`openapi.yaml`](../openapi.yaml) (`info.version 1.1.0`, OpenAPI 3.1.0). The URL major version is `/api/v{N}` with `openbank.api.version = "1"` (ADR-0048). Swagger UI is served at `/api/docs`.

> Note: the source `openapi.yaml` and the deployed `SctInstResource` have minor drift (see the "Drift" note at the bottom). The endpoints below are documented from the **actual resource code**, which is authoritative for behaviour.

## Base path

`/api/v1/sepa-instant`

## Endpoints

### `POST /api/v1/sepa-instant` — Submit a payment

Submits an SCT Inst payment. Synchronously screens debtor and creditor names (ADR-0032) before releasing.

- **Headers:** `Idempotency-Key` (optional; falls back to the body `idempotencyKey` field).
- **Request body** (`SubmitSctInstRequest`):

  | Field | Type | Notes |
  |---|---|---|
  | `idempotencyKey` | string | required (header or body) |
  | `debtorAccountId` | uuid | required |
  | `debtorIban` | string | required |
  | `debtorName` | string | required — screened |
  | `creditorIban` | string | required |
  | `creditorName` | string | required — screened |
  | `creditorBic` | string? | optional |
  | `amount` | number | required |
  | `currency` | string | default `EUR` |
  | `remittanceInfo` | string? | optional |
  | `endToEndId` | string | required |

- **Response:** `201 Created` with `SctInstPaymentResponse`. The `status` reflects the screening outcome: `PROCESSING` (CLEAR), `PENDING` (REVIEW / screening outage / scheme hold), or `REJECTED` (BLOCK / sanctions hit). When scheme submission is on, the payment is stored and claimed before the pacs.008 leaves. A pending pacs.002 (`RCVD`/`ACSP`) stays `PENDING`.

### `GET /api/v1/sepa-instant` — List all payments

Returns all payments as `SctInstPaymentResponse[]`. `200 OK`.

### `GET /api/v1/sepa-instant/{paymentId}` — Get by id

`paymentId` is a UUID. `200 OK` with `SctInstPaymentResponse`, or `404` if not found.

### `GET /api/v1/sepa-instant/debtor/{debtorAccountId}` — List by debtor

Query params: `page` (default `0`), `size` (default `20`). Returns `SctInstPaymentResponse[]`. `200 OK`.

## Agent read contract

The agent-service consumer contract covers the list, get-by-ID, and debtor-list reads above, including the `404` response for an unknown payment ID. Provider verification seeds one settled payment and replays the contract against the running service; it does not change the production API.

### `POST /api/v1/sepa-instant/{paymentId}/recall` — Recall

Recalls a **SETTLED** payment. Protected by `@Authorize(action = "sctInstPayment.recall", resource = "#paymentId")` (ADR-0034 OPA).

- **Request body** (`RecallRequest`): `{ "reason": "FRAUD" | "DUPLICATE" | "WRONG_AMOUNT" | "WRONG_BENEFICIARY" }`.
- **Response:** `200 OK` with the updated `SctInstPaymentResponse` (`status = RECALLED`), emits `SctInstPaymentRecalled`.
- **Errors:** `400` if the payment is not in `SETTLED` state; `404` if not found.

## Response shape — `SctInstPaymentResponse`

| Field | Type |
|---|---|
| `paymentId` | uuid |
| `status` | string (`PENDING`/`PROCESSING`/`SETTLED`/`REJECTED`/`TIMEOUT`/`RECALLED`) |
| `debtorIban` | string |
| `creditorIban` | string |
| `amount` | number |
| `currency` | string |
| `endToEndId` | string |
| `executionTimeoutAt` | date-time? |
| `settledAt` | date-time? |
| `createdAt` | date-time |
| `schemeDispatchedAt` | date-time? |

## Idempotency

The `Idempotency-Key` (header, or `idempotencyKey` in the body) is enforced by a **unique constraint** on `sct_inst_payments.idempotency_key`. The row is inserted before the scheme call, so two concurrent submits cannot both send. On a repeat submit with the same key, the service returns the already-persisted payment — no second screening, no duplicate event — unless the previous scheme attempt proved that nothing was sent, the claim was cleared, and the instant time limit has not passed. In that case the same payment id is submitted again. A payment whose `schemeDispatchedAt` is set is never submitted again.

## Error model

Errors are returned as a small JSON object via the exception mappers:

```json
{ "error": "Only SETTLED payments can be recalled" }
```

- `404 Not Found` — unknown `paymentId` (`NotFoundMapper`).
- `400 Bad Request` — invalid state transition, e.g. recalling a non-settled payment (`BadRequestMapper`).
- `400 Bad Request` on submit — the `amount` + `currency` pair cannot be a kernel `Money` (#11912). It is
  refused at the boundary, before any screening, row, event or downstream call, and the Idempotency-Key stays
  free. The body is the platform RFC 9457 `ProblemDetail` with a `violations[]` entry naming the field:
  - `AMOUNT_SCALE_EXCEEDED` — the amount has more decimals than the currency allows (e.g. `1.005 EUR`);
  - `CURRENCY_UNSUPPORTED` — not an ISO 4217 code with a minor unit (e.g. `XYZ`, `XAU`, blank);
  - `VALIDATION_ERROR` — the amount is out of range (more than 19 integer digits).
- `400 Bad Request` on submit, code `CURRENCY_NOT_ALLOWED` (#11913) — the currency is a valid ISO 4217 code but
  not `EUR`. SCT Inst is a euro-only scheme (ISO 20022 equivalent reason: `AM03` NotAllowedCurrency), so `USD`,
  `CZK`, `GBP` and every other non-EUR currency are refused at the same boundary, after the `Money` check and
  before screening, persistence, idempotency, events or the pacs.008. The `violations[]` entry names `currency`;
  the rejected value is not echoed.
  A lower-case or padded currency (`eur`, `" EUR "`) is normalised to `EUR`. Amounts are returned and emitted at
  the currency's scale (`10.50`, not `10.500000`).

(The `openapi.yaml` declares an `ApiError { code, message }` schema; the deployed mappers emit `{ error }`. Treat the resource behaviour as authoritative.)

## Versioning

- **URL/API contract version:** `/api/v1`, `openapi.yaml info.version = 1.1.0` (API-contract axis, ADR-0048).
- **Release version:** `version.txt = 0.2.0` (independent release axis, owned by release-please).
- `X-API-Version` / `X-Service-Version` headers and `/api/v1/info` are served by `openbank-libs`.

## Drift note

The checked-in `openapi.yaml` lists the submit body without `idempotencyKey`/`debtorIban`/`debtorName`, uses a different status enum (`SUBMITTED/ACCEPTED/SETTLED/REJECTED/RECALLED`), declares the debtor-list pagination as `limit`/`offset`, and a local server port `8111`. The running service uses `page`/`size`, the `PENDING/PROCESSING/SETTLED/REJECTED/TIMEOUT/RECALLED` enum, and port `8127`. Reconciling the contract to the implementation is a TBD follow-up.

## Third-party payments (#15016)

psd2-service (`service-account-openbank-psd2`, `ROLE_API`) creates payments for a PSU who approved them at a third
party, and reads those payments back. No other `ROLE_API` caller gains these rights.

- Its `Idempotency-Key` is always `psd2-payment:<uuid>`. Every other caller is refused that prefix with 403.
- `GET /api/v1/sepa-instant/{paymentId}` answers 404 for a payment created under any other key.
- `GET /api/v1/sepa-instant/third-party/{initiationId}` answers `FOUND` with the payment id, or `UNKNOWN`. `UNKNOWN` is not
  final: a submission still running can commit afterwards, so the caller repeats with the same key or waits.

psd2-service checks account ownership and standing and the PSU's approval before it calls, and refuses accounts not owned by an individual. Customer payment limits have to be applied to these payments before the client is enabled.
