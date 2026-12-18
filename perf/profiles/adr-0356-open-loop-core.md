# ADR-0356 open-loop core candidate

This local candidate is separate from the schedule-artifact PR. The stdlib-only
`perf/scripts/adr_0356_open_loop.py` reads and validates the JSONL artifact from that PR against
the current profile SHA-256 and each exact one-second bucket before it starts a run.

The core expands each bucket into stable sequential indexes and absolute monotonic due times. It
paces independently of dispatch completion, uses a fixed worker count and bounded queue, drops
arrivals if the scheduler is too late or the queue is full, and drops queued work that exceeds the
configured dispatch-lag bound. It never sends expired queued work as a catch-up burst. The run
handle exposes intended/enqueued/dispatched/completed/failed counts, scheduler and dispatch-lag
drops, bounded queue high-water, and dispatch-lag count/total/max without retaining per-arrival
samples. Cancellation stops future scheduling and pending dispatch. It does not interrupt an
active dispatch callback; a future adapter must bound its own request timeout.

The core intentionally has no command-line entrypoint, target URL, token handling, request body,
or production HTTP adapter. The tests use a deterministic stepped clock and tiny HTTP servers bound
only to `127.0.0.1`; they demonstrate exact indexes, a measured 25 ms dispatch lag, queue-full and
stale drops under a blocked request, and the absence of a catch-up request burst after release.
They do not start the bank stack or send a sustained load.

## Synthetic fixture handoff candidate

`perf/scripts/adr_0356_fixture_handoff.py` accepts the exact v1 manifest emitted by the opt-in
`FIXTURE_HANDOFF_URL` in the local k6 setup. It has no host override and binds only
`127.0.0.1`. Supply a canonical UUID `--run-id` and a private local `--artifact-root`; the
receiver stores one canonical manifest at `<artifact-root>/<run-id>/fixture-manifest-v1.json`
with mode `0400`. A retry with identical bytes returns no-content; a changed manifest for the
same run ID is rejected. Strict schema validation rejects unknown fields, including tokens,
requires at least two unique accounts in each pool, and caps the body at 16 KiB / 23 IDs.

`load_fixture_binding()` reads that immutable run-scoped artifact and
`start_fixture_open_loop()` binds scheduled arrival indexes to deterministic distinct account
pairs plus deterministic UUID idempotency metadata. Its dispatch callback receives metadata only;
the core has no transaction HTTP adapter, credentials, or bank target. Current tests capture the
metadata in memory and exercise the receiver over ephemeral loopback sockets.

This does not implement the ADR's 40/40/20 transaction mix, read workload, retries, SCA, financial
oracle, 5-million-client population, or bank-rail behavior. The exact schedule is still a proposed
artifact with unapproved peak-window placement, and this Python scheduler's headroom at the proposed
2,315 arrivals/second is unmeasured. No soak was run, no throughput result was produced, and no
qualification claim is made.

Manual synthetic handoff probe, requiring only k6 and Python and making no service requests.
Run the receiver in one terminal:

```sh
FIXTURE_RUN_ARTIFACTS=$(mktemp -d /tmp/adr-0356-fixtures.XXXXXX)
python3 perf/scripts/adr_0356_fixture_handoff.py \
  --run-id 7a2fd5e1-4ad4-5e29-95c8-81d1f6b7939a \
  --artifact-root "$FIXTURE_RUN_ARTIFACTS" --port 8765
```

Run the synthetic sender in another terminal:

```sh
FIXTURE_HANDOFF_URL=http://127.0.0.1:8765 \
  k6 run --vus 1 --iterations 1 perf/tests/k6-fixture-handoff-smoke.js
```

The probe manifest contains synthetic IDs only. The receiver persists local IDs; do not use it as
a shared or production listener. This remains a harness integration candidate and does not qualify
the proposed 72-hour workload.

This is not yet a qualified rate generator. It waits per arrival with `time.sleep`; the proposed
2,315/s peak gives about 432 microseconds between arrivals, so scheduler headroom at that rate is
unproven and missed deadlines will be counted as drops. Queue capacity and `queue_full_dropped`
are authoritative; `max_queue_depth` is sampled after enqueue and can undercount if a worker
dequeues immediately. It must not be used as the sole backpressure signal.

Before a future workload adapter exists, this candidate is not an executable benchmark. A real
adapter still needs an approved local-only target gate, bounded HTTP timeouts, workload-specific
synthetic fixtures and credentials, payload/idempotency behavior, a financial oracle, a measured
generator-headroom trial, and an external durable run/artifact handle. This candidate and the
schedule artifact make no capacity qualification claim.

Run the local contract tests with:

```sh
python3 -m unittest \
  perf.tests.test_adr_0356_fixture_handoff \
  perf.tests.test_adr_0356_open_loop \
  perf.tests.test_adr_0356_soak_schedule
node --test perf/tests/k6-fixture-handoff.test.mjs
```
