# DERIVED from docs/adr/0372-database-enforced-ledger-invariants-balance-and-append-only-at-the-storage-layer.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-ledger-service/src/test/kotlin/com/openbank/ledger/integration/LedgerStorageInvariantIT.kt && echo LedgerStorageInvariantIT.kt  # storage-invariant integration proof
grep -n 'id: ledger-journal-rewrite-declared' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced journal-rewrite gate
