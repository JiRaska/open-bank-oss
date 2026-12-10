# DERIVED from docs/adr/0246-admin-ui-swarm-thread-view-over-temporal-case-history.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-admin-ui/src/app/iaops/cases/page.tsx && echo openbank-admin-ui/src/app/iaops/cases/page.tsx  # case list
test -f 'openbank-admin-ui/src/app/iaops/cases/[caseId]/page.tsx' && echo case-drill-down  # case drill-down
test -f 'openbank-admin-ui/src/app/api/iaops/cases/[caseId]/route.ts' && echo case-bff  # read-only BFF route
git grep -n -E 'EvidenceDetails|evidenceId|correlationId' -- openbank-admin-ui/src/components/agent/CaseRuntimeViews.tsx  # expandable observation provenance
git grep -n -E 'SecurityIdentity|principal|roles' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/application/CaseThreadService.kt  # required D4 identity/capability context
git grep -n -E 'Audit|audit|channel.*ui' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/application/CaseThreadService.kt  # required D4 UI audit trail
git grep -n -E 'WHERE .*capability|capability[[:space:]]*=[[:space:]]*\?|principal[[:space:]]*=[[:space:]]*\?' -- openbank-case-coordinator-agent/src/main/kotlin/com/openbank/casecoordinator/infrastructure/persistence/CaseThreadReadRepository.kt  # required D4 capability-filtered query
git grep -n -E 'caseId|caseUrl|/iaops/cases' -- openbank-admin-ui/src/components/agent/AgentInsightsPanel.tsx  # required D3 case link
