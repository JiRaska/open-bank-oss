# Operational resilience and third-party risk — implementation plan

Decision: [ADR-0411](../adr/0411-operational-resilience-and-third-party-risk-management.md). Status: accepted by owner 2026-12-21, planned delivery; PR review and CI still apply. Deliver incremental vertical slices, with synthetic data until data protection, legal and operational owners approve live ingestion.

## Baseline and ADR grill (2026-12-21)

Compared against `origin/main` at `066c37943b2`, freshly fetched. The existing documentation describes technical continuity, a prose vendor register and incomplete regulatory obligations. The open issues #15753, #8347 and #15752 are retained as related work rather than silently closed. No live production coverage is asserted.

| Grill question | Verdict and evidence | Change applied |
|---|---|---|
| Q1 Adjacent decisions? | ADR-0134 and ADR-0174 already decide BCP and ICT provider inventory/exit; ADR-0364 technical ownership; ADR-0367 reporting and ADR-0379 trace; ADR-0031/0034/0156/0175/0202/0387 govern agent identity, access, routing and web; ADR-0152/0394 single-bank deployment; ADR-0407 malware scanning and ADR-0408 vulnerability monitoring. These are complementary to arrangement and business-impact ownership. `docs/adr/DIGEST.md`, cited decisions and `regulatory-obligations.yaml`. | Preserve original ADRs, declare migration of register authority, no duplicate reporting, source or agent framework. |
| Q2 Decision or work? | ADR-0052; competing boundaries are Security Scanner extension, Git/BFF register, independent GRC services and a dedicated resilience domain. | Choose single transactional context for approved graph and arrangement lifetime; track implementation in issues. |
| Q3 Enforcement? | `.github/gates/gates.yaml` includes agent charter parity, public web fetch, agent model ID, compliance trace and regulatory obligation gates. `rules.yaml` controls authorization and money path. | Reuse gates, define new integration/evidence gate with advisory → enforced promotion only after negative tests. Domain/DB/OPA enforce actual transitions. |
| Q4 Falsifiable? | Currently no service `openbank-operational-resilience-service`; `openbank-admin-ui/src/app/regulatory` and `security/incidents` are adjacent; `dora-register-of-information` coverage missing. | Require build/CDI, real DB, Pact, golden report, full browser flow, denial, outage, restore evidence and exact snapshot replay; planned until proof. |
| Q5 Regulated/money path and due dates? | `rules.yaml:money_path_services` excludes this new non-money-moving domain. Existing services remain source owners, threat models include agent, fetch broker, Document and Security Scanner. `docs/bcp/dora-ictrm.md` records gaps, current EBA and CNB sources cited in ADR. | Threat model new sensitive context; no synchronous payment calls; local filing calendar and non-ICT transitions must be verified by regulatory owner. Approval and no external submission by AI. |

### Adversarial review findings incorporated

| Severity | Failure mode | Required mitigation and proof |
|---|---|---|
| Critical | Two divergent provider registers, or calling GitOps egress list complete | One arrangement source and derived reconciliation, tests covering missing and ambiguous identity. |
| Critical | AI sees private contracts or injects invented values into RoI | In-residency qualified route or abstain, ACL at retrieval, citation validation, schema-constrained proposals, deterministic mandatory field rejection. |
| Critical | Self-approval or group data access through BFF, imports or service account | Server and DB revision-bound approval/role scope, negative integration tests across each entry point. |
| High | Business function criticality confused with T0 service tier or European critical provider designation | Model independent classifications and source provenance, test different function/provider classifications. |
| High | Supplier failure and subprocessor correlation hidden by averaging | Scenario traversal with group/chain/region and unknown exposure; no green on missing denominator. |
| High | A declared RTO or exit promise presented as demonstrated | Distinct targets versus measurements, time-bound test records and failed/stale status. |
| High | Reporting taxonomies and national deadlines drift | Pack version + effective date + approved fixture, frozen replay, regulatory watcher proposal and human change control. |
| High | Multiple polling agents overload sources or duplicate alerts | Shared deterministic ingestion, freshness and dedupe; budget and kill switch; match confidence and review. |
| High | Sensitive contractual history persists indefinitely | Classification, holds, retention, access/audit and deletion testing; no attachments in Git or observability logs. |
| Medium | Big-bang UI or agent rollout hides missing backend capability | Incremental API-first pages, no mock-only release claim, shadow evaluation and per-agent activation evidence. |

