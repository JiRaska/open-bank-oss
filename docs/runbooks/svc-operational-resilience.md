<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-operational-resilience-service

> Operational runbook for the `operational-resilience` service. Data domain **compliance**,
> classification **restricted**, datastore **PostgreSQL**.

## Deployment status — WORKLOAD NOT DEPLOYED

**This service has no workload anywhere in `openbank-infra/gitops/`** — no Deployment
or Rollout. Its data plane is declared separately (Namespace `operational-resilience`), but
declared GitOps state is not live evidence: do not run the workload, claim
traffic, or treat backup configuration as healthy until the separately reviewed sync and
cluster-health checks have completed. The operational commands below remain plans for the
absent workload, not proof that it has ever run.

The production-readiness matrix reports this as **NOT-DEPLOYED** because the service
workload is absent; a staged namespace or database cannot close runtime-readiness cells.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-operational-resilience-service` |
| HTTP port | `8175` |
| Data domain | compliance |
| Datastore | PostgreSQL (database `openbank_operational_resilience`) |
| Classification | restricted |
| Retention | source-aligned |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `operational-resilience`.

## Health & probes

- Readiness: not declared in a matching workload · Liveness: not declared in a matching workload
- Metrics: scraped by the fleet PodMonitor (namespace `operational-resilience`); dashboards in Grafana.
- Logs: `kubectl logs -n operational-resilience deploy/operational-resilience-service -f`, or Loki
  `{namespace="operational-resilience"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/operational-resilience-service -n operational-resilience` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/operational-resilience-service -n operational-resilience --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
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

- **RPO/RTO: undefined** — no backup is configured yet (see the prerequisite below), so no recovery-point/time guarantee can be made today.
- **⚠ Prerequisite NOT met:** this PostgreSQL cluster has **no backup configured** (`barmanObjectStore` absent — prod-readiness C5=1). **DR is not achievable today** and the RPO/RTO targets above do NOT yet apply. Enabling the CNPG backup is the blocking prerequisite (see the backup sweep). Once enabled, the procedure is:
- **Mechanism (after enablement):** CNPG continuous WAL + base backups → PITR.
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: operational-resilience.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `operational-resilience.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
