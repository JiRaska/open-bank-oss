# OIDC client tokens: refresh before expiry

`OidcClientRefreshMarginCustomizer` (libs-runtime, `com.openbank.libs.security`) sets
`refresh-token-time-skew` to **30 seconds** for every Quarkus OIDC client in every service that
depends on libs-runtime: the default client and all named clients. No `application.yaml` needs an
entry (issue #20421).

## Why

A service that calls another one sends a client-credentials token and reuses it until it expires.
Without a margin Quarkus replaces the token only after the expiry second has passed. A token picked
in the last second can be expired when the callee verifies it. The result is a regular `401`, about
once per token lifetime. A caller that retries only logs an error; a caller that does not retry
loses one operation.

## How Quarkus 3.40 behaves

Checked in the `quarkus-oidc-client` 3.40.2.1 sources.

- Despite its name, `quarkus.oidc-client.refresh-token-time-skew` is about the **access** token. The
  token is replaced when `now + skew > expiry` (`Tokens.isAccessTokenWithinRefreshInterval`). The
  check does not look at the grant type.
- A client-credentials response normally has no refresh token. `TokensHelper` then requests a new
  access token with the same grant.
- The property has no default, and a named client (`quarkus.oidc-client.<name>.…`) does **not**
  inherit it from the default client.
- `access-token-expiry-skew` is a different property: it is *added* to the expiry time and makes a
  token live longer. Do not use it for this purpose.
- The margin applies to the OIDC client filters (`@OidcClientFilter`,
  `OidcClientRequestReactiveFilter`) and to injected `Tokens`. Code that calls
  `OidcClient.getTokens()` directly gets a new token on each call and has nothing to refresh.

## Why a config customizer and not a properties file

Named clients inherit nothing, and `META-INF/microprofile-config.properties` cannot hold a wildcard,
so a properties file would need every client name. SmallRye Config default values accept wildcards.
The customizer registers two and never lists a literal key, so services without the OIDC client
extension do not log an "unrecognized configuration key" warning.

## Changing the margin

Default values have the lowest priority, so any service configuration wins, for one client at a time:

```yaml
quarkus:
  oidc-client:
    m2m:
      refresh-token-time-skew: 10S
```

Keep the margin well below the token lifetime. The deployed realm issues service tokens for 300
seconds. If the margin is as long as the lifetime or longer, every call requests a new token.

Inside the margin Quarkus does not fall back to the old token when the refresh fails. If the identity
provider is down, callers therefore start to fail up to 30 seconds earlier than without the margin.

The margin does not cover hand-written token caches that do not use the Quarkus OIDC client. Those
must keep their own margin.

## Tests

- `OidcClientRefreshMarginCustomizerTest` (libs-runtime): discovery, default and named clients,
  override, and no listed key.
- `OidcClientTokenRefreshMarginIT` (interest-service): the running application replaces a short-lived
  token while the old one is still valid. It fails when the customizer is not registered.
