# Operational resilience service threat model

Status: design, not deployed. ADR-0411 and issue #20063. The initial service has no business endpoints and does not yet enforce the controls below.

## Assets and trust boundaries

Restricted supplier agreements, assurance reports, institutional scope, risk decisions and audit evidence require confidentiality and integrity. Browser requests cross the admin BFF into the service. The service reads approved identities, document references, observations and incident evidence through their owning services. It persists decisions and audit outbox records to its own database. Future agents receive only authorized, source-bound evidence through scoped tools. External public sources enter through the fetch broker.

## Threats and required controls

| Threat | Required control | Evidence before release |
|---|---|---|
| Unauthorized cross-entity access or export | Service-side OPA scope on every entry point, including bulk and agent calls | Authenticated negative integration tests |
| Self-approval or approval of changed content | Independent maker/checker on exact revision, transactional state change | Real-database concurrent and stale-revision tests |
| Lost or duplicated audit evidence | Transactional outbox and stable event ID; consumer deduplication | Rollback and retry integration tests |
| Confidential contract leaves approved boundary | Document-owner authorization, model route and data classification, least-privilege egress | Negative retrieval, model-route and egress tests |
| Malicious source text changes agent behavior | Restricted typed tools, untrusted content separation, deterministic checks and review | Prompt-injection and tool-denial qualification corpus |
| Regime assumptions conceal missing information | Approved source-bound packs, explicit unknown and scoped assessments | Multi-regime missing and conflicting-scope fixtures |
| Database or provider outage obscures controls | Explicit stale/unavailable states and manual review path | Fault injection and restore drill with measured outcomes |
| Excess retention exposes private information | Classification, scoped retention and legal hold, auditable deletion | Owner-approved retention policy and deletion tests |

Operational owners must review the model when introducing persistence, access policies, external integrations, agent tools or deployment. Database backup, telemetry redaction, secrets, TLS and service identity remain delivery requirements. No assurance is claimed until these controls are wired and exercised.
