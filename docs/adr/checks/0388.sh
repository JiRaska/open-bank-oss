# DERIVED from docs/adr/0388-trace-contract-evidence-conventions-and-the-test-jvm-heap-budget.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f .github/scripts/check-trace-contract-heap.py && echo check-trace-contract-heap.py  # trace/heap ratchet
git grep -n -E '^    "openbank-(anacredit-service|incentive-service|onboarding-service|security-scanner|vop-service)"' -- .github/scripts/check-trace-contract-heap.py  # prints nothing when the five remaining baseline modules are drained
