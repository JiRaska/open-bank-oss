<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-transaction-service

> Operational runbook for the `transaction` service. Data domain **accounting**,
> classification **confidential**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-transaction-service` |
| HTTP port | `8102` |
| Data domain | accounting |
| Datastore | PostgreSQL (database `openbank_transactions`) |
| Classification | confidential |
| Retention | 7 years |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** `sepa-payment`, `sepa-instant`, `domestic-payment`, `swift-service`, `agent-service`
- **Downstream (depends on this service):** `fx-service`, `account-service`, `ledger-service`, `balance-service`, `audit-service`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `transaction`.

## Health & probes

- Readiness: `TCP :8102` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `payments`); dashboards in Grafana.
- Logs: `kubectl logs -n payments -l app.kubernetes.io/name=transaction-service -f`, or Loki
  `{namespace="payments"}`.

## Routine operations

- **Restart:** `kubectl argo rollouts restart transaction-service -n payments` (Argo Rollout — plain `kubectl rollout restart` does NOT work on the CRD). Without the plugin: `kubectl patch rollout transaction-service -n payments --type merge -p '{"spec":{"restartAt":"<RFC3339-now>"}}'`.
- **Scale:** `kubectl scale rollout/transaction-service -n payments --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

### Record-only refusals (ADR-0392)

`RecordOnlyTransactionTerminalFailure` / `RecordOnlyTransactionRetrying` read
`openbank_record_only_failures_total{producer,reason}`. Terminal reasons: `journal_mismatch`
(the journal contradicts the request: compare the producer's dead-lettered command with
ledger `GET /api/v1/journals/{journalId}`), `producer_conflict` (the `transactionId` is already
recorded by the other producer: a namespace collision, escalate), `fact_conflict` (same producer,
different facts, or the id belongs to an ordinary transaction). Retryable reasons
(`journal_not_found`, `journal_not_posted`, `ledger_unavailable`) clear on their own once
ledger-service serves the journal; if they persist, check ledger-service first. Never fix a
refusal by posting: record-only exists so the journal is not posted twice.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: transaction.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `transaction.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
