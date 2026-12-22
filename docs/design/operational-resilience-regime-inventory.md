# Operational resilience — global regulatory source and applicability inventory

ADR-0411, issue #20085 (G01), feeds #20062, #20086 and jurisdiction-specific qualification. Source discovery 2026-12-21. Status: design, legal review pending. This inventory provides traceability and candidate technical mappings; it does not activate a jurisdiction or declare legal coverage. Regional families can be combined where required. Dates and authority forms must be verified by the approving compliance owner for the reference date and entity.

## Applicability inputs

| Fact | Authority | Missing/conflicting evidence |
|---|---|---|
| Bank legal entity, charter/license, home supervisor | Institutional configuration and verified license records, ADR-0394 | Review required; do not infer from country or currency |
| Establishment and allowed activity, host supervisor | Approved institutional/market grants, ADR-0380/0394 | Review required; branch and subsidiary are distinct |
| Group and consolidation perimeter | Approved group register and imported signed/source-bound entity snapshots | Review required; no access to another deployment's source data by default |
| Contracting/receiving establishment and services | Approved arrangement revision and business-function graph | Review required; retain service classifications and source |
| Materiality, critical function, outsourcing, data movement | Approved regime-specific assessment and technical evidence | Unknown stays unknown; materiality may differ between regimes |
| Organizational framework adoption | Governance approval, independently scoped by entity/activity | Do not activate voluntary controls based on geographic location |

Use three distinct applicability outcomes per requirement: APPLICABLE, NOT_APPLICABLE with supported reason, REVIEW_REQUIRED. Candidate scope does not activate a pack. Derive and retain the evidence digest, evaluator revision and pack hash. Expired, missing, unapproved and ambiguous profiles cannot report compliant. Conflicting legal requirements create a review task with both sources, separate resulting risk and filings. No blanket “strictest jurisdiction wins” calculation.

## Source inventory and requirement mapping

Common control references below are design IDs. They map to evidence rather than declaring implementation. Source-specific labels and instruments use original authority terminology; `notification` and `report` requirements are only added to an active pack when official transport and reference-date rules have been confirmed.