No claim of independent reviewer approval is made. This is the author-side adversarial review before PR review. The highest-risk assumptions to challenge are the new domain boundary, actual legal applicability, taxonomies and data availability, ability to obtain substitutability evidence, and operational staffing for review queues.

## Implementation sequence

Each issue has its own acceptance criteria and dependencies. Workstreams refer to the IDs in the issue tracker below. Dependencies denote prerequisites for full acceptance; API slices and test fixtures can proceed in parallel. ADR merge gates deployment and activation. Development and review can proceed in stacked draft pull requests.

- **Wave 0 — controls and foundation:** G01, F01, F02, G02. Deliver regulatory-source inventory, domain threat model and deployable skeleton. Decide scope and approved sensitive-model route. Do not mark coverage shipped.
- **Wave 1 — authoritative records:** F03, F04, F05, F06. Deliver onboarding/contract assessment and BIA APIs and corresponding first Admin UI screens in F13. Reconcile #15753 source evidence. Entity and approval boundaries established before ingesting real contractual data.
- **Wave 2 — operational controls:** F07, F08, F09, F10. Deliver scenario analysis, continuity tests and exit planning, monitoring and triage. Coordinate #8347 and #15752 to prove restore/incident evidence. A failed drill creates an action.
- **Wave 3 — regulator and workbench:** F11, F12, F13. Validate all applicable ITS templates at entity/group scope, use authority-supported delivery formats, record actual receipt and revision. Link compliance trace; no independent BFF XML generator.
- **Wave 4 — AI:** A00 may start after wave 1 and source-monitoring contracts; each A01–A07 qualifies independently against its source domain. Shadow then operator preview, no automatic approval or filing. Deliver user feedback, per-agent liveness, model cost and pause/resume.
- **Wave 5 — qualification:** G03–G09, A07, F14. Measure capacity, latency, outage recovery, model quality, portfolio metrics and audit reconstruction; remediate critical findings. Roll out with approved profiles and operational ownership. Only then assert complete delivery.

## Proposed API and persistence boundaries

API names are indicative until design-first contract review. Use stable IDs and `asOf`/versioned views, bounded pagination and idempotent commands with expected version. Views are tenantless within one deployment, scope checks use the legal-entity business relationship. Each table has owner, source and lifecycle semantics; effective date differs from recorded time.

| Aggregate | Example routes | Important invariants |
|---|---|---|
| Provider, provider group, identity | `/api/v1/providers`, `/provider-groups` | External IDs can be unknown; merge requires reviewed identity and preserved aliases. |
| Arrangement, service, chain, contract revision | `/arrangements`, `/arrangements/{id}/revisions`, `/subcontractors` | One approved revision per effective period; foreign links validated; historical revision never overwritten. |
| Assessment, control, approval, remediation | `/assessments`, `/actions`, `/approvals` | Approved methodology pinned, independent approval on exact revision, expired evidence flagged. |
| Function and BIA revision, dependency | `/business-functions`, `/bia`, `/dependencies`, `/scenarios` | Approved BIA version and graph snapshot; cycle-safe traversal, known/unknown partition. |
| Continuity/exit plan, exercise | `/continuity-plans`, `/exit-plans`, `/exercises` | Test evidence includes measured results, failure state, timestamps, plan version and actions. |
| Observation, finding | `/observations`, `/findings` | Deduped source evidence; last success separate from latest attempt; review disposition bound to finding revision. |
| Reporting source snapshot | `/register-snapshots`, `/reporting-evidence` | Frozen scope/version/hash; reporting specs own transformed report and submission lifecycle. |

Events use versioned backward-compatible schemas, aggregate ID/version, occurredAt and source hash, transactionally persisted with state changes. Candidate event families arrangement changed, assessment approved, impact revised, incident linkage, observation, finding and exercise result. Consumer dedupe, out-of-order handling and dead-letter/replay explicit. Never persist full private document in events. Normal reads via BFF; jobs run outside payment workloads.

## Operational and regulatory acceptance matrix

