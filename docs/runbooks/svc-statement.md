<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-statement-service

> Operational runbook for the `statement` service. Data domain **core**,
> classification **restricted**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-statement-service` |
| HTTP port | `8136` |
| Data domain | core |
| Datastore | PostgreSQL (database `openbank_statement`) |
| Classification | restricted |
| Retention | 10 years |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `statement`.

## Health & probes

- Readiness: `TCP :8136` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `statements`); dashboards in Grafana.
- Logs: `kubectl logs -n statements deploy/statement-service -f`, or Loki
  `{namespace="statements"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/statement-service -n statements` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/statement-service -n statements --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

### Postings without a customer-facing transaction

Alerts `StatementPostingWithoutTransaction` and `StatementUnbackedPostingCheckIncomplete` (#17802).
Statement entries come from transaction-service `COMPLETED` transactions; the closing balance comes
from balance-service (ADR-0035). A ledger posting to a pocket with no `COMPLETED` transaction in
that pocket's currency can never appear on the statement, so every period from then on fails
reconciliation. The daily sweep (`openbank.statement.unbacked-posting-check.*`) reports how many
such postings it found per currency.

1. Find the postings: statement-service WARN log `posting without a customer-facing transaction`
   (account, currency, journal, transaction, entry date, delta).
2. Identify the producer from the journal in ledger-service. Known producers are interest
   capitalization, billing fees, and the other-currency leg of an exchange.
3. Fix the producer so that it records the transaction. **Do not edit the ledger or balance-service
   rows**: the close control was right, and the record that is missing is the transaction.
4. `StatementUnbackedPostingCheckIncomplete` means some pockets could not be read (balance-service
   posting read, transaction-service read, or a posting missing a field). Those pockets are
   unverified, not clean. Look for the WARN log `unbacked-posting check`.

Postings are checked up to today minus 3 days and transactions up to today (two days' grace for a
late completion). Liveness is recorded only when at least one pocket was read and none failed.
A posting whose transaction is booked more than 3 days before its ledger entry date is also
reported. That is a deliberate false positive: it is visible and cheap, whereas a wider window could
hide a real orphan.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: statement.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `statement.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
