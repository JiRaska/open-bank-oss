# DERIVED from docs/adr/0394-generic-offering-model-licensed-entities-distribution-and-core-as-a-service.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'pack-hash-stability' -- .github/gates/gates.yaml  # existing pack-hash stability control
git grep -n -E 'id: (market-pack-authoring-parity|market-manifest-signed-references)' -- .github/gates/gates.yaml  # required authoring-parity and signed-reference gates
