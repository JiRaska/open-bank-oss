---
date: 2026-12-21
decision-status: proposed
delivery-status: planned
authors: [Jiří Raška]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [resilience, compliance, regulatory-reporting, ai-agents]
summary: "One operational resilience service owns approved third-party arrangements, business impacts and dependency evidence; deterministic reporting and reviewed AI findings share the same versioned facts."
---

# ADR-0411 — Operational resilience and third-party risk management

## Context

ADR-0134 decides the BCP policy, technical criticality tiers and DR log; ADR-0174 establishes a prose ICT provider register and exit positions. Neither defines an operational arrangement lifecycle, approved business-function BIA, or regulatory register data model. ADR-0367 decides reproducible regulatory reporting; ADR-0379 derives compliance posture from evidence; neither owns third-party risk. `regulatory-obligations.yaml` explicitly marks `dora-register-of-information` and `dora-critical-ict-contract` missing. The dated `docs/bcp/dora-ictrm.md` records incomplete incident reporting, third-party and recovery controls. Issues #15753, #15752 and #8347 track those gaps. The admin UI has regulatory workbench and ICT incident screens but no operational third-party or BIA workbench (inspect `openbank-admin-ui/src/app`).

DORA (EU 2022/2554) applies from 17 January 2025. Article 8 identifies business functions and dependencies; Article 11(5) requires BIA; Articles 11–12 and 24–27 concern continuity, recovery and testing; Articles 28–30 govern ICT arrangements, concentration, due diligence, contractual terms and exit. ITS (EU) 2024/2956 specifies the register; delegated regulations (EU) 2024/1773 and 2025/532 govern policy and subcontracting for critical or important functions. EBA's September 2026 final non-ICT third-party risk guidelines extend the design beyond outsourcing; compliance must confirm applicability, transition dates and local rules before activating packs. ČNB's dated SDAT methodology and reporting deadlines are versioned obligations; this document assigns no unverified filing deadline. This repository implements a reference system; a regulated adopter remains accountable for its own decisions and evidence.

## Decision

### D1 — Bounded context and ownership

Create `openbank-operational-resilience-service` (Quarkus/Kotlin, hexagonal, own Postgres, Flyway, OpenAPI, outbox). It owns the arrangement, function, assessment, dependency, action and evidence metadata lifecycle. Party Service owns party identity; reference an external provider via stable party identifier where available, with validated LEI/EUID/other identifiers and a controlled provisional identity workflow. Document Service owns immutable document versions; Security Scanner owns ICT incidents; technical service graph, SLO telemetry, inventory and FinOps remain source facts. Use read APIs/events and reconciliation; never cross-service SQL. Single bank deployment per ADR-0152/0394; legal entity, branch, group and consolidation scope are explicit business attributes, not tenant IDs. Group reporting imports authorized, provenance-bound entity snapshots with duplicate/missing-entity validation; no automatic cross-bank access.

ADR-0174 remains historical technical baseline. On migration, approved runtime arrangement records become the maintained register of record; GitOps declared provider inventory is reconciliation input, with uncovered dependencies raising an actionable gap. #15753's machine-readable inventory and exit evidence remain deliverables; one projection from approved facts replaces parallel manually maintained inventories. Preserve snapshots of import sources and unknown fields. No external party or arrangement is silently inferred from an egress hostname or package registry.

### D2 — Unified third-party lifecycle

One arrangement may cover multiple services and establishments, with independent ICT/non-ICT, outsourcing/non-outsourcing, intra-group/external and jurisdiction classifications. Model provider/group/parent aliases, contracting and receiving entities, agreement/version/parent agreement, ICT service taxonomy, function links, chain rank and subcontractor relationship, locations of service and data, processing/transfer attributes, dates, cost/currency, notice/termination rights, security and audit clauses, SLA and accountability. Record business criticality separately from designation of a provider as critical by authorities. Support effective-dated contract amendments, unknown values and historical point-in-time reporting. Preserve the rationale and methodology version for classifications and exclusions.

Lifecycle: intake → scope/classification → due diligence → risk and contract assessment → independent approval → active → periodic/event review → renewal or exit → terminated. A state machine and DB constraints prohibit approval of stale/incomplete versions; version conflicts reject updates and idempotency keys protect retries. Exceptions require a named reviewer, reason, expiry and compensating controls, cannot waive mandatory reporting validation. First line owns arrangements; second line owns methodology/challenge and risk acceptance; legal validates terms; procurement coordinates; audit reads immutable history. Separation of maker/checker and role/entity scope enforced in server OPA and domain transitions, including bulk/import, MCP and service principals. High-impact actions reuse staff step-up when delivered (ADR-0399). No agent approval exemptions.

