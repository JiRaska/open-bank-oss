# DERIVED from docs/adr/0392-postings-made-outside-transaction-service-are-recorded-there-as-record-only-transactions.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n '@Path("/api/v1/transactions/record-only")' -- openbank-transaction-service/src/main/kotlin/com/openbank/transaction/infrastructure/rest/RecordOnlyTransactionResource.kt  # record-only transaction endpoint
git grep -n 'RecordOnlyTransactionClient' -- openbank-interest-service/src/main openbank-billing-service/src/main  # required producer clients
git grep -n 'pocket-posting-record-only' -- .github/gates/gates.yaml  # required static record-only pairing gate
git grep -n 'require-journal-origin: true' -- openbank-infra/gitops openbank-transaction-service/src/main/resources/application.yaml  # required enforced journal-origin rollout
