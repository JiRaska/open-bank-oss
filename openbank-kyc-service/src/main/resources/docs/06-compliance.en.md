# Compliance

`openbank-kyc-service` is the platform's KYC/CDD case-management service. It is **not** on the `money_path_services` list in `rules.yaml` (it moves no money), but it is a **compliance-critical, restricted-data** service: it is the audit-grade record of how a customer cleared Customer Due Diligence.

## Regulatory framework

| Regulation | Relation to this service | Implementation |
|---|---|---|
| **AMLD (4/5/6)** — Anti-Money Laundering Directives | Core: CDD/EDD, PEP screening, sanctions check, record-keeping | KYC case lifecycle, `pep_declaration`, `due_diligence_level` (SDD/CDD/EDD), 10-year retention |
| **EBA AML/CFT Guidelines** | Risk-based due diligence, periodic review | `risk_level`, `next_review_date` (HIGH 1yr / MEDIUM 2yr / LOW 3yr), escalation fields |
| **FATF Recommendations** (esp. R.10, R.12) | CDD, source of funds/wealth, PEP | `source_of_funds`, `source_of_wealth`, `business_purpose`, `expected_turnover` |
| **CNB / Czech AML Act (253/2008 Sb.)** | National AML transposition — identification & control | identity/address checks, beneficial owner (`beneficial_owner_id`) |
| **GDPR** | KYC data is restricted / special-category-adjacent | role-gated access, pseudonymous `party_id`, 10-year AML retention overrides erasure |
| **PSD2** | KYC clearance precedes account/payment onboarding | KYC status consumed by onboarding; not a direct PSD2 surface |
| **DORA** (Reg. (EU) 2022/2554) | Operational resilience | health probes, outbox resilience, audit events, SLO, runbooks |
| **NIS2** | Network & info security | mTLS in-cluster, security response headers, OPA authz, audit log |

## Automated customer screening at case opening

When a case opens from `PARTY_CREATED`, the service asks `sanctions-service` for one screen with
the `CUSTOMER` profile (sanctions lists, the national terrorist list and the PEP list) and settles
two checks from the answer:

| Outcome | `SANCTIONS_SCREENING` | Effect |
|---|---|---|
| no sanctions match | `PASSED` | — |
| match or potential match | `MANUAL_REVIEW` | risk tier `VERY_HIGH` (match) or at least `HIGH`; the case cannot reach `UNDER_REVIEW`, so it cannot be approved and the party is not activated, until a reviewer decides the check |
| no result (`sanctions-service` unreachable, or the event carries no legal name) | stays `PENDING` | never passed on a missing result; a pending check blocks approval the same way |

A PEP match is a risk input, not a sanctions hit: it sets `PEP_SCREENING` to `MANUAL_REVIEW` and
raises the tier to at least `HIGH`, as before.

Only a `PENDING` sanctions check is settled automatically, so a redelivered event does not replace
a reviewer's decision. The PEP check follows the same rule: a screen writes it only while it is
`PENDING`, or while it is under review because an earlier screen was unavailable.

**Retry after an outage.** A check left `PENDING` because `sanctions-service` was unavailable is
screened again by a scheduled sweep (every minute, at most 50 cases per run, at the earliest two
minutes after the last attempt). The retry is the same request with the same idempotency key
(`kyc-screen-<caseId>`), so a result the provider stored but could not deliver is replayed, not
screened twice, and it settles the case by the same rules as the opening — including the sandbox
auto-approval, and never on a missing result. The screen needs the party's legal name, which the
case does not otherwise store: it is kept in `kyc_cases.pending_screening_name` only while a retry
needs it, and cleared when the check is settled, when the case closes and on GDPR erasure. It is
never logged and never published. An erased case is not screened, written to or approved: the
sweep skips it when it reads a batch and again immediately before each screen. A case
the sweep has no name for (opened before this existed, or from an event without a legal name) is
not retried; it stays visible in `openbank_kyc_sanctions_unscreened_cases` and a reviewer settles
it through the check endpoint.

**Operator PEP re-screen.** `POST /cases/{caseId}/pep-rescreen` sends an idempotency key that
includes the time of the PEP result it replaces, so each re-screen after a recorded result is a
new screen against the current list. A request retried before its result was recorded carries the
same key and is replayed by the provider.

**Sandbox auto-approve** (`openbank.kyc.auto-approve`) now runs after the screen and approves only
a case screened clear. A sanctions match, a PEP match, a party that could not be screened and a
screening outage all leave the case open.

## Four-eyes control (ADR-0068)

Approval and rejection are **dual-control** actions: `POST /cases/{id}/approve` and `/reject` require `ROLE_ADMIN`/`ROLE_KYC` **and** pass through `@Authorize` (OPA, ADR-0034). The operator who opened/worked a case must not be the one approving it — enforced via the onboarding cockpit four-eyes policy. The sandbox straight-through path (`openbank.kyc.auto-approve`) bypasses this and **must be false in production**; an approval attributed to `sandbox-auto-approval` outside sandbox is a compliance incident.

