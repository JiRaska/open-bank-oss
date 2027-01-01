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

The hosted bank MCP client applies a five-second Vert.x response-idle timeout and a
separate five-second coroutine deadline covering request acquisition and the full response.

## Outbox dispatch (ADR-0321, #11604)

`McpAuditOutboxDispatcher` and `McpToolCallOutboxDispatcher` each admit one
scheduled drain at a time per instance, with a 30 s timeout. Their custom send
profiles both set a 5 s timeout per attempt. Audit claims one row at a time to
preserve chain order. Tool calls can publish up to 16 different aggregates
concurrently (`OutboxDispatch.SEND_CONCURRENCY`).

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

## Connection activity side path (#16650)

Every customer-channel `tools/call` offers one activity record (registered tool, capability,
outcome, time, and the connection or grant it ran under) to `ConnectionActivityRecorder`. The offer
is non-blocking: the queue is bounded (`mcp.customer.activity.queue-capacity`, default 2000) and a
full queue drops the record. A single daemon thread posts batches of at most 100 to
delegation-service every `mcp.customer.activity.flush-interval-ms` (default 2000) on the existing
`delegation-service` client timeouts; a failed post drops its batch. Nothing on this path can slow
or fail the tool call.

Metric `openbank_mcp_customer_connection_activity_total{result}` with `result` in
`queued | dropped | accepted | failed` (`accepted` = delegation answered 2xx for the batch) — no party, client, connection or key tags. A sustained
`dropped` or `failed` rate means customers see a thinner activity history in the app; the audit
trail is unaffected.

## Downstream circuit breakers (stream-I chaos finding)

The downstream read clients each carry a SmallRye `@CircuitBreaker` and `@Bulkhead`, using the fleet `read` profile values (ADR-0321): 10-call window, 50 % failure ratio, 5 s open, 2 successes to close, 50 concurrent. This covers the customer balance and transaction reads, the delegation grant resolve, the hosted proposal status, statements, and SEPA and domestic payment confirmations.
- **What trips it.** Only outages count: a 5xx (mapped to `McpDownstreamFault`) or a transport failure. A 4xx is the downstream's answer and never opens the breaker.
- **Open breaker.** The call fails at once with `CircuitBreakerOpenException`. Callers already turn that into an UNAVAILABLE refusal, never a policy denial.
- **No retry and no FT timeout.** The configured read timeout stays as it is, and a retry would multiply the wait during the outage. The sites therefore declare `ResilienceProfiles.CUSTOM`.
- **Metrics.** SmallRye FT exports `ft_circuitbreaker_state_current{method,state}` and `ft_circuitbreaker_opened_total{method}`.
- **Not covered yet.** The account-service client inherits its operations from a generated interface, so it gets its breaker once #17983's read-only `AccountReadApi` lands.

## Chaos verification (#16617 layer 7)

`McpCustomerChaosIT` holds these bounds against real faults injected by Toxiproxy between the service and
each dependency it calls. The Keycloak stand-in serves the customers realm's key set.

| Fault | Expected answer |
|---|---|
| Valkey down or slower than its timeout | 503 on every customer method, no challenge, within the store timeout; recovers when Valkey returns |
| Valkey down, hosted-OAuth client assertion | not authenticated |
| Keycloak down or hanging, token signed by a key the tenant has never seen | 401 at the OIDC tenant |
| Keycloak down, token signed by a key the tenant already cached | still verified (the cached key is used, the signature is still checked) |
| Keycloak back with a rotated key | the customer chaos test allows 45 s for the rotated key to verify |
| balance-service slower than its read timeout | transport error within 5 s, never treated as a refused customer token |

A connection Valkey drops mid-command (Vert.x `CONNECTION_CLOSED`, which is a `Throwable` but not an
`Exception`) is a 503 like any other store failure. Before the chaos layer found it, the request escaped
as a 500. It was still refused, but with the wrong status, and the error body named the client's
internal type.

## OIDC forced JWKS refresh

`token.forced-jwk-refresh-interval` is 30 s on the staff, customers and customers-hosted tenants. A token
signed by a key the resolver has not cached can trigger a forced fetch. The interval throttles
forced refreshes even after a failure, and shortens the delay to another attempt compared with
the 10-minute default. It does not impose a hard limit on concurrent fetches or on requests across
replicas. JWKS requests have a 5 s response-idle timeout. This limits periods without data
after connecting. It does not impose a total duration limit.

For clients protected by a circuit breaker, the timeout bounds apply to calls the breaker allows
through. An open breaker fails immediately.
