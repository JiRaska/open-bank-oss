<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-factoring-service

> Operational runbook for the `factoring` service. Data domain **lending**,
> classification **confidential**, datastore **PostgreSQL**.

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

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `factoring`.

## Health & probes

- Readiness: `GET :8085/q/health/ready` · Liveness: `GET :8085/q/health/live`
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

RPO and RTO remain undefined until a restore has been exercised and measured. A declared backup,
Ready Pod, or healthy archiving condition does not establish a recovery point or an exercised restore.

### Backup rollout and acceptance

1. Merge, apply and independently verify the backup Pod Identity association before applying the
   archival configuration. Existing database Pods must be admitted again with that identity in an
   approved maintenance window. Retain the temporary backup exemption until recovery evidence is
   available. The backing store must be scoped to the factoring database's own prefix.
2. Apply only the reviewed backup configuration and new immediate ScheduledBackup. A backup
   configuration alone is not proof of stored data. Before removing the exemption or adopting the
   service through Argo CD, obtain dated evidence of all of the following from the intended source:
   - A completed base Backup with a backup identifier and completion timestamp, matching the
     Cluster's successful-backup status.
   - Actual non-empty backup metadata and base archive objects in the expected archive prefix and
     original Barman server directory. A successful scheduled request or a directory name is
     insufficient evidence.
   - WAL archival after the completed base backup. Record a known post-backup WAL segment,
     confirm its successful archival and verify the corresponding object exists. The Cluster must
     have a non-empty first recoverability point compatible with the intended recovery target.
3. The next change removes the Cluster's temporary backup exemption and the corresponding
   `openbank:cnpg_backup_exempt` alert record together. It changes no backup settings. This step
   depends on the independent evidence in step 2. A successful base backup and archived WAL
   establish the recovery-chain prerequisites; only the drill below verifies actual restore.

### Restore and reconciliation drill

Use the CNPG recovery mechanism in [runbook 0003](0003-postgresql-16-to-18-major-upgrade.md), with an
independent recovery Cluster and the correct source PostgreSQL major version. Do not initialize a
new empty database in place of recovery. The recovery Cluster's ServiceAccount needs a separately
approved and applied least-privilege identity with list/read access to the source backup prefix.
The writer identity scopes object access to its own ServiceAccount name and does not automatically
authorize a different recovery Cluster to read it. Keep the read-only, exact namespace/ServiceAccount
cross-prefix grant in a separate infrastructure change before creating the drill. Do not grant the
recovery identity writes or deletes to the source archive. If a recovery manifest is added to GitOps,
its permitted reader must also satisfy the backup-prefix-scope gate.

- Use a separate, disposable namespace and database volume with no connection to live accounting
  workers. Verify the source archive layout before configuring `externalClusters` and set its
  `barmanObjectStore.serverName` to the actual original Barman server, not the recovery alias.
  The recovery target must follow the completed base backup and be covered by archived WAL.
- Record a known synthetic committed state after the base backup and an independently distinguishable
  later commit. Restore to a target between them, prove WAL was replayed, and verify that the known
  state is present and the later commit absent even though its WAL was archived. Compare the restored
  schema, receipt and allocation balances, receivable amounts and status, durable accounting operation
  states, original transaction and journal references, idempotency commands and audit events with the
  source snapshot at the chosen target. A Healthy Cluster and regenerated application Secret are
  necessary infrastructure checks but cannot prove accounting consistency.
- Confirm duplicate invoice and idempotency constraints and append-only event enforcement on the
  disposable target. Keep workers, scheduler and outbound access disabled. A restored factoring
  operation may look pending even though a newer external posting has already happened, so reconcile
  the original operation identities against Ledger and transaction records before any worker or
  customer-facing service can use restored data. Never invent a replacement transaction identity to
  resolve a mismatch.
- Record measured recovery time, recovery target, source/target reconciliation results and the
  cleanup result. Preserve evidence in the approved DR record without exporting customer data,
  credentials or journal identifiers. Dispose only of the independently created drill resources.

### Offline PostgreSQL PITR rehearsal

Run `python3 -B openbank-factoring-service/src/test/scripts/synthetic_pitr.py` with the pinned
PostgreSQL image already available locally. It uses two disposable, uniquely labelled Docker
containers, no network and `--pull=never`. The script applies the factoring Flyway SQL migrations to
an empty synthetic database, takes a physical base backup, generates `PENDING`, `POSTED`, `FAILED`
and `RECORDED` operations with receipt balances and stable identities. It archives WAL through
a second named marker created after a deliberately later commit. A separate local database restores only from the read-only local archive and promotes
at the first named restore point. Exact full-table snapshots must agree, the later marker row must be absent,
and duplicate normalized invoice, accounting and command keys and append-only audit protection must survive. Cleanup must
succeed before the script emits its local result.

This rehearsal covers the factoring schema and PostgreSQL filesystem WAL replay. It does not
exercise CNPG, object-store credentials or lifecycle, the first deployed base backup, a real recovery
window, service startup, or cross-service financial reconciliation. It supplies no operational RPO,
RTO or cloud restore attestation. Record these only after their corresponding live, authorized
exercise (`openbank-libs/governance/attestations.yaml: factoring.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `factoring.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
