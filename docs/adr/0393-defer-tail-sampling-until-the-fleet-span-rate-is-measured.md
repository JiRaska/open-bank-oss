---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [observability, finops]
summary: "Defer trace tail sampling until the fleet span rate is measured and a sized collector config exists. The existing otel-collector is the preferred tier for later; this ADR records its open questions."
---

# ADR-0393 — Defer tail sampling until the fleet span rate is measured

## Context

ADR-0077 intends 10% trace sampling (1% in prod); most services trace 100% (issue #17923).
Tier-1 alerts, Pyrra SLOs and the SLO dashboards read Tempo's `traces_spanmetrics_*`. Tempo
generates those from the spans it ingests, so any sampling in front of Tempo biases them,
histogram buckets included, until those inputs move to Micrometer (issue #17923 step 1).
Issue #17923 step 3 asks whether a collector should tail-sample: keep error and slow
traces, sample the rest. The constraint is cost: reuse what is deployed, spend as little
as possible.

Facts, read from `openbank-infra/gitops/` and `.github/scripts/`:

- **`apps/otel-collector.yaml`** is a single-replica `opentelemetry-collector-contrib`
  Deployment (256Mi/100m request, 512Mi/1 CPU limit). Its image includes `tail_sampling`.
  It is **not idle**: `components/accounts/instrumentation.yaml` sends the product-catalog
  Java-agent pilot (`product-catalog.yaml:71`) to it on `:4318`, already head-sampled at
  `parentbased_traceidratio` 0.1. The rest of the fleet exports straight to
  `tempo.observability.svc:4317`.
- That collector **already ran out of capacity once** on aml/sanctions span volume alone:
  its limits were raised from 500m/256Mi after exports timed out (its own comment). It has
  no PodDisruptionBudget. A tail-sampling buffer in one replica is lost on every restart.
  Its sizing for the whole fleet at 100% is unknown.
- **`apps/rum-gateway.yaml`** is a second collector with `probabilistic_sampler` (ADR-0088
  D4b). It is the public, OIDC-gated mobile ingest, kept separate from the in-VPC path by
  its threat model, so it cannot be the fleet's tier.
- **`apps/alloy.yaml`** is a log DaemonSet. Tail sampling there needs a `loadbalancing`
  hop by trace id. It records 256Mi OOM-killing a DaemonSet pod on log volume alone.
- **Sampler env vars:** 71 manifest values set `OTEL_TRACES_SAMPLER_ARG: "0.1"` and none
  sets `OTEL_TRACES_SAMPLER`. Quarkus maps only `QUARKUS_OTEL_*` env vars, so on the 57
  default-group services they are inert. The 13 legacy-umbrella services read them through
  `${OTEL_TRACES_SAMPLER_ARG:0.1}`. Measured with a config probe in #17921.
- **Storage:** 2.84 GB per 7 days, measured 2026-09-30 (`tempo.yaml`), so ~12 GB for the
  30-day retention in S3 Standard.
- **Unmeasured:** the live fleet span rate. The authoring session had no metrics access.

## Decision

We will **defer** tail sampling. The precondition to revisit is both of:

1. a **measured fleet span rate** (per service, peak and daily mean) from Tempo's
   distributor or an equivalent counter, recorded with its exact query; and
2. a **sized collector config** derived from it: `num_traces`, `decision_wait`, memory,
   replicas with a PDB, and a `loadbalancing` exporter by trace id if more than one
   replica is needed.

Until then, issue #17923 steps 1 and 2 proceed as the issue states. This ADR changes
neither.

**Preferred design when the precondition is met** (recorded, not adopted):

- Tier: the existing `otel-collector`. Pipeline `memory_limiter → tail_sampling → batch`.
  Policies: status `ERROR` → keep; latency ≥ 1s (`rules.yaml:
  slo.latency_threshold_seconds`) → keep; rest probabilistic 10% sandbox / 1% prod.
- Services move `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` to the collector in one change.
  Network-policy regeneration is a no-op: the generated policies are ingress-only.
- The service head sampler must then stay at 100%. The tail sampler cannot keep an error
  trace the head sampler already dropped. That conflicts with issue #17923 step 2, and the
  choice between them is made at revisit time.
- No always-keep policy for money-path services. `rules.yaml: money_path_services` lists
  28 (of ~57 exporters), and we estimate (not measured) that they carry most of the
  volume. The error and slow policies already keep the traces worth having there.
- No `spanmetrics` connector. Its metric and label names differ from Tempo's
  (`duration`/`latency`, `service_name`/`service`). Step 1 removes the consumers instead.

**Open questions for that design:**

- **Product-catalog pilot:** its traces arrive already sampled at 0.1, so a policy must
  exclude that service or account for the earlier ratio.
- **Fate of the 71 inert `OTEL_TRACES_SAMPLER_ARG` values:** step 3 removes them where
  the collector owns the ratio, or sets them to 1.0 on the 13 legacy-umbrella services that
  read them. Otherwise those services keep dropping 90% of traces before the tail sampler.
- **Gate bypass:** `check-otel-exporter-endpoint.py` accepts a service whose
  `application*.yaml` points the exporter anywhere off localhost
  (`config_points_off_localhost`). Enforcing "export to the collector" must close that path.
- **No alert fires when the collector is down.** One must exist before it carries the fleet.

## Alternatives considered

- **Adopt the collector design now.** Rejected for now: fleet sizing is unknown and this
  same collector has already run out of capacity on two services.
- **A new single-replica Alloy Deployment.** Rejected: it duplicates the existing
  collector at the same cost (+256Mi request).
- **Tail sampling in the Alloy DaemonSet with a `loadbalancing` exporter.** Rejected:
  two hops and a buffer on every node, on a pod already sized against log OOMs.
- **The RUM gateway as the tier.** Rejected: it is a public trust boundary.
- **Generate span-metrics before sampling to keep today's alerts.** Rejected: different
  names, see above.

## Consequences

**FinOps.** The real trade is cost against keeping error traces, not storage money.
Storage saving is ~90% of ~12 GB of S3 Standard, about 0.25 USD/month at list price. The
cost is buffer memory and CPU in the collector. That is unknown until the span rate is
measured, and it is the reason for deferring. Deferring spends nothing.

**Positive**
- No new component and no capacity risk on a collector that has already saturated once.

**Negative**
- Until revisit, error traces follow whatever head sampling step 2 sets (with 0.1 head
  sampling, ~90% of error traces are dropped).

**Neutral**
- After step 2, Tempo's span-metrics and service-graph counts and histogram buckets are
  sampled. No alert may read them by then.

### Delivery check

Delivery of this ADR is the deferral plus the measured precondition:

```
# 1. no tail_sampling has been added while deferred (expect: no output)
grep -rn tail_sampling openbank-infra/gitops/apps/otel-collector.yaml
# 2. the gate this ADR's open question names still exists (expect: self-test PASS)
python3 .github/scripts/check-otel-exporter-endpoint.py --self-test
```

The revisit is due when the issue or PR adopting the design records the span-rate query
and its result, and the sized `num_traces`/`decision_wait`/replica values.

## Compliance impact

- PCI DSS: not applicable — no data flow changes.
- DORA:    not applicable — monitoring inputs move under issue #17923 step 1, not here.
- GDPR:    not applicable — no new personal data.
- PSD2:    not applicable — no payment flow changes.
- CNB:     not applicable — no reporting changes.

## References

- ADR-0008 (Collector as ingest point), ADR-0077 (sampling intent), ADR-0088 (RUM
  gateway), ADR-0388 (sampler pinned in tests), issue #17923, #17921,
  `openbank-infra/gitops/apps/{otel-collector,rum-gateway,alloy,tempo}.yaml`,
  `openbank-infra/gitops/components/accounts/instrumentation.yaml`.
