# Resilience bounds — openbank-delegation-service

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
| `party-service` | 2000 | 2000 |
| `pid-service` | 2000 | 2000 |
| `sca-service` | 2000 | 2000 |

## Disclosure export retries

The custom profile on `RestExternalDisclosureDocumentExporter.export` (ADR-0321)
allows two attempts, each with a 3 s timeout. Both carry the same disclosure ID.
The retry delay is 100 ms with 50 ms of jitter. A timeout on the first attempt
can therefore leave the export in progress after 3 s.

## Reactive datasource pool self-heal

Quarkus leaves `idle-timeout` / `max-lifetime` / `max-size` off by default, so a
transient DB blip that poisons pooled connections wedges the service until a pod
restart — with every health probe green (billing #1682: ~8h unreachable against a
healthy DB). These bounds make the pool discard suspect connections on its own.

- `idle-timeout` evicts a dead idle connection within the cleaner period.
- `max-lifetime` is the hard ceiling on how long any wedge can survive.
- `max-size` bounds a reconnect storm.

Configured values:

- `idle-timeout: 60S`
- `max-lifetime: 30M`
- `max-size: 20`

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Payment-proposal idempotency: only definitive answers are stored

`PaymentProposalResource` replays a stored response for a repeated `Idempotency-Key`, but it
stores only a definitive answer. A 5xx is released from the idempotency store, never saved:
customer-edge sends a FIXED key per proposal for reject (`mcp-proposal-reject-<id>`), so a stored
transient failure would be replayed to every retry for the record's whole TTL and the customer
could never reject that proposal. A retry after a 5xx therefore executes again.

## Expiry sweep isolation

The hourly expiry sweep (`delegation-expiration-sweep`) expires each grant on its own. If one grant
fails, the failure is logged and counted in `openbank_delegation_expiration_item_failures_total`, and
the rest of the batch still expires. A sweep with any failed grant does not record liveness success,
so the workflow-liveness alert fires while a bad row persists.

An `MCP_CLIENT` grant expires as `McpClientGrantExpired` on `openbank.delegation.mcp-client-events`
(ADR-0384 D2), never as `DelegationExpired`: `openbank.delegation.events` carries PARTY grantees only. Before this, an expiring MCP grant failed the whole batch, and party
grants after it stayed `ACTIVE` past `validTo`.

`openbank_delegation_expiration_overdue_active_party` reports PARTY grants still `ACTIVE` more than
one sweep interval past `validTo`. It should be 0; anything else means access that has ended is still
enforced as live.

## Payment-proposal expiry sweep: bounded, multi-replica, never waits

`PaymentProposalExpirySweepJob` (cron `openbank.delegation.payment-proposals.expiry-cron`, every
minute) persists `EXPIRED` and its `PaymentProposalExpired` outbox row for PENDING proposals past
`expires_at`. Before it, EXPIRED was only derived on read or on the same party's next create, so a
proposal nobody touched again never announced its expiry and the `expired` funnel stage
under-counted. Each tick handles at most `expiry-batch-parties` parties and
`expiry-batch-rows-per-party` rows per party, **one short transaction per row**. Each row takes the
party's advisory lock (the one a create takes) by TRYING it (`pg_try_advisory_xact_lock`) and is
read `FOR UPDATE SKIP LOCKED`, so a sweep never delays a customer's create or approval, and two
replicas never expire the same party at once.

A row that cannot be expired (a malformed legacy row, a guard trigger) rolls back alone: its party's
other rows still expire. The row is then **parked** in memory for an hour, so it is neither retried
every minute nor able to keep its party at the head of every batch. Parking is per pod and capped at
1000 rows. The gauge `openbank_delegation_payment_proposal_expiry_parked` shows parked rows, and the
alert `DelegationProposalExpiryRowsParked` fires when it stays above zero. Liveness:
`payment-proposal-expiry-sweep` (ADR-0237), one unit per expired proposal; a failing row counts as
`row_expiry_failed` on the run where it first fails.

## Transport identity for MCP-only operations

In enforce mode, `McpTransportGuard` answers 403 (`MCP_TRANSPORT_REFUSED`) for every operation marked
`@McpTransportOnly` (MCP grant resolve, activity ingest, proposal create, hosted create and
hosted proposal status) unless the request arrived on the 8443 listener with a verified client certificate whose
DNS SAN equals `openbank.delegation.mcp-transport.caller-identity`. This is in addition to the
bearer token and the in-code service-account checks. The listener requests (not requires) a
certificate, so balance-service can continue to connect over server-only TLS. A presented client
certificate must chain to the listener trust store. Decisions are counted in `openbank.delegation.mcp.transport.refused{reason,decision}`, where
reason is `plaintext`, `no_certificate` or `identity_mismatch`. `mode` (`openbank.delegation.mcp-transport.mode`)
is `report` or `enforce`:
- `report` counts `decision=would_refuse` and admits;
- `enforce` answers 403 and counts `decision=refused`.

GitOps starts in `report` while the MCP client keeps its original URL. The client switches in a
separate change after ingress verification, followed by observation before enforcement. The cutover
runbook is `docs/runbooks/mcp-transport-mtls-cutover.md`. The default mode is `enforce`. An unknown
mode, or `enforce` with no pinned identity, refuses to start. Annotate new MCP-only endpoints.

## Amounts in business-signing requests

An amount in an evaluation, a policy proposal or an approval request has at most 30 digits, 30
decimal places and 18 integer digits. Anything else is answered with 400 before the policy is read.
Stored policies and approvals are not checked again when they are loaded.

`trustedPayeeCap` has at most 15 integer digits and 4 decimal places, trailing zeros aside, because that
is what its column keeps. A policy change that was already waiting for signatures with a larger or finer
cap ends as `REJECTED` with the reason `TRUSTED_PAYEE_CAP_OUT_OF_RANGE` at its last signature. It is never
applied with a value nobody signed.
