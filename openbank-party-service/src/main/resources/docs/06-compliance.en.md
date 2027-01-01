# Compliance

party-service holds customer identity (PII) and the KYC/AML lifecycle, so it is in scope for GDPR, AML, and the operational-resilience regimes — even though it is **not** a money-path service (no funds move through it).

## Regulatory framework

| Regulation | Relation to this service | Implementation |
|---|---|---|
| **GDPR** (Reg. (EU) 2016/679) | Holds the canonical PII record of every customer | Right-to-erasure endpoint (`DELETE /parties/{id}` → anonymise + tombstone), data-minimisation (tax id moving from plaintext to encrypted storage, see Data minimisation; identifiers never searchable by prefix), explicit consent fields (`gdpr_consent_at/version`), retention windows |
| **AMLD** (4/5/6 AML Directives) | Records KYC + AML outcomes, PEP, risk rating; drives activation gate | `kyc_status`/`aml_status`, two-key activation gate (in code, no ADR), `pep_flag`, `risk_rating`, `next_review_due`, sanctions-check metadata; column COMMENTs cite the articles |
| **PSD2** (Reg. (EU) 2015/2366) | Identity backing account/consent flows | party is read-only resolved by `account-service`; no direct TPP access |
| **FATCA / CRS** | Tax-residence reporting | `fatca_status`, `crs_status` columns on the party |
| **DORA** (Reg. (EU) 2022/2554) | Operational resilience | health probes, fault-tolerant outbox (circuit breaker/retry/bulkhead/timeout), poison-pill-safe consumer, audit events, SLO, runbooks |
| **NIS2** | Network & info security | OIDC, security response headers (CSP/HSTS/…), in-cluster mTLS, rate limiting |
| **CNB / ČNB customer due-diligence** | Customer record-keeping | onboarding channel/agent capture, risk rating, periodic review dates |

## GDPR mapping

### Lawful basis (Art. 6)

- **Contract** (Art. 6(1)(b)) — maintaining the party record is necessary to perform the banking contract.
- **Legal obligation** (Art. 6(1)(c)) — AML CDD, FATCA/CRS, tax record-keeping.
- **Consent** (Art. 6(1)(a)) — `marketing_consent` only; recorded with `gdpr_consent_at/version`.

### Data subject rights