| Requirement | Evidence and delivery |
|---|---|
| DORA Art. 8 identification | F03/F06 graph and inventory reconciliation, owner-approved coverage |
| DORA Art. 11/12 BIA and recovery | F06/F08 + #8347 approved impact and measured recovery test |
| DORA Art. 24–27 testing | F08 test programme, scope/applicability and measured result/mitigation |
| DORA Art. 28/29 lifecycle and concentration | F03/F05/F07/F09/F10 due diligence, contractual risk, exit and exposure |
| Art. 30 + RTS subcontracting | F04/F09 evidence-backed contract policy and exit rights |
| ITS 2024/2956 and national SDAT | F11/F12 complete validated applicable templates, authority-supported export and receipt record |
| Non-ICT third-party rules / outsourcing | F01/F03–F05/F12 country/sector applicability profiles, owner-approved classifications and notices |
| Incident classification and staged reporting | #15752 and F08/F12 linkage with Security Scanner source |
| Legal/privacy responsibilities | F01/F02/F04/F05, restricted document/transfer/retention evidence and independently approved scope |
| AI oversight and model risk | A00–A07, F14, seven charters and evaluated evidence, exact citation and authority restrictions |

KRI catalogue: arrangement coverage/completeness with denominator, critical-function dependencies without verified alternative, overdue critical reviews, evidence expiry, untested exits, measured RTO/RPO misses, risk appetite breaches, high-risk overdue treatment, provider watch feed freshness and acknowledged critical signals, reporting readiness and rejection, AI precision/recall/abstention, citation integrity, cost and last success. Definitions use approved entity scope, reference date, incomplete-denominator marker and source time. Drill-down to immutable records; no personal identifiers in metric labels.

## Agent evaluation and delivery milestones

A00 publishes typed tools for authorized snapshots with only read scope and an existing proposal entry point, plus versioned schemas for evidence and findings. One worker or service implementation can host separately governed agent identities. Each charter declares allowed data class, sources/tools, owners, model route, invocation cadence, budget, output schema, failure signals and human reviewer. Evaluate with a synthetic benchmark per language and task; initial target for hard guards 100% resolvable citations and zero permission/egress violations on corpus. Risk owners approve task-specific precision/recall thresholds based on critical misses and false alarms; disable if thresholds fail. No live model dependence for registry, risk scoring, scheduling, reports or approvals. For each of seven agents retain benchmark hash, model/prompt/tool revisions, per-class confusion matrix and abstention, review dispositions and run freshness; no invented production metrics. F14 verifies all seven separately rather than accepting one generic chatbot.

## Issue tracker and dependency graph

