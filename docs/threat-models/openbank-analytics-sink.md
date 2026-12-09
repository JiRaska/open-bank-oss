<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-analytics-sink

## Scope and security posture

`openbank-analytics-sink` is an asynchronous Kafka consumer and ClickHouse warehouse writer. It is
not in `rules.yaml: money_path_services`; it authorises no payment and moves no funds. Its principal
assets are the integrity and availability of the analytics record, the confidentiality of customer
identifiers, and the durability of evidence that an erasure was performed.

This revision adds the ADR-0384 customer MCP ingest boundary. Tool calls, MCP connection lifecycle
and payment-proposal facts arrive with a raw party UUID on authenticated in-cluster Kafka topics.
The raw identifier is permitted on that hop, but must not reach the channel's warehouse projection.
The general bronze pipeline continues to use `PayloadMasker`; MCP records use the narrower
`McpChannelProjection` allowlists and `VaultPartyRefDeriver` instead of relying on field-name masking.

The MCP channel is disabled by default through `ANALYTICS_MCP_INGEST_ENABLED=false`. Enabling it is
a deployment decision, not evidence that Vault, ClickHouse, ACLs or the warehouse schema are live.
`McpIngestPrerequisite` refuses boot when the enabled channel has a non-durable or non-capable binding.

## Assets

1. Raw party UUIDs on Kafka, in Vault requests, in the internal `erased_subjects` tombstone and in
   persistent-failure DLQ records.
2. Per-party Vault Transit keys and the derived `party_ref` pseudonyms.
3. Bronze event integrity, 90-day MCP tool-call history and governed gold report definitions.
4. Erasure tombstones and the guarantee that a shredded pseudonym cannot be recreated.
5. Kafka consumer offsets, explicit DLQ evidence and operator audit evidence.

## Data-flow diagram

```text
                         trust boundary: authenticated Kafka / mTLS + ACL
 mcp-service ─────────────── openbank.mcp.customer.tool-calls ───────────────┐
 delegation-service ──────── openbank.delegation.mcp-client-events ──────────┤
 delegation-service ──────── openbank.delegation.payment-proposal-events ────┤
                                                                             v
                                                  ┌────────────────────────────────┐
 party-service ── openbank.party.events ────────> │ AnalyticsConsumer             │
                         PARTY_ERASED only        │  └─ McpPartyErasure           │
                                                  │       └─ ErasureService       │
                                                  └──────────────┬─────────────────┘
                                                                 |
                                                  ┌──────────────v─────────────────┐
 MCP records ───────────────────────────────────> │ McpChannelConsumer             │
                                                  │  ├─ McpChannelProjection       │
                                                  │  └─ PartyRefDeriver            │
                                                  └───────┬───────────────┬────────┘
                                                          |               |
                                 Vault/OpenBao Transit <──┘               └──> ClickHouse
                                 per-party HMAC + key deletion                 tool calls: silver, 90 days
                                 tombstone read before/after create            lifecycle/proposals: bronze
                                                                               abuse rows: 90 days
                                                                               tombstones: no TTL

 persistent dependency failure ── NACK ──> SmallRye dead-letter strategy
                                           └─> openbank.dlq.analytics-sink.mcp-channel-in (30 days)
 malformed/superseded record ─────────────> DeadLetterSink (redacted body + SHA-256), then ACK

 admin-ui BFF ── governed report registry ──> selected gold views only
```

Trust boundaries are Kafka producers to the broker, the sink to Vault/OpenBao, the sink to
ClickHouse, and admin-ui to its governed reporting backend. The reporting registry governs the
admin-ui query path; it does not prove that no other ClickHouse principal can query the underlying
tables. Direct database grants remain a separate operational control.

## STRIDE analysis

