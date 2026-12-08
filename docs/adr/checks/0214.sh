# DERIVED from docs/adr/0214-credit-lifecycle-audit-evidence.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'EvidenceBundle' -- openbank-audit-service/src/main  # durable evidence bundle
git grep -n -E 'DISCLOSURE_DELIVERED|DisclosureDelivered' -- openbank-lending-service/src/main  # required disclosure lifecycle evidence
