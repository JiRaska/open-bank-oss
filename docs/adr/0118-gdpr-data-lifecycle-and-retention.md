---
date: 2026-06-25
decision-status: accepted
delivery-status: shipped
authors: [Claude (paired with Jiří Raška)]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [privacy-gdpr, compliance, audit]
summary: "GDPR lifecycle policy classifies PII into five tiers, sets statutory retention (10y ledger, 5y KYC/audit, 90d session logs) and makes erasure an anonymise-and-cascade model where AML and accounting duties override Art. 17."
---

# 118. GDPR data lifecycle — PII classification, retention periods, erasure model

**Delivery note (updated 2026-07-10):**
- **Art. 17 erasure cascade** — ✅ Shipped: `party-service` anonymises in-place + deletes binary documents; `kyc-service` deletes documents and anonymises check results (`PartyEventConsumer.handleErased`); `notification-service` deletes preferences and history (`PartyErasureConsumer`); `card-issuance-service` anonymises `cardholderName`, `embossedName`, `deliveryAddress` (`PartyEventConsumer`). `audit-service`, `ledger-service`, `transaction-service` correctly retain data (AML/accounting override, Art. 17(3)(b)).
- **Art. 15 data export** — ✅ Shipped: `GET /api/v1/parties/{id}/gdpr-export` in `party-service` aggregates direct PII with the cross-service contributions — `GdprAggregationAdapter` calls kyc-service (`GET /api/v1/kyc/cases/party/{id}`, sensitive PII) and card-issuance-service (`GET /api/v1/cards/party/{id}`, card PII), best-effort so one downstream being down degrades the export rather than failing it. Endpoints wired via #2630; cross-service test coverage closed via #356.
- **Automated retention enforcement** — ✅ Shipped: three schedulers now exist. `card-issuance-service` (`CardPiiRetentionScheduler`) and `kyc-service` (`KycRetentionScheduler`) are enabled and live (`RETENTION_*_ENABLED=true`, `dry-run=false`, 5-year retention per AML Act §16). `audit-service`'s `SessionLogRetentionScheduler` (session/access-log 90-day TTL) ships **disabled-by-default** (`openbank.retention.session-log.enabled=false`, `dry-run=true`, #356) — it is new PII-deletion code, so enabling it per environment is a deliberate operational decision, not a delivery gap.

Issue #268 (Art. 15 export gaps + retention enforcement) is **closed** (2026-07-06). Remaining is operational only: a deliberate per-environment decision to enable session-log retention.

## Context

GDPR Art. 17 (Right to Erasure) is partially implemented in `party-service`: `DELETE /api/v1/parties/{id}`
anonymises the party row in-place and deletes binary document files. `PARTY_ERASED` is published
via `KafkaPartyEventPublisher`.

This ADR establishes the data lifecycle policy and the implementation plan, all of which has since shipped:
1. ✅ `PARTY_ERASED` consumers implemented in `kyc-service` (`PartyEventConsumer`) and
   `notification-service` (`PartyErasureConsumer`).
2. ✅ GDPR Art. 15 (Right of Access / data export) implemented and aggregated cross-service:
   `GET /api/v1/parties/{id}/gdpr-export` in party-service pulls kyc + card PII via
   `GdprAggregationAdapter`.
3. ✅ Retention enforcement (automated cleanup) implemented: `CardPiiRetentionScheduler` (live),
   `KycRetentionScheduler` (live), `SessionLogRetentionScheduler` (shipped, disabled-by-default).
4. The AML/accounting retention vs. GDPR erasure conflict is documented below.

## Decision

**1. PII classification.**

| Class | Where | Examples |
|-------|-------|---------|
| Direct PII | party-service | Name, email, phone, national ID, address |
| Sensitive PII | kyc-service | Identity documents, PEP/sanctions results (GDPR Art. 9) |
| Financial PII | ledger-service, transaction-service | IBAN, amounts, counterparties |
| Behavioural PII | audit-service | Access logs, actions, timestamps |
| Pseudonymised | party-service (post-erasure) | UUID + tombstone email only |

**2. Retention periods.**

| Data type | Retention | Legal basis |
|-----------|-----------|-------------|
| Transactions / ledger entries | **10 years** | Zákon o účetnictví No. 563/1991 §31 |
| KYC documents and screening results | **5 years** after relationship end | AML Act No. 253/2008 §16 |
| Audit log | **5 years** | AML Act §16 + GDPR accountability (Art. 5(2)) |
| Complaints and disputes | **5 years** | EBA Guidelines + civil statute of limitations |
| Session / access logs | **90 days** | Proportionality; no specific statutory requirement |
| Card data (maskedPan, cardholder name) | Duration of card + 5 years | AML Act §16 |

Retention enforcement is implemented by per-service schedulers: `CardPiiRetentionScheduler`
(card-issuance-service) and `KycRetentionScheduler` (kyc-service) run live on the 5-year AML clock;
`SessionLogRetentionScheduler` (audit-service, 90-day session/access logs) ships disabled-by-default
and is enabled per environment by a deliberate operational decision (it is PII-deleting code).

