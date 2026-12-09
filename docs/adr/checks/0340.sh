# DERIVED from docs/adr/0340-crs-fatca-information-exchange-reporting-is-a-tax-reporting-service-capability-and-the-sole-tin-consumer.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'CrsFatcaReturnDataAdapter' -- openbank-tax-reporting-service/src/main  # CRS/FATCA data adapter
git grep -n 'UnavailableReturnWireRenderer' -- openbank-tax-reporting-service/src/main  # prints nothing when the CRS/FATCA wire renderer is bound
