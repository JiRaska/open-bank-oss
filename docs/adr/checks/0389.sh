# DERIVED from docs/adr/0389-operational-knobs-are-configuration-not-pull-requests.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
python3 .github/scripts/check-config-inventory.py  # enforced operational-knob inventory
git ls-files '.github/scripts/*hardcoded*numeric*' '.github/scripts/*numeric*env*'  # required numeric-env follow-up guard