| ID | Threat | Control / mitigation | Residual risk |
|---|---|---|---|
| S1 | A forged `PARTY_ERASED` on another subscribed topic destroys a party's MCP key. | `AnalyticsConsumer` honours the event only when both the event type and `McpPartyErasure.PARTY_EVENTS_TOPIC` match. `McpPartyErasure` maps it to the erasable `MCP_PARTY` subject, never to legal-hold `PARTY`. Kafka ACLs and producer authentication remain the outer boundary. | A compromised party-service producer or broker can still emit a genuine-looking erasure. Shred failure is NACKed, but a valid malicious event is intentionally irreversible. |
| S2 | A producer spoofs synthetic or identity metadata to contaminate reports. | `EventAddress` reads transport addressing and `McpChannelProjection` combines transport and payload taint. Silver retains synthetic rows; gold MCP reports filter them. | Kafka producer compromise remains able to falsify business fields within its topic ACL. The sink is not the authenticating authority for producer semantics. |
| T1 | Extra fields smuggle raw party IDs, arguments, amounts or response bodies into durable storage. | `McpChannelProjection.validateToolCall` requires exactly the 13 tool-call v1 fields and closed outcome/reason values. Lifecycle/proposal mappings use explicit allowlists. `McpChannelConsumer` serialises each projected output and refuses it if the raw party UUID survives. | Lifecycle and proposal payloads are only as complete as their producer contracts. Unknown fields are dropped, not preserved for later schema interpretation. |
| T2 | Malformed or superseded facts poison the stream or acquire fabricated identity/time values. | Tool-call parsing never generates an event ID or occurrence time. Deterministic parse/schema failures go to `DeadLetterSink` with a redacted body and content hash, then ACK. | Redacted quarantine preserves a hash and diagnostic class, not enough data to reconstruct the original record. Recovery requires the retained upstream record. |
| T3 | At-least-once delivery double-counts calls, proposals or connections. | Silver and abuse storage use event identity; gold counts use `uniqExact` where duplicate delivery could inflate measurements. The ClickHouse integration fixture includes a redelivered event. | Merge timing and query construction still matter. A new report must preserve the deduplication rule rather than assume physical uniqueness immediately after insert. |
| T4 | An erasure races key creation and leaves a live replacement key. | `ErasureService` records the tombstone and evicts the cache before `VaultCryptoErasure` deletes the key. `VaultPartyRefDeriver` checks `ErasedSubjects` before creation, after creation and after caching; a losing creator shreds the key it just made. | Vault and ClickHouse must both be durable. A tombstone write followed by a failed key deletion leaves the tombstone in place and the operation retryable, not a reported success. |
| R1 | An operator or service denies an erasure, replay or report action. | Erasure decisions and existing backfill operations retain their audit records. The MCP tombstone is the internal record that pseudonym erasure occurred. | This change adds no per-party activity lookup endpoint and no new public operator action. Per-party REST lookup remains outside scope. |
| I1 | Raw party UUID leaks through silver, bronze or a governed report. | `McpChannelConsumer` performs a post-projection raw-value scan before either write. Tool calls store only `party_ref`; erased parties use null. The registry exposes no per-party activity lookup. | The Kafka source records still contain the raw UUID. Pseudonyms are not anonymous data, and a principal with both warehouse and source-system access may correlate other retained fields. |
| I2 | Persistent dependency failure copies the original raw-party record to DLQ. | This is an explicit, bounded exception: the SmallRye DLQ retains the original record for 30 days so it can be repaired and replayed. The KafkaUser has Write/Describe, not Read, on this DLQ. Malformed-record quarantine is different: `McpChannelConsumer` redacts that body. | Broker/DLQ administrators and any separately authorised replay operator can read raw party UUIDs for up to 30 days. DLQ access, replay and deletion need operational audit; this PR does not create a self-service replay endpoint. |
| I3 | `erased_subjects` becomes a public list of erased customers. | The table is sink-internal and has no report-registry entry, mart, Grafana definition or REST lookup in this change. It has no TTL because deleting it would permit key recreation. | The raw subject UUID is deliberately present. Direct ClickHouse entitlements and backups must protect it; registry omission alone is not a database authorization boundary. Restore must reconcile the table against independent erasure evidence. |
| I4 | Abuse views disclose every pseudonym rather than only investigated outliers. | The `mcp-abuse-indicators` registry query applies governed indicator/threshold parameters and returns `party_ref` only at or above the selected threshold. Other MCP gold reports omit `party_ref`; key reuse returns `jkt_ref`, not a party reference. | Thresholds are measurements, not verdicts. Registry governance does not restrict a separately privileged direct ClickHouse user. |
| D1 | Vault or ClickHouse outage causes silent event loss. | Dependency calls use `EventRetry`; persistent failure is NACKed and the configured SmallRye dead-letter strategy parks the record in the explicit MCP DLQ. the Redpanda integration test exercises this path against Redpanda. | Retries delay processing and DLQ retention is finite. Alerts and replay procedures are required; a parked record is not proof that warehouse history is complete. |
| D2 | A disabled/offline adapter appears healthy while dropping telemetry. | `McpIngestPrerequisite` checks key-holder availability, actual crypto-erasure capability, durable tombstones and durable tool-call storage at startup when the channel is enabled. The consumer checks key-holder availability again per record. | Build-time binding and runtime health are different. A boot-time capable adapter can fail later; D1 covers that case. |
| D3 | A new channel's ConfigMap reaches an old image and prevents boot. | Deployment is split: code/channel/schema/ACLs first, then the image rollout, then a follow-up adds `group.id` and `auto.offset.reset`. The KafkaUser covers both interim `openbank-analytics-sink` and target `analytics-sink-mcp` groups. | Enabling the channel remains off until durable bindings and schema are verified. Applying the follow-up out of order can still cause the documented boot failure. |
| E1 | Registry SQL or ClickHouse access is used to bypass report permissions. | MCP report SQL lives in the reviewed admin-ui registry with closed parameter handling and fixed limits. Abuse thresholds are data, not caller-supplied SQL. No direct browser-to-ClickHouse route is added. | The registry is not a fleet-wide ClickHouse authorization layer. Database grants, BFF authentication and admin-ui permission enforcement must be verified independently in the target environment. |
| E2 | Rollback removes compliance state or resurrects erased identities. | Rollback disables `ANALYTICS_MCP_INGEST_ENABLED` or rolls back the image only. It never drops `erased_subjects`, deletes Vault keys as a recovery shortcut, or purges DLQ evidence. | Restoring an old warehouse backup without its tombstones can recreate linkage risk. Restore and rollback procedures must preserve or reconcile tombstones before ingest resumes. |

