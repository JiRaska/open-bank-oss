- **2026-12-02 (ADR-0383 P4, C-S2)** — The replay store is highly available, and replay stays closed across failover through an epoch fence.
  - *Availability.* `mcp-valkey` is now a StatefulSet of three Valkey nodes (one primary, two replicas)
    with a Sentinel beside each (quorum 2), a PDB (`maxUnavailable: 1`) and a hard hostname spread.
    mcp-service uses the Sentinel client (`role=master`). Owner decision: replication + Sentinel, no operator.
  - *Spoofing (replay across failover): the guarantee is the REPLAY EPOCH FENCE.* Replication is
    asynchronous, and Sentinel may promote a replica that missed the last claims, or an empty node can
    become primary. Counting acknowledgements cannot close that (WAIT 2 would make one replica loss
    stop the channel). Instead, each claim is one Lua call on the primary (`ValkeyDpopReplayStore.CLAIM`):
    - It reads the store's epoch `mcp:customer:dpop-epoch` = `<master_replid>|<millis>`. When the key is
      absent or bound to another replid, it starts a new epoch at now. The replid changes on every
      promotion and every restart.
    - It refuses a proof with `iat <= epoch + futureSkew` (`STALE_EPOCH` → 401 `invalid_dpop_proof`;
      the client mints a fresh proof).
    - Otherwise it runs `SET NX PX`.

    Argument: the old memory admitted a proof at some t < epoch, with `iat <= t + futureSkew`, so after
    the epoch change no such proof is admitted, whichever node is primary and whatever it holds. The
    fence lives in the shared verifier contract (`DpopReplayStore.EpochFence`, default no-op for durable
    stores). The hosted-OAuth `private_key_jwt` assertion claim uses the same fence (skew 5 s).
  - *Best effort on top.* `WAIT 1` on the same connection (refuse unless a replica acked) and
    `min-replicas-to-write 1`. A production launch refuses to boot without
    `mcp.customer.shared-store-replica-acks >= 1`. Start script: an empty Sentinel answer is
    "unknown" and retried. A node still named primary waits for failover, then exits. An empty
    primary starts only when every peer's data and Sentinel ports stay unreachable for three rounds.
    Replicas start at `replica-priority 0` until their first sync completes.
  - *Evidence.* `ValkeyReplayFailoverIT`, real primary and replica:
    - A proof admitted by the primary but never replicated (replica paused, no WAIT) is STALE_EPOCH on
      the promoted replica, even though the replica holds the old epoch key.
    - After FLUSHALL, every proof the old memory admitted is refused (property over 20 iats up to the
      accepted skew).
    - A fresh proof after epoch + skew is admitted.
    - Control: the unfenced claim admits the lost proof twice.
    - A paused replica makes a claim UNAVAILABLE. A down primary is UNAVAILABLE until promotion, then
      recovers.

    Libs: `DpopProofVerifierTest` shows the fence is fed the proof's `iat` and the policy skew. Boot
    refusal: `CustomerChannelTest`, `CustomerChannelBootGuardIT`.
  - *Budgets do not wait or fence (by decision).* A D5.3 counter that a failover forgets lets a caller
    re-spend at most the last unreplicated instant of one window. That bounds a rate, not a security
    decision.
  - **Residual:** after any epoch change (failover, empty restart) honest proofs are refused for up to
    `futureSkew` (60 s by default; the hosted assertion path 5 s). That is an availability cost, never
    an admission. Budgets reset when all nodes are lost at once. The Sentinel election, the client's
    master discovery and the start script are verified on the deployment (runbook), not in the IT.
  - Rollback: revert the commit. The single-pod Deployment returns and the store restarts empty.
