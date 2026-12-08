# Shared HTTP latency SLO

`openbank-libs-runtime` adds a 1-second boundary to the Micrometer HTTP server timer
and keeps any service-specific boundaries. The production money-path latency SLO
uses the resulting bucket for HTTP traffic and excludes probes. During rollout the
recording rules choose one source per service. Micrometer wins when its 1-second
bucket is present. Otherwise the rules use Tempo span-metrics, whose volume
depends on trace sampling. If neither source is available, the SLI is absent.
A single emitting pod switches the service to Micrometer. Both counters then
cover only emitting pods. During a mixed rollout this is a canary subset,
not evidence for the entire service.

## LatencySLOOnSpanMetricsFallback

This fleet-wide informational alert can name services without a configured
money-path latency SLO.

1. In Prometheus, find the affected service in
   `openbank:latency_slo_spanmetrics_fallback`. Check the service scrape target
   and look for the 1-second boundary (`le="1"` or `le="1.0"`) on
   `http_server_requests_seconds_bucket` for actual HTTP traffic.
2. If the bucket is absent, verify that the deployed service image includes the
   updated `openbank-libs-runtime`. Roll it out through the normal delivery path,
   then verify the latency SLI uses Micrometer and the fallback series disappears.
   If the bucket is already present, inspect its `job` and `service` labels against
   the recording rule before changing the deployment.

## Fallback retirement

Use the exact 28 services in `rules.yaml` under `money_path_services` as the
coverage checklist. For each of them, require positive evidence of healthy
scrapes, the Micrometer 1-second bucket and its matching request denominator
for a full 30-day SLO window. Verify that every serving replica is on the
bucket-emitting build. An empty fallback series is insufficient: an idle
service may have no request series, and a scrape gap can hide both sources.
Confirm idle-service instrumentation with an approved test request, and
resolve scrape gaps before counting the service toward retirement.
