# Inbound token verification — openbank-campaign-service

Inbound bearer tokens are verified by the `quarkus.oidc` block in `application.yaml`.

- A JWT signed by a realm key is verified locally against the realm's JWKS. No call to Keycloak.
- A token that cannot be verified locally (an opaque token, or a JWT whose signing key cannot be
  resolved) is sent to Keycloak's `token/introspect` endpoint, authenticated as
  `quarkus.oidc.client-id` with `quarkus.oidc.credentials.secret`.

The secret is read from `OIDC_CLIENT_SECRET`, the variable the outbound `quarkus.oidc-client` block
already uses and the deployment already mounts. Before 2026-12-01 the inbound block named the
client-id without the secret, so Keycloak answered `401 invalid_client` and a token that needed
introspection was rejected even when valid. The Loki rule `OidcIntrospectionClientAuthFailed`
alerts if any service logs that failure again.
