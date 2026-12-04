<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-control-liveness-sentinel

> Operational runbook for the `control-liveness-sentinel` service. Data domain **platform**,
> classification **internal**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-control-liveness-sentinel` |
| HTTP port | `8144` |
| Data domain | platform |
| Datastore | PostgreSQL (database `openbank_liveness`) |
| Classification | internal |
| Retention | "7 years" |
| Lineage role | internal |

## Dependencies

- **Upstream (this service consumes):** `prometheus`
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `control-liveness-sentinel`.

## Health & probes

- Readiness: `GET :8085/q/health/ready` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `control-liveness-sentinel`); dashboards in Grafana.
- Logs: `kubectl logs -n control-liveness-sentinel deploy/control-liveness-sentinel -f`, or Loki
  `{namespace="control-liveness-sentinel"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/control-liveness-sentinel -n control-liveness-sentinel` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/control-liveness-sentinel -n control-liveness-sentinel --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

## LivenessSentinelBlind / INCONCLUSIVE runs

The daily check finished INCONCLUSIVE: at least one mechanism's signal queries still failed
after the workflow's bounded retries. That run says nothing about stale controls, and it
records no sentinel success. A query that failed once and then succeeded on retry does not
make the run INCONCLUSIVE and does not fire this alert.

1. **Read the exception.** Look in the pod log for `Prometheus vector query failed`. The
   adapter logs the exception class and stack, not just the message:
   `kubectl logs -n control-liveness-sentinel deploy/control-liveness-sentinel | grep -A30 "query failed"`.
2. **See which signals failed.** Query
   `sum by (query) (increase(openbank_sentinel_query_failures_total[2d]))`. The `query` tag
   is the series name, or `other` for a query that is not a bare series name. If every
   series failed, suspect the client or the network path. If only one failed, suspect that
   query.
3. **Check Prometheus is reachable from the pod.** Use the configured `PROMETHEUS_URL`:
   `kubectl exec -n control-liveness-sentinel deploy/control-liveness-sentinel -- sh -c 'curl -sS -m 5 "$PROMETHEUS_URL/api/v1/query?query=up" | head -c 200'`.
   A timeout or refusal points at a NetworkPolicy or Prometheus itself, not the sentinel.
4. **After the fix, confirm a conclusive run.** Trigger a check, or wait for the next
   03:15 UTC run, then check that
   `openbank_sentinel_run_outcome_total{outcome=~"clean|findings"}` advanced.
   **The alert can keep firing for up to 2 days after the fix.** Its window is `[2d]`,
   because the subject runs daily, and the window stays non-zero until the inconclusive
   run has aged out. Silence it once a conclusive run is confirmed.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: control-liveness-sentinel.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `control-liveness-sentinel.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