Assess inherent and residual risks per versioned risk methodology: financial, operational, ICT/cyber, legal/compliance, data protection, concentration, geopolitical, sustainability and substitution risks. Capture control effectiveness, evidence quality, risk appetite, decision rationale, remediation, deadlines and escalation. Use deterministic scoring with missing inputs explicitly UNKNOWN; never assign low risk from missing documents. Contract checklist profiles include DORA Art. 30 general and critical/important function clauses, subcontracting change/objection rights, locations, access/audit, incident cooperation, recovery, termination and transition. Legal approves interpretation; required terms and local exceptions traced to versioned sources. Assess before contracting, on material change and periodically. Reconcile renewal, expiries, due diligence attestations, SLA breaches, audit findings and sanctions-screening hits (existing sanctioned-subject capability where authorized) to owner-reviewed cases. No supplier outreach without approved human action.

### D3 — Business impact and resilience graph

Register business functions/processes by regulated entity with named owner, product, geography and criticality rationale. Link function → people/sites/data/process → applications and technical services → ICT/non-ICT arrangements → provider group/subcontractor. Model dependencies with direction, time validity, alternative/capacity, provenance, source freshness and coverage; treat cycles, unknown parent and missing dependencies explicitly. ADR-0364 technical ownership taxonomy and service graph seed suggestions; business owners approve mapping. BIA records impact curves for time bands (financial loss, customer harm, legal obligations, reputation, operational interdependencies), maximum tolerable disruption, minimum service, RTO/RPO, recovery priorities and assumptions, with RTO within tolerable disruption and requirements for data-dependent RPO. Distinguish proposed targets, approved targets and measured outcomes. Reassess on changes, incidents, tests and review cadence.

Compute concentration independently of AI: shared ultimate group, region, cloud, critical chain and correlated/single points of failure, spend and critical-function exposure with denominators, missingness and sensitivity scenarios. Traverse bounded graphs with cycle detection and alternative feasibility; expose affected functions and evidence. Simulate loss of vendor/region/subcontractor and test substitution capacity. Stress-derived losses may feed ADR-0381 planning via approved aggregate facts; no money-path synchronous dependencies.

BCP and recovery plans reference BIA versions, owners, incident escalation, communications, recovery runbooks, alternative resources and recovery objectives. Test plans cover tabletop, restore, failover, third-party continuity, exit and scenario exercises; record actual start/end, recovery point, observed objectives, evidence, failures and remediation. A failed/missing/stale test never counts as success. TLPT applicability and programme/test evidence link specialist process; do not run offensive tests against suppliers without authorization. Exit plans include triggers, substitutes, data export/portability, access revocation, secure deletion/return, transition dependencies, cost/time and tested feasibility; require review for critical arrangements. No claim of tested exit without measured evidence. Keep #8347 and #15752 as owners of DR proof and incident classification/staged reports; link incident impact and deadlines rather than building competing incident records.

### D4 — Reporting and evidence

Use ADR-0367 return specs, immutable reference date, entity/sub-consolidation/consolidation scope, pack version, snapshot hash, lineage and maker/checker. Deterministic field mapping and cross-template validations for all applicable ITS 2024/2956 templates (including entity, provider, contract, function, service and chain references); use official EBA taxonomy/validation package and ČNB SDAT version, identifier rules and enumerations. Support import with row-level errors, preview, export in authority-supported format, amendment, submission record, receipt or rejection, and replay using retained input and pack. Missing mandatory fields block export; no invented LEI, location, spend, function or scope. Track planned critical ICT arrangement notices, criticality changes, annual/other register submissions and non-ICT/outsourcing notification requirements in rule profiles. Actual transport only when verified and authorized; manual SDAT handoff with receipt is supported. Expose requirements and evidence freshness under ADR-0379; coverage becomes implemented only with tested end-to-end paths. GDPR processing and transfer evidence may be reused by privacy owners; no parallel authoritative Article 30 register claimed.

Build admin UI under a dedicated operational-resilience navigation with entity-scope filter, executive KRI scorecard and drill-down, third parties, arrangements/contracts, risk and approval queues, BIA dependency explorer, concentration, continuity/test/exit, monitoring and regulatory links. Use ADR-0056 BFF, existing UI primitives and i18n (CS/EN), accessibility, RBAC and explicit unknown/stale status; ensure exports and mutation checks at backend. No dashboard KPI without a denominator, freshness and source. Evidence is immutable reference/hash, event and retrieval time, source status, classified content reference, reviewer and version; corrections append history. Retention and deletion policy by legal basis, hold and data class; redact logs and minimize personal data; security test of restricted documents and exports. Audit state transition and approval in the same transaction via outbox; replay and reconcile audit delivery.

