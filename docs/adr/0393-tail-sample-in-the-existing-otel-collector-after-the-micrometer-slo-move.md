---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [observability, finops]
summary: "Tail-sample in the otel-collector that already runs and sees no spans: keep errors and >=1s traces, 10%/1% of the rest. No new pod. Only after SLOs leave span-metrics (issue 17923 step 1)."
---

# ADR-0393 — Tail-sample in the existing otel-collector after the Micrometer SLO move

## Context

ADR-0077 intends 10% trace sampling (1% in prod); most services trace 100% (issue #17923).
Tier-1 alerts, Pyrra SLOs and the SLO dashboards read Tempo's `traces_spanmetrics_*`. Tempo
generates those from the spans it ingests, so any sampling in front of Tempo biases them
until they move to Micrometer (issue #17923 step 1). The constraint here is cost: reuse what
is deployed and spend as little as possible.

What is deployed, read from `openbank-infra/gitops/apps/`:

- **`otel-collector.yaml`**: a single-replica `opentelemetry-collector-contrib`
  Deployment (256Mi/100m request, 512Mi/1 CPU limit) that was put there as "one place to
  add sampling" (ADR-0008 names a Collector as the fleet's ingest point). It already runs
  and is already paid for, but **it sees no spans**, because services export straight to
  `tempo.observability.svc:4317` (its own comment, measured 2026-09-30). Its image is the
  contrib build, which ships `tail_sampling`. One replica holds whole traces, so no
  load-balancing tier is needed.
- **`rum-gateway.yaml`**: a second collector with `probabilistic_sampler` (ADR-0088 D4b).
  It is the public, OIDC-gated mobile ingest and is deliberately kept separate from the
  in-VPC path (TB-2 isolation in its threat model), so it cannot be the fleet's tier.
- **`alloy.yaml`**: a DaemonSet that handles logs. Tail sampling there would need a
  `loadbalancing` exporter hop by trace id, because one trace's spans land on many nodes.
- **Trace storage**: 2.84 GB per 7 days, measured 2026-09-30 (`tempo.yaml`), so about
  12 GB for the 30-day retention.

Live span rate and per-service volume could not be measured for this ADR (no metrics
access from the authoring session). Every volume statement below is an estimate and is
marked as one.

## Decision

1. **Prerequisite:** issue #17923 step 1 (SLO and alert inputs on Micrometer) lands first.
2. We will add `tail_sampling` to the existing `otel-collector` pipeline, after
   `memory_limiter` and before `batch`, with `decision_wait: 10s` and three policies:
   - status `ERROR` → keep;
   - latency ≥ 1s → keep (`rules.yaml: slo.latency_threshold_seconds`);
   - everything else → probabilistic, 10% sandbox / 1% prod (ADR-0077), one value.
3. Services switch `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` to
   `http://otel-collector.observability.svc:4317` in one mechanical change, with network
   policies regenerated (`gen-network-policies.py`).
4. **The service-side head sampler stays at 100%** (parent-based always-on). The tail
   sampler cannot keep an error trace that the head sampler already dropped, so issue
   #17923 step 2 (`traceidratio` 0.1) is not taken while this tier exists. Note
   ADR-0388: tests pin always-on, and the default parent-based sampler drops fresh roots
   on some modules; the always-on setting must be explicit, not inherited.
5. **No "always keep money-path" policy.** `rules.yaml: money_path_services` lists 28
   services, about half of the ~57 exporters, and they include the busiest paths
   (ledger, transaction, payments). We estimate (not measured) that they carry most of
   the span volume, so keeping all of them would remove most of the saving. The traces
   worth keeping there, errors and slow requests, are kept by the first two policies. The
   record of what money moved is the ledger and the audit log, not traces.
6. **No span-metrics connector.** Alloy's and the collector's `spanmetrics` connectors use
   different metric and label names from Tempo's (`duration` vs `latency`,
   `service_name` vs `service`), so keeping today's alerts would mean rewriting every
   consumer anyway. Step 1 removes the consumers instead, and Micrometer counts 100% of
   requests at no extra cost. Tempo's service-graph metrics become sampled counts; no
   alert may read them.
7. **Gate:** extend the enforced `otel-exporter-endpoint` gate
   (`check-otel-exporter-endpoint.py`) to require the collector endpoint, not just any
   endpoint. That stops a new manifest from bypassing the sampler by writing to Tempo
   directly. The ratio is one collector value, so it needs no per-service gate.

## Alternatives considered

- **Head sampling only (issue #17923 step 2).** Zero infra, and it also cuts service
  export CPU. But it drops ~90% of error traces. The collector that would keep them is
  already running and idle, so leaving it unused saves nothing. Rejected.
- **A new single-replica Alloy Deployment for tail sampling.** Rejected: a duplicate of
  the existing collector. Its own cost (+256Mi request) is what the existing collector
  already costs.
- **Tail sampling in the Alloy DaemonSet with a `loadbalancing` exporter.** Rejected: two
  hops and a sampling buffer on every node. `alloy.yaml` records 256Mi OOM-killing the
  DaemonSet pod on log volume alone.
- **The RUM gateway collector as the tier.** Rejected: it is the public trust boundary
  and must stay separate (above).
- **Generate span-metrics before sampling to keep today's alerts.** Rejected: different
  names (item 6).

## Consequences

**Cost delta (estimate).** There is no new pod. The collector's 256Mi/100m request is
already scheduled and counted in today's observability footprint (Tempo 640Mi request,
Alloy 640Mi request per node, collector 256Mi). The only possible addition is the
tail-sampling buffer: about span rate × 10s × ~1 KiB. At an estimated few hundred
spans/s that is a few MiB, inside the existing 512Mi limit. The observability node-pool
capacity is not declared in this repo's gitops, so the denominator is the footprint
above, not the pool. Storage: about 90% of ~12 GB in S3 Standard (Tempo's bucket sets no
other storage class), roughly 0.25 USD/month at eu-north-1 list price. The saving is small.
The case for this ADR is that keeping error and slow traces costs nothing extra, not the
storage money.

**Positive**
- Errors and slow traces stay at 100% while the rest is cut 10× (100× in prod), with no
  new component.

**Negative**
- The collector becomes a single point of failure on the trace path. `memory_limiter` and
  the `sending_queue` already handle backpressure. If it is down, traces are lost but
  metrics and logs are not.
- Services keep exporting 100% of spans (export CPU unchanged).

**Neutral**
- Service-graph metrics become sampled.

### Revisit triggers (measurable)

- `otelcol_processor_tail_sampling_sampling_trace_dropped_too_early` > 0 over 1h: the
  buffer is too small. Raise `num_traces` or memory.
- Collector `container_memory_working_set_bytes` > 80% of its 512Mi limit for 1h, or
  `otelcol_exporter_send_failed_spans` rate > 0 for 15m: resize or add a load-balancing
  tier.
- `rate(otelcol_receiver_accepted_spans[1d])` per service shows money-path traffic is not
  the majority (falsifies the estimate in item 5): reconsider a money-path keep policy.

### Delivery check

```
# 1. every service exports to the collector, not to Tempo (expect: no output)
grep -rn -A1 QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT openbank-infra/gitops | grep value | grep -v otel-collector.observability.svc:4317
# 2. the collector pipeline carries tail_sampling (expect: a match in the processors list)
grep -n "processors: \[memory_limiter, tail_sampling, batch\]" openbank-infra/gitops/apps/otel-collector.yaml
# 3. the gate enforces it and its negative case fails (expect: self-test PASS)
python3 .github/scripts/check-otel-exporter-endpoint.py --self-test
# 4. nothing outside Tempo's generator reads span-metrics any more (expect: no output)
grep -rln traces_spanmetrics_ openbank-infra openbank-admin-ui .github | grep -v apps/tempo.yaml
```
Live check after deploy: `otelcol_receiver_accepted_spans` > 0 on the collector (it is 0
today), and Tempo still shows a trace for an injected 5xx.

## Compliance impact

- PCI DSS: not applicable — no cardholder data flow changes; traces already go to the same backend.
- DORA:    not applicable — monitoring inputs move to Micrometer under issue #17923 step 1, not here.
- GDPR:    not applicable — fewer traces stored, no new personal data.
- PSD2:    not applicable — no payment flow changes.
- CNB:     not applicable — no reporting changes.

## References

- ADR-0008 (Collector as the ingest point), ADR-0077 (sampling intent), ADR-0088 (RUM
  gateway), ADR-0388 (sampler pinned in tests), issue #17923,
  `openbank-infra/gitops/apps/{otel-collector,rum-gateway,alloy,tempo}.yaml`,
  `rules.yaml: slo`, `rules.yaml: money_path_services`.
