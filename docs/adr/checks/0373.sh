# DERIVED from docs/adr/0373-production-durability-profile-synchronous-quorum-for-ledger-class-databases-and-a-replicated-kafka.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'instances: 3' -- openbank-infra/gitops/components/ledger/postgres.yaml openbank-infra/gitops/components/kafka/kafka.yaml  # replicated stateful profile
grep -n 'acknowledged-but-lost' docs/bcp/dr-test-log.md  # required dated durability drill entry