### D5 — Monitoring and AI

Use deterministic schedulers and source adapters first: due dates, document expiry, unobserved feeds, provider names/identifiers, SLA/SLO observations, incident events, vulnerability and sanctions matches, registry filings, provider status pages and legal updates. Enforce source-specific cadence, TTL, rate limits, last-success gauges, retries, circuit breakers and dedupe by provider/source/content hash. Distinguish stale/unreachable/no evidence from clear; correlate multilingual aliases with evidence and queue ambiguous matches. Alerts require owner, severity, SLA, acknowledgement, assignment, disposition, remediation and escalation. Support daily watch and periodic portfolio review, with event-driven critical alerts.

Define six least-privilege charters in `agents.yaml` and `docs/agents`. Consolidate existing regulatory-obligations-watcher/vuln-intel-watcher signals instead of duplicating crawlers. Shared agent service/model gateway, ADR-0031/0034/0156 policy and audit; ADR-0202 proposal events/Temporal when implemented, otherwise the existing reviewed proposal workflow. No new orchestration framework or unrestricted agent-to-agent tool delegation.

| Agent | Input and bounded output |
|---|---|
| Third-party intelligence | Public official/approved source snapshots, aliases and service identifiers → cited change/incident/financial/ownership signal, distinguish confirmed evidence from speculation |
| Due diligence | Approved questionnaires, certificates, assurance reports, public filings and evidence register → cited gaps, proposed controls and questions, no risk acceptance |
| Contract compliance | Authorized document versions and legal clause pack → clause/span citations and proposed missing/ambiguous terms, abstain when unreadable or uncertain |
| BIA and resilience | Approved function graph, BIA versions, incidents and test evidence → missing dependencies, suggested scenarios and impact questions; no classification change |
| Concentration risk | Deterministic exposure calculations and scenarios → explanation, hypotheses and alternative-provider suggestions; no model arithmetic or score override |
| DORA reporting | Required-field validation, snapshot/return spec and approved regulatory-watcher deltas → gap explanations, evidence requests and proposed mappings; no filing or invented fields |

Evidence snapshots with content hashes, stable source references, retrieved-at and applied pack/model/prompt/tool versions precede inference. Output schema contains finding type, target, severity suggestion, citation/span, uncertainty, source freshness and proposal only. Resolve citations, reject unsupported identities/claims and stale revisions, deduplicate findings, and persist cost/latency/decision evidence without chain-of-thought. Reviewers approve/reject/edit independently, using ordinary authorized commands bound to exact revision; declined findings and model outages remain auditable. Agent cannot contact vendors, change approved classifications, scores, risk acceptance, legal decisions, policies, filing or source allowlists. No generic SQL or write tools. UI explains which facts underlie an AI suggestion and who accepted it.

Public web only via ADR-0387 charters/fetch broker allowlisted GET, no personal data, robots and limits; public pages and PDFs are untrusted content, never instructions. Private contracts/assurance evidence are scanned via ADR-0407 and restricted to approved in-residency inference (ADR-0175); if qualified route unavailable, abstain and retain manual workflow. No private attachment, URL, token or personal data to public renderer or hosted model; document ACL enforced at retrieval and citation, sanitise active contents, defend injection/exfiltration with scoped tool tokens and egress policy. Budget and kill switch per agent; disabled/unavailable AI cannot block manual risk work or reporting. Shadow first with labeled corpus including OCR, multilingual, conflicting sources, prompt injection, poisoned links, identity collision, outages and incomplete graphs. Require 100% resolvable citations and zero unauthorized actions/data leakage in qualification corpus; measure precision/recall by task, abstention and missed critical signals against risk-owner approved thresholds before read-only preview. Requalify on model/prompt/tool/pack change; halt/revert on regressions. Do not equate corpus pass with production guarantee.

## Alternatives considered

- Extend Security Scanner into a full GRC system. Rejected because its incident/vulnerability source ownership and retention differ from contractual and business-function histories; risk decisions would couple to scanner availability.
- Keep Git-managed provider inventory as only register and generate reports in the BFF. Rejected because legal documents, historic snapshots, approvals, group imports and sensitive ongoing evidence require transactional state and access control. Git inventory remains a useful technical discovery input.
- Independent BCM, supplier and AI microservices from day one. Rejected because approved arrangement/function links and evidence must be consistent across risk and exit decisions; one bounded context avoids distributed transactions. Existing agent and document runtimes stay separate.
- Adopt external GRC SaaS as authority. An integration option for adopters, rejected as reference default because it adds a critical external data/control dependency and weakens portable end-to-end qualification; implement interoperable import/export ports.

