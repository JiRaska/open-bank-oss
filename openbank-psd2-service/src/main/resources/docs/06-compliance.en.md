# Compliance

> **Money-path status:** `openbank-psd2-service` is **not** listed in `rules.yaml: money_path_services`. The money path runs through `consent-service`, `transaction-service` and the payment executors (`sepa-payment`, `sepa-instant`, `domestic-payment`), `clearing-service` and `ledger-service` — which this facade *delegates to*. PSD2 is the regulated **access channel** in front of them; its threat surface is significant (it is internet-facing and initiates payments), so it is treated with money-path-adjacent rigor even though it carries no `money-path` label and persists no value.

## Regulatory framework

| Regulation | Relation to this service | Implementation |
|---|---|---|
| **PSD2** (Dir. (EU) 2015/2366) + RTS on SCA/CSC | This **is** the PSD2 surface — AIS, PIS, consent lifecycle for TPPs | `/open-banking/v2` AIS/PIS/consents; eIDAS QWAC TPP auth; AISP/PISP role check via tpp-registry; consent-gated reads/initiations |
| **ČOBS** (Czech Open Banking Standard) | Local Open Banking flavour | `DOMESTIC_CZ` + `SIPO` products; variable/specific/constant symbols; standing-orders / direct-debits consent extensions; TPP webhook events |
| **eIDAS** (Reg. (EU) 910/2014) | TPP identification via QWAC certificates | `EidasMtlsFilter` takes the identity from the client certificate the TLS listener verified |
| **GDPR** | IBANs and PSU data transit the channel; third-party payment orders are stored | PII masked in logs (`****<last4>` for IBANs); names and IBANs at rest only in `payment_initiation`, kept 5 years, see [GDPR mapping](#gdpr-mapping); rights to account and consent data served by owning services |
| **AMLD** | Payment initiation feeds AML/sanctions screening downstream | screening runs in the executor/clearing path, not here; events emitted for audit |
| **DORA** (Reg. (EU) 2022/2554) | Operational resilience of a critical access channel | circuit breakers / retries / fallbacks, health probes, metrics, audit events, SLO, runbooks |
| **NIS2** | Network & info security | mTLS in-cluster, strict security response headers, restricted CORS, audit log |

## PSD2 specifics

### TPP authorization (Art. 30, RTS Art. 34)

TPP identity comes from an eIDAS QWAC certificate (`organizationIdentifier`) verified by this service's TLS listener, never from a header; the role (`AISP` for AIS/consents, `PISP` for payments) is verified against `tpp-registry-service` before any business logic runs. No identity ⇒ `401 CERTIFICATE_MISSING`; not authorized ⇒ `401 CERTIFICATE_INVALID` (including a registry HTTP 403 whose body is a well-formed `authorized:false` denial for the same TPP, which is a business denial and not an outage); registry down, timing out, circuit-open, or answering anything else (401, 404, malformed 403) ⇒ `503` (fail closed).

### Consent (Art. 64–67)

Every AIS read and PIS initiation calls `consent-service.validateConsent(consentId, tppId, scope, iban)`. The **fallback denies access** (`false`) when consent-service is unavailable — the channel fails closed. Consent `validUntil` is capped to 90 days at creation; `frequencyPerDay` and `recurringIndicator` are carried through. ČOBS access extensions map to `STANDING_ORDERS_READ` / `DIRECT_DEBITS_READ` scopes.

### SCA (RTS Art. 4, ADR-0021)

Strong Customer Authentication is **not performed here**. The facade surfaces SCA links (`startAuthorisation`, `scaStatus`); the decoupled device-approval SCA flow (no auto-approve) lives in `sca-service` — see [ADR 0021](../../../../docs/adr/0021-sca-decoupled-device-approval-no-auto-approve.md).

### Payment initiation (PIS, Art. 66)

Supported products: SEPA credit transfer, instant SEPA and Czech domestic. The PSU approves each payment (exact amount and payee) in the bank's app before it is sent. An unknown result is a `503`, never a success. The payment is stored under the TPP's request id, so a retry cannot pay twice.

## GDPR mapping

### Controller / processor

For the PSD2 access channel OpenBank is the **controller** of the underlying data; this service acts as a **pass-through** — it persists personal data only in the payment orders of third parties. Other personal data only transits in flight, under an explicit PSU consent.

### Lawful basis (Art. 6)

- **Consent / contract** (Art. 6(1)(a)/(b)) — PSD2 access is exercised under the PSU's explicit consent and the underlying account contract.
- **Legal obligation** (Art. 6(1)(c)) — PSD2 itself mandates the access channel for licensed TPPs.

### Data subject rights

| Right | Where served |
|---|---|
| Access (Art. 15) | owning services (`account-service`, `consent-service`, `party-service`) |
| Rectification (Art. 16) | owning services |
| Erasure (Art. 17) | owning services; AMLD overrides where applicable |
| Restriction (Art. 18) | consent revocation (`DELETE /open-banking/v2/consents/{id}`) stops TPP access |
| Portability (Art. 20) | owning services; payment orders: see below |

### Stored payment orders

`payment_initiation` keeps the payer's name, party id and account, the payee's name and IBAN, the amount and the message of each third-party payment for 5 years, as evidence of what the PSU approved. The [retention job](./05-operations.md#retention-job) deletes final orders after that time; it is off by default. This service has no interface for data-subject requests about stored orders yet.

**Both are preconditions for switching payment initiation on: automated deletion after the retention period, and a way to answer access and erasure requests about stored orders** (`OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED`, off by default). While the switch is off, no new order is stored.

### Data flows

- → **tpp-registry-service** (REST): `tppId`, role — TPP authorization.
- → **consent-service** (REST): `consentId`, `tppId`, scope, IBAN — consent validate / lifecycle.
- → **account-service** (REST): `partyId`, `accountId` — AIS reads (accounts/balances/transactions returned in flight).
- → **transaction-service** (REST): `accountId` — AIS transaction reads.
- → **party-service** (REST): `partyId` — the payer's name for a payment.
- → **sca-service** (REST): `partyId`, creditor IBAN and name, amount — the PSU's approval.
- → **domestic-payment, sepa-payment, sepa-instant** (REST): payer and payee name and account, amount, remittance — the approved payment.
- → **Kafka** `openbank.psd2.payment.events` (outbox): steps of third-party payments (`PSD2_PAYMENT_*`) for audit-service.

No data leaves the EU/EEA region. The external boundary is the TPP, reached only after eIDAS authentication and consent validation.

## DORA mapping (Reg. (EU) 2022/2554)

| Article | Topic | Implementation |
|---|---|---|
| Art. 5/6 | ICT risk management | centralized dependency on `openbank-libs`; in the operations register |
| Art. 9 | Protection & prevention | strict security headers, restricted CORS, mTLS in-cluster, fail-closed consent |
| Art. 10 | Detection | Prometheus metrics, OpenTelemetry traces, alerting on error rate / latency / circuit state |
| Art. 11 | Response & recovery | circuit breakers + retries + fallbacks isolate downstream faults; runbooks in [05 — Operations](./05-operations.md) |
| Art. 16/17 | Incident management & reporting | outbox events to the audit pipeline for evidence |
| Art. 28 | Third-party risk | TPPs vetted via tpp-registry; no third-party SaaS in the request path (all self-hosted) |

## Security controls

- ✅ TPP authN: eIDAS QWAC (verified client certificate), role-checked via tpp-registry (`EidasMtlsFilter`).
- ✅ AuthZ per resource: consent validation on every AIS read / PIS initiation; **fail closed** on consent-service outage.
- ✅ Idempotency: required on PIS and consent creation, Redis-backed, replay-safe.
- ✅ Resilience: MicroProfile Fault Tolerance (timeout / retry / circuit breaker / bulkhead / fallback) on every outbound call.
- ✅ Security response headers: CSP, HSTS, `X-Frame-Options: DENY`, `X-Content-Type-Options`, `Referrer-Policy`, `Permissions-Policy`.
- ✅ PII minimisation: IBANs masked in logs; payee and payer names are kept only with a third-party payment.
- ✅ Audit: notifications emitted via the outbox → Kafka for the audit pipeline.
- ✅ TLS: mTLS in-cluster; QWAC terminated at the gateway.
- ⚠️ The bank does not yet enforce the RTS Art. 10 limits on transaction history (90 days without a new SCA).
- ⚠️ **OpenAPI ↔ code drift:** header names and the server port differ between `openapi.yaml` and the resources (see [03 — API](./03-api.md)); reconcile before publishing the contract to TPPs.
