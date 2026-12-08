# DERIVED from docs/adr/0228-unified-entity-resolution-search.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n '/api/entities/resolve' -- openbank-admin-ui/src  # entity-resolution BFF
git grep -n 'entity_resolve' -- openbank-agent-service/src/main openbank-admin-ui/src  # required MCP entity-resolution tool
