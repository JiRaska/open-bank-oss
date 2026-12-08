# DERIVED from docs/adr/0246-admin-ui-swarm-thread-view-over-temporal-case-history.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-admin-ui/src/app/iaops/cases/page.tsx && echo openbank-admin-ui/src/app/iaops/cases/page.tsx  # case list
test -f 'openbank-admin-ui/src/app/iaops/cases/[caseId]/page.tsx' && echo case-drill-down  # case drill-down
test -f 'openbank-admin-ui/src/app/api/iaops/cases/[caseId]/route.ts' && echo case-bff  # read-only BFF route
git grep -n -E 'EvidenceDetails|evidenceId|correlationId' -- openbank-admin-ui/src/components/agent/CaseRuntimeViews.tsx  # expandable observation provenance
