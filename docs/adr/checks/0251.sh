# DERIVED from docs/adr/0251-independent-model-review-of-money-path-and-governance-prs.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'AGENT_REVIEW_API_ENABLED' -- .github/workflows/agent-review.yml  # gated independent-review workflow
git grep -n 'ready_for_review' -- .github/workflows/agent-review.yml  # required automatic paid-review trigger
