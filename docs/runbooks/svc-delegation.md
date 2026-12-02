<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-delegation-service

> Operational runbook for the `delegation` service. Data domain **identity**,
> classification **confidential**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-delegation-service` |
| HTTP port | `8126` |
| Data domain | identity |
| Datastore | PostgreSQL (database `openbank_delegations`) |
| Classification | confidential |
| Retention | 5 years |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** `sca-service`, `pid-service`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `delegation`.

## Health & probes

- Readiness: `GET :8090/q/health/ready` · Liveness: `GET :8090/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `delegation`); dashboards in Grafana.
- Logs: `kubectl logs -n delegation deploy/delegation-service -f`, or Loki
  `{namespace="delegation"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/delegation-service -n delegation` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/delegation-service -n delegation --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: delegation.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `delegation.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.

## MCP transport mTLS cutover (ADR-0383 D3)

delegation-service serves its MCP-only operations (grant resolve, proposal create, hosted create,
hosted status) only to mcp-service's pinned client certificate (`McpTransportGuard`). The guard
rolls out in two phases, because the customer channel is live and the two services roll
independently.

1. **Report** (shipped first). `OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=report`: every MCP-only
   request is evaluated and admitted, and what enforcement WOULD refuse is counted.
2. **Enforce**: a one-line gitops change sets the same variable to `enforce`. From then on,
   plain HTTP, a missing certificate or another SAN gets 403 `MCP_TRANSPORT_REFUSED`.

Flip to enforce only when all of these hold:

- both delegation-service and mcp-service run the release that carries the guard and the client
  certificate (`kubectl -n platform get certificate mcp-delegation-client-tls` is `Ready`);
- this query has returned 0 for the last 24 hours:

  ```promql
  sum by (reason) (increase(openbank_delegation_mcp_transport_refused_total{decision="would_refuse"}[24h]))
  ```

  The metric is deliberately alert-free; it exists to gate this step.

If the query is non-zero, the reason says why. `plaintext` means a caller still uses 8126 (an
mcp-service pod on the old URL). `no_certificate` means the TLS bucket is not selected
(`MCP_DELEGATION_TLS_CONFIGURATION`). `identity_mismatch` means a different certificate is being
presented: check the Secret mounted at `/mnt/delegation-client-tls`.

After the flip, `decision="refused"` should stay at 0. To back out, set the variable to `report`
again. No rebuild is needed; client auth `request` on 8443 changes nothing for callers that present
no certificate.