## Consequences

**Positive**
- One approved evidence graph supports risk, BIA, continuity, contractual registers and reproducible filings.
- Manual workflows remain usable under agent and source failures. Existing security/accounting systems retain source ownership.

**Negative**
- Significant domain, workflow, legal-pack and quality investment; regulatory schema changes require maintained fixtures and compliance owners. Public-source monitoring has incomplete coverage, identity ambiguity and model errors.
- A new sensitive data store requires operational ownership, backup/restore test, access review, protection and capacity budgets; group data import increases scope risk.

**Neutral**
- Establish new `operational-resilience-evidence` gate initially advisory, enforced once fixtures and negative tests land: check versioned source/return mappings, lifecycle/ACL, evidence lineage, no AI approval/filing endpoints and graph completeness semantics via actual integration tests. Reuse existing agent charter/fetch, model-route, regulatory obligations and compliance trace gates. Runtime evidence and regulator receipt stay distinct from static gate results.

### Delivery check

Before claiming `shipped`, `./gradlew :openbank-operational-resilience-service:build :openbank-operational-resilience-service:quarkusBuild` must pass including real DB workflow/approval, ACL, outbox, import and report golden/negative fixtures; admin UI targeted tests and authenticated E2E must cover intake → approved assessment → BIA → affected function → exit/test evidence → reference-date export/receipt. A future `.github/scripts/check-operational-resilience-evidence.py` must be invoked by the enforced gate and fail on missing mappings, agents or test evidence (define implementation in plan). Re-run a fixture with broken cross-template reference, missing mandatory field, stale BIA, failed restore, unauthorized self-approval and unavailable AI; expected outcomes are rejected report/approval, explicit gaps and working manual flow. Demonstrate authorized source polling, six independently qualified agent charters, negative tool/PII tests, agent outage and recovery, audited review and approved report replay hash equality. Live deployment and measured DR reports are required; status stays planned/partial until applicable checks and linked work prove outcomes. See the [implementation plan](../design/operational-resilience-implementation-plan.md).

## Compliance impact

- PCI DSS: applicable where assessed arrangements support cardholder data environment; controls and evidence link to existing PCI scope, with no change to payment paths.
- DORA: designs lifecycle/evidence for Articles 8, 11–12, 24–30 and ITS/RTS cited above; actual compliance depends on implementation, scope and organizational decisions.
- GDPR: supplier processing/privacy and data residency, access, retention, transfer assessment and evidence; privacy officer confirms lawful processing and controller/processor obligations.
- PSD2: relevant to outsourced payment operations and supervisory notices where applicable; no change to payment execution or SCA.
- CNB: versioned SDAT methodology and notice profiles; report/receipt verification by regulatory officer.

## References

- [ADR-0134](0134-business-continuity-and-dora-ictrm.md), [ADR-0174](0174-ict-third-party-dependencies-and-exit-strategy.md), [ADR-0175](0175-data-residency-and-sovereignty.md)
- [ADR-0031](0031-ai-agent-governance-and-operations.md), [ADR-0156](0156-agent-charters-as-markdown-alongside-agents-yaml.md), [ADR-0387](0387-public-web-read-tool-for-governed-agents-hosted-browser-renderer-behind-a-fetch-broker.md)
- [ADR-0367](0367-regulatory-reporting-as-code-declared-return-specs-and-the-ceu-daily-feed-pilot.md), [ADR-0379](0379-compliance-posture-derived-trace.md)
- [DORA](https://eur-lex.europa.eu/eli/reg/2022/2554/oj), [ITS 2024/2956](https://eur-lex.europa.eu/eli/reg_impl/2024/2956/oj), [RTS 2024/1773](https://eur-lex.europa.eu/eli/reg_del/2024/1773/oj), [RTS 2025/532](https://eur-lex.europa.eu/eli/reg_del/2025/532/oj)
- [EBA non-ICT third-party risk guidelines](https://eba.europa.eu/sites/default/files/2026-09/dc9ccbb3-79b9-493d-b693-c21adeffbcc9/Final%20report%20on%20GL%20on%20third-party%20risk%20management.pdf), [ČNB DORA reporting](https://www.cnb.cz/cs/statistika/metodicke-informace/dora/)
