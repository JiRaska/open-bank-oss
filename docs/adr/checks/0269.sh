# DERIVED from docs/adr/0269-customer-facing-lending-pull-only-offer-surfacing.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'CreditProfileResource' -- openbank-analytics-sink/src/main  # server-derived credit profile
git grep -n -E 'BindingOffer|AcceptOffer|OfferAcceptance' -- openbank-customer-edge/src/main  # required binding offer and acceptance
