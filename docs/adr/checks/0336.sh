# DERIVED from docs/adr/0336-pension-regulatory-returns.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'class PensionReturnDataAdapter' -- openbank-tax-reporting-service/src/main  # pension return read models
git grep -n 'pensionersBetween' -- openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/reporting/PgParticipantReportingQueries.kt  # prints nothing when the instruction-created-at proxy becomes an as-of pensioner count
