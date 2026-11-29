# ADR-0326 phase C foundation: measured, opt-in generic-mapper demotion

## Approved scope

Implement the first safe slice of ADR-0326 phase C and issue #11610:

1. Add one shared runtime configuration property,
   `openbank.api.errors.generic-jdk-mappers.demote`, to the three generic JDK exception mappers.
   It defaults to `false`, requires no service configuration, and preserves every legacy status,
   code, message, and header while off.
2. When a service explicitly opts in later, `IllegalArgumentException`,
   `IllegalStateException`, and `NoSuchElementException` map to HTTP 500 with
   `INTERNAL_ERROR`, the existing `ApiError` envelope, the constant client message
   `Internal server error`, and `Content-Type: application/json`. The exception's own message is
   never rendered in this mode. Existing server-side logging stays in place.
3. Record the existing generic-mapper counter with the status actually returned, so an opted-in
   firing produces `status="500"` and retains both `mapped` and concrete `thrown` labels.
4. Add a Prometheus recording rule that aggregates the firing rate by `service`, `mapped`,
   `thrown`, and `status`, plus a Grafana dashboard for rates, one-hour increases, and series
   presence per service. The dashboard must state that no series means **not measured**, not zero.
5. Verify the recording rule with the repository's real promtool harness and verify dashboard
   queries with the emitted-metric gate. Run clean libs-runtime tests and packaging checks.

No service is opted in by this change. No availability SLO is re-baselined because no deployed
response changes. This PR references #11610 with `Refs` and does not close it.

## Design choices and alternatives

### Immediate fleet demotion — rejected

Flipping every service now would violate the ADR's load-bearing precondition: each service's
counter must first be read and every remaining concrete `thrown` class triaged. It would also mix
message-hygiene changes and availability-SLO changes into one fleet-wide behavioral release.

### Observation only — rejected as incomplete preparation

A recording rule and dashboard would satisfy the measurement prerequisite, but a later service
migration would still need a second kernel release before it could opt in. Shipping the default-off
branch now makes the later per-service change small, explicit, and reversible.

### Default-off shared switch plus measurement — selected

Constructor injection without a Kotlin parameter default preserves real Quarkus configuration,
while an explicit public no-arg constructor selecting `false` preserves existing direct unit-test
call sites. The MicroProfile `defaultValue = "false"` means missing configuration cannot prevent a
service from starting. A small shared rendering helper selects the legacy or demoted response and
records the actual status in one place. Only the demoted branch sets an explicit JSON media type;
the legacy branch remains byte-for-byte and header-for-header compatible.

The recording rule uses the existing Micrometer counter exported as
`openbank_api_generic_exception_mapper_fired_total`. It retains only the bounded ADR labels and the
`service` scrape label, which the fleet PodMonitor propagates from each pod's
`app.kubernetes.io/name` label under an enforced contract. The dashboard reads both the recording rule and the raw
counter: aggregated rates support triage, while raw-series presence distinguishes an unmeasured
service from one whose counters have been read as zero.

## Explicitly excluded

- Setting the new property to `true` in any service or GitOps manifest.
- Money-path migration, service selection, or a claim that any live counter has been read.
- Re-baselining availability SLOs, which belongs to each actual service flip.
- Changing `WebApplicationExceptionMapper`, policy mappers, or other message-rendering mappers.
- Removing generic mappers or the legacy `api.error.ErrorCode` enum (phase D).
- Completing the remaining phase-B service migrations or closing issue #11610.

## Verification

- Unit tests pin all three legacy responses with the flag off and all three demoted responses with
  it on, including constant message, JSON media type, no internal-text leakage, and status="500"
  metrics with unchanged `mapped`/`thrown` labels.
- A `CancellationException` remains distinguishable through the `thrown` label in demoted mode.
- Promtool evaluates the shipped recording rule against known-increasing counter series and proves
  both per-label preservation and cross-series aggregation.
- The dashboard metric-emission gate must recognize both the raw Micrometer metric and the new
  recording-rule output; no baseline exception is added.
- Clean `:openbank-libs-runtime:build --rerun-tasks`, ktlint, detekt, duplicate-YAML checks, and the
  relevant governance gates run before the PR is published.
