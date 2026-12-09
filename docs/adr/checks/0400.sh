# DERIVED from docs/adr/0400-customer-spending-mandates-per-account-time-boxed-scopes-and-agent-origin-marking-for-customer-mcp-connections.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'class McpSpendingMandate' -- openbank-delegation-service/src/main  # customer spending-mandate aggregate
git grep -n 'initiationOrigin' -- openbank-fx-service/src/main openbank-sepa-instant-service/src/main  # required remaining-rail agent-origin marking
