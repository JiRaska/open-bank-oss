# DERIVED from docs/adr/0208-admin-ui-consolidation-a-primitive-layer-one-status-vocabulary-and-an-interactive-flow-explainer.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'StatusBadge' -- openbank-admin-ui/src  # shared status primitive
git grep -n 'fetch(' -- 'openbank-admin-ui/src/app/**/page.tsx'  # prints nothing when D4 is complete
