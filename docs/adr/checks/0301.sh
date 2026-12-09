# DERIVED from docs/adr/0301-wealth-service-declared-holdings-and-net-worth-composition.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-customer-edge/src/main/kotlin/com/openbank/customeredge/infrastructure/rest/NetWorthComposer.kt && echo NetWorthComposer.kt  # edge composition
git grep -n 'declaredHoldingId' -- openbank-lending-service/src/main  # required D3 collateral promotion
