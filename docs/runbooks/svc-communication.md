<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-communication-service

> Operational runbook for the `communication` service. Data domain **engagement**,
> classification **internal**, datastore **PostgreSQL**.

## Deployment status — REVIEWED GITOPS OPERATIONS

Declared replicas are desired state, not proof of a running workload. Activation and
rollback require a reviewed GitOps change and separate operator approval. Verify the
signed image, contracts, sync and actual management health before claiming availability.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-communication-service` |
| HTTP port | `8158` |
| Data domain | engagement |
| Datastore | PostgreSQL (database `openbank_communication`) |
| Classification | internal |
| Retention | 3 years |
| Lineage role | internal |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `communication`.

## Runtime operations — REVIEWED GITOPS ONLY

Use reviewed GitOps changes for activation, replica changes, restart and rollback;
do not use direct scale or restart commands to bypass approval. Retain the database
and published copy during rollback. After the separately approved rollout, verify
the actual image digest and management probes before claiming health.

- Readiness: `GET :8086/q/health/ready` · Liveness: `GET :8086/q/health/live`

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
> (`openbank-libs/governance/attestations.yaml: communication.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `communication.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.

## Recovering a saved style draft after sign-in

If a maker's session expires between save and submit, sign in again from the style
editor. The editor retains only the saved draft ID in persona-scoped browser session
storage. If storage is unavailable or the tab changed, enter the previously recorded
ID in **Existing saved draft ID**. Submit sends that saved version; it does not save
the current form or publish anything. Recovered draft content is not loaded in this
view and must not be inferred from the current published style.

Treat `IN_REVIEW` as confirmed only after a successful service response and verify
the version and ID. A separate authorized bank approver must verify the draft's
persona and saved content before using the governed publication flow. Technical
review by an agent does not constitute that approval. Never repair workflow state
with a direct database update or impersonate another approver.
