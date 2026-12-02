- **2026-12-02 (ADR-0383 P4, C-S2)** — The replay store is highly available and its claims survive failover.
  - *Availability.* `mcp-valkey` is now a StatefulSet of three Valkey nodes (one primary, two replicas)
    with a Sentinel beside each (quorum 2), a PDB (`maxUnavailable: 1`) and a hard hostname spread.
    mcp-service uses the Sentinel client (`role=master`). Owner decision: replication + Sentinel, no operator.
  - *Spoofing (replay across failover).* Replication is asynchronous, so a primary that answered `OK`
    to a `SET NX` and died before replicating it let the promoted replica admit the same proof again.
    Every claim is now followed by `WAIT 1 <timeout/2>` on the SAME connection
    (`ReactiveRedisDataSource.withConnection`; WAIT on another pooled connection proves nothing). Fewer
    acknowledgements is `UNAVAILABLE` → 503, never an admission. The primary also refuses writes with no
    replica acked for 10 s (`min-replicas-to-write 1`). A production launch refuses to boot unless
    `mcp.customer.shared-store-replica-acks >= 1`.
  - *Evidence.* `ValkeyReplayFailoverIT` runs a real primary and replica. An acknowledged claim is
    REPLAYED on the promoted replica. A claim with the replica paused is UNAVAILABLE. With the primary
    down, claims are UNAVAILABLE until promotion, and they recover once a replica re-attaches. The
    control (no WAIT, lagging replica) shows the same proof admitted twice across the failover — the
    window this closes. Boot refusal: `CustomerChannelTest`, `CustomerChannelBootGuardIT`.
  - *Budgets do not wait (by decision).* A D5.3 counter a failover forgets lets a caller re-spend at
    most the last unreplicated instant of one window. That bounds a rate, not a security decision, and
    a WAIT per counter would double the store round trips of every call.
  - *Detection.* `MCPValkeyNoReplica` (critical, 2m) and `MCPValkeyReplicaDegraded` (warning, 10m),
    promtool-tested including the cold set.
  - **Residual:** no persistence. Losing all three nodes at once empties the store (replay reopened for
    up to 365 s), as one pod's loss did before. A former primary waits up to 60 s for a failover rather
    than wiping its replicas. The Sentinel election itself and the client's master discovery are
    Valkey's and Vert.x's, and are verified on the deployment (runbook), not in the IT.
  - Rollback: revert the commit. The single-pod Deployment returns and the store restarts empty.
