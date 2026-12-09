# DERIVED from docs/adr/0382-in-cluster-read-only-alertmanager-digest.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'kind: CronJob' -- openbank-infra/gitops/components/alert-digest  # in-cluster scheduled digest
git ls-files .github/workflows/standing-critical-digest.yml  # prints nothing when the GitHub digest producer is retired
