# DERIVED from docs/adr/0324-replace-retired-ingress-nginx-with-gateway-api-on-envoy-gateway.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'kind: HTTPRoute' -- openbank-infra/gitops  # Gateway API routes
git grep -n 'ingress-nginx' -- openbank-infra/gitops  # prints nothing when Phase 5 retires ingress-nginx
