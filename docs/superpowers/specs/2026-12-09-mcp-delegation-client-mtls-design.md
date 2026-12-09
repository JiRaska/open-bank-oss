# MCP to Delegation client mTLS cutover design

Date: 2026-12-09
Issue: #18409
ADR: ADR-0383 D3

## Decision and critical fit

Implement only the client-switch phase of the already accepted and staged MCP transport cutover.
This is consistent with ADR-0383 D3, which identifies the delegation grant as the read authority
and records plaintext in-cluster transport as residual risk. It directly implements the staged
rollout described by the MCP and Delegation threat-model deltas and
`docs/runbooks/mcp-transport-mtls-cutover.md`. No architectural decision changes, so no new ADR or
ADR status change is required.

The client switch must not be conflated with transport enforcement. Delegation remains in `report`
mode until a full 24-hour observation window proves successful guarded-route traffic and zero
`would_refuse` decisions for every reason. Combining both steps would violate the rollout plan.

## Scope

Change the MCP GitOps deployment so that its Delegation REST client:

- targets `https://delegation-service.delegation.svc:8443`;
- selects the `delegation-mtls` TLS configuration through
  `MCP_DELEGATION_TLS_CONFIGURATION=delegation-mtls`;
- mounts the `mcp-delegation-client-tls` Secret read-only at
  `/mnt/delegation-client-tls`;
- projects the `mcp-delegation-tls` ConfigMap's `application.yaml` into `/app/config` alongside
  the existing `application.properties` from `mcp-bound-read-tls`.

Retire only the ASVS V9.1 baseline entry and its stale explanatory comment for the
mcp-service to delegation-service plaintext hop. Preserve every unrelated plaintext baseline.

Update the cutover runbook and existing threat-model delta only where needed to distinguish the
implemented client switch from the still-pending observation and enforcement phases. Do not claim
that deployment, live traffic verification, or enforcement has occurred.

## Runtime prerequisites and merge evidence

Before treating the PR as rollout-ready, verify in the target environment:

1. Delegation runs the staged listener in `report` mode.
2. MCP can reach Delegation's HTTPS listener through the staged NetworkPolicy.
3. Certificate `mcp-delegation-client-tls` and its Secret are Ready.
4. The Keycloak MCP authority certificate chains to the CA trusted by Delegation's HTTPS listener.

If read-only environment access cannot establish these facts, leave them explicitly unchecked in
the PR. Static manifest validation is not a substitute for runtime evidence.

## Compatibility and failure behavior

Bearer authentication and application authorization are unchanged. Other Delegation callers and
its plaintext listener remain unchanged. The MCP client loses the old plaintext fallback after the
switch: missing certificate material, an untrusted chain, or an unavailable HTTPS listener fails
the Delegation call rather than silently downgrading. Existing fail-closed MCP behavior therefore
remains the protection against unauthenticated or unverified access.

Rollback requires Delegation to remain in `report` mode, then reverting this GitOps change. No
database or event migration is involved.

## Validation

- Parse all changed YAML and reject duplicate keys.
- Render or validate the affected GitOps manifests and confirm exactly one projected
  `application.yaml` source and the expected Secret and ConfigMap references.
- Run the ASVS mechanical subset and prove the single stale mcp-to-delegation baseline entry is
  gone without removing unrelated entries.
- Run relevant network-policy, TLS certificate reload, threat-model, runbook-drift, and
  security-sensitive-path gates selected by the changed files.
- Record runtime checks separately from static checks. Do not infer live success from green CI.

## Explicitly out of scope

- Setting `OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=enforce`.
- Removing Delegation's plaintext listener or changing other callers.
- A dedicated certificate issuer, which remains a separate hardening follow-up.
- Staff passkey enforcement, Keycloak subject-key provisioning, and Ledger V22 rollout.
