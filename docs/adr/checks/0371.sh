# DERIVED from docs/adr/0371-aml-transaction-monitoring-and-suspicious-transaction-reporting-operating-model.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'MonitoringEvaluator' -- openbank-aml-service/src/main  # transaction-monitoring evaluator
grep -n 'id: aml-no-customer-surface' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced no-customer-surface gate
