# DERIVED from docs/adr/0229-roles-single-source-persona-ia.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'persona' -- openbank-admin-ui/src/lib/auth openbank-admin-ui/src/components/layout  # persona-driven navigation
git grep -n -E 'generateRoleMatrix|roleMatrix[.]generated' -- openbank-admin-ui/src openbank-admin-ui/scripts  # required generated role-matrix parity
