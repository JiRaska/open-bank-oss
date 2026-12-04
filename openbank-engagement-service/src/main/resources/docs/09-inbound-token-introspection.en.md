# Inbound token verification — openbank-engagement-service

Inbound bearer tokens are verified by the `quarkus.oidc` block in `application.yaml`.

- A JWT signed by a realm key is verified locally against the realm's JWKS. No call to Keycloak.
- A token that cannot be verified locally (an opaque token, or a JWT whose signing key cannot be
  resolved) is sent to Keycloak's `token/introspect` endpoint, authenticated as
  `quarkus.oidc.client-id` with `quarkus.oidc.credentials.secret`.

The secret is read from `OIDC_CLIENT_SECRET`, the same variable the outbound `quarkus.oidc-client`
block uses. Without it Keycloak answers `401 invalid_client` and the request is rejected even when
the token is valid. campaign-service failed this way on 2026-12-01.

The `oidc-inbound-introspection-secret` gate enforces that every inbound block naming a client-id
also supplies its secret (#17800).
