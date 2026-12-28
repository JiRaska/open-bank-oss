# Data

This page documents the outbox lifecycle and selected parts of the data model; the rest is not yet written up.

## Outbox retention (SENT rows)

`delegation_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.

## Organization delegation authority

Preview and offer resolve the actor's current mandate from party-service. An
organization delegation requires explicit sole signing authority with a quorum
of one. A joint mandate or incomplete representation evidence needs a separate
statutory signing workflow. Employee approval groups retain their own
management and operation rules.

At offer creation the grant stores the signing human and, for an organization,
the verified sole mandate ID. Acceptance rechecks the issuing organization's
mandate and confirms that the accepting human can sign for the grantee. The
grantee's SCA challenge belongs to that human. Organization offers created
without verified issuance evidence require a new offer. Existing individual
offers remain eligible after party-service verifies the grantor.

## Resource-ownership reads, per resource type (ADR-0375 D5)

A grant is authority in itself once a product service projects it, so before an offer is minted this
service asks the service that OWNS the resource whether the grantor really owns it. The answer is
fail-closed in both failing directions: `NOT_OWNED` refuses, and so does `UNVERIFIABLE` — a lookup
that could not be performed is not permission.

A 404 from the owning service is a definite answer, not a failed lookup: an unknown resource is
`NOT_OWNED`, and an unknown principal in party-service is `DENIED`. Any other error status, a timeout
or a refused connection is `UNVERIFIABLE`. Decide by the HTTP status: the REST client throws the same
exception type for every error status, never `NotFoundException` (#19315).

The same holds for two other lookups (#19337). A party unknown to pid-service is ineligible, so an
offer to it is refused with 422. An SCA challenge unknown to sca-service is asked for once and does
not count as a failure in the circuit breaker.

| resource type | asked of | status |
|---|---|---|
| `ACCOUNT`, `SAVINGS_GOAL` | account-service (a savings goal is keyed on its owning account, ADR-0153) | resolved |
| `CARD` | card-issuance-service | resolved |
| `DOCUMENT` | document-service `GET /api/v1/documents/{id}/owner`, action `document.verifyOwnership` | resolved (ADR-0375 D5) |
| `PAYMENT`, `STATEMENT` | nothing — see below | always `UNVERIFIABLE`, so every such offer is refused |

The document read uses the NAMED `m2m` OIDC client, so it authenticates as
`service-account-openbank-delegation` (ROLE_API only) and not as the shared `openbank-services`
identity, which document-service refuses for that action. `M2mOidcClientIdentityWiringTest` pins the
client selection.

`PAYMENT` and `STATEMENT` are refused by measurement, not because the work is unfinished.
statement-service is addressed by `accountId` and holds no statement object with an id of its own,
so a `STATEMENT` resource id refers to nothing its owning service can resolve. A payment id resolves
in no single service: six rails own payments and nothing maps an id to its rail. Neither type has an
owner to ask, so both stay refused until those pairs leave the capability matrix.

### Preset catalog corrections are forward migrations (ADR-0375 D7)

The role-preset catalog is seeded by migration, and a preset can be wrong in a way nothing notices
while the enforcement around it is also wrong. `Účetní` and `Pokladník` grant
`ACCOUNT_READ_BALANCES` without `ACCOUNT_VIEW_DETAILS`; that was invisible for as long as the edge's
account-detail read asked for the balances capability. V33 adds the missing capability to both
presets.

It touches the CATALOG only. Grants already minted are immutable snapshots — a grant carries what
the grantor agreed to at the time, and widening one afterwards would be this service editing
somebody's mandate. An existing grantee of those two roles keeps balances and transactions and
loses the account-detail drill-down until the grantor re-shares from the corrected preset.

## Spend reservations settled by the payment outcome (ADR-0249 D3 amendment, #16000)

A domestic-payment spend reservation is settled by what happened to the payment, not by the rail
having accepted it. `DomesticPaymentOutcomeConsumer` reads `openbank.domestic.payment.events`
(group `delegation-service-domestic-payment-outcomes`) and dispatches on the `ce-type` header:

| Event | Reservation |
|---|---|
| `domestic.payment.status-changed`, `newStatus` SETTLED | RESERVED → CONFIRMED |
| … REJECTED, CANCELLED; `domestic.delegated-spend.finalized-absent` | RESERVED → RELEASED |
| … RETURNED | RESERVED or CONFIRMED → RELEASED (the only way out of CONFIRMED) |
| no `reservationId`, a non-terminal status, `created`, `held` | unchanged (`ignored`) |
| any other or missing `ce-type`, unreadable body | unchanged (`unrecognised`, alerted) |

A redelivered outcome is a no-op; a contradicting one is acked and counted as `conflict`. Every
record is counted in `openbank_delegation_payment_outcome_events_total{outcome}`. Only a failed
write is dead-lettered, to `openbank.dlq.delegation.domestic-payment-events-in`.

The consumer is off until `OPENBANK_DELEGATION_PAYMENT_OUTCOME_CONSUMER_ENABLED=true`; while off,
the channel does not exist. Switch-on order: this consumer, then the rail's reservation binding,
then the edge stops confirming on the rail's 2xx.

## MCP client grantees (ADR-0383 D3)

A grant records whether its recipient is a party (the default for older grants) or a registered
assistant client. On the authorized grant list and detail routes, `granteeType` identifies that
recipient and `granteeClientId` names the OAuth client for an assistant grant. Its
`granteePartyId` is a compatibility UUID derived from the client identifier. Use the registered
identifier to display the assistant. The read response omits the proof-key thumbprint and the
connection binding.

The OpenBank app activates grants for the accounts and capabilities the customer approves.
A direct client is bound to its proof key. A hosted client is bound to the approved connection.
The allowed capabilities cover account reads and payment drafts. Executing a payment requires
separate customer approval in the bank app.

The general party grant offer and acceptance paths remain reserved for party recipients. The
ordinary party lifecycle publisher excludes assistant grants so its consumers cannot apply
party rights to an assistant.

- **Lookup for mcp-service:** `POST /api/v1/delegations/mcp-client/resolve` returns the ACTIVE
  `MCP_CLIENT` grants for the triple (grantor, client id, DPoP key thumbprint). Only mcp-service's own
  service-account may call it (OPA `delegation.mcp-client.resolve` plus an in-code client-id check).
  The answer carries only grant id, resource type and id, capabilities and `validTo`; an empty list
  is the refusal.

The internal balance-read authorization component selects one active grant for the requested account
and checks account ownership before recording the issuer proof claim. It returns the grant ID,
account ID and validity deadline only after the first claim commits. The HTTP entry point requires the
dedicated bank issuer service account. The issuer must independently verify the DPoP evidence, and
the downstream balance route must enforce the account binding and current grant.

The balance-service grant recheck is reserved to its dedicated reader identity. It re-reads the
grant by ID and verifies the customer, MCP client, account, capability and current validity window
before returning an empty success response.

## `delegation_payment_proposals` (V38, ADR-0383 D6)

Payment **proposals** made by a customer-connected MCP client under an ACTIVE `MCP_CLIENT` grant.
A row moves no money. It holds the immutable instruction (operation type, debtor account, payee
IBAN and name, amount, currency, reference), `payload_sha256` over its canonical form (domain tag,
proposal id, party, every instruction field), the grant and client it was made under, and a
one-way status: `PENDING → APPROVED | REJECTED | EXPIRED`, `APPROVED → EXECUTED | EXECUTION_FAILED`.
A trigger pins the instruction columns and the state graph; DELETE raises. Proposals expire after
24 h; at most 10 are open and 20 created per customer per 24 h. Lifecycle events go to
`openbank.delegation.payment-proposal-events` (no payee IBAN, name or reference on the wire).

The proposal store checks the payee IBAN's uppercase, unspaced form with
`Iban.hasCanonicalShape` and retains that canonical value in the hashed instruction. The shape check
does not validate the country, account structure or checksum. After customer approval, the
customer edge submits the stored instruction through the usual payment initiation path, where
the selected rail applies its own account validation.

### Hosted MCP grants

A hosted grant without a DPoP thumbprint is bound to the approved connection ID. Lookup uses the exact customer, client and connection. It does not return grants with a DPoP thumbprint. The dedicated read issuer must also prove current account ownership and commit a first-use read reference before receiving a permit.

## Native MCP handoff

Delegation stores the digest of a short-lived handoff and its guarded OAuth context. Claiming the handoff and registering the customer's pending Connect request commit in one transaction. The issuer attests the immutable selection before Customer Edge verifies the native passkey for that context. An issuer can consume the verified receipt only once. The existing SCA approval remains separate. Native handoff operations are disabled by default.

### Customer proposal decisions

V46 records a write-once origin at customer account selection. Customer Edge verifies the
ADR-0331 provenance. A proposal inherits the origin from the selected account bound to its
exact active grant and connection. The MCP caller cannot set or override it. A replay of
the original selection keeps the original classification. Older or unlinked records without
this evidence retain a null origin. Their stages appear separately in
`openbank_mcp_customer_proposals_unclassified_total{stage}`. The existing boolean outbox
envelope marks an event synthetic only when the stored origin is true.

Delegation emits `openbank_mcp_customer_proposals_total{stage,client,synthetic}` after a
committed create, deduplication, limit decision, approval, customer rejection or expiry.
Replaying an idempotency key returns its receipt. An automatic grant closure never increases
the customer rejection count. `openbank_mcp_customer_proposal_decision_seconds` measures
time from creation to a customer's approval or rejection. The row and its outbox provide the
durable record if a process stops between a commit and a metrics update.

## Hosted MCP payment proposals

The authenticated MCP service can create a PENDING draft for an active hosted connection only when its exact debtor-account grant permits payment proposals. Idempotent replays require live authorization. The customer still reviews and signs in the bank app.

Own-account drafts store the destination account ID in the immutable instruction. The v2 hash binds both accounts and the proposal amount and currency. Creation and replay require a live proposal grant and current ownership of both accounts.

MCP grant resolution can return the personal account type and, on a separate explicit lookup request, the IBAN and BBAN. Delegation reads Accounts only for an active grant with `ACCOUNT_VIEW_DETAILS` and verifies both the returned account ID and the owner. It validates the canonical IBAN before deriving BBAN. Invalid identifiers are omitted. A balance-only or proposal-only grant does not trigger this lookup.

For bank-hosted ChatGPT and Claude connections, account selection accepts the payment proposal capability only when the OAuth request explicitly includes `mcp:payment:propose`. This also applies when the request is bound to a DPoP key.

## Absolute hosted consent

With independent consent enabled, the issuer can activate either profile for a bank-hosted
adapter after checking account ownership and consuming the native SCA challenge. The
read-only profile grants balance access on the selected accounts. For the combined
profile, every selected account must allow balance access and at least one must allow
payment proposals. Access to account details and permission to propose a payment are
granted individually on each account. Each payment needs a separate signature in the app.

Delegation returns the signed profile's activation and fixed 90-day end in `grantLifetime`.
New families expire after 30 days without a successful refresh. Each rotation preserves
the original absolute end, including after logout from the mobile app. Existing independent
balance-only families retain their original deadline and permissions. Revocation prevents
renewal. Keep independent consent disabled until the issuer, adapter and app are ready.

## Active customer MCP grants

Every minute Delegation counts current `MCP_CLIENT` grants and distinct client apps.
The count includes hosted and DPoP connections. Sharing two accounts with the same app
counts as two grants and one client. Each grant must be active within its validity
window and any linked connection must still be active.

`openbank_delegation_mcp_active_grants{client}` groups approved short client IDs listed in
`openbank.delegation.mcp-metric-clients`. All other IDs are grouped under `unlisted`.
`openbank_delegation_mcp_connected_clients` counts distinct clients across the full set.
Admin UI shows a measured zero after a successful count. An unavailable or stale
`mcp-grant-projection` workflow leaves both figures unavailable.

## Hash-linked audit of proposal decisions

Every payment-proposal state change also writes a hash-linked audit record in the same
transaction as the change and its lifecycle event (ADR-0323, ADR-0401 D5). All paths go through
one repository function, so none can skip it.

- **Creation** is attributed to the MCP client (`AI_AGENT`).
- **Approval and rejection** are attributed to the customer (`HUMAN`).
- **Expiry, grant-driven rejection and recorded execution outcomes** are attributed to
  `delegation-service` (`SYSTEM`). A grant-driven rejection is `payment-proposal.system_rejected`,
  never the customer's `payment-proposal.rejected`.

If the audit row is not written, the whole transaction fails. A decision that rolls back leaves no
record, and a committed decision always has one.

- **Chain.** The producer `delegation-service` keeps one chain. Its head lives in
  `delegation_audit_chain_head` and survives the purge of sent rows.
- **Delivery.** Each link is an ordinary row of the existing `delegation_outbox`, written in the
  same transaction. The lifecycle dispatcher routes it by event type to
  `openbank.delegation.audit-chain`, sending the canonical JSON unchanged. audit-service stores it
  and deduplicates on the event id. Delivery order is not relied on: `AuditChain.verify` takes the
  links in `seq` order (the caller sorts) and fails closed on an empty set, and a link that ends DEAD after the dispatcher's bounded retries stays in the outbox and
  shows as a missing `seq`. That hole is counted on `openbank_delegation_audit_chain_dead_links`,
  alerted critical (`DelegationAuditChainLinkDead`) and redriven per the runbook.
- **Content.** Each record holds the proposal id, the instruction hash (`payloadSha256`), the
  MCP client id, the grant id, the revision and the status. It never holds the payee, IBAN,
  amount or reference, because the hash already binds them.
- **Use.** A record's chain position (`producer`, `seq`, `hash`) is what an ADR-0401 approval
  receipt signs.

## Signed approval receipts

An approval also writes a `PENDING` row in `delegation_approval_receipts`, in the same
transaction (Flyway V62, ADR-0401 D3). The row holds the statement to sign:

- receipt id, proposal id and instruction hash
- MCP client id and grant id
- approval time
- the approval's own audit-chain position (`audit_producer`, `audit_seq`, `audit_hash`)

A scheduled signer signs each receipt after the approval commits and moves it to `SIGNED`. The
receipts table is its own work queue: rows are leased with `FOR UPDATE SKIP LOCKED`, and each row
has its own backoff, so there is no outbox table and no dispatcher cutover.

- **Format.** The signature is ES256 over `openbank.mcp.proposal.receipt.v1`, a `0x00` byte, and
  the RFC 8785 JCS form of the body. It is stored as JOSE `r || s`. The row stores the exact
  signed body, and the signer emits `PaymentProposalReceiptSigned`. Before storing, the signer
  verifies the new signature under the published key. Only a receipt whose proposal was approved
  is ever signed. `signed_at` comes from the database clock and is operational metadata, not
  evidence: it is not in the signed body.
- **Failure.** A signing failure never affects the approval. Lag shows on
  `openbank_delegation_receipt_oldest_pending_age_seconds` and
  `openbank_delegation_receipt_stuck{reason}`.
- **ES256 encoding.** The signer converts the ECDSA signature from ASN.1 DER to the
  fixed-width JOSE `R || S` representation. The converter reads the DER sequence's
  length field before decoding the two integers.
- **Signer.** `openbank.delegation.receipt.signer` selects it. `local` is a throwaway key for dev
  and test only. `kms` is the managed key and needs only `kms-key-id`: the `kid` is derived from
  the key's own public key and cannot be configured. `none`, the production default until a key
  is configured, signs nothing, so receipts stay `PENDING` under reason `signer_unconfigured`.
  Approvals are never blocked by it: the approval only writes the receipt row.
- **Format v2 (ADR-0403 D3 step 2, V67).** `openbank.delegation.receipt.format` selects `v1`
  (the default) or `v2`. A v2 receipt adds `mlDsaAlg: ML-DSA-87` and `mlDsaKid` to the signed
  body, and both signatures cover `openbank.mcp.proposal.receipt.v2`, a `0x00` byte, and the JCS
  body, at most 4096 bytes. The ML-DSA-87 half is stored raw (base64url) in `ml_dsa_signature`,
  which stays `NULL` for every v1 receipt. Under `kms`, v2 needs `ml-dsa-kms-key-id`, a managed
  `ML_DSA_87` key that signs with `ML_DSA_SHAKE_256` and message type `RAW`, never `EXTERNAL_MU`.
  Its kid is derived from its own public key. Before flipping, point `kms-key-id` at a fresh ES256
  key that has never signed v1, and publish it with `receiptVersion: 2` and the `v2CutoverAt`.
  Both halves are verified with the v2 verifier before anything is stored; an ML-DSA answer that
  is not 4627 bytes leaves the row `PENDING` as `signature_malformed`. Keys are compared by their
  resolved KMS ARN, not by the configured string. Set `v1-kms-key-id` to the key that signed v1:
  with `v2` boot then refuses if `kms-key-id` resolves to that same key, and without it boot logs
  a warning. Flip steps: create the keys, set `v1-kms-key-id` to the v1 key, point `kms-key-id`
  at the fresh v2 ES256 key, publish it with `receiptVersion: 2` and `v2CutoverAt`, set the v1
  key's `notAfter`, then set `format: v2`.
- **Cutover.** Receipts exist from the V62 deploy onward. A proposal approved before V62 has no
  receipt row, and none is created for it retroactively, so "every approval gets a receipt"
  holds for approvals made after the deploy.

## MCP connection activity (V53, #16650)

`mcp_connection_activity` holds, per connection, which registered tool ran under which capability,
its outcome (`ALLOWED`, `DENIED`, `FAILED`, `PROPOSED`) and when — and the grant it ran under when
known. Nothing else: no arguments, results, account ids, IPs or key thumbprints. mcp-service posts
batches of at most 100 to `POST /api/v1/delegations/mcp-client/activity` on its own service-account;
a record lands only on a connection of the party and client it names, records older than one hour
are dropped, and `occurred_at` is clamped to the database clock.

The customer edge reads it newest first with
`GET /api/v1/delegations/mcp-connect/customer/connections/{connectionId}/activity?limit=1..100&cursor=`
(default 50; `nextCursor` is opaque). A connection that is unknown or owned by another party is 404.

`mcp_connect_requests` gained `client_name` (captured at activation from
`openbank.delegation.mcp-client-display-names`, `<client_id>=<name>` entries, unset by default) and
`last_used_at`, written only when null or older than five minutes. Both appear on the connection list
as `clientName` and `lastUsedAtEpochSecond`.

Retention: 90 days, purged every 15 minutes by `mcp-connection-activity-retention` in chunks of 5000.
Erasure: `PARTY_ERASED` on `openbank.party.events` (channel `party-events-in`, DLQ
`openbank.dlq.delegation.party-events-in`) deletes the party's activity and clears `last_used_at`.
The channel exists only while `OPENBANK_DELEGATION_PARTY_ERASURE_CONSUMER_ENABLED=true`.

Erasure also writes `mcp_connection_activity_erased_parties` (party id and time), and ingest
refuses every later record for that party. Malformed ingest records are dropped one by one and
counted in `openbank_delegation_mcp_activity_rejected_total{reason="malformed"|"stale"}`. To roll
back, revert the image first, then drop the V53 objects: the running image writes `client_name`.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Customer spending mandates (ADR-0400)

`mcp_spending_mandates` holds at most one customer-set mandate per propose-capable `MCP_CLIENT` grant:
currency, per-payment limit, a rolling-period total (`period_seconds`, 1–31 days), payee policy
(`LISTED_PAYEES`, `KNOWN_PAYEES` = the party's active `trusted_payees`, `ANY_PAYEE`), optional expiry
and a revision. Listed payees live in `mcp_spending_mandate_payees` only; the
`McpSpendingMandateChanged` event carries the policy kind, never IBANs or amounts.

The proposal store evaluates the FULL mandate (payee policy included; KNOWN payees re-read) with one
period definition: APPROVED and EXECUTED proposals of the grant decided in the rolling period ending
now. The binding check runs at approval under a `FOR UPDATE` lock on the grant; create runs the same
rule as an advisory precheck. The mandate expiry is capped by the grant's `valid_to` (a trigger clamps
it when the grant shortens). A refusal answers `422 PROPOSAL_MANDATE_REFUSED` (fleet problem body, ADR-0326) whose single
violation on field `mandate` carries the closed reason as its `code`, and no numbers. An unreadable
trusted-payee set answers `503 MANDATE_CHECK_UNAVAILABLE` and writes nothing. Creating the first mandate needs SCA, as does every change that is not a provable
narrowing. `openbank.delegation.mcp-mandate.required` (default `false`) refuses grants without a mandate.

### Default mandate at connect, and shortening one account's scope (ADR-0400 D4–D6)

With `openbank.delegation.mcp-mandate.required=true` (production), connect activation inserts a
default mandate for every propose-capable grant it creates, in the activation transaction under the
connect ceremony's SCA: `openbank.delegation.mcp-mandate.default.*` (CZK, 5 000 per payment, 20 000
per 7 rolling days, KNOWN payees only, expiry = the grant's own end). Each insert publishes
`McpSpendingMandateChanged` with reason `CONNECT_DEFAULT`. Grants activated before the switch carry
no mandate and are refused with `MANDATE_REQUIRED` until the customer sets one in the app.

`PUT /api/v1/delegations/mcp/grants/{grantId}/validity` moves one grant's `valid_to` earlier (never
later, never into the past). The V54 trigger clamps the mandate in the same transaction, and
`McpGrantValidityShortened` is published.

## Assignment mandates and evidence deadlines (V68–V69)

The draft stores a bank mandate, ordered signer reservations and verified receipt references.
It seeds no mandate and enables no writer. If a writer waits for the mandate lock past the
exclusive deadline, PostgreSQL refuses the insert (SQLSTATE `23514`), even for a timely signature.
The receipt and approval cursor roll back together. The check concerns acceptance of evidence,
not the time the transaction commits. Keep previous evidence intact and reconcile the signed
document before any new ceremony. A failed import does not cancel a signature at its source.