## Privacy and retention decisions

- `MCP_PARTY` is behavioural and erasable; the existing `PARTY` KYC legal hold is unchanged.
- The Transit key is `<prefix>-mcp_party-<partyId>` (default prefix `analytics`). It is intentionally
  distinct from the older `analytics-party-<partyId>` proposal so channel erasure cannot weaken the
  KYC/category boundary.
- Tool calls and per-party abuse rows expire after 90 days. Lifecycle and proposal facts use the
  existing bronze policy. The tombstone has no TTL and is never a public report.
- tool-call v1 has no page count or requested-window field. No read-sweep score is fabricated
  from latency, response bytes or tool names.
- Synthetic records remain in silver for diagnosis and are excluded from MCP gold baselines.

## Verification and change control

The change is covered by strict projection/consumer unit tests, party-erasure and startup-prerequisite
tests, real OpenBao Transit derivation/race tests, real ClickHouse schema/TTL/report tests, and a real
Redpanda DLQ test. A green test report must be read with its skipped count; an unexecuted integration
test is not evidence of a working adapter. Kafka ACL, topic, DLQ, dotted-key, ClickHouse replay and
threat-model gates provide independent structural checks.

Any new source topic, new raw identifier, direct per-party lookup, new report exposing `party_ref`,
retention change, or change to erasure ordering requires this model to be revisited in the same PR.
