- **2026-12-02 (ADR-0383 P4, C-S2)** — The replay store is highly available, and replay stays closed across failover through an epoch fence.
  - *Availability.* `mcp-valkey` is now a StatefulSet of three Valkey nodes (one primary, two replicas)
    with a Sentinel beside each (quorum 2), a PDB (`maxUnavailable: 1`) and a hard hostname spread.
    mcp-service uses the Sentinel client (`role=master`). Owner decision: replication + Sentinel, no operator.
  - *Spoofing (replay across failover): the guarantee is the REPLAY EPOCH FENCE.* Replication is
    asynchronous, and Sentinel may promote a replica that missed the last claims, or an empty node can
    become primary. Counting acknowledgements cannot close that (WAIT 2 would make one replica loss
    stop the channel). Instead, each claim is one Lua call on the primary (`ValkeyDpopReplayStore.CLAIM`):
    - **Epoch.** `mcp:customer:dpop-epoch` = `<master_replid>|<millis>`. The replid changes on every
      promotion and every restart, and a changed or absent epoch starts a new one at
      `max(primary TIME, calling pod's clock, high-water mark) + margin`. The high-water mark
      (`mcp:customer:dpop-hw`) is raised to each accept time in the same script and replicates with
      the claims. The margin is `mcp.customer.replay-epoch-margin-ms`, 5 s by default. A lagging pod
      or primary clock therefore cannot place the epoch before an earlier acceptance.
    - **Fence.** A proof with `iat <= epoch + futureSkew` is admitted only if its `nonce` claim
      carries a server nonce of THIS epoch: `e1.<sha1(epoch)>.<expiry>.<HMAC(jkt, epoch id, expiry)>`,
      60 s life, keyed with the customer-store HMAC secret. Otherwise mcp-service answers 401
      `error="use_dpop_nonce"` with a `DPoP-Nonce` (RFC 9449 §8). A compliant client retries once,
      so an epoch change costs one round trip, not a refusal window. Outside the window the nonce
      stays optional, and `futureSkew` is unchanged. The bound-read resource nonce shares the claim
      as `resource~epoch`.
    - **Then** `SET NX PX`.

    Argument: every proof the old memory accepted was signed before the new epoch existed, so it
    cannot carry an epoch-E nonce. Its `iat <= accept time + skew <= epoch + skew`, because the epoch
    is at or after every recorded acceptance and the primary's clock, plus the margin. So no such
    proof is admitted again, whichever node is primary and whatever it holds. **Assumption:** clock
    drift between pods and Valkey nodes stays within the margin. `MCPNodeClockDrift` (critical) fires
    when a node's kernel max-error (`node_timex_maxerror_seconds`) exceeds 2.5 s or its clock is
    unsynchronised, for 10m. `MCPNodeClockSignalMissing` warns if those metrics stop arriving.
    Measured on the cluster 2026-12-02 (read-only Prometheus query): 33/33 nodes report the timex
    metrics, max-error 8 ms, all synced. The timex collector is enabled (default, not disabled in the
    DaemonSet args). However `node_timex_offset_seconds` is **0 on every node**, because chrony
    disciplines the clock without the kernel PLL offset. An alert on the offset could never fire, and
    that was the first draft of this rule. The contract
    (`DpopReplayStore.EpochFence` with nonce, `epochNonce`, `DpopResult.USE_NONCE`) lives in
    libs-domain, and its default is a no-op for durable stores. The hosted `private_key_jwt`
    assertion claim is fenced with skew 5 s; it carries no DPoP nonce, so it is refused for that
    window, and the vendor's token request is retried.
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
    - Nonce: a fresh proof right after failover is challenged and admitted on retry with the epoch
      nonce. The lost proof is refused bare, with an old-epoch nonce, with a forged nonce, and with a
      nonce for another key.
    - Clock: a pod 30 s behind starting the epoch still refuses the lost proof. A replicated
      high-water mark from an acceptance 30 s ahead still fences.
    - A paused replica makes a claim UNAVAILABLE. A down primary is UNAVAILABLE until promotion, then
      recovers.

    Libs: `DpopProofVerifierTest` shows the fence is fed the proof's `iat` and the policy skew. Boot
    refusal: `CustomerChannelTest`, `CustomerChannelBootGuardIT`.
  - *Budgets do not wait or fence (by decision).* A D5.3 counter that a failover forgets lets a caller
    re-spend at most the last unreplicated instant of one window. That bounds a rate, not a security
    decision.
  - *Review of c416af7ab6.*
    - **Clamp.** A pod's clock counts only up to store clock + margin, both for the accept stamp (the
      high-water mark) and for a new epoch. The epoch adds two margins (one for each clock involved).
      A proof whose `iat` exceeds store clock + margin + skew is refused (503) before it can raise
      anything. A fast pod therefore cannot ratchet the high-water mark or the epoch, and every
      admitted `iat` stays within the fence. IT: a +30 s pod; a lost claim from it is still fenced.
    - **Measured offset.** Each pod reports its offset against Valkey `TIME`
      (`openbank_mcp_customer_replay_clock_offset_seconds`) and the high-water lead. Alerts
      `MCPReplayClockOffset` (critical, > 2.5 s) and `MCPReplayHighWaterAhead` are promtool-tested.
    - **Margin bounds.** `mcp.customer.replay-epoch-margin-ms` is refused at boot outside 2.5 s to 30 s.
    - **WAIT shortfall.** The claim is deleted on the same connection, so the client's retry of that
      proof is a first use, not 401 REPLAYED (IT). If the store failed after writing, a best-effort
      DEL follows. If that also fails, the retry of that one proof answers 401 and the client mints a
      fresh proof.
    - **Key layout and version.** `jti` is now HMAC'd in the key. The epoch carries a version derived
      from the key-HMAC secret and the key layout, so rotating the secret, or this layout change,
      starts a new epoch instead of orphaning claims into replayability.
    - **Sentinel AUTH.** In the Vert.x Redis client (5.2.3), the Sentinel topology lookup opens each
      Sentinel connection through the client's connection manager, which sends `AUTH` with the URI
      password or the connect options' password (checked with javap; library internals, not this
      repo's code). The Sentinels run `requirepass` with the same password.
  - *Review of 407028ab20.*
    - **Nonce expiry.** The upper bound now tolerates a minting pod up to the epoch margin ahead. The
      MAC binds the expiry, so this is no extension. IT: a nonce from a pod 2 s ahead is accepted.
    - **Secret rotation.** It is a drain, scale-to-0 and scale-up procedure, because pods on the old
      and the new secret derive different epoch versions and would thrash the epoch.
    - **Clock alerts.** `MCPNodeClockDrift` is scoped to nodes that run mcp-service or mcp-valkey
      (`kube_pod_info` host_ip join). `MCPValkeyNoReplica` also fires when the exporter series are
      absent.
    - **Ops doc.** Losing all three nodes: a new replid starts a new epoch and the budgets reset.
      Replay stays closed only under the clock precondition stated in the next review.
  - *Review of b727085979.*
    - **Nonce expiry bound is a constant.** It is TTL + the maximum configurable margin (30 s) + 1 s,
      not this pod's margin, so a rollout that changes the margin never makes pods refuse each other's
      nonces. IT: a nonce at the bound is accepted, one second past it is refused.
    - **Clock join guard.** The `<host_ip>:9100` instance format the drift alert's join relies on was
      verified live; `MCPNodeClockJoinInert` fires if a node hosting an MCP pod has no matching
      clock series, so the join cannot go silently inert.
    - **Total loss precondition.** Losing all three nodes keeps replay closed only while the pod
      clocks and the new primary's clock agree within the margin: the high-water key is lost with the
      data, so the new epoch rests on the clamped clocks alone.
    - **Rotation runbook.** Replica and env changes go through git (Argo self-heal reverts
      `kubectl scale`). Drain is `MCP_CUSTOMER_ENABLED=false` by commit, verified per pod; the
      ExternalSecret header no longer suggests a rolling restart.
  - **Residuals (accepted 2026-12-02):**
    - *Transport.* Valkey and Sentinel traffic is in-cluster plaintext, password-authenticated and
      NetworkPolicy-restricted. TLS to the store is tracked in #18072.
    - *Clock assumption.* The fence holds only while inter-node drift stays within the 5 s margin.
      This is watched as above.
    - *Clients without `use_dpop_nonce`.* For up to `futureSkew` (60 s) after an epoch change they are
      refused. That is an availability cost, never an admission. Epoch changes are rare (a failover or
      an empty restart), and both supported clients (the e2e harness and `HostedBankMcpHttpUpstream`)
      retry once on the challenge. Shrinking `futureSkew` instead would shorten the window for every
      client on every request, to buy back a rare event.
    - *Hosted `private_key_jwt` assertions.* These carry no DPoP nonce, so they are refused for their
      5 s skew after an epoch change. The vendor retries its token request. Admitting them unfenced
      would reopen assertion replay across a failover.
    - *Total loss.* When all three nodes are lost at once, the budgets reset, and replay stays closed
      only if the pod and new-primary clocks agree within the margin (the high-water key is gone).
    - *Unverified pieces.* The Sentinel election, the client's master discovery and the start script
      are verified on the deployment (runbook), not in the IT.
  - Rollback: revert the commit. The single-pod Deployment returns and the store restarts empty.
