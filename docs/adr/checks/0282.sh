# DERIVED from docs/adr/0282-lipa-loyalty-ecosystem-financial-health-rewards-personal-offerings.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -d openbank-loyalty-service/src/main && echo openbank-loyalty-service  # loyalty production service
git grep -n 'PersonalOfferingOverlay' -- 'openbank-*/src/main/**'  # required personal-offering overlay
