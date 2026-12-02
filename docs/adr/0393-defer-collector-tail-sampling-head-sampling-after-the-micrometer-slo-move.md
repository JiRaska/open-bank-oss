---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [observability, finops]
summary: "No tail-sampling collector now: it saves cents of trace storage for a new stateful hop. Head sampling (issue 17923 step 2) after SLOs move to Micrometer; revisit tail sampling only on the stated triggers."
---

# ADR-0393 — Defer collector tail sampling; head sampling after the Micrometer SLO move

## Context

ADR-0077 intends 10% trace sampling (1% in prod); in practice most services trace 100%
(issue #17923). That issue lists an optional third step: a collector that tail-samples
(keep every error trace and every slow trace, ~10% of the rest). The constraint for this
decision is cost: spend as little as possible, reuse what is deployed.

What is deployed, read from `openbank-infra/gitops/apps/`:

- **Alloy runs as a DaemonSet** (`alloy.yaml`, 640Mi request per pod) and today handles
  logs only. Tail sampling needs every span of a trace on ONE instance, so the DaemonSet
  cannot do it as-is: it would need a `loadbalancing` exporter tier keyed by trace id in
  front of a sampling tier, i.e. two hops, or a separate single-replica Deployment.
- **Services export straight to Tempo** `:4317` (one env var in ~70 manifests).
- **Tempo's own metrics-generator** produces `traces_spanmetrics_*` and service-graph
  metrics from whatever it ingests. Tier-1 alerts, Pyrra SLOs and the SLO dashboards read
  those series (issue #17923), so ANY sampling in front of Tempo, head or tail, biases
  them unless they move first.
- **Trace storage is small.** Measured 2026-09-30 (comment in `tempo.yaml`): 7 days of
  blocks = 2.84 GB, so the 30-day retention is ~12 GB in S3.

Live span rate could not be measured for this ADR; the figures below are estimates from
the storage number and service count, and say so.

## Decision

We will **not** add a tail-sampling collector now. The order is:

1. Move SLO and alert inputs to Micrometer `http_server_requests_seconds`
   (issue #17923 step 1, tracked separately).
2. Then turn on head sampling, `parentbased_traceidratio` with
   `${OTEL_TRACES_SAMPLER_ARG:0.1}` (prod 0.01 per ADR-0077). It costs nothing to run and
   also cuts service-side export CPU and network, which tail sampling does not.
3. Revisit tail sampling only when one of these is true: trace storage plus Tempo
   ingest cost exceeds the collector's cost; or an incident review shows a needed error
   or slow trace was dropped by head sampling.

If step 3 triggers, the design is fixed now so it need not be re-argued:

- **Topology:** a second Argo app on the same Alloy chart and image, `controller.type:
  deployment`, 1 replica, on the observability node pool. No load-balancing tier
  (single replica holds whole traces). Services switch `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT`
  to it in one mechanical change, and network policies are regenerated.
- **Policies** (`otelcol.processor.tail_sampling`, decision_wait 10s): status ERROR → keep;
  latency ≥ 1s → keep (`rules.yaml: slo.latency_threshold_seconds`, the money-path SLO
  threshold); else probabilistic, 10% sandbox, 1% prod, one config value.
- **No "always keep money-path" policy.** The 12 money-path services carry most of the
  request volume, so keeping them at 100% removes most of the saving, while the cases
  worth a trace (errors, slow requests) are already kept by the first two policies. The
  record of what money moved is the ledger and the audit log, not traces.
- **Span-metrics:** none generated in the collector. Alloy's `otelcol.connector.spanmetrics`
  emits different metric and label names (`duration` vs `latency`, `service_name` vs
  `service`) from Tempo's, so it would need its own rewrite of every consumer; step 1
  removes the consumers instead, and Micrometer already counts 100% of requests at zero
  extra cost.

## Alternatives considered

- **Tail sampling now, on a single-replica Alloy Deployment.** Estimated +256Mi request
  (512Mi limit) and +50m CPU on the observability pool, i.e. less than half of one Alloy
  DaemonSet pod. Saving: at most ~90% of ~12 GB of S3, about 0.25 USD/month, plus some
  Tempo ingest. The extra hop is a stateful single point of failure on every trace and
  does not cut what services export. Rejected: cost and risk exceed the saving.
- **Tail sampling in the existing DaemonSet** with a load-balancing exporter. No new pod,
  but every Alloy pod grows a sampling buffer and spans cross nodes twice. Rejected for the
  same reason, with more moving parts.
- **Generate span-metrics in Alloy before sampling and keep the current alerts.**
  Rejected: names differ from Tempo's, so it is a full consumer rewrite anyway, done
  better against Micrometer in step 1.

## Consequences

**Positive**
- No new component, no new spend; head sampling delivers the cut ADR-0077 intended.

**Negative**
- With head sampling, ~90% of error traces are dropped too; errors stay visible in
  metrics and logs (with trace ids), but not every one has a trace.

**Neutral**
- Service-graph metrics from Tempo become sampled counts after step 2; edges remain,
  rates are scaled.

## Compliance impact

- PCI DSS: not applicable — no cardholder data flow changes.
- DORA:    not applicable — monitoring inputs move to Micrometer under issue #17923 step 1, not here.
- GDPR:    not applicable — fewer traces stored, no new personal data.
- PSD2:    not applicable — no payment flow changes.
- CNB:     not applicable — no reporting changes.

## References

- ADR-0077 (sampling intent), issue #17923, `openbank-infra/gitops/apps/alloy.yaml`,
  `openbank-infra/gitops/apps/tempo.yaml`, `rules.yaml: slo`.
