# DERIVED from docs/adr/0312-business-payment-signing-multi-signature-approval-and-trusted-payees.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'TrustedPayee' -- openbank-delegation-service/src/main  # delegation trusted payees
git grep -n 'SigningRule' -- openbank-account-service/src/main  # prints nothing when the legacy account signing model is removed
