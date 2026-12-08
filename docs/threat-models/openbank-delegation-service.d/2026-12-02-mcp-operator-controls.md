- **2026-12-02** — **Customer MCP operator controls and connection lifecycle events (ADR-0384 D2/D4)**
  - *New surface:* `/api/v1/delegations/mcp-operator/*` for bank staff, reached through the admin BFF. It
    lists per-client counts, shows one party's connections (by party id only), revokes one connection,
    suspends a client, and runs a four-eyes queue for lifting a suspension and bulk-revoking a client.
  - *Threat — a machine or a single insider loosens access:* every route sits behind `@RolesAllowed`, an
    OPA rule that admits human operators only and vetoes every service account
    (`delegation_rest_ext.rego`, tested by a negative case), and a refusal of `service-account-*` in code.
    Lifting a suspension and bulk revoke need a second operator. The service refuses maker == checker,
    the shared `Proposal` state machine refuses it, and so does a CHECK on the approval row.
  - *Threat — the kill switch is abused or forgotten:* suspension is a single-actor break-glass act,
    because halting must not wait. It opens a review due in 24 hours that only a different operator
    can close. The `openbank_delegation_breakglass_review_overdue` gauge counts overdue reviews. An
    unsuspend proposal is bound to the suspension revision it saw, so it cannot lift a newer stop.
  - *Enforcement path:* a suspended client resolves to no grant in `McpClientGrantResolver` (every
    mcp-service call) and in the per-read balance recheck. Connect activation refuses it. A failed
    suspension read is a 5xx, which mcp-service already refuses on. Grants are not mutated, so lifting
    the stop restores exactly what existed.
  - *Data minimisation:* lifecycle events go to `openbank.delegation.mcp-client-events`, never to the
    shared topic. They carry the DPoP key only as `jktRef`, an HMAC under
    `openbank.delegation.mcp-jkt-ref-key`. With no key the field is null, never an unkeyed digest.
    Operator reasons are a closed enum, and no free text reaches events, audit payloads or logs.
  - *Defect fixed:* the expiry sweep built `DelegationExpired` for an expiring MCP grant. That
    event's dormancy guard throws, so the first expiring MCP grant failed the whole hourly batch and
    left party grants active past `validTo`. MCP grants now expire onto their own topic.
  - *Review hardening:*
    - `delegation.check` answers for PARTY grantees only. It is keyed by grantee, and every customer of a client shares that client's grantee id, so it could otherwise answer "covered" for a suspended client's grant and bypass the kill switch.
    - Suspend, bulk revoke and connect activation take one per-client advisory lock, so an activation cannot commit after a concurrent suspension.
    - A bulk revoke also closes in-flight connect ceremonies. It does not suspend: reconnecting with fresh consent stays possible.
    - Every operator write commits `McpOperatorActionRecorded` in the same transaction as the change.
    - The jktRef key is required in %prod (at least 32 UTF-8 bytes, from an ExternalSecret), so a deployed service without it refuses to boot.
  - *Delta review:*
    - The kill switch also stops live sessions: while a client is suspended, no refresh family is active (`activeFamily`) and no hosted refresh token rotates.
    - An already-approved proposal's retry is checked under the shared client lock.
    - Client-scoped events are tainted synthetic only when every selection the client ever had was synthetic; one real selection makes them real.
    - A suspended client's hosted connection admits no new payment proposal and no hosted status read. Both answer 409 `CLIENT_SUSPENDED`, which is distinct from the 403/404 for a connection without the proposal scope.
    - Hosted refresh rotation, the active-family read and the hosted proposal check take the client lock SHARED, the same key suspend takes EXCLUSIVE. None of them can land after `suspendClient` returns.
    - A repeated suspend is audited with outcome `NOOP`.
