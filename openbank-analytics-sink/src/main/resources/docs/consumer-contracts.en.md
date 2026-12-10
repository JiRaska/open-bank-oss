# Consumer contracts — openbank-analytics-sink

analytics-sink is a consumer in two pact relationships and a provider in one.
This page records the consumer side; the provider side
(`CreditProfile*` verification tests) is documented in the API docs.

## analytics-sink → openbank-account-service

`AccountRegistryPactConsumerTest` publishes
`pacts/openbank-analytics-sink-openbank-account-service.json`. It pins the
initial-load page of `GET /api/v1/accounts/active`:

- the row fields the reconcile projection binds (`id`, `accountNumber`,
  `accountType`, `partyId`, `productId`, `currencyCode`, `openedAt`),
- the default 200-row request and its optional terminal cursor, plus a one-row
  nonterminal page seeded with two existing ACTIVE-account provider states;
  this page requires a non-empty `pagination.nextCursor` and `hasNextPage=true`,
  so a renamed cursor cannot silently truncate the snapshot,
- the unauthenticated refusal (401, ADR-0279 #3).

The provider replays the contract in account-service's
`AccountPactFolderProviderVerificationTest` (positive states) and its
NegativeAuth verification class (refusal state).
The initial-load paging test also verifies the actual 200-row requests and
that the next request echoes the returned opaque cursor.

## Customer MCP Kafka consumers (ADR-0384)

These are Kafka schema/consumer tests, **not additional Pact relationships**. No MCP Pact is added by
this change. `McpChannelProjectionTest` and `McpChannelConsumerTest` exercise strict mapping and
ack/nack behaviour; `McpChannelDlqIT` drives the production consumer against Redpanda and its explicit
DLQ. A test result counts only when the corresponding JUnit report shows it executed, not skipped.

`mcp-channel-in` subscribes to:

- `openbank.mcp.customer.tool-calls`
- `openbank.delegation.mcp-client-events`
- `openbank.delegation.payment-proposal-events`

For tool calls, `ToolCallFactV1` requires exactly these 13 properties and rejects every additional
property:

```text
schemaVersion, eventId, occurredAt, channel, clientId, partyId, tool,
capability, outcome, reason, latencyMs, responseBytes, synthetic
```

`schemaVersion` is integer `1`; `channel` is `customer`; `eventId` is a UUID; `occurredAt` is an ISO
instant; `latencyMs` and `responseBytes` are non-negative integers; `synthetic` is boolean. Only
`partyId`, `capability` and `reason` may be null. Outcome is one of
`SUCCESS | DENIED | UNAVAILABLE | DOWNSTREAM_REJECTED`. Reason is null or one of
`NO_PARTY | GRANT_LOOKUP_UNAVAILABLE | REFUSED | REFUSED_UNAVAILABLE | DOWNSTREAM_REJECTED`.

The consumer derives `decision`, `rejectLayer` and bounded stored values from that contract. It does
not accept superseded `decision`, `rejectLayer`, `pageCount` or `windowDays` properties, and it never
invents a missing event id/time. There is therefore no read-sweep measure in this consumer version.
Malformed or unsupported records are redacted and quarantined; dependency failures follow the
channel's explicit SmallRye DLQ. Lifecycle/proposal events use separate allowlisted projections into
bronze; their producer schemas remain authoritative for those topics.

## Running

```bash
./gradlew :openbank-analytics-sink:consumerPactTest
```

(or `:openbank-analytics-sink:test --tests '*AccountRegistryPactConsumerTest'` inside the full suite).

The generated pact lands in the repo-root `pacts/` directory
(`pact.rootDir`, git-pact convention) and is committed; the
`pact-drift-check` workflow replays it against the provider on every change.
