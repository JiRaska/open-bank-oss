#!/usr/bin/env python3
"""Apply and verify the reviewed ADR delivery-status reconciliation."""

from __future__ import annotations

import argparse
import json
import pathlib
import re


AUDIT_MARKER = "**Delivery audit (2026-12-08).**"


def _change(
    after: str,
    evidence: str,
    remaining_gap: str,
    note: str,
    checks: list[str],
    followup: str | None = None,
) -> dict:
    decision = {
        "after": after,
        "evidence": evidence,
        "remaining_gap": remaining_gap,
        "note": note,
        "checks": checks,
    }
    if followup is not None:
        decision["followup"] = followup
    return decision


CHANGES: dict[str, dict] = {
    "0208": _change(
        "partial",
        "The admin-ui primitive layer, status vocabulary, layout guard and BPMN/YAML explainer assets are present.",
        "D4's single typed server-data path is incomplete: raw fetch calls remain in app pages.",
        "The visual and explanatory slices are delivered. Raw browser-page fetch calls still falsify the unified data-path decision, so this is partial rather than shipped.",
        [
            "git grep -n 'StatusBadge' -- openbank-admin-ui/src  # shared status primitive",
            "git grep -n 'fetch(' -- 'openbank-admin-ui/src/app/**/page.tsx'  # prints nothing when D4 is complete",
        ],
        "none — D4 still has raw fetch calls in admin-ui application pages",
    ),
    "0214": _change(
        "partial",
        "Audit evidence bundles, credit reconstruction queries, the ClickHouse credit-lifecycle model and evidence-integrity tests exist.",
        "The mandatory disclosure-delivered lifecycle evidence is absent from lending production code.",
        "The reconstruction and evidence-integrity spine is implemented. The accepted lifecycle is not complete until lending records disclosure delivery, so the ADR remains partial.",
        [
            "git grep -n 'EvidenceBundle' -- openbank-audit-service/src/main  # durable evidence bundle",
            "git grep -n -E 'DISCLOSURE_DELIVERED|DisclosureDelivered' -- openbank-lending-service/src/main  # required disclosure lifecycle evidence",
        ],
        "none — lending still lacks the mandatory disclosure-delivered lifecycle evidence",
    ),
    "0221": _change(
        "partial",
        "Campaign Studio, the linear JourneyEditor, four-eyes actions and operator dashboard pages are implemented.",
        "The delivered/opened/clicked/converted engagement stream is not implemented end to end.",
        "The authoring and approval experience is real code, not a plan. Campaign opened and clicked event ingestion remains absent, leaving the measurement slice undelivered.",
        [
            "git grep -n 'JourneyEditor' -- openbank-admin-ui/src  # campaign journey editor",
            "git grep -n -E 'CampaignOpened|CampaignClicked|campaign[.]opened|campaign[.]clicked' -- 'openbank-*/src/main/**'  # required engagement event stream",
        ],
        "none — campaign opened and clicked engagement events remain undelivered",
    ),
    "0228": _change(
        "partial",
        "Party search, /api/entities/resolve and CommandPalette are present in admin-ui.",
        "The facade covers party and IBAN-account resolution; chained resolution, resolution audit and the entity_resolve MCP tool remain absent.",
        "The first entity-resolution facade and global-search surface are delivered. The MCP and chained-resolution portions of the accepted decision are still missing.",
        [
            "git grep -n '/api/entities/resolve' -- openbank-admin-ui/src  # entity-resolution BFF",
            "git grep -n 'entity_resolve' -- openbank-agent-service/src/main openbank-admin-ui/src  # required MCP entity-resolution tool",
        ],
        "none — chained resolution, resolution audit and the entity_resolve MCP tool remain",
    ),
    "0229": _change(
        "partial",
        "Persona definitions, persona-aware Sidebar navigation and role/persona tests exist.",
        "D1–D3 do not yet have one generated role matrix with enforced source/generated parity.",
        "Persona-driven information architecture is implemented in the UI. The single-source generated role matrix and parity control are not, so the delivery status is partial.",
        [
            "git grep -n 'persona' -- openbank-admin-ui/src/lib/auth openbank-admin-ui/src/components/layout  # persona-driven navigation",
            "git grep -n -E 'generateRoleMatrix|roleMatrix[.]generated' -- openbank-admin-ui/src openbank-admin-ui/scripts  # required generated role-matrix parity",
        ],
        "none — the generated role matrix and source/generated parity gate are missing",
    ),
    "0231": _change(
        "partial",
        "Session-backed identity, removal of the technical-account mock path and the shared EntityChip are present.",
        "EntityChip/related-entity adoption is incomplete and Keycloak realm-event forwarding into audit is not implemented.",
        "The identity administration and entity-navigation slices have shipped incrementally. Realm-event audit forwarding and complete entity-chip adoption remain open.",
        [
            "git grep -n 'EntityChip' -- openbank-admin-ui/src  # shared entity-navigation component",
            "git grep -n -E 'KEYCLOAK_REALM_EVENT|KeycloakRealmEvent' -- 'openbank-*/src/main/**'  # required realm-event audit forwarding",
        ],
        "none — realm-event audit forwarding and complete related-entity navigation remain",
    ),
    "0238": _change(
        "partial",
        "Copilot has Postgres conversation history, retention enforcement and PartyErasureConsumer hard deletion.",
        "Tier-2 long-term memory (LongTermMemory/MemoryFact and its store) is absent.",
        "The Tier-1 conversation store and erasure path are delivered. No Tier-2 explicit long-term memory implementation was found, which keeps the two-tier decision partial.",
        [
            "git grep -n 'PartyErasureConsumer' -- openbank-copilot-service/src/main  # Tier-1 erasure consumer",
            "git grep -n -E 'LongTermMemory|MemoryFact|memory_facts' -- 'openbank-*/src/main/**'  # required Tier-2 long-term memory",
        ],
        "none — the explicit Tier-2 long-term memory tier is not implemented",
    ),
    "0246": _change(
        "partial",
        "The /iaops/cases list and drill-down, their BFF routes, thread/timeline/topology rendering, provenance, read-only behavior and distinct honest states are present.",
        "D4 is incomplete: case reads have role checks but no capability-filtered list/thread authorization or UI audit trail. D3 also lacks the case link from AgentInsightsPanel.",
        "The read-only case list, drill-down and provenance views are delivered. D4 capability-filtered access and UI audit, plus the D3 AgentInsightsPanel case link, remain mandatory, so the ADR is partial rather than shipped.",
        [
            "test -f openbank-admin-ui/src/app/iaops/cases/page.tsx && echo openbank-admin-ui/src/app/iaops/cases/page.tsx  # case list",
            "test -f 'openbank-admin-ui/src/app/iaops/cases/[caseId]/page.tsx' && echo case-drill-down  # case drill-down",
            "test -f 'openbank-admin-ui/src/app/api/iaops/cases/[caseId]/route.ts' && echo case-bff  # read-only BFF route",
            "git grep -n -E 'EvidenceDetails|evidenceId|correlationId' -- openbank-admin-ui/src/components/agent/CaseRuntimeViews.tsx  # expandable observation provenance",
            "git grep -n -E 'SecurityIdentity|principal|roles' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/application/CaseThreadService.kt  # required D4 identity/capability context",
            "git grep -n -E 'Audit|audit|channel.*ui' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/application/CaseThreadService.kt  # required D4 UI audit trail",
            "git grep -n -E 'WHERE .*capability|capability[[:space:]]*=[[:space:]]*\\?|principal[[:space:]]*=[[:space:]]*\\?' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/infrastructure/persistence/CaseThreadReadRepository.kt  # required D4 capability-filtered query",
            "git grep -n -E 'caseId|caseUrl|/iaops/cases' -- openbank-admin-ui/src/components/agent/AgentInsightsPanel.tsx  # required D3 case link",
        ],
        "none — D4 capability-filtered case access and UI audit plus the D3 AgentInsightsPanel case link remain",
    ),
    "0251": _change(
        "partial",
        "The independent-review workflow, money-path/governance scope and proof-of-review artifacts exist.",
        "Paid review is manual-dispatch and flag-gated; automatic ready_for_review triggering is absent.",
        "The review control and evidence format are delivered. Automatic invocation for a PR marked ready for review is not, so the operating model remains partial.",
        [
            "git grep -n 'AGENT_REVIEW_API_ENABLED' -- .github/workflows/agent-review.yml  # gated independent-review workflow",
            "git grep -n 'ready_for_review' -- .github/workflows/agent-review.yml  # required automatic paid-review trigger",
        ],
        "none — automatic ready_for_review invocation of the independent paid review is missing",
    ),
    "0269": _change(
        "partial",
        "Consent/distress gates, one credit journey, server-side credit profiles/quotes and AI-level controls are implemented.",
        "A binding offer and customer acceptance path is not present at the customer edge.",
        "The pull-only surfacing and server-pricing slices are delivered. The accepted journey cannot be marked shipped before its binding offer/acceptance path exists.",
        [
            "git grep -n 'CreditProfileResource' -- openbank-analytics-sink/src/main  # server-derived credit profile",
            "git grep -n -E 'BindingOffer|AcceptOffer|OfferAcceptance' -- openbank-customer-edge/src/main  # required binding offer and acceptance",
        ],
        "#6214 — binding offer and customer acceptance remain outside the delivered credit journey",
    ),
    "0277": _change(
        "partial",
        "The openbank-batch/openbank-dr runner configuration, DR RBAC and quarterly restore workflow exist.",
        "D3 still lacks proven chaos Scenario A/RTO execution and the attestation burn-down tracked by #4755/#2365.",
        "Cluster-capable runner infrastructure is now present. The accepted resilience evidence is incomplete until the chaos scenario, measured RTO and attestation burn-down are demonstrated.",
        [
            "git grep -n -E 'openbank-batch|openbank-dr' -- openbank-infra/aws/envs/sandbox-platform .github/workflows  # batch and DR runner lanes",
            "git grep -n -E 'Scenario A.*(PASS|attested)|RTO.*(PASS|attested)' -- docs/bcp docs/runbooks  # required attested chaos Scenario A and RTO",
        ],
        "#4755, #2365 — chaos Scenario A, measured RTO and attestation burn-down remain unproven",
    ),
    "0278": _change(
        "partial",
        "SECURITY.md, disclosure/support runbooks, conformity classification and signed CycloneDX/SBOM release evidence exist; #9879–#9881 are closed.",
        "Operational CRA readiness remains unproven: #9882/#9883 are open, including a named owner, tabletop exercise and evidence for the 24-hour reporting path.",
        "The policy, support-period and SBOM slices are delivered, so the former planned status was stale. The remaining gap is exercised vulnerability-handling operations, not absence of the policy or SBOM machinery.",
        [
            "test -f SECURITY.md && echo SECURITY.md  # coordinated vulnerability-disclosure policy",
            "git grep -n 'CycloneDX' -- .github/workflows  # release SBOM generation",
            "git grep -n -E 'tabletop (exercise )?(held|completed)|exercise (held|completed)' -- SECURITY.md docs/runbooks  # required completed CRA tabletop evidence",
        ],
        "#9883 — named ownership, tabletop exercise and 24-hour reporting-path evidence remain open",
    ),
    "0282": _change(
        "partial",
        "The loyalty ledger, customer edge, admin UI and analytics are implemented.",
        "D6–D9 personal offering overlays and household gift/community-tree capabilities are not implemented.",
        "Lípa has a real loyalty and operator/customer surface. The later personal-offering and household/community decisions remain undelivered.",
        [
            "test -d openbank-loyalty-service/src/main && echo openbank-loyalty-service  # loyalty production service",
            "git grep -n 'PersonalOfferingOverlay' -- 'openbank-*/src/main/**'  # required personal-offering overlay",
        ],
        "none — D6–D9 personal offerings and household gift/community capabilities remain",
    ),
    "0301": _change(
        "partial",
        "Wealth declared holdings, customer-edge net-worth composition and the corresponding contracts are present.",
        "D3 promotion of a declaredHoldingId into lending collateral is absent.",
        "Declared holdings and net-worth composition are delivered. Lending does not consume a declared holding as collateral, leaving the cross-domain decision partial.",
        [
            "test -f openbank-customer-edge/src/main/kotlin/com/openbank/customeredge/infrastructure/rest/NetWorthComposer.kt && echo NetWorthComposer.kt  # edge composition",
            "git grep -n 'declaredHoldingId' -- openbank-lending-service/src/main  # required D3 collateral promotion",
        ],
        "none — D3 declared-holding promotion into lending collateral is missing",
    ),
    "0310": _change(
        "partial",
        "Referral program drafting/publishing, loyalty earn and customer capability slices are present.",
        "D2 reward posting and D4 benefit-application outcome ports/events are design-only.",
        "The growth lifecycle has delivered referral and loyalty slices. Reward settlement and benefit application outcomes are not implemented, so it remains partial.",
        [
            "git grep -n 'ReferralProgram' -- 'openbank-*/src/main/**'  # referral program implementation",
            "git grep -n -E 'ReferralRewardPostingPort|ReferralRewardPosted|BenefitApplied|BenefitApplicationFailed' -- 'openbank-*/src/main/**'  # required reward settlement and benefit outcomes",
        ],
        "none — D2 reward posting and D4 benefit-application outcomes remain unimplemented",
    ),
    "0312": _change(
        "partial",
        "TrustedPayee, delegation policy/payee approvals and customer-edge recurring approvals exist.",
        "Legacy account SigningRule code remains and the full payment-rail/deprecation scope is unfinished.",
        "The delegation-centered business-signing slice is delivered. The legacy account signing model has not been removed and rail adoption is incomplete.",
        [
            "git grep -n 'TrustedPayee' -- openbank-delegation-service/src/main  # delegation trusted payees",
            "git grep -n 'SigningRule' -- openbank-account-service/src/main  # prints nothing when the legacy account signing model is removed",
        ],
        "none — legacy account SigningRule removal and full payment-rail adoption remain",
    ),
    "0324": _change(
        "partial",
        "Gateway API/Envoy Gateway resources and broad HTTPRoute migration are present.",
        "Phase 5 is incomplete because ingress-nginx applications and component ingresses remain.",
        "The Gateway migration is substantial and no longer merely planned. Retained ingress-nginx artifacts falsify completion of the retirement phase.",
        [
            "git grep -n 'kind: HTTPRoute' -- openbank-infra/gitops  # Gateway API routes",
            "git grep -n 'ingress-nginx' -- openbank-infra/gitops  # prints nothing when Phase 5 retires ingress-nginx",
        ],
        "none — remaining ingress-nginx applications and component ingresses must be retired",
    ),
    "0327": _change(
        "partial",
        "The shared outbox kernel, OutboxClaimPlanIT, conformance kit, service migrations and adoption gates exist.",
        "Phase 4 fleet adoption is incomplete; manual FOR UPDATE SKIP LOCKED implementations remain outside libs-runtime.",
        "The kernel and a non-empty fleet adoption are delivered. Manual service-specific claim SQL remains, so the fleet-migration decision is partial.",
        [
            "test -f openbank-libs-runtime/src/test/kotlin/com/openbank/libs/persistence/outbox/OutboxClaimPlanIT.kt && echo OutboxClaimPlanIT.kt  # indexed-claim plan proof",
            "git grep -n 'FOR UPDATE SKIP LOCKED' -- 'openbank-*/src/main/**' ':(exclude)openbank-libs-runtime/src/main/**'  # prints nothing when Phase 4 completes",
        ],
        "none — manual outbox claim SQL remains outside the shared kernel",
    ),
    "0328": _change(
        "partial",
        "Langfuse web/worker 4.50.0, ClickHouse, Valkey, S3 and retention configuration exist; #11759 closed with end-to-end masking evidence.",
        "Adopted LLM-as-judge evaluators and annotation queues are not configured.",
        "The v4 platform and upstream PII-masking prerequisite are delivered. The two adopted review capabilities remain absent; the gap is not the already-completed PII guardrail.",
        [
            "git grep -n '4.50.0' -- openbank-infra/gitops/components/ai-platform  # Langfuse v4 web and worker",
            "git grep -n -E 'LlmAsJudge|LLMAsJudge|AnnotationQueue' -- openbank-infra/gitops/components/ai-platform 'openbank-*/src/main/**'  # required adopted evaluators and annotation queues",
        ],
        "none — LLM-as-judge evaluators and human annotation queues are not adopted",
    ),
    "0334": _change(
        "partial",
        "Both pension services, jurisdiction packs, lifecycle UI/tests and the real PensionFundRestAdapter/FundAdministrationPort integration exist.",
        "External DISTRIBUTOR/BANK_WRAPPER bindings and the full deployment/distribution scope remain undelivered.",
        "The pension platform and the real inter-service REST port are implemented. External distributor and bank-wrapper integration, not the internal fund-administration port, is the remaining gap.",
        [
            "git grep -n 'class PensionFundRestAdapter' -- openbank-pension-service/src/main  # real fund-administration REST adapter",
            "git grep -n -E 'DistributorFundAdapter|BankWrapperAdapter' -- openbank-pension-service/src/main openbank-pension-fund-service/src/main  # required external distribution bindings",
        ],
        "none — external distributor and bank-wrapper bindings plus deployment rollout remain",
    ),
    "0336": _change(
        "partial",
        "PensionReturnDataAdapter now has real REST sources, catalogue/lifecycle/scheduler support and golden/integration tests; UNSOURCED is empty and SDAT is deliberately unavailable by D5.",
        "PSP31-04 pensionersBetween still counts distinct payment-instruction contracts by created_at/status instead of pensioners as of the reference date.",
        "The source read models are delivered and the unavailable SDAT renderer is an accepted limitation. One mandatory figure still uses instruction-creation semantics, which can count pending instructions, omit continuing pensions and rewrite history.",
        [
            "git grep -n 'class PensionReturnDataAdapter' -- openbank-tax-reporting-service/src/main  # pension return read models",
            "git grep -n 'pensionersBetween' -- openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/reporting/PgParticipantReportingQueries.kt  # prints nothing when the instruction-created-at proxy becomes an as-of pensioner count",
        ],
        "none — PSP31-04 still needs an as-of pensioner count instead of instruction-created-at semantics",
    ),
    "0340": _change(
        "partial",
        "The CRS/FATCA return family, party/account/income sources and reporting catalogue exist.",
        "D4 has no verified/bound CRS/FATCA XML or EPO wire renderer; UnavailableReturnWireRenderer remains bound.",
        "CRS/FATCA data assembly is implemented. The tax-information-exchange schema explicitly leaves wire rendering unverified and the production renderer unavailable, so the reporting decision remains partial.",
        [
            "git grep -n 'CrsFatcaReturnDataAdapter' -- openbank-tax-reporting-service/src/main  # CRS/FATCA data adapter",
            "git grep -n 'UnavailableReturnWireRenderer' -- openbank-tax-reporting-service/src/main  # prints nothing when the CRS/FATCA wire renderer is bound",
        ],
        "none — verified and bound CRS/FATCA XML/EPO wire rendering remains undelivered",
    ),
    "0341": _change(
        "partial",
        "Product-revision pinning exists in several modules and check-product-revision-pinned.py measures adoption.",
        "Seven-module adoption and enforced full-fleet gating are incomplete.",
        "The product-revision mechanism and an adoption checker are delivered. The checker still reports pending adoption in enforce mode, so the single-source decision is not fleet-complete.",
        [
            "test -f .github/scripts/check-product-revision-pinned.py && echo check-product-revision-pinned.py  # adoption checker",
            "python3 .github/scripts/check-product-revision-pinned.py --root . --enforce  # enforced full-fleet product-revision adoption",
        ],
        "none — remaining modules must adopt pinned revisions before the gate can enforce cleanly",
    ),
    "0353": _change(
        "shipped",
        "openbank-libs-fincrime owns the shared rail vocabulary and one threshold, the old enum baseline count is zero, and PID no longer supplies a default customer risk score.",
        "",
        "The complete vocabulary-consolidation build axis is present: shared types, one threshold, drained baseline entries and no PID-assigned default risk. This is repository delivery, not a claim about external deployment.",
        [
            "git grep -n -E 'enum class (AmlCaseSeverity|ScreeningRole|ScreeningMatchStatus|ScreeningDecision|ScreeningPolicy|FraudVerdict)' -- openbank-libs-fincrime/src/main  # shared financial-crime vocabulary",
            "git grep -n -E 'enum class (AmlCaseRiskLevel|FraudVerdict|ScreeningDecision|ScreeningMatchStatus|ScreeningRole)([^A-Za-z0-9_]|$)' -- 'openbank-*/src/main/**' | grep -v '^openbank-libs-fincrime/'  # prints nothing when duplicate rail enums are removed",
            "grep -E '#1343(5|9)' .github/scripts/enum-reference-data-baseline.txt  # prints nothing when the old baseline entries are drained",
            "git grep -n 'POTENTIAL_HIT_BLOCK_THRESHOLD = ' -- 'openbank-*/src/main/**/*.kt'  # one shared screening threshold",
            "git grep -n 'amlRiskScore = AmlRiskScore.LOW' -- openbank-pid-service/src/main  # prints nothing when PID stops assigning a risk rating",
        ],
    ),
    "0366": _change(
        "partial",
        "The artifact lock/resolver, ECR Public mirror configuration and mirror workflow exist.",
        "The direct-download call-site sweep, enforced resolver gate and current mirror/manifest evidence are incomplete.",
        "Pinned resolution and an external mirror are delivered. The resolver gate is not yet enforced for the fleet and current mirror completeness is not established by local files alone.",
        [
            "test -f .github/scripts/check-artifact-lock.py && echo check-artifact-lock.py  # pinned artifact lock checker",
            "grep -n 'id: ci-artifact-fetch-via-resolver' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced resolver gate",
        ],
        "none — direct-download migration, enforced resolver gating and mirror evidence remain",
    ),
    "0371": _change(
        "partial",
        "Monitoring counters, SHADOW packs, four-eyes, suspicious-transaction reports and REST/integration tests are implemented.",
        "ACTIVE rollout evidence and the declared aml-no-customer-surface gate are absent.",
        "Slices 1–3 provide a real monitoring and case-management implementation. Monitoring is still shadow-oriented and the no-customer-surface control is not registered, so the operating model is partial.",
        [
            "git grep -n 'MonitoringEvaluator' -- openbank-aml-service/src/main  # transaction-monitoring evaluator",
            "grep -n 'id: aml-no-customer-surface' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced no-customer-surface gate",
        ],
        "none — ACTIVE monitoring rollout evidence and the no-customer-surface gate remain",
    ),
    "0372": _change(
        "partial",
        "The V44 constraint trigger and LedgerStorageInvariantIT enforce balance and append-only behavior at storage level.",
        "The ledger-journal-rewrite-declared gate and required performance evidence are absent.",
        "Database-enforced invariants are delivered. Static rewrite governance and performance evidence remain mandatory unfinished components.",
        [
            "test -f openbank-ledger-service/src/test/kotlin/com/openbank/ledger/integration/LedgerStorageInvariantIT.kt && echo LedgerStorageInvariantIT.kt  # storage-invariant integration proof",
            "grep -n 'id: ledger-journal-rewrite-declared' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced journal-rewrite gate",
        ],
        "none — the journal-rewrite gate and performance evidence remain undelivered",
    ),
    "0373": _change(
        "partial",
        "Step 1 is present: ledger Postgres has three instances and Kafka has a two-node broker-only pool beside the existing broker. The manifests still explicitly leave synchronous commit unset and Kafka defaults at RF 1/min.insync 1.",
        "Runbook steps 2–4 are incomplete: synchronous quorum commit, topic RF 3, cluster RF 3/min.insync 2 and the final acknowledged-but-lost drill are not delivered.",
        "Only step 1 of the durability rollout is present. Three database instances and three brokers alone do not provide the accepted durability profile; steps 2–4 and the failure drill remain, so the ADR stays partial.",
        [
            "git grep -n 'instances: 3' -- openbank-infra/gitops/components/ledger/postgres.yaml  # step 1: three ledger database instances",
            "git grep -n -A4 'synchronous:' -- openbank-infra/gitops/components/ledger/postgres.yaml  # required step 2: ANY 1 quorum with dataDurability required",
            "git grep -n -E '^[[:space:]]+replicas: 3$' -- 'openbank-infra/gitops/components/**/kafka.yaml'  # required step 3: declared topics at RF 3",
            "git grep -n 'default.replication.factor: 3' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: cluster RF 3",
            "git grep -n 'min.insync.replicas: 2' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: minimum in-sync 2",
            "git grep -n -E 'offsets.topic.replication.factor: 3|transaction.state.log.replication.factor: 3|transaction.state.log.min.isr: 2' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: internal-topic durability",
            "grep -n 'acknowledged-but-lost' docs/bcp/dr-test-log.md  # required dated durability drill entry",
        ],
        "none — complete runbook steps 2–4 (synchronous quorum, RF 3/min.insync 2) and record the final durability drill",
    ),
    "0374": _change(
        "partial",
        "The shared admission chain, domestic-payment adoption, generic HELD state and AML four-eyes integration exist.",
        "Not every mandated rail/limit/AML/fraud path is adopted and payment-admission-chain-adopted is not registered.",
        "The ordered control chain has a real shared implementation and initial rail adoption. Fleet-wide money-path admission is not enforced, leaving later phases incomplete.",
        [
            "git grep -n -E 'PaymentAdmissionChain|AdmissionHold' -- 'openbank-*/src/main/**'  # shared admission chain and hold",
            "grep -n 'id: payment-admission-chain-adopted' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced fleet-adoption gate",
        ],
        "none — all mandated rails and the enforced payment-admission adoption gate remain",
    ),
    "0382": _change(
        "partial",
        "The GET-only relay, daily CronJob, S3/IAM integration and restrictive network policy are present.",
        "A live daily handoff and scheduled adoption are unproven; the GitHub standing-critical digest workflow remains.",
        "The in-cluster producer is implemented and scheduled in GitOps. The operational cutover is incomplete while the old GitHub digest producer remains and no live handoff evidence is recorded.",
        [
            "git grep -n 'kind: CronJob' -- openbank-infra/gitops/components/alert-digest  # in-cluster scheduled digest",
            "git ls-files .github/workflows/standing-critical-digest.yml  # prints nothing when the GitHub digest producer is retired",
        ],
        "#6432 — observe the live in-cluster handoff and retire the GitHub digest workflow",
    ),
    "0388": _change(
        "partial",
        "TraceContractProfile, sampler/heap conventions, authored docs and the trace-contract-heap ratchet exist; six modules were baselined at decision time and five remain.",
        "Five baseline modules still need explicit test heap declarations and documentation burn-down.",
        "The hermetic trace contract and ratchet are delivered. The baseline has shrunk from six to five, but the remaining entries prevent marking the sweep shipped.",
        [
            "test -f .github/scripts/check-trace-contract-heap.py && echo check-trace-contract-heap.py  # trace/heap ratchet",
            "git grep -n -E '^    \"openbank-(anacredit-service|incentive-service|onboarding-service|security-scanner|vop-service)\"' -- .github/scripts/check-trace-contract-heap.py  # prints nothing when the five remaining baseline modules are drained",
        ],
        "#16805 — five baselined modules still need the trace-contract heap burn-down",
    ),
    "0389": _change(
        "partial",
        "SAFE-class OpenTofu/runtime/schedule knobs and the enforced configuration inventory are implemented.",
        "The follow-up CI guard for newly hardcoded numeric workflow env values is absent.",
        "Operational tuning is available through governed configuration and registered variables. The companion guard against new numeric literals has not shipped, so the control set is partial.",
        [
            "python3 .github/scripts/check-config-inventory.py  # enforced operational-knob inventory",
            "git ls-files '.github/scripts/*hardcoded*numeric*' '.github/scripts/*numeric*env*'  # required numeric-env follow-up guard",
        ],
        "none — the CI guard against newly hardcoded numeric workflow env values is missing",
    ),
    "0392": _change(
        "partial",
        "The transaction-service record-only operation, ledger-origin verification, authorization, alerts and tests exist.",
        "Interest and billing producer clients, the static pairing gate, settlement, runtime/backfill evidence and enforced journal-origin configuration remain incomplete.",
        "The transaction-service record-only operation, ledger-origin verification, authorization, alerts and tests are implemented. Interest and billing producer clients, the static pairing gate, settlement, historical/runtime evidence and the final require-journal-origin rollout remain undelivered.",
        [
            "git grep -n '@Path(\"/api/v1/transactions/record-only\")' -- openbank-transaction-service/src/main/kotlin/com/openbank/transaction/infrastructure/rest/RecordOnlyTransactionResource.kt  # record-only transaction endpoint",
            "git grep -n 'RecordOnlyTransactionClient' -- openbank-interest-service/src/main openbank-billing-service/src/main  # required producer clients",
            "git grep -n 'pocket-posting-record-only' -- .github/gates/gates.yaml  # required static record-only pairing gate",
            "git grep -n 'require-journal-origin: true' -- openbank-infra/gitops openbank-transaction-service/src/main/resources/application.yaml  # required enforced journal-origin rollout",
        ],
        "#17822, #17823, #17826, #17837, #17825 — producer wiring, static gate, settlement, backfill/runtime evidence and journal-origin rollout remain",
    ),
    "0394": _change(
        "partial",
        "Markets, manifests, offering-axis migrations, governed envelopes and pack-hash stability controls exist.",
        "The market-pack-authoring-parity and market-manifest-signed-references gates are absent.",
        "The generic offering model has substantial production and governance implementation. Two explicitly required parity/signature gates remain undelivered.",
        [
            "git grep -n 'pack-hash-stability' -- .github/gates/gates.yaml  # existing pack-hash stability control",
            "git grep -n -E 'id: (market-pack-authoring-parity|market-manifest-signed-references)' -- .github/gates/gates.yaml  # required authoring-parity and signed-reference gates",
        ],
        "none — market authoring parity and signed manifest-reference gates remain missing",
    ),
    "0397": _change(
        "partial",
        "libs-restriction, the Ledger fence, legal process handling and Legal Cases UI are implemented.",
        "Legal enforcement must remain disabled until S2b Balance-funded permit issuance; later S3+ adoption is incomplete.",
        "The shared restriction model and initial Legal Orders slices are delivered. The posting-permit prerequisite and later adoption phases keep the operating model partial.",
        [
            "test -d openbank-libs-restriction/src/main && echo openbank-libs-restriction  # shared restriction library",
            "git grep -n -E 'BalanceFundedPermit|BALANCE_FUNDED_PERMIT' -- openbank-ledger-service/src/main openbank-delegation-service/src/main  # required S2b Balance-funded permit issuance",
        ],
        "#16324, #17926, #6646 — S2b Balance-funded permits and later Legal Orders adoption remain",
    ),
    "0399": _change(
        "partial",
        "The step_up_required contract, policy/checker, passkey re-authentication UI and focused tests exist.",
        "Step-up is still shadow/rollout limited and D4 end-to-end audit evidence is absent.",
        "High-impact actions can challenge staff through a real passkey flow. Full activation and the accepted audit-evidence loop are not yet demonstrated.",
        [
            "test -f openbank-admin-ui/src/components/auth/StepUpPrompt.tsx && echo StepUpPrompt.tsx  # passkey challenge UI",
            "git grep -n -E 'StepUpAudited|step_up_(completed|succeeded)' -- openbank-audit-service/src/main openbank-admin-ui/src  # required D4 step-up audit evidence",
        ],
        "none — full step-up activation and D4 end-to-end audit evidence remain",
    ),
    "0400": _change(
        "partial",
        "McpSpendingMandate, narrowing/expiry enforcement, routes, production required=true, connect defaults and domestic/SEPA initiationOrigin are implemented.",
        "The remaining mandated rail/event scope is incomplete, including initiationOrigin beyond domestic and SEPA payment.",
        "The customer mandate and enforcement path is live in code and enabled in production configuration. Origin marking has not reached every mandated rail, so the accepted scope remains partial.",
        [
            "git grep -n 'class McpSpendingMandate' -- openbank-delegation-service/src/main  # customer spending-mandate aggregate",
            "git grep -n 'initiationOrigin' -- openbank-fx-service/src/main openbank-sepa-instant-service/src/main  # required remaining-rail agent-origin marking",
        ],
        "none — remaining payment rails and event/origin propagation must adopt the mandate scope",
    ),
}