New terminal events can include the decision path as `decisionOrigin`. The values `AUTHENTICATED_REVIEWER` and `SANDBOX_AUTOMATION` describe the producing path. When absent, the origin is unknown. This field does not establish clearance for a lending application.

## GDPR mapping

### Lawful basis (Art. 6)

- **Legal obligation** (Art. 6(1)(c)) — primary: AML/CFT identification and due diligence are statutory obligations (AMLD, Czech AML Act).
- **Contract** (Art. 6(1)(b)) — secondary: KYC is a precondition of the banking contract.

KYC findings can touch **special-category-adjacent** data (adverse media, PEP). Access is restricted to KYC/compliance/admin roles.

### Data subject rights

| Right | Application |
|---|---|
| Access (Art. 15) | `GET /api/v1/kyc/cases/party/{partyId}` returns the subject's case state |
| Rectification (Art. 16) | check re-evaluation via `PUT …/checks/{checkType}` (audit logged) |
| Erasure (Art. 17) | **Not applicable** during the statutory window — AMLD 10-year retention overrides |
| Restriction (Art. 18) | case can be held in a non-terminal state (e.g. `UNDER_REVIEW` / escalation) |
| Portability (Art. 20) | N/A — AML records are legal-obligation processing, not portable |
| Object (Art. 21) | N/A — no marketing/consent-based processing here |

### Data flows out

- → **party-service** (events / API): KYC outcome drives party activation — `partyId`, `status`. Same controller, intra-OpenBank.
- → **aml-service / sanctions-service** (Kafka `openbank.kyc.events`): `kycCaseId`, `partyId`, `status`, `riskLevel` to trigger / correlate screening.
- → **notification-service** (Kafka): event metadata for customer/ops notifications.
- → **audit-service** (Kafka / events): full decision trail for evidence.

Inbound: ← **party-service** (`openbank.party.events`, `PARTY_CREATED`) to auto-open a case.

No data leaves the EU/EEA region. No third-party SaaS in the request path (the actual screening provider integration is in `sanctions-service`).

### Retention (Art. 5(1)(e))

| Case status | Retention |
|---|---|
| Active (OPEN … UNDER_REVIEW) | ongoing |
| APPROVED / REJECTED / EXPIRED | **10 years** after relationship end (AMLD record-keeping, governance.yaml) |

## DORA mapping (Reg. (EU) 2022/2554)

| Article | Topic | Implementation |
|---|---|---|
| Art. 5 | ICT risk management | service in the central operations register |
| Art. 6 | Risk framework | dependency = openbank-libs (centralized) |
| Art. 9 | Identification | `BuildInfo` (gitCommit, buildTime, version) on `/api/v1/info` |
| Art. 10 | Detection | Micrometer metrics + alerting on error rate / latency / outbox lag |
| Art. 11 | Response & recovery | runbooks in `05-operations.md`, RTO 15 min / RPO 5 min; outbox `@CircuitBreaker`/`@Retry` |
| Art. 16 | Incident management | domain events to audit-service for evidence |
| Art. 28 | Third-party risk | no third-party SaaS in this service — screening provider isolated in sanctions-service |

## Audit trail

Every state transition emits a domain event (`KYC_CASE_OPENED` / `_STATUS_CHANGED` / `_APPROVED` / `_REJECTED`) via the transactional outbox → `audit-service`, which persists it for the statutory period. The four-eyes decision (`reviewed_by`, `reviewed_at`, rejection `notes`) is stored on the case itself.

## Security controls

- ✅ AuthN: Keycloak OIDC, RS256 JWT bearer
- ✅ AuthZ: Quarkus `@RolesAllowed` per endpoint + `@Authorize` (OPA, ADR-0034) on four-eyes / check mutations
- ✅ Dual control: four-eyes approve/reject (ADR-0068)
- ✅ Domain idempotency: `uq_kyc_cases_active_party` prevents duplicate active cases under replay/scale-out
- ✅ Input validation: Bean Validation on request DTOs; enum-bounded `checkType` / status
- ✅ Output security headers: HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, X-Content-Type-Options nosniff
- ✅ Resilience: outbox `@Bulkhead`/`@CircuitBreaker`/`@Retry`/`@Timeout`, poison-pill-safe consumer
- ✅ Secrets: DB/OIDC secrets via env, Vault in prod; dev placeholders must be overridden
- ✅ Audit: every state change → audit-service via event
- ⚠️ OPA authz is **advisory** by default (`authz.enforce=false`) — flip to enforce per the ADR-0034 rollout
- ⚠️ Sandbox auto-approve (`openbank.kyc.auto-approve`) must be verified `false` in every non-sandbox environment
