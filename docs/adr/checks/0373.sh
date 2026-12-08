# DERIVED from docs/adr/0373-production-durability-profile-synchronous-quorum-for-ledger-class-databases-and-a-replicated-kafka.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'instances: 3' -- openbank-infra/gitops/components/ledger/postgres.yaml  # step 1: three ledger database instances
git grep -n -A4 'synchronous:' -- openbank-infra/gitops/components/ledger/postgres.yaml  # required step 2: ANY 1 quorum with dataDurability required
git grep -n -E '^[[:space:]]+replicas: 3$' -- 'openbank-infra/gitops/components/**/kafka.yaml'  # required step 3: declared topics at RF 3
git grep -n 'default.replication.factor: 3' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: cluster RF 3
git grep -n 'min.insync.replicas: 2' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: minimum in-sync 2
git grep -n -E 'offsets.topic.replication.factor: 3|transaction.state.log.replication.factor: 3|transaction.state.log.min.isr: 2' -- openbank-infra/gitops/components/kafka/kafka.yaml  # required step 4: internal-topic durability
grep -n 'acknowledged-but-lost' docs/bcp/dr-test-log.md  # required dated durability drill entry
