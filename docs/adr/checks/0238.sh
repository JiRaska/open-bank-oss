# DERIVED from docs/adr/0238-copilot-conversation-memory-two-tiers-explicit-only.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'PartyErasureConsumer' -- openbank-copilot-service/src/main  # Tier-1 erasure consumer
git grep -n -E 'LongTermMemory|MemoryFact|memory_facts' -- 'openbank-*/src/main/**'  # required Tier-2 long-term memory