UNCHANGED_REVIEW: dict[str, dict] = {
    "0368": {
        "evidence": "The workflow_run lane and DEPLOY_AFTER_SERVICES_CI_ENABLED=true exist, but post-enablement push Auto deploy failures 42674367265, 42593592189 and 42574990320 still contain PENDING_BUILD. The saved logs show affected services; timing/causality is not sufficient to prove the new lane completed its burn-down.",
        "remaining_gap": "A clean measured window without PENDING_BUILD is still required before promotion.",
    }
}


def _replace_front_matter(text: str, decision: dict) -> str:
    end = text.find("\n---\n", 4)
    if not text.startswith("---\n") or end < 0:
        raise ValueError("ADR has no front matter")
    front = text[4:end]
    body = text[end + 5 :]
    front, count = re.subn(
        r"(?m)^delivery-status:\s*\S+\s*$",
        f"delivery-status: {decision['after']}",
        front,
    )
    if count != 1:
        raise ValueError("ADR must have exactly one delivery-status")
    front = re.sub(r"(?m)^followup:.*\n?", "", front)
    if decision["after"] == "partial":
        followup = decision["followup"].replace("\\", "\\\\").replace('"', '\\"')
        front = front.replace(
            f"delivery-status: {decision['after']}",
            f'delivery-status: {decision["after"]}\nfollowup: "{followup}"',
            1,
        )
    return "---\n" + front + "\n---\n" + body


