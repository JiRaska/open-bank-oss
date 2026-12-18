<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-factoring-service

> Operational runbook for the `factoring-service` service. Data domain **lending**,
> classification **confidential**, datastore **PostgreSQL**.

## Deployment status — SANDBOX, OUTSIDE GIT

The sandbox runs this service in the `factoring` namespace on synthetic data, but its
manifests are **not yet in `openbank-infra/gitops/`**, so Argo CD does not reconcile it and
the production-readiness matrix reports it as NOT-DEPLOYED. A merge does not change the
running pods. Bringing the manifests into Git is tracked in #19283.

## Failed accounting operation

`GET /api/v1/factoring/receivables/{id}/events` shows an `ACCOUNTING_FAILED` event with the operation
id and the reason. Fix the cause first (closed
accounting day, a refused record-only binding), then a human operator calls
`POST /api/v1/factoring/accounting-operations/{id}/retry`. The retry finishes the same journal
under the same idempotency key. While an operation is unfinished, the receivable accepts no
cash, credit note or recourse. Never edit the operation in the database.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-factoring-service` |
| HTTP port | `8160` |
| Data domain | lending |
| Datastore | PostgreSQL (database `openbank_factoring`) |
| Classification | confidential |
| Retention | 7 years |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** `ledger-service`, `transaction-service`, Temporal, Keycloak
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `factoring-service`.

## Health & probes

- Readiness: not declared in a matching workload · Liveness: not declared in a matching workload
- Metrics: scraped by the fleet PodMonitor (namespace `factoring`); dashboards in Grafana.
- Logs: `kubectl logs -n factoring deploy/factoring-service -f`, or Loki
  `{namespace="factoring"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/factoring-service -n factoring` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/factoring-service -n factoring --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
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
> (`openbank-libs/governance/attestations.yaml: factoring-service.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `factoring-service.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
