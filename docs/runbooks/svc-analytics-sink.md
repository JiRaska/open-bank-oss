<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — openbank-analytics-sink

> Operational runbook for the `analytics-sink` service. Data domain **platform**,
> classification **confidential**, datastore **none**.

## Service identity

| Field | Value |
|---|---|
| Service | `openbank-analytics-sink` |
| HTTP port | `8134` |
| Data domain | platform |
| Datastore | none (database `—`) |
| Classification | confidential |
| Retention | No local database; downstream warehouse retention is governed by its operator. |
| Lineage role | consumer |

## Dependencies

- **Upstream (this service consumes):** _none declared_
- **Downstream (depends on this service):** _none declared_

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `analytics-sink`.

## Health & probes

- Readiness: `GET :8086/q/health/ready` · Liveness: `GET :8086/q/health/live`
- Metrics: scraped by the fleet PodMonitor (namespace `analytics`); dashboards in Grafana.
- Logs: `kubectl logs -n analytics deploy/analytics-sink -f`, or Loki
  `{namespace="analytics"}`.

## Routine operations

- **Restart:** `kubectl rollout restart deploy/analytics-sink -n analytics` (rolling, zero-downtime at >1 replica).
- **Scale:** `kubectl scale deploy/analytics-sink -n analytics --replicas=<n>` (or edit the GitOps manifest — GitOps is source of truth, a later ArgoCD sync reconciles manual changes).
- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.

## Common failure modes

- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret
  (`ExternalSecret` not synced). Check `kubectl describe pod` events and the
  first 50 log lines.
- **Readiness flapping:** this service holds no datastore, so look outward — an
  upstream dependency below, or the OPA sidecar if `AUTHZ_ENFORCE` is on (with no
  reachable PDP, `@Authorize` fails closed).
- **`AnalyticsSinkQuarantinedRecords` firing:** the sink parked messages in `dead_letter_events`
  and acked them (unparseable payload, unknown schema, party-bearing event with no party), so
  neither consumer lag nor a Kafka DLQ shows them. Read `dead_letter_events.error`, fix the
  producer, then replay `raw_payload` through the normal mapping path (see the service docs,
  Runbooks). The alert clears 30 minutes after the last new record.
- **`AnalyticsSinkConsumerBacklog` firing:** the sink is Ready but not draining (readiness
  deliberately ignores event age and backlog, #19268). Check consumer-group `analytics-sink`
  lag (`kafka_consumergroup_lag`), that the consumer has partitions assigned, its topic ACLs
  (`kubectl logs -n analytics deploy/analytics-sink`) and the ClickHouse write path. Records stay
  on the topic, so nothing is lost while it is fixed. A large
  `openbank_analytics_ingest_lag_seconds` alone is not a fault: it is the age of the last event,
  and a replayed event is old by definition.
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

## Disaster recovery

- **RPO: n/a** — no persistent state. **RTO target:** ≤ 10 min (image pull + rollout).
- **Mechanism:** none needed — this service declares no primary datastore, so it holds no state to lose. Recovery is a redeploy from the GitOps manifests, which are the source of truth.
- **Restore:** re-sync the ArgoCD Application (or `kubectl rollout restart` the Deployment). Any state this service reads lives in its upstream services above — recover those first, using their own runbooks.
- **Verify:** health endpoint green, then re-drive one request end to end against an upstream that is already known-good.

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: analytics-sink.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `analytics-sink.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
