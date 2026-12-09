# DERIVED from docs/adr/0374-payment-admission-one-ordered-pre-execution-control-chain-with-a-generic-hold.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n -E 'PaymentAdmissionChain|AdmissionHold' -- 'openbank-*/src/main/**'  # shared admission chain and hold
grep -n 'id: payment-admission-chain-adopted' -A4 .github/gates/gates.yaml | grep 'mode: enforced'  # required enforced fleet-adoption gate
