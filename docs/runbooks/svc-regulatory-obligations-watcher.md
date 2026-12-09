<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-regulatory-obligations-watcher

> Operational runbook for the `regulatory-obligations-watcher` service. Data domain **platform**,
> classification **public**, datastore **PostgreSQL**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-regulatory-obligations-watcher` |
| HTTP port | `8173` |
| Data domain | platform |
| Datastore | PostgreSQL (database `openbank_regwatcher`) |
| Classification | public |
| Retention | "7 years" |
| Lineage role | internal |

## Dependencies

- **Upstream (this service consumes):** `openbank-fetch-broker`, `litellm`
- **Downstream (depends on this service):** `github`

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `regulatory-obligations-watcher`.

## Health & probes

- Readiness: `GET :8085/q/health/ready` · Liveness: `GET :8085/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `regulatory-obligations-watcher`); dashboards in Grafana.
- Logs: `kubectl logs -n regulatory-obligations-watcher deploy/regulatory-obligations-watcher -f`, or Loki
  `{namespace="regulatory-obligations-watcher"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/regulatory-obligations-watcher -n regulatory-obligations-watcher` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/regulatory-obligations-watcher -n regulatory-obligations-watcher --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Activation with partial provisioning

The Deployment sets `OPENBANK_REGULATORY_WATCHER_ENABLED: "true"`; for staged activation, change
that GitOps value to `"false"` until the read path has passed its smoke tests. The kill switch
skips every scheduled or operator-triggered run. Missing secrets are optional and fail closed, but
they are not a substitute for the kill switch during provisioning.

1. Keep the kill switch off. Create `openbank-regulatory-obligations-watcher` in the live Keycloak
   realm and seed `keycloak/regulatory-obligations-watcher` property `client_secret` in OpenBao.
   Updating the realm import artifact alone does not update a live realm: import runs on cold start
   only (runbook 0009).
2. Seed `litellm` property `KEY_REGULATORY_OBLIGATIONS_WATCHER`. Smoke the client-credentials token,
   an allowlisted broker `web.fetch`, the LiteLLM chat path and the OPA `draft.ticket` decision.
3. If those checks pass, enable the watcher and run it once without a GitHub token. Fetched sources
   and model calls are expected; writer results must remain `NOT_FILED_WRITER_UNAVAILABLE`, with no
   issue created. Do not treat this as live provisioning evidence until it has actually been run.
4. Only after the read-path smoke succeeds, seed `regulatory-obligations-watcher` property
   `GITHUB_TOKEN` (fine-grained, issues:write on this repository only) as the last activation step,
   roll out the revised secret and verify one operator-triggered run. If any earlier smoke fails,
   disable the watcher and leave the GitHub token unseeded.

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
> (`openbank-libs/governance/attestations.yaml: regulatory-obligations-watcher.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `regulatory-obligations-watcher.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
