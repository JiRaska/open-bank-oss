- **2026-12-02 (ADR-0383 D5, C-D2)** — `McpRateLimiter` counts in Valkey, and mcp-service scales with an HPA.
  - *Denial of service / amplification.* With N replicas, per-pod counters gave a staff or agent
    caller N x every window and in-flight cap. A pod roll also reset them. With
    `openbank.mcp.rate-limit.store=valkey` the windows and slots live in `mcp-valkey` (one Lua call
    each, TTL set atomically, keys HMAC'd), so the configured values are totals. `SharedRateLimitWindowsIT`
    shows two pods sharing one per-minute budget and one in-flight cap. The HPA (`minReplicas: 2`,
    `maxReplicas: 4`) is safe on that basis.
  - *Fail closed.* A store failure refuses the call (`Outcome.UNAVAILABLE`, no in-flight slot). Only the
    audit de-duplication window falls back to per pod, because it is not a security bound. The boot
    gate (`RateLimitStoreSelection`, `@Startup`) refuses `valkey` without host, password or key secret.
  - **Residual:** the staff path now depends on `mcp-valkey` for availability (refusal, not bypass). A
    pod that dies mid-call holds its slot for at most 120 s.
  - Rollback: set `MCP_RATE_LIMIT_STORE=memory` and pin `replicas: 1` (or revert). Budgets become per pod again.