**3. Erasure model (GDPR Art. 17 vs. AML conflict).**

GDPR Art. 17(3)(b) permits refusal of erasure when processing is necessary to comply with a legal
obligation. The AML Act and accounting law override GDPR erasure for financial records:

| Service | Action on erasure request |
|---------|--------------------------|
| party-service | Anonymise in-place (name → `"GDPR_ERASED"`, email → UUID tombstone); delete binary documents | ✅ Implemented |
| kyc-service | Delete KYC documents; anonymise check results | ✅ Implemented (`PartyEventConsumer.handleErased`) |
| notification-service | Delete notification preferences and history | ✅ Implemented (`PartyErasureConsumer`) |
| card-issuance-service | Anonymise `cardholderName`, `embossedName`, `deliveryAddress`; retain card aggregate | ✅ Implemented (`PartyEventConsumer`) |
| audit-service | **Do NOT delete** — AML retention obligation overrides GDPR | ✅ Correct (no subscriber needed) |
| ledger-service | **Do NOT delete** — 10-year accounting retention overrides GDPR | ✅ Correct |
| transaction-service | **Do NOT delete** — 10-year accounting retention overrides GDPR | ✅ Correct |

The tombstone email pattern (`GDPR_ERASED_{uuid}@tombstone.openbank.internal`) preserves the
unique-constraint on the `email` column after PII removal.

**4. Cross-service erasure propagation.**

`PARTY_ERASED` is published by party-service and consumed by:
- ✅ `kyc-service` — `PartyEventConsumer.handleErased`: deletes KYC documents, anonymises check result notes.
- ✅ `notification-service` — `PartyErasureConsumer`: deletes notification preferences, purges
  undelivered queued messages.
- ✅ `card-issuance-service` — `PartyEventConsumer` anonymises `cardholderName`, `embossedName`, and `deliveryAddress`; card aggregate (status, limits, expiry) retained under AML/banking record-retention obligations.

Services that retain data under AML/accounting obligations (`audit-service`, `ledger-service`,
`transaction-service`) must explicitly **not** subscribe to `PARTY_ERASED`.

**5. Retention enforcement.** ✅ Shipped (see the delivery note above).

Per-service `@Scheduled` retention jobs enforce these periods (implemented as service-local
schedulers rather than one central Temporal workflow — each owner deletes its own PII, keeping the
boundary clean):
- Session/access logs older than 90 days → delete from audit-service (`SessionLogRetentionScheduler`,
  behavioural PII only; ships disabled-by-default — enabling it per environment is a deliberate
  operational decision, not a delivery gap).
- KYC documents older than `relationshipEndDate + 5 years` → delete from kyc-service
  (`KycRetentionScheduler`, live).
- Card PII older than `cardExpiry + 5 years` → anonymise in card-issuance-service
  (`CardPiiRetentionScheduler`, live).

Ledger and transaction records are never deleted by these jobs.

**6. Right of Access — Art. 15.**

✅ `GET /api/v1/parties/{id}/gdpr-export` is implemented in party-service (`PartyGdprExport` aggregate,
`PartyResource`). It aggregates party-service PII directly and pulls kyc-service and
card-issuance-service contributions via `GdprAggregationAdapter` (best-effort cross-service fan-out).

The subject receives `PartySubjectExport`: their own data and what they supplied, each section an
allowlist reviewed by the DPO. The aggregate above is the complete record for ROLE_ADMIN and ROLE_DPO on
`POST /api/v1/parties/{id}/gdpr-export/full`, with a purpose, a case reference and the approval of a
second ROLE_ADMIN or ROLE_DPO person, recorded before it is returned.

## Alternatives considered

- **Physical deletion of party row.** Infeasible — FK references in ledger and transaction tables
  prevent deletion. In-place anonymisation is the industry standard for banking.
- **Centralised GDPR service.** Over-engineering for the current number of PII holders; the
  event-driven fan-out is simpler and more resilient.
- **Synchronous erasure call to all services.** Tight coupling; a single failing downstream blocks
  the entire erasure. Event-driven is eventual but resilient.

## Consequences

**Positive**
- The AML / GDPR conflict is explicitly decided: AML Act and accounting law override Art. 17 for
  financial records. This is documented and auditable.
- party-service erasure (anonymise + document delete) is already implemented.

**Negative**
- Session-log retention (audit-service) ships disabled-by-default, so behavioural-PII cleanup does
  not run until an operator deliberately enables it per environment. KYC-document and card-PII
  retention run live; ledger/transaction records are intentionally never deleted (AML/accounting
  override).
- The cross-service Art. 15 export is best-effort: if kyc-service or card-issuance-service is
  unavailable, the export degrades (omits that section) rather than failing — an availability, not
  a completeness, trade-off.

