# DERIVED from docs/adr/0327-kernel-owned-outbox-v2.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-libs-runtime/src/test/kotlin/com/openbank/libs/persistence/outbox/OutboxClaimPlanIT.kt && echo OutboxClaimPlanIT.kt  # indexed-claim plan proof
git grep -n 'FOR UPDATE SKIP LOCKED' -- 'openbank-*/src/main/**' ':(exclude)openbank-libs-runtime/src/main/**'  # prints nothing when Phase 4 completes
