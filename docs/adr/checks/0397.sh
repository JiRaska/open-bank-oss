# DERIVED from docs/adr/0397-legal-orders-operating-model-and-a-shared-account-restriction-model.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -d openbank-libs-restriction/src/main && echo openbank-libs-restriction  # shared restriction library
git grep -n -E 'BalanceFundedPermit|BALANCE_FUNDED_PERMIT' -- openbank-ledger-service/src/main openbank-delegation-service/src/main  # required S2b Balance-funded permit issuance
