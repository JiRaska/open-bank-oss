# DERIVED from docs/adr/0366-ci-fetches-external-tools-and-charts-through-a-pinned-lock-a-resolver-and-a-mirror-outside-github.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f .github/scripts/check-artifact-lock.py && echo check-artifact-lock.py  # pinned artifact lock checker
grep -n 'id: ci-artifact-fetch-via-resolver' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced resolver gate