Parent tracker: [#20061](https://github.com/JiRaska/open-bank-oss/issues/20061).

| ID | GitHub issue | Depends on |
|---|---|---|
| F01 | [#20062](https://github.com/JiRaska/open-bank-oss/issues/20062) — Regulatory applicability, control matrix and versioned methodology packs | ADR acceptance |
| F02 | [#20063](https://github.com/JiRaska/open-bank-oss/issues/20063) — Operational resilience service foundation and threat model | #20062 |
| F03 | [#20064](https://github.com/JiRaska/open-bank-oss/issues/20064) — Third-party master, identity, services and arrangement registry | #20063 |
| F04 | [#20065](https://github.com/JiRaska/open-bank-oss/issues/20065) — Contract and subcontracting lifecycle, obligation checklist and approvals | #20064 |
| F05 | [#20066](https://github.com/JiRaska/open-bank-oss/issues/20066) — Due diligence, risk methodology, risk acceptance and remediation | #20064, #20065 |
| F06 | [#20067](https://github.com/JiRaska/open-bank-oss/issues/20067) — Business-function catalog, dependency map and BIA lifecycle | #20064 |
| F07 | [#20068](https://github.com/JiRaska/open-bank-oss/issues/20068) — Deterministic concentration and disruption scenarios | #20066, #20067 |
| F08 | [#20069](https://github.com/JiRaska/open-bank-oss/issues/20069) — BCP, DR exercise and resilience testing portfolio | #20067, #20068 |
| F09 | [#20070](https://github.com/JiRaska/open-bank-oss/issues/20070) — Exit strategies, substitutability and transition testing | #20065, #20068, #20069 |
| F10 | [#20071](https://github.com/JiRaska/open-bank-oss/issues/20071) — Continuous monitoring adapters, reconciliation, findings and action queues | #20064, #20066 |
| F11 | [#20072](https://github.com/JiRaska/open-bank-oss/issues/20072) — DORA RoI deterministic register, validations and export | #20062, #20064, #20065, #20066, #20067, #20068 |
| F12 | [#20073](https://github.com/JiRaska/open-bank-oss/issues/20073) — Regulatory notification, submissions, receipts and compliance trace | #20072, #20070, #20071 |
| F13 | [#20074](https://github.com/JiRaska/open-bank-oss/issues/20074) — Admin UI operational resilience workbench | #20064, #20065, #20066, #20067, #20068, #20069, #20070, #20071, #20073 |
| A00 | [#20075](https://github.com/JiRaska/open-bank-oss/issues/20075) — Shared governed AI evidence, proposal and qualification infrastructure | #20063, #20065, #20071 |
| A01 | [#20076](https://github.com/JiRaska/open-bank-oss/issues/20076) — AI third-party intelligence agent | #20075, #20064, #20071 |
| A02 | [#20077](https://github.com/JiRaska/open-bank-oss/issues/20077) — AI due diligence agent | #20075, #20066 |
| A03 | [#20078](https://github.com/JiRaska/open-bank-oss/issues/20078) — AI contract compliance agent | #20075, #20065 |
| A04 | [#20079](https://github.com/JiRaska/open-bank-oss/issues/20079) — AI BIA and resilience agent | #20075, #20067, #20069 |
| A05 | [#20080](https://github.com/JiRaska/open-bank-oss/issues/20080) — AI concentration risk agent | #20075, #20068, #20070 |
| A06 | [#20081](https://github.com/JiRaska/open-bank-oss/issues/20081) — AI DORA reporting and evidence readiness agent | #20075, #20072, #20073 |
| F14 | [#20082](https://github.com/JiRaska/open-bank-oss/issues/20082) — Management reporting, evidence, operational qualification and go-live | #20069, #20070, #20073, #20074, #20076, #20077, #20078, #20079, #20080, #20081 |

Related existing work: #15753 (ICT register and exit proof), #8347 (DR evidence), #15752 (ICT incident classification and staged reporting). F14 also verifies these outputs.

## Global extension and second adversarial grill

| Question | Evidence and verdict | Change |
|---|---|---|
| Q1 Overlap | ADR-0380 market/establishment facts, ADR-0394 single licensed bank, ADR-0212/0395/0405 domain packs, current `jurisdiction-pack-v1.schema.json` (two-letter jurisdiction), KYB and lending/pension registries. | Reuse identity, governance and pack versioning; operational resilience needs its own regime profile with supranational and voluntary scope. No new generic rules service. |
| Q2 Decision | Alternatives are DORA-shaped global core, per-country forks, or common facts with composed domain packs. | Choose latter; preserve independent classifications and regulator-specific rendering. |
| Q3 Enforcement | `.github/gates/gates.yaml`: ADR-0394 governed pack hash goldens, no tenant column, hard-coded home-country controls; existing agent, reporting and trace gates. | Extend evidence gate with schema, activation, source and dual-regime golden/negative fixtures; runtime authorization and domain pins remain authoritative. |
| Q4 Falsifiable | ADR-0367 frozen return model and existing pack registries are building blocks; no current generic resilience service. | Qualify simultaneous EU/non-EU applicability, distinct materiality, legal conflict, shared evidence, pack rollback/history, unknown coverage and two different exports. |
| Q5 Scope | DORA, US federal bank guidance, UK, Singapore, HK, Australia official sources below; single licensed bank per deployment remains binding. | Each pack independently reviewed and approved, jurisdiction-specific rollout and no blanket compliance claims. |

Critical findings: country is insufficient for legal applicability (license, supervisor, activity and establishment); regulatory obligations can conflict, so a strictest-rule aggregator is unsafe; US guidance is not an EU filing regime; outsourcing and ICT are independent classifications; voluntary standards must not be reported as law; global group data cannot cross authorization or residency boundaries. Mitigations: D0 typed applicability, regime-qualified independent outcomes, source/authority types, signed activation, local report ports and explicit UNKNOWN; AI proposes scope questions and can never activate packs.

### Initial regulatory packages and qualification

These are source entry points, not comprehensive legal inventories. Regulatory owners confirm current versions, coverage, transitions, supervisory deadlines and applicable forms before activation.

| Pack family | Sources and qualification focus |
|---|---|
| EU | DORA/ITS/RTS in ADR, EBA non-ICT guidance, national authority overlay starting ČNB; separate RoI, notice and resilience test applicability. |
| US | [Federal banking agencies interagency third-party risk guidance](https://occ.treas.gov/news-issuances/news-releases/2023/nr-ia-2023-53.html); charter/supervisor, lifecycle and evidence, applicable notification rules; no fictitious RoI filing. |
| UK | [PRA SS2/21](https://www.bankofengland.co.uk/prudential-regulation/publication/2021/march/outsourcing-and-third-party-risk-management-ss), PRA SS1/21 impact tolerance and FCA profile; important business services, outsourcing/materiality, reporting changes. |
| Singapore | [MAS third-party risk](https://www.mas.gov.sg/regulation/third-party-risk-management), [operational resilience](https://www.mas.gov.sg/regulation/operational-resilience); banks versus merchant banks and non-bank scope, outsourced relevant services and BCM. |
| Hong Kong | [HKMA SA-2 outsourcing](https://brdr.hkma.gov.hk/eng/doc-ldg/spm/current/SA-2), operational resilience OR-2; authorized institution scope, approval/notification, critical operations and testing. |
| Australia | [APRA CPS 230](https://www.apra.gov.au/standards/cps-230), [CPG 230](https://www.apra.gov.au/practice-guides/cpg-230); critical operations, tolerance, material service providers and approved register template. |
| Voluntary/organizational | ISO 22301, ISO 27001 and NIST CSF control references; use authorized source material and organization-defined adoption/assurance, no reproduction of licensed standards or regulatory filing claim. |

Complete G01 before F01; G02 follows F02 and precedes regime-dependent implementation and reporting. F11/F12 define generic renderer and notification ports with EU DORA as reference; each non-EU pack has separate conformance tests and activation. F13 UI selects entity/regime/profile without forcing DORA labels. A00, A03 and A06 carry pack provenance and scope; A07 independently proposes applicability questions. F14 cannot claim full initial scope until the pack qualification, country-specific fixtures and all seven agents are evidenced. No claim of global coverage for undeveloped countries.

### Global backlog

| ID | GitHub issue | Depends on |
|---|---|---|
| G01 | [#20085](https://github.com/JiRaska/open-bank-oss/issues/20085) — Source inventory and applicability | ADR review |
| G02 | [#20086](https://github.com/JiRaska/open-bank-oss/issues/20086) — Versioned pack engine | #20085, #20063 |
| G03 | [#20087](https://github.com/JiRaska/open-bank-oss/issues/20087) — EU/ČNB pack | #20086, #20072, #20073 |
| G04 | [#20088](https://github.com/JiRaska/open-bank-oss/issues/20088) — US pack | #20086, #20073 |
| G05 | [#20089](https://github.com/JiRaska/open-bank-oss/issues/20089) — UK pack | #20086, #20073 |
| G06 | [#20090](https://github.com/JiRaska/open-bank-oss/issues/20090) — Singapore pack | #20086, #20073 |
| G07 | [#20091](https://github.com/JiRaska/open-bank-oss/issues/20091) — Hong Kong pack | #20086, #20073 |
| G08 | [#20092](https://github.com/JiRaska/open-bank-oss/issues/20092) — Australia pack | #20086, #20073 |
| G09 | [#20093](https://github.com/JiRaska/open-bank-oss/issues/20093) — Voluntary/control baseline | #20086, #20066, #20067 |
| A07 | [#20094](https://github.com/JiRaska/open-bank-oss/issues/20094) — Applicability agent | #20075, #20086 |

Additional dependencies: F01 blocked by G01; F11/F12/F13/A03/A06 blocked by G02; F14 blocked by G03–G09 and A07 as well as previous prerequisites. F11/F12 deliver shared interfaces and EU reference output; G03 independently qualifies EU activation, avoiding a cycle. All native dependency links are tracked under #20061.
