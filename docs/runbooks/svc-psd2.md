<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-psd2-service

> Operational runbook for the `psd2` service. Data domain **open-banking**,
> classification **confidential**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-psd2-service` |
| HTTP port | `8107` |
| Data domain | open-banking |
| Datastore | PostgreSQL (database `openbank_psd2`) |
| Classification | confidential |
| Retention | 5 years |
| Lineage role | consumer |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** `consent-service`, `account-service`, `transaction-service`, `sca-service`, `party-service`, `domestic-payment`, `sepa-payment`, `sepa-instant`, `tpp-registry-service`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `psd2`.

## Health & probes

- Readiness: `TCP :8107` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `psd2`); dashboards in Grafana.
- Logs: `kubectl logs -n psd2 deploy/psd2-service -f`, or Loki
  `{namespace="psd2"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/psd2-service -n psd2` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/psd2-service -n psd2 --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

- **Payment initiation switch:** `OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED`, off unless the value is exactly
  `true`; it takes effect after a restart. Off: new payments answer `503`, approvals are not spent, nothing
  is sent or sent again, account information and consents work. Payments in progress: one the payer has not
  approved stays `RCVD`, one approved but without a known result stays `PDNG` (an earlier attempt is still
  looked up), and one already sent keeps reporting its real status. Switched on again, a payment whose
  approval has expired meanwhile ends as `RJCT`. Switch it on only when customer payment
  limits apply to these payments.
- **SEPA products:** `OPENBANK_PSD2_SEPA_INITIATION_ENABLED` is needed as well, off by default. Keep it off until
  the SEPA payment services can route a payment without the creditor bank's BIC: they reject one with `RC01`
  after the payer has approved it, and psd2 sends none. While scheme submission is switched off in those services
  (`SEPA_SCHEME_SUBMISSION_ENABLED`, `SCT_INST_SCHEME_SUBMISSION_ENABLED`), an approved SEPA payment stays there
  unsent and reads `ACTC` or `PDNG`, never `ACSC`.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check
  `kubectl describe pod` events and the first 50 log lines.
- **Readiness flapping:** datastore (PostgreSQL) unreachable or saturated — check the
  datastore pod/cluster health and connection-pool metrics.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

- **A third-party payment stays `PDNG`:** its result is unknown. The service looks it up in the payment
  service every 30 s and sends it again only under the same key. If it does not settle, find the payment there
  by the key `psd2-payment:<id>` before any manual step; never create a second one.
- **An approval is good for one hour, also across midnight:** a payment approved at 23:50 may be sent at 00:40. After that the payment is not sent any more, only looked up. If the payment
  service holds it, its real status is reported. If it holds none and the last attempt is over ten minutes old, the
  payment ends as `RJCT`. If the lookup fails, it stays unknown until the lookup works again.
- **`Payment service answered 401/403/409` in the log (ERROR), repeating for one payment:** repeating the call does
  not cure it. `401`/`403`: check the `openbank-psd2` client and the policy of the payment service. `409`: compare
  the order in the payment service with the one in `payment_initiation`.

## Disaster recovery

- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up).
- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to S3 (`barmanObjectStore`). Point-in-time recovery (PITR).
- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the backup object store; CNPG replays WAL to the target time. See runbook 0003 (PG major upgrade) for the cluster-recreate mechanics.
- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster Healthy and the `*-app` secret regenerated.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: psd2.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `psd2.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
