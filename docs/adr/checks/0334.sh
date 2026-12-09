# DERIVED from docs/adr/0334-pension-fund-platform.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'class PensionFundRestAdapter' -- openbank-pension-service/src/main  # real fund-administration REST adapter
git grep -n -E 'DistributorFundAdapter|BankWrapperAdapter' -- openbank-pension-service/src/main openbank-pension-fund-service/src/main  # required external distribution bindings