def _add_audit_note(body: str, note: str) -> str:
    if AUDIT_MARKER in body:
        return re.sub(
            rf"(?m)^{re.escape(AUDIT_MARKER)}[^\n]*$",
            lambda _: f"{AUDIT_MARKER} {note}",
            body,
            count=1,
        )
    match = re.search(r"(?m)^# ADR-\d{4}[^\n]*\n", body)
    if not match:
        raise ValueError("ADR has no H1")
    at = match.end()
    return body[:at] + f"\n{AUDIT_MARKER} {note}\n" + body[at:]


def _add_delivery_checks(body: str, checks: list[str]) -> str:
    if not checks or "```bash\n" + "\n".join(checks) in body:
        return body
    block = "```bash\n" + "\n".join(checks) + "\n```\n"
    section = re.search(r"(?m)^###? Delivery check[^\n]*\n", body)
    if section:
        # The executable-check generator recognizes exactly one H2 section. Older ADRs
        # sometimes used H3, so normalize it instead of adding a second logical section.
        heading = re.sub(r"^###", "##", section.group(0), count=1)
        body = body[: section.start()] + heading + body[section.end() :]
        section = re.search(r"(?m)^## Delivery check[^\n]*\n", body)
        assert section is not None
        next_section = re.search(r"(?m)^## ", body[section.end() :])
        at = section.end() + next_section.start() if next_section else len(body)
        prose = re.sub(r"(?ms)^```bash\n.*?^```\n?", "", body[:at]).rstrip()
        return prose + "\n\n" + block + "\n" + body[at:].lstrip("\n")
    compliance = re.search(r"(?m)^## Compliance impact", body)
    at = compliance.start() if compliance else len(body)
    return body[:at].rstrip() + "\n\n## Delivery check\n\n" + block + "\n" + body[at:].lstrip("\n")


