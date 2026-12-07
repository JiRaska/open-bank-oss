- **2026-12-02 (ADR-0383 go-live, C-D3)** — mcp-service runs two replicas. Gitops only; no code change.
  - *Availability.* `replicas: 2`, a `PodDisruptionBudget` (`maxUnavailable: 1`), a hard
    `kubernetes.io/hostname` spread and a best-effort zone spread (the customer-edge shape). The three
    `public-workload-ha` baseline lines for mcp-service are deleted, so the enforced gate now holds the
    channel to this shape. Rollout stays terminate-first (`maxSurge: 0`), which with two replicas keeps
    one pod serving through a roll and needs no spare headroom on a full node pool.
  - *Why it was single-replica, and why that no longer holds on the public path.* DPoP `jti` claims and
    the D5.3 budgets are in `mcp-valkey` (`shared-store=valkey`, boot-refused otherwise in prod);
    hosted-OAuth transactions and grants are Postgres; account handles use the shared generated key
    (`McpAccountRefEphemeralKey` fires if a pod falls back to a per-process key).
  - *Budget multiplication on the staff/agent path.* `McpRateLimiter` is still in-process, so N pods
    would give a caller N windows. Each pod is configured to 1/N of the intended total
    (30/min, 500/day, 5/min anonymous, 2 in flight); uneven balancing can only refuse early, never
    admit above the total. This is why the count is fixed and not an HPA. Moving `McpRateLimiter`
    onto the shared store removes the coupling and is the follow-up.
  - **Residual:** `mcp-valkey` is still a single pod. Its loss is fail-closed (503 on the customer
    channel), and a restart empties the keyspace, reopening replay for proofs inside their window.
    Store HA is a separate change (no fleet Valkey HA pattern exists yet).
  - Rollback: revert the commit; ArgoCD scales back to one pod and the baseline lines return.
