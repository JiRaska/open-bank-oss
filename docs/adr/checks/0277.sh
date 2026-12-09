# DERIVED from docs/adr/0277-cluster-capable-runner.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n -E 'openbank-batch|openbank-dr' -- openbank-infra/aws/envs/sandbox-platform .github/workflows  # batch and DR runner lanes
git grep -n -E 'Scenario A.*(PASS|attested)|RTO.*(PASS|attested)' -- docs/bcp docs/runbooks  # required attested chaos Scenario A and RTO
