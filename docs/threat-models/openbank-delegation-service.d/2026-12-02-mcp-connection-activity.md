- **2026-12-02 — MCP connection activity, client name and last use (#16650).** New internal ingest
  `POST /api/v1/delegations/mcp-client/activity` (action `delegation.mcp-client.activity.record`)
  and edge read `GET …/mcp-connect/customer/connections/{id}/activity` (action
  `delegation.mcp-connect.customer.read`). **Spoofing:** ingest is admitted only for mcp-service's
  own service-account, keyed on the principal ID in `delegation_rest_ext.rego` (never a principal
  type) and re-checked in code by verified client id; the customer-party header is refused. A record
  lands only on a connection of the (party, client) it names, resolved in SQL, so a compromised
  caller cannot write into another customer's history by guessing a connection id. **Information
  disclosure:** the read answers 404 for an unknown and a foreign connection alike (no existence
  oracle); entries hold tool name, capability, outcome enum and time only — no arguments, results,
  account ids, IPs or key thumbprints. **Tampering:** `occurred_at` is clamped to the database clock
  and records older than one hour are dropped, so injected timestamps cannot reorder the view.
  **DoS:** batches are capped at 100, `last_used_at` is coalesced to one write per connection per 5
  minutes, retention purges past 90 days in bounded chunks. **Erasure (ADR-0118):** a new
  `PARTY_ERASED` consumer deletes the party's activity and last-use stamp and writes a tombstone
  (`mcp_connection_activity_erased_parties`) that makes ingest refuse every later record for that
  party, so a grant left ACTIVE cannot re-create erased history. Delegation had no erasure consumer
  before this; grants are authority records and are deliberately not revoked by erasure here. The
  consumer ships gated **OFF** (`openbank.delegation.party-erasure-consumer.enabled`, default false)
  until its KafkaUser ACLs and DLQ topic are applied. **Residual risk while it is off:** erasure of
  activity relies only on the 90-day retention purge, and no tombstone is written, so an erased
  party's still-active connection keeps recording until retention or revocation. Owner action:
  enable the switch once the `kafka` application has synced. Ingest validates per record (a
  malformed one is dropped and counted in `openbank_delegation_mcp_activity_rejected_total{reason}`).
  The activity cursor is unsigned and is not a guard; every page query is re-scoped by party and
  connection, and an out-of-range cursor is a 400.
