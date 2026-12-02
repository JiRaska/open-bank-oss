- **2026-12-02 (ADR-0383 D5, C-D2)** — `McpRateLimiter` counts in Valkey, and mcp-service scales with an HPA.
  - *Denial of service / amplification.* With N replicas, per-pod counters gave a staff or agent
    caller N x every window and in-flight cap. A pod roll also reset them. With
    `openbank.mcp.rate-limit.store=valkey` the windows and slots live in `mcp-valkey` (one Lua call
    each, TTL set atomically, keys HMAC'd), so the configured values are totals. `SharedRateLimitWindowsIT`
    shows two pods sharing one per-minute budget and one in-flight cap. The HPA (`minReplicas: 2`,
    `maxReplicas: 4`; `replicas: 2` kept in git, Argo ignores `.spec.replicas`) is safe on that basis.
  - *In-flight cap as per-slot leases (review of #17993).* The first design refreshed one counter's TTL
    on every acquire, so a leaked slot never freed under steady traffic. Each slot is now a
    client-generated token in a sorted set scored by expiry. Expired leases are dropped on every
    acquire. Release is by token in `finally`, also on the failure path, so a reply lost after a
    server-side acquire does not leak. A live call renews every lease/3. IT: a dead holder's slots free
    after the lease while the key stays busy; a long call keeps its slots; a lost reply leaks nothing.
  - *Fail closed.* A store failure refuses the call (`Outcome.UNAVAILABLE`, no in-flight slot). Only the
    audit de-duplication window falls back to per pod, because it is not a security bound. The boot
    gate (`RateLimitStoreSelection`, `@Startup`) refuses `valkey` without host, password or key secret.
  - **Residual:** the staff path now depends on `mcp-valkey` for availability (refusal, not bypass). A
    dead holder's slot frees after one lease (30 s). If the store is down while a long call runs, its
    renewal can lapse and the concurrency cap is briefly loose. Limiter keys carry no replay epoch
    fence: a failover may forget a window, which is a rate loosening, not a security decision.
  - Rollback: set `MCP_RATE_LIMIT_STORE=memory` and pin `replicas: 1` (or revert). Budgets become per pod again.