def apply_decision(text: str, decision: dict) -> str:
    """Return one ADR with its reviewed status, audit note and local falsifiers."""
    updated = _replace_front_matter(text, decision)
    head, body = updated.split("\n---\n", 1)
    body = _add_audit_note(body, decision["note"])
    body = _add_delivery_checks(body, decision.get("checks", []))
    return head + "\n---\n" + body


def build_decisions(evidence: list[dict]) -> dict[str, dict]:
    decisions = {}
    for record in evidence:
        number = record["number"]
        before = record["delivery_status"]
        change = CHANGES.get(number, {})
        review = UNCHANGED_REVIEW.get(number, {})
        decisions[number] = {
            "file": record["file"],
            "before": before,
            "after": change.get("after", before),
            "evidence": change.get(
                "evidence",
                review.get(
                    "evidence",
                    "Repository-wide reference/history inventory and candidate review proved no status correction; the current status is retained conservatively.",
                ),
            ),
            "remaining_gap": change.get("remaining_gap", review.get("remaining_gap", "")),
        }
        for key in ("followup", "note", "checks"):
            if key in change:
                decisions[number][key] = change[key]
    return decisions


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    root = pathlib.Path(args.root)
    audit = root / "scripts/adr-audit"
    registry = json.loads((root / "docs/adr/index.json").read_text(encoding="utf-8"))
    decisions = build_decisions(registry["adrs"])
    decision_path = audit / "review-decisions.json"
    expected = json.loads(decision_path.read_text(encoding="utf-8"))
    if args.check:
        # "before" is historical review metadata. The committed registry necessarily
        # contains the reconciled status, so it cannot reproduce the original value.
        current_review = {
            number: {key: value for key, value in decision.items() if key != "before"}
            for number, decision in decisions.items()
        }
        expected_review = {
            number: {key: value for key, value in decision.items() if key != "before"}
            for number, decision in expected.items()
        }
        if current_review != expected_review:
            raise SystemExit("review-decisions.json is stale")
        for number, decision in decisions.items():
            path = root / "docs/adr" / decision["file"]
            match = re.search(r"(?m)^delivery-status:\s*(\S+)", path.read_text(encoding="utf-8"))
            if not match or match.group(1) != decision["after"]:
                raise SystemExit(f"ADR-{number} status differs from review-decisions.json")
        print(f"ADR reconciliation: {len(decisions)} decisions verified")
        return 0
    # Both generation and --apply are reproducible from committed files. The registry
    # supplies current filenames/statuses; the reviewed file preserves historical "before".
    for number, decision in decisions.items():
        previous = expected.get(number, {})
        if "before" in previous:
            decision["before"] = previous["before"]
    decision_path.write_text(json.dumps(decisions, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    if args.apply:
        for number, change in CHANGES.items():
            path = root / "docs/adr" / decisions[number]["file"]
            path.write_text(apply_decision(path.read_text(encoding="utf-8"), decisions[number]), encoding="utf-8")
    counts: dict[str, int] = {}
    for decision in decisions.values():
        counts[decision["after"]] = counts.get(decision["after"], 0) + 1
    print(f"ADR reconciliation: {len(CHANGES)} corrections; {dict(sorted(counts.items()))}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
