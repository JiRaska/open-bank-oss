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
  - *Review of 19558d0ef0.*
    - **Store failures are metered apart from throttling.** The new counter is
      `openbank_mcp_rate_limit_store_unavailable_total{operation}`, a closed enum: window,
      slot_acquire, slot_renew, slot_release. `McpRateLimitStoreUnavailable` (critical) and
      `McpRateLimitLeaseRenewalFailing` (warning) are promtool-tested. The WARN log is limited to once
      a minute per operation.
    - **Fail-fast breaker.** After 3 consecutive store failures, calls are refused at once for 5 s
      instead of each holding a JAX-RS worker for the 250 ms timeout, so a brownout cannot starve the
      worker pool. IT: in a paused-store brownout only the first 3 calls wait.
    - **Server time.** Windows are indexed by the store's clock (server TIME) inside the INCR script,
      so pods with skewed clocks still share one window. IT: two pods 30 minutes apart.
    - **Batched lease renewal.** One batched call renews every held slot each tick (one Lua call per
      500 slots), not one call per slot on one thread. IT: 150 held slots, none lapses.
    - **Endpoint-level test:** with the store down, no PDP call and no tool execution, and the refusal
      is not metered as a throttled caller.
  - *Review of b99ac577bc.*
    - **Breaker clock.** The breaker runs on monotonic `nanoTime`. IT, with a test clock: exactly the
      first 3 calls wait; of 4 concurrent callers past the window exactly one probes; a failed probe
      re-opens; a successful one closes.
    - **Acquire failure.** On a store failure the acquire returns its slot off the request path (no
      second synchronous call; how that release is batched and why it never counts is in the next
      review). A definite "cap reached" releases nothing.
    - **Max hold.** A slot is renewed for at most `openbank.mcp.rate-limit.in-flight-max-hold-ms`
      (120 s), then released, so a stuck call cannot pin a caller's cap. IT covers it.
    - **Customer-path metering.** A customer-path refusal caused by a store failure is not metered as
      throttled (IT; since 0b69629d06 it is a 503, see below).
    - **Rollback.** The procedure is now explicit: Argo prunes the HPA, the owner runs a manual
      `kubectl scale` to 1, and only then is the store switched to memory.
  - *Review of fe0985a088.*
    - **Renewal tick cannot die.** Each stage of a tick (max-hold expiry, releases, renewals) is guarded,
      and the whole tick again: an exception out of a scheduled task would cancel every later run and
      let every held slot lapse. IT: a release that throws a non-store `RuntimeException` does not stop
      the renewals of other held slots.
    - **Batched, bounded releases.** Off-request-path releases are queued (bounded at 1024, oldest dropped
      and metered as `slot_release_dropped`) and returned in one Lua call per tick on the renewal thread.
    - **Releases never count toward the breaker,** and are refused fast while it is open, so one failed
      acquire is one count. IT: after two failed releases the breaker still opens after exactly three
      failed acquires.
    - **Re-open owner.** A failed half-open probe needs no re-set: the probe's CAS already pushed the
      window out. The failure path only opens a closed breaker.
    - **Max hold rationale.** Every tool call is bounded by downstream timeouts (seconds), so a call
      holding a slot past 120 s is stuck by definition. The max-hold IT asserts the slot is not freed
      before the max hold.
    - **Metering by outcome.** The customer path meters a local-limiter refusal by its `Outcome`, not its
      text. IT positive control: one over-budget refusal moves the throttled counter by exactly one.
  - *Review of 0b69629d06.*
    - **Merge repair.** The C-D2 and C-D3 rows the main merge had reverted to their pre-PR text are
      restored.
    - **Renewal task.** The tick catches `Throwable` (an `Error` included), meters it and continues;
      if the task ever stops anyway, the next acquire re-arms it. The max-hold stage has its own guard.
      IT: an `Error` thrown by the renewal stage does not stop later renewals.
    - **Background work outside the breaker.** Renewals, like releases, neither count nor probe. IT:
      renewals failing during a pause do not open the breaker early. An acquire refused by the open
      breaker queues no release (the store was never called); a success closes only the breaker state
      it observed.
    - **Customer store outage is `503` with `Retry-After`,** never a `429`, so a client cannot mistake
      it for being over budget. IT: store down, 503 with `Retry-After: 5`, throttled counter unchanged.
    - **Max-hold IT** asserts the slot is never freed before the max hold, with one shared client.
  - *Review of 20ba23ea3e.*
    - **Re-arm on every acquire.** Every acquire, refused or not, re-arms a stopped renewer before any
      check. IT: with the renewal task stopped, a cap-full acquire re-arms it and the held slots stay
      held.
    - **Per-stage `Throwable` guard.** Each tick stage and the tick itself catch everything but a
      `VirtualMachineError` (out of memory, stack overflow), which is rethrown. IT: an `Error` in the
      max-hold stage does not stop renewals.
    - **Positive control.** The "renewals never count" IT first asserts that at least two renewal
      failures were recorded during the pause.
  - **Residuals:**
    - The staff path depends on `mcp-valkey` for availability (refusal, not bypass).
    - A dead holder's slot frees after one lease (30 s).
    - An acquire that times out client-side but is applied by the server AFTER the failure-path
      release has run is held until its lease expires (30 s), never longer.
    - If renewal fails while a long call runs, its lease can lapse and the concurrency cap is briefly
      loose; this is alerted.
    - Limiter keys carry no replay epoch fence: a failover may forget a window, which loosens a rate
      but makes no security decision.
  - **Rollback to the per-pod (`memory`) store.** Order matters: `apps/mcp.yaml` ignores `.spec.replicas`, so a `replicas:` edit in git does nothing to a live Deployment, and the HPA (even at `minReplicas: 1`) can scale to 4 on a store that is no longer shared.
    1. Remove `components/mcp/hpa.yaml` in git and let Argo prune it. Confirm the object is gone: `kubectl -n platform get hpa mcp-service` answers NotFound.
    2. MANUAL LIVE STEP (owner): `kubectl -n platform scale deploy/mcp-service --replicas=1`.
    3. Verify exactly one pod: `kubectl -n platform get pods -l app.kubernetes.io/name=mcp-service`.
    4. Only then set `MCP_RATE_LIMIT_STORE=memory` in git.

    Reverting the whole commit instead takes the same order: the HPA has to be gone and the Deployment at one pod before the memory store serves.