**Neutral**
- Tombstone email pattern is an established industry approach for GDPR erasure in systems with
  unique email constraints.

## Compliance impact

- GDPR Art. 5(1)(e): storage limitation — retention periods defined above and enforced by the
  per-service retention schedulers (card/KYC live; session-log disabled-by-default).
- GDPR Art. 17: right to erasure — party-service ✅, kyc-service ✅, notification-service ✅, card-issuance-service ✅.
- GDPR Art. 15: right of access — party-service ✅ implemented; kyc + card export ✅ aggregated via `GdprAggregationAdapter`.
- GDPR Art. 5(2): accountability — audit log retention (5 years) supports this.
- AML Act No. 253/2008 §16: 5-year retention after relationship end — implemented by omission
  (audit/ledger/transaction records are not deleted).
- Zákon o účetnictví No. 563/1991 §31: 10-year accounting record retention — implemented by
  omission.
- ČNB: data lifecycle policy must be documented for the licensing application.
- DORA Art. 6: ICT risk management must include data lifecycle; this ADR is part of that record.

## References

- `openbank-party-service/src/main/kotlin/.../usecase/PartyService.kt` (erasure implementation)
- `openbank-party-service/src/main/kotlin/.../port/out/PartyPorts.kt` (GDPR Art. 17 comments)
- `openbank-party-service/src/main/kotlin/.../kafka/KafkaPartyEventPublisher.kt` (`PARTY_ERASED`)
- ADR-0113 (card issuance — `cardholderName` PII)
- ADR-0116 (KYC engine — sensitive PII)
- ADR-0086 (customer payment non-repudiation — audit chain retention)
- GDPR Art. 17(3)(b) — erasure exemption for legal obligations
- AML Act No. 253/2008 §16 (Czech AML — retention after relationship end)

## Amendment 2026-12-24: every service declares and reports its erasure (#15755)

Section 4 listed three consumers. Ten more services held party data and did nothing on `PARTY_ERASED`, and
nothing showed it: an event without a consumer raises no error.

1. **Declaration.** `openbank-libs/governance/erasure-handling.yaml` says for every service that holds
   personal data whether it consumes the event, retains by decision, holds nothing, or is a known gap. The
   gate `erasure-handling-declared` derives the scope from `governance.yaml` and the migrations. The set of known gaps may
   only shrink.
2. **Answer.** A consumer publishes `PartyErasureReported` on `openbank.party.erasure-outcomes`: per dataset
   `ERASED`, `ANONYMISED`, `RETAINED` (with the decision that allows it and, where it is known, the end date),
   `RETAINED_PENDING_DECISION` or `NOTHING_HELD`. Party-service compares the answers with the services it
   expects and alerts on a missing one. The ten consumers that existed before this amendment do not report yet.
3. **Precondition.** An erasure is refused while the party has an open account, open credit, an unfinished
   protected-account request or a legal hold, and when any of these cannot be established.
   `GET /api/v1/parties/{id}/erasure` also names every module that does not answer.
4. **No invented periods.** Where no retention period is decided, the service keeps the data and answers
   `RETAINED_PENDING_DECISION`. This includes the party row: section 2 calls it "UUID + tombstone email only", but
   it keeps the KYC, AML, risk, sanctions, PEP, FATCA and CRS facts and the proof of the GDPR consent. The registry
   lists what happens to each of its columns.

Section 4 stands for audit, ledger and transaction: they do not subscribe.

Evidence per service, read from the migrations and service documents on 2026-12-24:

| Service | Personal data | Decided basis | On erasure |
|---|---|---|---|
| consent | party id, IP address, user agent, IBAN, third-party identifiers | 5 years (service documents); analytics uses 3 | restrict; the length for IP address and user agent is open |
| communication | none | not needed | nothing |
| campaign | party id in enrolments, send log, recipients, journey intents | ADR-0240: wiped on `PARTY_ERASED`; `governance.yaml` says 5 years | stop contact and remove queued work; the history is kept until the conflict is decided |
| lending | party id, income, age, residency, decline reviews | 7 years after closure for loans | retain loans; applications that never became a loan are open |
| dispute | party id, free text, hash-chained evidence, complaints | this ADR says 5 years, the service documents 7 | open |
| document | party reference, signers, rendered PDFs with name, address, IBAN | 10 years; ADR-0162 keeps signed and AML documents | open: start of the period, and documents that are not contracts |
| pension, pension-fund | contracts, beneficiaries, death claims with third-party names and IBAN | ADR-0334: pension law per pack, none stated | open |
| loyalty | party id in ledger, grants, outbox | ADR-0282: anonymise in place | anonymise |
| referral | both party ids, link token, audit details | ADR-0310: 13 months | anonymise; the other party's row is open |

Section 2 keeps KYC documents for 5 years after the relationship ends, while section 3 deletes them on
erasure. This amendment does not resolve that; it is an owner decision.
