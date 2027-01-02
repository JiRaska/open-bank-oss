# Customer MCP channel: operator controls and lifecycle events

ADR-0384 D2 and D4. The bank's controls over the customer MCP channel (ADR-0383), and the facts this
service publishes about MCP connections.

## Lifecycle events

Topic `openbank.delegation.mcp-client-events` (channel `mcp-client-events-out`, AsyncAPI
`mcpClientEvents`), written through the transactional outbox in the same transaction as the change.
This topic is never `openbank.delegation.events`.

| Event | When | `reasonCode` |
|---|---|---|
| `McpClientGrantActivated` | A connect ceremony commits a grant (one event per account) | — |
| `McpClientGrantRevoked` | The customer revokes, an operator revokes, or a bulk revoke executes | `customer`, `operator`, `client_bulk_revoke` (and `family_revoked_reported`, reserved for #16608) |
| `McpClientGrantExpired` | The hourly expiry sweep closes a grant past `validTo` | `expiry` |
| `McpClientGrantSuspended` / `McpClientGrantReinstated` | A lifecycle approval acts on one MCP grant | — |
| `McpClientSuspended` / `McpClientUnsuspended` | The client kill switch is engaged or lifted | operator reason code |

`jktRef` is HMAC-SHA256 of the DPoP key thumbprint under `openbank.delegation.mcp-jkt-ref-key` (env
`OPENBANK_DELEGATION_MCP_JKT_REF_KEY`, at least 32 characters). If the key is missing it is `null`, and
the service logs that once at boot. The raw thumbprint never leaves the grant row.

## Operator API (`/api/v1/delegations/mcp-operator`)

Callers must be human `ROLE_OPERATOR` or `ROLE_ADMIN`. Service accounts are refused by OPA and in code.

| Action | Route | Who |
|---|---|---|
| Client list (counts, suspension state) | `GET /clients` | one operator |
| One party's connections | `GET /connections?partyId=` (audited) | one operator |
| Revoke one connection | `POST /connections/{id}/revoke` | one operator, immediate |
| Kill switch | `POST /clients/{clientId}/suspend` | one operator, immediate, opens a 24h review |
| Lift a suspension | `POST /clients/{clientId}/unsuspend-requests`, then `POST /action-approvals/{id}/decision` | maker + a different checker |
| Bulk revoke a client | `POST /clients/{clientId}/bulk-revoke-requests`, then decision | maker + a different checker |
| Close a break-glass review | `POST /breakglass-reviews/{id}/close` | anyone except the suspending operator |

While a client is suspended:
- every grant lookup for it answers "no grant", so mcp-service refuses the call;
- the per-read balance recheck fails;
- a new connection cannot activate.

Grants are untouched, so lifting the suspension restores exactly what existed.

While a client is suspended, its payment proposals can be neither approved nor retried: `approve` answers 409 with code `CLIENT_SUSPENDED`, and the proposal is not changed. Proposals are not rejected when the suspension starts, so lifting it restores exactly the state they had. Recording the outcome of a payment that has already been initiated is not blocked, because it records a fact.

A bulk revoke is not a suspension. It closes every current connection and grant of the client, and any connect ceremony still in flight, but the client stays allowed. A customer can reconnect afterwards with fresh consent. To keep a client out, use the kill switch.

Every operator write commits its audit record, `McpOperatorActionRecorded` on `openbank.delegation.mcp-client-events`, in the same transaction as the change. A change cannot commit without its record. The party lookup is a read, and it is audited separately.

Suspension, bulk revoke and connect activation all take the same per-client advisory lock (`pg_advisory_xact_lock`). An activation can therefore never commit for a client a concurrent suspension has just stopped.

`delegation.check` answers for PARTY grantees only. It is keyed by grantee, so it can never answer an MCP question, and MCP access is resolved only by the (party, client, key) resolver that enforces the kill switch.

Every action writes an audit event with a closed reason code. The suspension is recorded as
`breakglass.mcpClientSuspend`.

## Operating

- Alert on `openbank_delegation_breakglass_review_overdue > 0`. It means a suspension has gone 24h
  without an independent review.
- An unsuspend proposal is bound to the suspension revision it saw. If the client was suspended
  again in the meantime, the decision answers 409 and a new proposal is needed.

### Lifecycle approval evidence and rollout state

The human-only `GET /api/v1/delegations/approvals/capabilities` describes
the lifecycle mutation switch and support for a reviewed decision.
Discovery requires both flags and the existing domain grants. A missing,
unavailable or disabled feature leaves list and immutable detail available
under their normal authorization. The Admin grant detail page stays read-only.

The service obtains the checker from the authenticated identity. A reviewed
decision supplies the immutable proposal UUID, its observed maker and the
grant lifecycle revision observed by the maker. Under the proposal lock the
service checks both preconditions before either vote or an idempotent replay.
The existing independent-checker rule also applies on rejection. Execution
still requires the exact locked grant revision, a legal transition, and atomic
storage of the grant, proposal and outbox record. A missing review conflicts (409) on either vote and on retries.
A lifecycle vote never authorizes a client-side bulk operation. See ADR-0224 D7 and ADR-0230 D2.

## MCP staff decision (#20857)

The staff inbox uses the lifecycle approval ID. Recheck the delegation, operation, reason, maker and lifecycle revision. Independent disposition is available only when both the mutation switch and reviewed-decision capability are enabled. Both writes default to enabled. Set `OPENBANK_DELEGATION_LIFECYCLE_APPROVALS_MUTATIONS_ENABLED=false` and restart to stop writes before rollback. Reads remain available. On both writes, use an interactive authorized staff session with MFA and a verified `person_id`. The two accounts must represent different people, even for rejection. V70 retains the person bindings internally. An older proposal without `makerVerified: true` remains read-only. Reinspect the grant and propose again with a fresh request ID. A client-action vote cannot substitute for a lifecycle decision.
