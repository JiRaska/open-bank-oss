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
- the `pagination` object of a terminal page (`hasNextPage: false`, no
  `nextCursor` — the provider omits the cursor on the last page, so this
  single-row state cannot pin it; a cursor-bearing interaction needs a provider
  state with more rows than the page limit),
- the unauthenticated refusal (401, ADR-0279 #3).

The provider replays the contract in account-service's
`AccountPactFolderProviderVerificationTest` (positive states) and its
NegativeAuth verification class (refusal state).

## Running

```bash
./gradlew :openbank-analytics-sink:consumerPactTest
```

(or `:openbank-analytics-sink:test --tests '*AccountRegistryPactConsumerTest'` inside the full suite).

The generated pact lands in the repo-root `pacts/` directory
(`pact.rootDir`, git-pact convention) and is committed; the
`pact-drift-check` workflow replays it against the provider on every change.

## Customer MCP channel topics (ADR-0384 D2/D3) — the shape analytics-sink reads

No producer for two of the three topics is on `main` yet, so this is the contract the consumer
implements; producers are welcome to add fields (unknown fields are DROPPED, never stored).

- **`openbank.mcp.customer.tool-calls`** (`mcp.customer.tool-call.v1`): `eventId`, `occurredAt`,
  `clientId`, `partyId`, `tool`, `capability`, `decision` (`allow|deny`), `outcome`
  (`success|error|rejected`), `rejectLayer`, `rejectReason` (ADR-0384 D1 enums), `latencyMs`,
  `responseBytes`, `pageCount`, `windowDays`, `schemaVersion`; synthetic via the ADR-0252 header.
  Values outside the closed sets are stored as `other`.
- **`openbank.delegation.mcp-client-events`**: `eventType` whose suffix is the state
  (`…Activated|Revoked|Expired|Suspended|Reinstated`; `McpClient…` types file as `MCP_CLIENT`),
  `aggregateId` or `grantId`, `partyId` or `grantorPartyId`, `clientId`, `granteeType`,
  `capabilities`, `expiresAt`, `reasonCode`, `jktRef`. The record must name its aggregate: one whose
  only id is the party is quarantined.
- **`openbank.delegation.payment-proposal-events`**: the ADR-0383 D6 v1 events as published today;
  `amount`, `payloadSha256` and `executedPaymentId` are dropped at the sink.