| Right | Application |
|---|---|
| Access (Art. 15) | `GET /api/v1/parties/{id}/gdpr-export` returns the subject's own data, section by section from an allowlist. Authorised staff read the complete record on `/gdpr-export/full` with a purpose, a case reference and the approval of a second administrator or DPO on `/full-record-approvals` (audited as `PARTY_FULL_RECORD_EXPORTED`); both staff accounts need a verified person in their token. The decision stores the approver's person and deciding role; the read requires both, and a person other than the requester |
| Rectification (Art. 16) | `PATCH /api/v1/parties/{id}` (audit-logged via event) |
| Erasure (Art. 17) | `DELETE /api/v1/parties/{id}` — refused while an account, credit, a protected-account request or a legal hold is open. Clears the direct identifiers, keeps the KYC and AML facts as `RETAINED_PENDING_DECISION`, keeps a non-correlatable tombstone email, sets `status=CLOSED`, emits `PARTY_ERASED`. Data that arrives later for the erased party is refused with 409. Each service reports what it erased or kept; `GET /api/v1/parties/{id}/erasure` shows the answers and the services that have not answered. Services without a consumer are listed in `erasure-handling.yaml` as `not-handled` (#15755) and named in the answer under `notCovered` |
| Restriction (Art. 18) | `status=SUSPENDED` |
| Portability (Art. 20) | `GET /api/v1/parties/{id}/gdpr-portability-export` (ADR-0204); party and document fields come from the same allowlist; accounts, transactions or cards that could not be read are null and named in `missingSections`; `limitNotice` is set when the export holds 50 accounts or 200 transactions of one account, the most it can hold |
| Object (Art. 21) | `marketing_consent=false` |

### Data minimisation

- **`parties.tax_id` holds the identifier the customer or operator supplied, and for a Czech natural person that is the birth number (rodné číslo).** What is stored depends on `openbank.party.tax-id.storage-mode` (#16898):
  - `plaintext` (default): the clear value, as it has been since the service exists.
  - `dual`: the clear value and a ciphertext (OpenBao Transit, bound to the party id), plus a keyed blind index. Used while the backfill seals older rows.
  - `encrypted`: new rows get the ciphertext and the index only. Older rows keep their clear value until the later contract migration removes it.
- The only read that returns the clear value is the Art. 15 export. Events, staff views, the Art. 20 export, logs and the analytics feed do not carry it.
- When a birth-number pepper is configured, party-service also stores the birth number's blind index (`rc_blind_index`) for de-duplication. Without the pepper there is no index and no de-duplication.
- `pid-service` holds the birth number as a blind index only. Its `birth_number_encrypted` column exists, but no code path fills it.
- `party_aml_profiles.tax_residencies` holds the foreign tax numbers a customer declares for CRS/FATCA **in clear**. They are not covered by this change.
- Fuzzy search (ADR-0055) covers names only; national identifiers (any country) match exactly after normalisation, never by substring or prefix. It refuses blank/`*`/sub-2-char terms and a bare date of birth to prevent enumeration, and returns a **data-minimised** summary (incl. `dateOfBirth` to tell namesakes apart).

### Data flows out

- → **account-service** (Kafka `openbank.party.events` + read API): `partyId`, status, name, email — same controller, intra-OpenBank.
- → **audit-service** (Kafka): full event payload — same controller, evidence trail.
- → **pid-service**: document linkage (downstream), birth-number data held there as a blind index.

Data stays within the EU/EEA (Czech Republic primary).

### Retention (Art. 5(1)(e))

| State | Retention |
|---|---|
| Active relationship | ongoing |
| Closed / erased | AML record-keeping window (`data_retention_until`; declared 10 years in `governance.yaml`; configured `gdpr.retention-days=2555`) — reconcile before go-live |

## AML — KYC + AML activation gate

The party's lifecycle is gated by two independent compliance signals; party-service is the **single authority** that activates a party.

```mermaid
sequenceDiagram
  participant KYC as kyc-service
  participant AML as aml-service
  participant P as party-service
  participant Acc as account-service

  KYC->>P: openbank.kyc.events: KYC_CASE_APPROVED
  P->>P: kycStatus=APPROVED, recompute status
  Note over P: still PENDING_KYC (AML not yet CLEARED)
  AML->>P: openbank.aml.events: status=CLEARED
  P->>P: amlStatus=CLEARED → status=ACTIVE
  P->>Acc: KYC_STATUS_CHANGED (status=ACTIVE)

  alt Hard negative
    KYC-->>P: KYC_CASE_REJECTED  (or AML BLOCKED)
    P->>P: status=SUSPENDED
  end
```

Gate logic (`deriveStatus`, fail-closed):
- `CLOSED` parties are never re-opened.
- KYC `REJECTED` **or** AML `BLOCKED` → `SUSPENDED`.
- KYC `APPROVED` **and** AML `CLEARED` → `ACTIVE`.
- otherwise → `PENDING_KYC`.

## DORA mapping (Reg. (EU) 2022/2554)

| Article | Topic | Implementation |
|---|---|---|
| Art. 9 | Identification | `/api/v1/info` (gitCommit, buildTime, version) |
| Art. 10 | Detection | Micrometer/Prometheus metrics, OTLP traces |
| Art. 11 | Response & recovery | runbooks in `05-operations.md`; fault-tolerant outbox; poison-pill-safe consumer |
| Art. 16 | Incident management | domain events to audit-service |
| Art. 28 | Third-party risk | all self-hosted (Postgres/Kafka/Keycloak/flagd/OPA), no third-party SaaS |

## Audit trail

Every mutation emits a domain event on `openbank.party.events`, consumed by `audit-service` for the statutory retention period. The outbox guarantees at-least-once delivery; events are append-only (corrections via a new event, never by rewriting).

## Security controls

- ✅ AuthN: Keycloak OIDC (RS256 JWT)
- ✅ AuthZ: `@RolesAllowed` per endpoint + OPA `@Authorize` (advisory, ADR-0034)
- ✅ Idempotency on create + email-uniqueness de-dup
- ✅ Rate limiting (`openbank.rate-limit`, 150 concurrent)
- ✅ Security headers (CSP, HSTS, X-Frame-Options, X-Content-Type-Options, Referrer/Permissions-Policy)
- ✅ Secrets must be overridden in prod (`CHANGE_ME_LOCAL_DEV_ONLY` placeholders fail-fast intent)
- ⚠️ Tax id (which may be a birth number) is stored in clear until the encryption rollout completes (`docs/runbooks/0038-party-tax-id-encryption.md`)
- ✅ Identifiers exact-match only, fuzzy search on names only
- ✅ Poison-pill-safe Kafka consumer
- ✅ A birth number dated after today (Europe/Prague, from the service clock) is invalid: no blind index is computed for it, and search takes no blind-index path. An exact identifier match on the stored `tax_id` still applies
- ⚠️ OPA is advisory (not yet enforcing) — flip is a later ADR-0034 phase
- ⚠️ OpenAPI contract drift vs implementation — to reconcile (see `03-api.md`)
- ⚠️ Retention figures (10y vs 2555d) need reconciliation before go-live
