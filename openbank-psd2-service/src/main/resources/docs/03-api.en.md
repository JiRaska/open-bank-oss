# API & contracts

## Base path

- **App port:** `8107` (in-cluster `http://openbank-psd2-service:8107`), management port `8085` (root-path `/q`).
- **Open Banking base path:** `/open-banking/v2`
- **Sandbox base path:** `/open-banking/sandbox/v2`
- **OpenAPI spec:** [`src/main/resources/openapi.yaml`](../openapi.yaml) (`info.version: 2.0.0`)
- **Swagger UI:** `/open-banking/docs`

> **Contract drift to reconcile (not yet formalized):** the checked-in `openapi.yaml` describes header names `X-Consent-Id` / `X-Idempotency-Key` and a local server on port `8122`, whereas the JAX-RS resources actually read `Consent-ID` / `Idempotency-Key` and the app runs on `8107`. The resource code is authoritative for runtime behavior; the OpenAPI document and resources should be brought into sync (tracked as a follow-up). The descriptions below reflect the **code**.

## Authentication & authorization

PSD2 endpoints are **not** Keycloak-gated. TPP identity and role are enforced by `EidasMtlsFilter`:

| Step | Mechanism |
|---|---|
| TPP identity | PSD2 `organizationIdentifier` (OID 2.5.4.97, `PSDCZ-CNB-…`) of the eIDAS QWAC client certificate verified in the TLS handshake; no header is read |
| Role check | `tpp-registry-service` `GET /api/v1/tpp-registry/check?tppId&role`; role = `PISP` for `/payments`, `PIISP` for confirmation of funds, otherwise `AISP` |
| Per-resource access | `consent-service` `validateConsent(consentId, tppId, scope, iban)` on every AIS read and PIS initiation |

Outcomes from the filter:

| HTTP | `tppMessages.code` | When |
|---|---|---|
| 401 | `CERTIFICATE_MISSING` | no verified client certificate with a PSD2 identifier |
| 401 | `CERTIFICATE_INVALID` | TPP not authorized for the required role |
| 503 | `SERVICE_UNAVAILABLE` | an upstream (tpp-registry, consent, account, transaction) gave no authoritative answer |

Sandbox paths skip the filter entirely.

## Idempotency

| Surface | Key source | Cache key | Store |
|---|---|---|---|
| PIS — payment initiation | `Idempotency-Key` header (required, must be non-blank) | `psd2:payment:{tppId}:{product}:{key}` | Redis, 24 h TTL |
| Consent creation | `X-Request-ID` header (required) | `psd2:consent:{tppId}:{requestId}` | Redis, 24 h TTL |

On a cache hit the original status code and body are replayed with the response header `X-Idempotency-Replayed: true`. TTL is configured by `openbank.psd2.idempotency-ttl-seconds` (default `86400`).

## Account Information Service (AIS)

```http
GET /open-banking/v2/accounts
Consent-ID: <consentId>
# TPP identity: the QWAC client certificate of the TLS connection
```

```http
GET /open-banking/v2/accounts/{accountId}/balances
Consent-ID: <consentId>
```

```http
GET /open-banking/v2/accounts/{accountId}/transactions
  ?dateFrom=2026-01-01&dateTo=2026-06-30
  &bookingStatus=BOOKED|PENDING|BOTH
  &limit=50&afterCursor=<cursor>
Consent-ID: <consentId>
```

`PSU-IP-Address` must be a literal IPv4 or IPv6 address, anything else is a `400`. A cursor works once, and the whole list has to be read within 15 minutes of its first page; entries that arrive meanwhile are not part of it.

Transactions are paged; when more results exist the response carries `_links.next.href = "?afterCursor=…"`. The booking status defaults to `BOOKED` and `limit` defaults to `50`. Each AIS call first validates consent for the matching scope (`ACCOUNTS_READ` / `BALANCES_READ` / `TRANSACTIONS_READ`); failure ⇒ `ConsentUnauthorizedException` → `401 CONSENT_INVALID`.

## Consent lifecycle

```http
POST /open-banking/v2/consents
X-Request-ID: <uuid>            # required
TPP-Redirect-URI: <uri>         # optional

{ "access": { "accounts": [...], "balances": [...], "transactions": [...] },
  "recurringIndicator": true, "validUntil": "2026-09-01",
  "frequencyPerDay": 4, "combinedServiceIndicator": false }
```

```http
201 Created
Location: /open-banking/v2/consents/{consentId}
{ "consentId": "...", "consentStatus": "RECEIVED", "access": {...},
  "links": { "self": "...", "status": ".../status",
             "scaStatus": ".../authorisations/{authorisationId}" } }
```

The name shown to the PSU is the organisation from the TPP certificate; a `TPP-Name` header is ignored. `scaStatus` leads to the authorisation the PSU decides on their own device.

- A TPP may ask one PSU to approve at most three times for one consent and ten times over all consents in 24 hours (`429 ACCESS_EXCEEDED`). At most 20 accounts can be named, and only recurring access (`recurringIndicator: true`) is granted.
- Requested `validUntil` is capped to **90 days** from now.
- `access` is translated into internal scopes (`ACCOUNTS_READ`, `BALANCES_READ`, `TRANSACTIONS_READ`, plus ČOBS extensions `STANDING_ORDERS_READ`, `DIRECT_DEBITS_READ`).
- `GET /open-banking/v2/consents/{id}` and `GET .../{id}/status` return the consent / its status; `DELETE .../{id}` revokes it (`204 No Content`).
- Consent status is mapped from internal states: `ACTIVE→VALID`, `PENDING_SCA→RECEIVED`, `REVOKED→REVOKED_BY_PSU`, `EXPIRED→EXPIRED`, `REJECTED→REJECTED`.

