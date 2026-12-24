<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-customer-edge

> Operational runbook for the `customer-edge` service. Data domain **channels**,
> classification **confidential**, datastore **Redis**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-customer-edge` |
| HTTP port | `8128` |
| Data domain | channels |
| Datastore | Redis (database `—`) |
| Classification | confidential |
| Retention | passkeys until revoked; all other Redis keys 30 days or less |
| Lineage role | internal |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** `party-service`, `account-service`, `sca-service`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `customer-edge`.

## Health & probes

- Readiness: `GET :8085/q/health/ready` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `customer-edge`); dashboards in Grafana.
- Logs: `kubectl logs -n customer-edge -l app.kubernetes.io/name=customer-edge -f`, or Loki
  `{namespace="customer-edge"}`.

## Routine operations

- **Restart:** `kubectl argo rollouts restart customer-edge -n customer-edge` (Argo Rollout — plain `kubectl rollout restart` does NOT work on the CRD). Without the plugin: `kubectl patch rollout customer-edge -n customer-edge --type merge -p '{"spec":{"restartAt":"<RFC3339-now>"}}'`.
- **Scale:** `kubectl scale rollout/customer-edge -n customer-edge --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced). Check `kubectl describe pod` events and the
  first 50 log lines.
- **Readiness flapping:** this service owns no database, but check its **Redis**
  connectivity before ruling out the datastore — an upstream dependency below, or the
  OPA sidecar if `AUTHZ_ENFORCE` is on (with no reachable PDP, `@Authorize` fails
  closed), are the other likely causes.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

### CustomerEdgeClosedPartyLookupFailing

The edge asks party-service for the status of a caller's party and refuses a closed one. The lookups have failed
for ten minutes. Requests go on without the check, so customers are not locked out, but a closed party can be
served until the lookups work again.

1. Check party-service: readiness, restarts, latency of `GET /api/v1/parties/{id}`. The edge gives up after one
   second, so a slow party-service is enough.
2. If it is healthy, check the path from the edge: network policy, the edge's service token, and the edge log line
   `party status could not be read`.
3. Nothing has to be repaired afterwards. A failed lookup is tried again after 30 seconds, and the alert ends
   when no lookup has failed for five minutes.

## Disaster recovery

- **RPO/RTO: not this service's to promise** — it owns no database. Its **Redis** state has its own recovery posture; see the mechanism below before assuming zero impact.
- **Mechanism:** this service owns no database — there is no managed backup to restore, and none is expected. It does hold state in **Redis**.
- **Before assuming zero impact:** check this service's own `governance.yaml` and `Redis` keys for anything with a long or no TTL (a durable credential, not a session cache) — losing that requires its own recovery path, not a redeploy.
- **Restore:** re-sync the ArgoCD Application (or `kubectl rollout restart` the Deployment). Verify against the `Redis` cluster's own health/backup posture, which this runbook does not track.
- **Verify:** health endpoint green, then re-drive one request end to end.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: customer-edge.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `customer-edge.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
