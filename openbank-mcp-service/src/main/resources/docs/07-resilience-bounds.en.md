# Resilience bounds — openbank-mcp-service

Operational reference for the declarative resilience configuration seeded in
`application.yaml` by the 2026-10 fleet sweep (billing #1682 convention). The
values below are held by the enforced CI gates `rest-client-timeouts` and
`datasource-pool-self-heal`; loosening them requires an explicit owner decision
in this file's service, not a silent edit.

## REST client timeouts

An unbounded wait on an upstream call is a defect in itself: one slow upstream
holds caller threads until the pool exhausts and the failure surfaces several
services away from its cause.

| Client | connect-timeout | read-timeout |
|---|---|---|
| `account-service` | 2000 | 5000 |
| `balance-service` | 2000 | 5000 |
| `consent-service` | 2000 | 5000 |
| `transaction-service` | 2000 | 5000 |

## Reactive datasource pool self-heal

Quarkus leaves `idle-timeout` / `max-lifetime` / `max-size` off by default, so a
transient DB blip that poisons pooled connections wedges the service until a pod
restart — with every health probe green (billing #1682: ~8h unreachable against a
healthy DB). These bounds make the pool discard suspect connections on its own.

- `idle-timeout` evicts a dead idle connection within the cleaner period.
- `max-lifetime` is the hard ceiling on how long any wedge can survive.
- `max-size` bounds a reconnect storm.

Configured values:

- `idle-timeout: 5M`
- `max-lifetime: 30M`
- `max-size: 20`



## JSON-RPC input bounds

Every caller-supplied value on `POST /mcp` is bounded before it is reflected, audited or
forwarded (`McpInputBounds`, #16628):

- U+0000 anywhere in the decoded body (keys or values, any depth) → HTTP 400, JSON-RPC
  `-32602`, before dispatch. Not audited; logged without the payload.
- Tool names, unknown methods and invalid ids are echoed at most 64 characters, then
  `...[truncated]`.
- `list_transactions.limit`: integer in `1..200`, default `50` when absent; anything else
  is `-32602`.
- Audit `argument_keys`: at most 32 keys, each at most 64 characters.
- `accountRef` on those tools must match `^acr_[A-Za-z0-9_-]{43}$` and resolve within the caller's own scope (#16678), or the call is `-32602`.
- `accountId` on `get_balance` / `list_transactions` / `get_statement` must be a canonical IBAN (uppercase, no spaces; shape and libs-domain
  mod-97) before consent-service is called; otherwise `-32602`.
- Every NUL refusal increments `openbank.mcp.input_refused{reason="nul"}` (closed tag set).

## Customer-channel shared store

`mcp.customer.shared-store-timeout-ms` (250 ms) bounds every Valkey command of the customer channel's
DPoP replay store and D5.3 budgets. A timeout, a refused connection or an unexpected reply answers
**503** on that request and never admits it; the store is never bypassed for the per-pod fallback. The
Valkey client has no readiness check (`quarkus.redis.health.enabled: false`), so a store outage takes
the customer channel down without making the staff path unready.

## Chaos verification (#16617 layer 7)

`McpCustomerChaosIT` holds these bounds against real faults injected by Toxiproxy between the service and
each dependency it calls. The Keycloak stand-in serves the customers realm's key set.

| Fault | Expected answer |
|---|---|
| Valkey down or slower than its timeout | 503 on every customer method, no challenge, within the store timeout; recovers when Valkey returns |
| Valkey down, hosted-OAuth client assertion | not authenticated |
| Keycloak down or hanging, token signed by a key the tenant has never seen | 401 at the OIDC tenant |
| Keycloak down, token signed by a key the tenant already cached | still verified (the cached key is used, the signature is still checked) |
| Keycloak back with a rotated key | the rotated key verifies within one forced-refresh interval (30 s) |
| balance-service slower than its read timeout | transport error within 5 s, never treated as a refused customer token |

A connection Valkey drops mid-command (Vert.x `CONNECTION_CLOSED`, which is a `Throwable` but not an
`Exception`) is a 503 like any other store failure. Before the chaos layer found it, the request escaped
as a 500. It was still refused, but with the wrong status, and the error body named the client's
internal type.

## OIDC forced JWKS refresh

`token.forced-jwk-refresh-interval` is 30 s on the staff, customers and customers-hosted tenants. A token
signed by a key the tenant has not cached forces one JWKS fetch. Quarkus then refuses another forced fetch
for the interval, even after a failed fetch. With the 10-minute default, a Keycloak outage that spanned a
key rotation refused every token signed by the new key for up to 10 minutes afterwards. At 30 s the load
stays bounded: at most one JWKS request per tenant every 30 s, however many unknown or forged `kid` values
arrive.

None of the customer read clients has a circuit breaker. During a downstream outage every call waits for
the full read timeout.
