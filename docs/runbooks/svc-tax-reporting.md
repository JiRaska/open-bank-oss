<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-tax-reporting-service

> Operational runbook for the `tax-reporting` service. Data domain **reporting**,
> classification **confidential**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-tax-reporting-service` |
| HTTP port | `8152` |
| Data domain | reporting |
| Datastore | PostgreSQL (database `openbank_tax_reporting`) |
| Classification | confidential |
| Retention | 10 years |
| Lineage role | consumer |

## Dependencies

- **Upstream (this service consumes):** `interest-service`
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `tax-reporting`.

## Health & probes

- Readiness: `GET :8085/q/health/ready` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `tax-reporting`); dashboards in Grafana.
- Logs: `kubectl logs -n tax-reporting deploy/tax-reporting-service -f`, or Loki
  `{namespace="tax-reporting"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/tax-reporting-service -n tax-reporting` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/tax-reporting-service -n tax-reporting --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Statutory-return register

- **History:** `GET /api/v1/statutory-returns/history` pages every assembled revision newest
  first (keyset cursor; filters `catalogueId`, `returnCode`, `entityId`, `status`,
  `periodFrom`, `periodTo`). `/{id}/revisions` is the correction chain of one return and
  period, `/{id}/timeline` the audit trail (assembled → approved → submitted →
  acknowledged/rejected, with the actor of each step).
- **Evidence:** `GET /{id}/artefact` serves the attested canonical content; its SHA-256 equals
  `contentHash` (also sent as `X-Content-SHA256`). If it does not, the stored content was
  altered after approval — treat as an integrity incident, do not refile.
- Readable by ADMIN, OPERATOR, AUDITOR, VIEWER and COMPLIANCE (`tax.statutory-return.inspect`).
  In the admin UI: Regulatory → Submission Register.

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
> (`openbank-libs/governance/attestations.yaml: tax-reporting.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `tax-reporting.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