| Profile | Authority / source | Scope facts to establish | Candidate control mapping | Open legal review |
|---|---|---|---|---|
| EU ICT | [DORA 2022/2554](https://eur-lex.europa.eu/eli/reg/2022/2554/oj) arts. 8, 11–12, 24–30 | financial entity type, group level, ICT service, critical or important function, authority | inventory, BIA, continuity, tests, due diligence, contract, concentration, exit, notification | exclusions, proportionality, TLPT applicability, notification dates |
| EU ICT contract | [RTS 2024/1773](https://eur-lex.europa.eu/eli/reg_del/2024/1773/oj), [RTS 2025/532](https://eur-lex.europa.eu/eli/reg_del/2025/532/oj) | ICT supporting critical or important function, chain, contracting context | approval, due diligence, subcontracting, contractual change, exit | chain applicability and material part assessment |
| EU ICT reporting | [ITS 2024/2956](https://eur-lex.europa.eu/eli/reg_impl/2024/2956/oj), [EBA RoI](https://www.eba.europa.eu/activities/direct-supervision-and-oversight/digital-operational-resilience-act/preparation-dora-application) | individual/subconsolidated/consolidated reporting scope, record reference date | immutable snapshots, taxonomy and cross-template validation, export and receipt | current technical package and regulator reporting cycle |
| EU non-ICT | [EBA final third-party risk guidelines](https://www.eba.europa.eu/activities/single-rulebook/regulatory-activities/internal-governance/guidelines-third-party-risk-management) | entity scope, non-ICT arrangement, critical or important function, guideline application and transition | inventory, due diligence, risk, subcontracting, contracts, oversight, exit | authoritative final application date, local implementation, transitional review |
| Czech overlay | [ČNB DORA methodology](https://www.cnb.cz/cs/statistika/metodicke-informace/dora/) | authority, reporting scope, versioned SDAT framework, entity type | local report adapter, notices, receipt and remediation | filing schedule, transport/authentication and current validation rules |
| US banking TPRM | [2023 interagency guidance](https://occ.treas.gov/news-issuances/news-releases/2023/nr-ia-2023-53.html) | charter, federal supervisor, relationship, risk and business profile | lifecycle inventory, planning, due diligence, selection, contract, ongoing monitoring, termination and governance | agency-specific rules, reporting/notification requirements, state overlays |
| US operational resilience | [Interagency sound practices](https://www.federalreserve.gov/frrs/guidance/interagency-paper-on-sound-practices-to-strengthen-operational-resilience.htm) | institution size/risk profile, applicable supervisory framework, critical operations/core business lines | impact, dependencies, risk, continuity testing, third-party oversight, reporting to management | applicable size and risk scope, agency-specific supervisory expectations |
| UK outsourcing | [PRA SS2/21](https://www.bankofengland.co.uk/prudential-regulation/publication/2021/march/outsourcing-and-third-party-risk-management-ss) | PRA-regulated entity, outsourcing materiality, third party, local data/access obligations | contract, due diligence, oversight, material arrangement, exit | FCA and PRA rules by license and effective-date changes, reporting/notice scope |
| UK resilience | [PRA SS1/21](https://www.bankofengland.co.uk/prudential-regulation/publication/2021/march/operational-resilience-impact-tolerances-for-important-business-services-ss) | entity scope, important business services, approved impact tolerance | BIA, mapping, scenario testing, self-assessment, remediation | applicable FCA overlay, impact-tolerance metrics and reporting requirements |
| Singapore outsourcing | [MAS third-party risk, Notices 658 and 1121](https://www.mas.gov.sg/regulation/third-party-risk-management) | bank vs merchant bank, licensed activity, outsourced relevant service, materiality | inventory, contract, due diligence, monitoring, notification | current notices, distinctions for non-banks, register/notification requirements |
| Singapore resilience | [MAS operational resilience](https://www.mas.gov.sg/regulation/operational-resilience) | regulated financial institution type, BCM and technology-risk expectations | impact, recovery, continuity testing, cyber/third-party oversight | specific notices and applicable sector guidelines |
| Hong Kong outsourcing | [HKMA SA-2](https://brdr.hkma.gov.hk/eng/doc-ldg/spm/current/SA-2) | authorized institution, outsourced banking-related function, jurisdiction of service | due diligence, contract, advance discussion, monitoring, contingency and audit | actual scope of supervisory discussion and approval |
| Hong Kong resilience | [HKMA OR-2](https://brdr.hkma.gov.hk/eng/doc-ldg/spm/current/OR-2) | authorized institution, critical operations and tolerances | critical operations, dependency mapping, severe plausible scenarios, testing, incidents | effective supervisory texts, specific transition and reporting expectations |
| Australia operational risk / MSP | [APRA CPS 230](https://www.apra.gov.au/standards/cps-230), [CPG 230](https://www.apra.gov.au/practice-guides/cpg-230), [notifications and register](https://www.apra.gov.au/about-us/our-functions/notify-breach-or-incident) | APRA-regulated entity, critical operations, material service provider, risk and disruption tolerance | register, continuity plans, tolerance, third-party lifecycle, notification, change/exit | effective standard edition, material-services-provider template, legal notification conditions |
| Voluntary baseline | [ISO 22301](https://www.iso.org/standard/75106.html), [NIST CSF 2.0](https://csrc.nist.gov/pubs/cswp/29/the-nist-cybersecurity-framework-csf-20/final) | organization-approved adoption and official licensed/source references | continuity and cybersecurity governance mappings | exact version/edition, licensed standard access, assurance scope; no regulatory submission by default |

For each candidate profile G03–G09 records an immutable source revision and precise citation at requirement level, a scoped applicability predicate, type of instrument, owner-approved interpretation, control mapping, approval date, effective range, local deadlines/calendar/timezone and reporting spec where required. Source link alone is not proof of interpretation. Negative scope cases include US guidance not applying to an unrelated EU entity merely because a provider is US domiciled, and branch scope not automatically extending to independent subsidiaries.

## Shared evidence vocabulary and controls

| Control ID | Evidence and evaluation | Implementation |
|---|---|---|
| OR-INVENTORY | Approved party/arrangement/service/chain and source freshness, reference-date history; identity gaps explicit | F03 |
| OR-CLASSIFICATION | Profile-qualified materiality and criticality rationale; no overwrite of other regimes | F03, F06, G02 |
| OR-DUE-DILIGENCE | Approved risk assessment, inherent/residual methodology version, sourced findings, exceptions expiry | F05 |
| OR-CONTRACT | Contract revision, clause-to-requirement spans, legal review, subcontracting terms | F04 |
| OR-IMPACT | Function graph, time-based impacts, approved tolerances and assumptions | F06 |
| OR-CONCENTRATION | Source-stamped deterministic calculation, exposure/denominator and unknowns | F07 |
| OR-CONTINUITY | Plan revision, exercise outcomes, observed recovery and action closure | F08 |
| OR-EXIT | Approved exit readiness, alternatives and actual drill evidence; approval distinct from successful test | F09 |
| OR-MONITOR | Source coverage, liveness, event/periodic review, signal disposition and escalation | F10 |
| OR-FILING | Applicable authority and taxonomy, frozen snapshot/lineage, form validation, submission record, receipt or rejection | F11/F12 |
| OR-OVERSIGHT | Governance and entity scope, maker/checker, dated legal approval, management pack | F02, F13, F14 |

Control reuse does not merge obligations. Example: the same approved contract revision can evidence audit access for EU and UK criteria, but the clause-to-source assessment differs and could pass one regime while remaining unknown for the other. The same BIA measurement can be shared while a UK important business service and an EU critical or important function have distinct definitions. An APRA register and EU RoI use the same arrangement facts with different field/format requirements.

## Scope and acceptance scenarios for G02

All scenarios synthetic. Expected outcomes are engineering contract expectations, not jurisdictional legal opinions.

| Scenario | Expected |
|---|---|
| Approved EU parent with UK branch and independently reviewed activities | EU and UK profiles each evaluated; profiles and approvals are distinct |
| EU entity uses US-based cloud | Provider location alone does not establish US bank supervision; preserve location for applicable due diligence |
| US bank profile with no EU-regulated entity or activity | No DORA filing inferred; scope reason retained |
| Missing charter or authority | REVIEW_REQUIRED, evidence request; no success or assumed home country |
| Country supported but active pack expired | REVIEW_REQUIRED with expired reference; prior frozen output still replays |
| Same dependency meets both EU and APRA materiality definitions under reviewed synthetic packs | Two qualified outcomes and separate report adapters |
| One pack permits a term while another requires change | Both outcomes kept, legal conflict flagged, no automatic approval |
| Voluntary standard selected by organization | Organization control status only; no government filing created |
| Group import with missing entity or unauthorized source | Block affected consolidation; no cross-tenant read or fabricated record |
| New official update received by watcher | Candidate revision and impact review; current approved pack remains pinned pending reviewed activation |

## Review ownership and exit criteria

The institutional compliance owner approves regulatory applicability and deadlines, legal owner approves source interpretation and contractual mapping, operational risk owner approves method and controls, reporting owner validates actual authority forms, privacy/security owners verify local processing and data constraints. Pack approval and enforcement evidence are separate. Unreviewed sources/requirements remain design status; G01 records the discovery and review queue. G03–G09 retain the responsibility to produce approved, activated profiles and repeatable fixtures. G02 does not grant legal authority. For each profile record coverage and gaps in ADR-0379 trace with independent review and linked tests.
