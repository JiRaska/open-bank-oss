<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-domestic-payment

> Operational runbook for the `domestic-payment` service. Data domain **payments**,
> classification **confidential**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-domestic-payment` |
| HTTP port | `8116` |
| Data domain | payments |
| Datastore | PostgreSQL (database `openbank_domestic_payments`) |
| Classification | confidential |
| Retention | 7 years |
| Lineage role | both |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** `transaction-service`, `aml-service`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `domestic-payment`.

## Health & probes

- Readiness: `TCP :8116` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `payments`); dashboards in Grafana.
- Logs: `kubectl logs -n payments -l app.kubernetes.io/name=domestic-payment -f`, or Loki
  `{namespace="payments"}`.

## Routine operations

- **Restart:** `kubectl argo rollouts restart domestic-payment -n payments` (Argo Rollout — plain `kubectl rollout restart` does NOT work on the CRD). Without the plugin: `kubectl patch rollout domestic-payment -n payments --type merge -p '{"spec":{"restartAt":"<RFC3339-now>"}}'`.
- **Scale:** `kubectl scale rollout/domestic-payment -n payments --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

## Debtor account check before submission

A payment is sent only after account-service answered `standing.mayDebit: true` for its debtor account. The
behaviour is described in the service's operations page. Never work around the check by changing a payment row.

- **`DomesticDebtorStandingUnavailable`** — payments are waiting. Check that account-service is up and answers
  from the `payments` namespace, then its logs for authorization errors and for restriction coverage that could
  not be verified (it answers `ACCOUNT_RESTRICTION_UNKNOWN` then). Waiting payments continue by themselves if
  the answer returns within about 7 minutes of their first attempt.
- **`DomesticDebtorStandingGivenUp`** — some payments ended `REJECTED` with `TECHNICAL_ERROR`. They were neither
  sent nor booked, and a delegated spend was released by the status event. Restore account-service as above. The
  payer submits a new payment; a rejected one cannot be resumed. This finds them, read-only:

  ```sql
  SELECT payment_id, debtor_account_id, updated_at FROM domestic_payments
  WHERE status = 'REJECTED' AND reject_reason = 'TECHNICAL_ERROR'
    AND reject_detail LIKE '%required check did not complete%' ORDER BY updated_at DESC LIMIT 50;
  ```

- **`DomesticDebtorStandingRefusalsHigh`** — compare the refused payments (`reject_reason =
  'DEBTOR_ACCOUNT_BLOCKED'`) by `debtor_account_id`. One shared account that a service pays out from has to be
  `ACTIVE` and unrestricted. Many different accounts point to a wrong answer from account-service. Do not tell
  a customer why the account may not be debited.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: domestic-payment.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `domestic-payment.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
