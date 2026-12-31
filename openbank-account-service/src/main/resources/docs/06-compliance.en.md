# Compliance

## Regulatory framework

| Regulation | Relation to this service | Implementation |
|---|---|---|
| **AMLD** (Anti-Money Laundering Directive) | Account = candidate for screening, freeze workflow for suspicious activity | freeze/unfreeze API, event `account.frozen.v1` with `reason=AML_HOLD` |
| **GDPR** | IBAN is PII, owner_party_id pseudonymized | PiiMask in logs, 10-year AML-driven retention (overrides GDPR erasure) |
| **PSD2** | Account info accessible via Open Banking | `consent-service` validates TPP access; account-service serves account info |
| **DORA** | Operational resilience | health probes, audit events, SLO, runbooks. `BootstrapVerifier` was listed here and does not exist (#8426) — secrets are held instead by ESO/OpenBao `secretKeyRef` injection (ADR-0007) |
| **NIS2** | Network & info security | mTLS via Istio, network policies, audit log |
| **CNB Decree 163/2014** | Account keeping, IBAN per ISO 13616 | `libs.domain.account.Iban` validator with mod-97 checksum |

## GDPR mapping

### Lawful basis (Art. 6)

- **Contract** (Art. 6(1)(b)) — primary: maintaining an account is necessary to perform the contract with the customer.
- **Legal obligation** (Art. 6(1)(c)) — secondary: AML, tax records, FATCA/CRS reporting.

### Data subject rights

| Right | Application |
|---|---|
| Access (Art. 15) | `GET /api/v1/accounts?partyId=...` returns the subject's data |
| Rectification (Art. 16) | typo corrections through the admin UI (audit logged) |
| Erasure (Art. 17) | **Not applicable** — AMLD 6 overrides (10 years after closure) |
| Restriction (Art. 18) | `account.status=FROZEN` with reason=GDPR_RESTRICT |
| Portability (Art. 20) | bulk export via `/api/v1/accounts/{id}/export` (CSV/JSON) |
| Object (Art. 21) | N/A (no marketing processing here) |

### Data flows out

- → **balance-service** (Kafka): `accountId`, `iban` (pseudonym pair) — same controller, intra-OpenBank.
- → **audit-service** (Kafka): full event payload incl. IBAN — same controller.
- → **kyc-service** (Kafka): `accountId`, `ownerPartyId` — KYC has its own KYC data, no IBAN.
- → **external** (PSD2 TPP via consent-service): controlled by consent, scope `accounts:read`.

No data leaves the EU/EEA region (Czech Republic primary, Ireland DR).

### Retention (Art. 5(1)(e))

| Account status | Retention after `closed_at` |
|---|---|
| ACTIVE | ongoing, no retention |
| CLOSED current account | 10 years (AMLD 6 Art. 40) |
| CLOSED with suspicious activity flag | 10 years or until AML case closure + 5 years |

## DORA mapping (Reg. (EU) 2022/2554)

| Article | Topic | Implementation |
|---|---|---|
| Art. 5 | ICT risk management | service is in the central register operations |
| Art. 6 | ICT risk management framework | dependency = openbank-libs (centralized) |
| Art. 9 | Identification | `BuildInfo` (gitCommit, buildTime, version) in `/api/v1/info` |
| Art. 10 | Detection | metrics + alerting on error rate, latency |
| Art. 11 | Response & recovery | runbook in `05-operations.md`, RTO 15 min, RPO 5 min |
| Art. 16 | Incident management | events emitted to audit-service for evidence |
| Art. 17 | Reporting | major incidents reported via audit pipeline |
| Art. 28 | Third-party risk | no third-party SaaS — all self-hosted |

## PSD2 (Reg. (EU) 2015/2366) — Open Banking

PSD2 access does NOT go directly to account-service. Flow:

```
TPP → consent-service (validate consent)
    → psd2-service (translate to internal)
    → account-service (read account info)
    → response back through chain
```

account-service sees a standard bearer token; **role `ROLE_SERVICE_PSD2`** authorises read-only access.

## AML — account-opening screening retry

Account opening sends `partyId` as sanctions-service `subjectId`, separately from the per-attempt
`account-open:<partyId>:<idempotencyKey>` replay key. Every new key causes a fresh list screen;
an old `CLEAR` is never reused for a new attempt. An unexpired analyst `WHITELISTED` decision may
permit the attempt for 90 days only when the subject attributes and current match identities are
exactly covered by that review. New uncovered hits, changed subjects and expired clearances remain
blocking. Legacy checks without `subjectId` require a fresh screen and review (#11694).

## AML — freeze workflow

```mermaid
sequenceDiagram
  participant AML as aml-service
  participant Comp as compliance ops
  participant Acc as account-service
  participant Bal as balance-service
  participant Pay as payment-services

  AML->>Comp: HIGH-RISK alert (admin UI)
  Comp->>Acc: POST /accounts/{id}/freeze<br/>{reason: AML_HOLD, expiresAt: T+30d}
  Acc->>Acc: status=FROZEN, write outbox
  Acc-->>Comp: 200 OK
  Acc->>Bal: account.frozen.v1 (via Kafka)
  Acc->>Pay: account.frozen.v1 (Kafka)

  Note over Pay: All inbound/outbound<br/>payments rejected<br/>(422 account-frozen)

  alt Cleared
    Comp->>Acc: POST /accounts/{id}/unfreeze
  else Confirmed money laundering
    Comp->>Acc: POST /accounts/{id}/close<br/>{reason: AML_CONFIRMED}
    Comp->>Audit: file SAR (Suspicious Activity Report) externally
  end
```

## Audit trail

Every mutation produces a domain event → `audit-service` persists it with a tamper-evident chain (previous event hash → next event payload). 10-year retention.

Endpoint for audit query: `audit-service /api/v1/audit/events?aggregateId=acc-...`.

## Security controls

- ✅ Input validation (Bean Validation, custom Iban checksum)
- ✅ Output encoding (Jackson, automatic)
- ✅ AuthN: Keycloak OIDC, RS256 JWT
- ✅ AuthZ: Quarkus `@RolesAllowed` + custom `AuthorizationService` per-account
- ✅ Rate limiting: `libs.web.RateLimitFilter` (100 req/min per token)
- ✅ Idempotency: required on mutations
- ✅ TLS: mTLS in-cluster (Istio), TLS termination at gateway
- ⬜ Secrets: **no `BootstrapVerifier` exists** — nothing fails startup on a dev placeholder. The property is held by `POSTGRES_PASSWORD` arriving through `secretKeyRef` from ESO/OpenBao in the deployed manifest (ADR-0007), which carries no placeholder. Configuration, not a boot-time control (#8426)
- ✅ Audit: every state change → audit-service via event
- ⚠️ Tokenisation (PCI-like for IBAN): not implemented yet, tracked as a risk in the regulatory audit

## Time-limited administrator elevation (ADR-0406)

An administrator can hold a legal role for a limited time and use it for protected-account actions.
This is off by default. Where a deployment turns it on, the service refuses to start unless that
deployment is labelled as the sandbox. ADR-0406 D5 describes the switch and the label.

- **Source of truth.** legal-process holds the elevation. For each request by a human administrator
  this service asks it for a live record for the token's `sub`, as `service-account-openbank-account`.
  Nothing is taken from a request header or a token claim.
- **Audit first.** legal-process records each elevated request in the elevation's hash chain before
  the request is handled. A refused record returns 403.
- **Fail closed.** If legal-process is unavailable at verification, no legal role is added. If it is
  unavailable when the use is recorded, the request returns 503 and is not handled.
- **Refused by role.** A request refused by `@RolesAllowed` is recorded after the refusal. If that
  write fails it is logged, because nothing was served.
- **Scope.** A READ elevation opens reads, such as protection status and the list of client documents
  (ids, kinds and times, no content). Changes, such as handing a document over, need WRITE. Erasing a
  client document is never available under an elevation; compliance or counsel does it in their own role.
- **Restricted scope.** It never applies here. legal-process ties a restricted elevation to one case and
  does not report it to this service, because the case limit cannot be enforced here. An administrator
  who holds only a restricted elevation has no legal role in this service.
- **Four eyes.** Unchanged. The person who made a request cannot approve it, elevated or not.
