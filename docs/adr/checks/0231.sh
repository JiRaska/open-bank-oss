# DERIVED from docs/adr/0231-backoffice-identity-admin-no-mock.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'EntityChip' -- openbank-admin-ui/src  # shared entity-navigation component
git grep -n -E 'KEYCLOAK_REALM_EVENT|KeycloakRealmEvent' -- 'openbank-*/src/main/**'  # required realm-event audit forwarding