## Payment Initiation Service (PIS)

```http
POST /open-banking/v2/payments/sepa-credit-transfers
POST /open-banking/v2/payments/instant-sepa-credit-transfers
POST /open-banking/v2/payments/domestic-cz
POST /open-banking/v2/payments/sipo
Consent-ID: <consentId>
Idempotency-Key: <uuid>         # required
```

Request body varies by product:

| Product | Body model | Notable fields |
|---|---|---|
| SEPA / instant SEPA | `PaymentInitiation` | `debtorAccount.iban`, `creditorAccount.iban`, `creditorName`, `instructedAmount {currency, amount}`, `endToEndIdentification`, `remittanceInformationUnstructured` |
| Domestic CZ | `DomesticCzPayment` | adds `variableSymbol` / `specificSymbol` / `constantSymbol` (joined as remittance) |
| SIPO | `SipoPayment` | refused: no payment rail |

```http
201 Created
{ "paymentId": "...", "transactionStatus": "RCVD", "scaStatus": "received",
  "links": { "self": "...", "status": ".../status" } }
```

1. psd2 checks the request, the debtor account and the payer, freezes the payment in `payment_initiation`, asks the PSU through `sca-service` and answers `RCVD`. `Consent-ID` is optional; a consent that is named must allow the payment. One request id is one payment, also after the cache is lost.
2. The PSU approves the exact amount and payee in the bank's app. The approval is spent once.
3. A status read, or the sweep every 30 seconds, sends the approved payment to its payment service under one idempotency key. `transactionStatus` then comes from that service. While the result is not known the answer is `503`, never `ACSC`.

An approved payment is sent for one hour after the approval. Later it is only looked up: one the payment service holds reports its real status, one it does not hold ends as `RJCT`. `creditorAgent` is refused with `400 FORMAT_ERROR`. The SEPA products have their own switch and answer `503` while it is off.

A refused or expired approval ends as `RJCT`. SIPO has no payment rail and answers `400 PRODUCT_INVALID`.

For `domestic-cz`, both the bespoke and Berlin PIS endpoints accept CZK only. A different currency returns `400 FORMAT_ERROR` before reserving `Idempotency-Key` / `X-Request-ID` or checking consent, so a corrected request can reuse the key. Missing TPP credentials return `401` before payment initiation.

```http
GET /open-banking/v2/payments/{product}/{paymentId}/status
# product ∈ sepa-credit-transfers | instant-sepa-credit-transfers | domestic-cz | sipo
→ 200 { "transactionStatus": "RCVD|PDNG|ACTC|ACSC|RJCT|CANC" }
```

An unknown `product` value ⇒ `404`.

`transactionStatus` (ISO 20022) values: `RCVD` (received), `PDNG` (pending), `ACTC` (accepted technical validation), `ACSC` (accepted settlement completed), `RJCT` (rejected), `CANC` (cancelled).

## Confirmation of funds

`POST /v1/funds-confirmations` with a `Consent-ID` answers `{ "fundsAvailable": true|false }` for one account and amount. It needs the role `PIISP` and its own consent, created at `POST /v2/consents/confirmation-of-funds` and approved by the PSU in the bank's app. That consent opens no account information. Nothing is reserved. The questions of one consent are limited in 24 hours: by default 30, and three times "no" to a smaller amount than before. After that the answer is `429` for any amount. The answer uses the available balance and does not count an arranged overdraft.

## Sandbox

`/open-banking/sandbox/v2/{accounts,…/balances,…/transactions,consents,payments/{product}}` and `…/health` return deterministic fixtures (e.g. account `CZ6508000000192000145399`, balance `50000.00 CZK`) and bypass TPP authentication. Used by TPP developers during onboarding.

## Error model

Errors use the Open Banking / Berlin-Group `tppMessages` envelope (not the generic `openbank-libs` `ApiError`):

```json
{ "tppMessages": [ { "category": "ERROR", "code": "CONSENT_INVALID", "text": "..." } ] }
```

| HTTP | code | When (exception) |
|---|---|---|
| 400 | `FORMAT_ERROR` | `IllegalArgumentException` (e.g. blank required header) |
| 400 | `PRODUCT_INVALID` | `InvalidPaymentProductException` |
| 401 | `CERTIFICATE_MISSING` | no TPP identity (filter) |
| 401 | `CERTIFICATE_INVALID` | `TppNotAuthorizedException` / role rejected |
| 401 | `CONSENT_INVALID` | `ConsentUnauthorizedException` |
| 401 | `CONSENT_EXPIRED` | `ConsentExpiredException` |
| 429 | `ACCESS_EXCEEDED` | more than four AIS reads of one resource in 24 hours without `PSU-IP-Address`, or more than 100 with it |
| 404 | `CONSENT_UNKNOWN` | `ConsentNotFoundException` |
| 404 | — | unknown payment product on status lookup |
| 503 | `SERVICE_UNAVAILABLE` | tpp-registry circuit open / unreachable |

## Versioning

- **API version in the path** — `/open-banking/v2/...`. The OpenAPI `info.version` is `2.0.0`.
- **Event version in the topic** — `openbank.psd2.payment.events` (additive evolution; breaking change ⇒ new topic).
- The two version axes (release `version.txt` vs API `openapi.yaml:info.version`) are independent (ADR-0048).

## Payment symbols (#16748)

`variableSymbol` and `specificSymbol` must be 1-10 ASCII digits and `constantSymbol` 1-4 (libs-domain `CzechPaymentSymbol`; KS matches the domestic-payment column); a blank value counts as absent. Anything else is refused with 400 before the request goes further.
For `DOMESTIC_CZ` and `SIPO` the check runs before consent is validated.
