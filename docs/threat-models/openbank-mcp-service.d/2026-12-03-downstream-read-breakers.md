- **2026-12-03 — Circuit breakers on the downstream read clients (#18024).** Every MCP read client
  method (balances, transactions, statements, payment confirmations, proposal status, delegation
  grants) carries the fleet `read` breaker and bulkhead with no retry, so a downstream outage fails
  fast instead of holding each tool call for the full read timeout.
  - *What counts.* Only a 5xx (`McpDownstreamFault`) or a transport failure. Every 4xx (400, 403,
    404, 409, 422, 429) is the downstream's deliberate answer to the caller's input and never counts,
    so one customer cannot trip a breaker by sending bad arguments or naming a foreign account
    (`McpDownstreamCircuitBreakerIT`, all six statuses).
  - **Accepted residual — shared blast radius.** Breakers are per client METHOD and shared by every
    customer and agent: while one is open, that tool answers "unavailable" for everyone. This is
    intended — the breaker is a downstream-health signal, not a per-caller control — and it fails
    closed (no data, never a wrong answer). `McpDownstreamBreakerOpen` (warning) fires when an mcp
    breaker keeps opening for 5m; runbook `docs/runbooks/mcp-customer-channel.md`.
  - *Gate.* The ADR-0383 D6 propose-only gate no longer admits annotations by resolving names. Every
    client method must carry exactly one direct HTTP verb (jakarta/javax.ws.rs only), GET unless
    allow-listed; every other annotation must be on a fixed list, imported only from its own package;
    local declarations or typealiases of an admitted name, backticked annotations, foreign wildcard
    imports and duplicate import bindings are findings. **`RestClientVerbReflectionTest` is the authoritative control**:
    it checks the compiled interfaces (inherited methods included) through `@HttpMethod`
    meta-annotations in the normal mcp-service test task on every PR; the source gate is a fast pre-check.
  - Rollback: revert the commit; the clients lose their breakers and the alert goes silent.
