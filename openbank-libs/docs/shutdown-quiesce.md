# Shutdown quiesce (`ShutdownQuiescer`)

`openbank-libs-runtime` ships `com.openbank.libs.lifecycle.ShutdownQuiescer`, active in every
service. At `ShutdownEvent` it stops admitting new background work and drains what is running
**before** the datasources close.

## Why

Quarkus (3.40) stops in this order:

1. graceful `ShutdownListener` phase — readiness goes DOWN if `quarkus.shutdown.delay-enabled`,
   and logging switches into the mode that suffixes every ERROR with
   `[Error Occurred After Shutdown]` (`LogCleanupFilter`, `LoggingSetupRecorder$ShutdownNotifier`);
2. `ShutdownEvent` observers (ordered by priority, lowest first);
3. container destruction — first the before-destroyed event of the application context (SmallRye
   Kafka's connector `terminate`, priority 50, which runs the channel's `graceful-shutdown`), then
   the beans in no defined order: the scheduler's pre-destroy `stop()`, the Hibernate Reactive session factory, the
   reactive and Agroal pools.

Nothing paused the scheduler before step 3, so an interval trigger firing during it ran an outbox
claim or a backlog-gauge refresh against a closed pool (`HR000092`,
`UnknownServiceException ... ReactiveConnectionPool`). Over 72 h (2026-11-28..12-01), 301 of 322 fleet ERRORs
carrying the shutdown suffix were logged by the scheduler's `StatusEmitterInvoker` for an
`IntervalTrigger`; of the other 21, 9 were Hibernate Reactive connection errors, 5 gauge refreshes
(also scheduler- or Micrometer-driven), 3 SmallRye messaging and 4 JGroups (cache cluster leave).

## What it does

At `ShutdownEvent`, priority `-100000` (before every default-priority observer):

1. `Scheduler.pause()` — no trigger fires afterwards; running executions continue;
2. pauses incoming messaging: channels declared `pausable=true` via `ChannelRegistry.getPausable`,
   and every Kafka consumer via `KafkaClientService` (best effort — SmallRye's
   `pause-if-no-requests` loop can resume a non-pausable channel once its queue drains);
3. waits up to `openbank.shutdown.quiesce.timeout` for running scheduled executions, counted by
   matching the scheduler's own `StartedExecution` / `SuccessfulExecution` / `FailedExecution` events
   by class NAME (an observer of every synchronous event; measured cost for an unrelated event is in
   the tens of nanoseconds). A typed observer cannot be used from this library: ArC keeps every bean
   that declares observers and loads the event types at boot, so a service without
   `quarkus-scheduler` would fail to start with `ClassNotFoundException`.

The Kafka consumer pauses are issued concurrently and share one 2 s budget; consumers that do not
confirm in time are reported as `failed` in the shutdown log line (details at DEBUG).

Records already handed to a consumer are completed by SmallRye's `graceful-shutdown` in step 3 of
the Quarkus order above, which still precedes the pools' destruction.

Services without `quarkus-scheduler` or `quarkus-messaging` can boot and shut down without those
extensions. Quiesce probes availability by class name and resolves scheduler and channel methods
through constant public API names, so optional class constants do not enter the native executable's
static linkage. The native Product Catalog smoke exercises a real scheduler without the messaging
extension; it asserts that shutdown logs `scheduler: paused`. The runtime tests exercise present
scheduler and messaging APIs and check that their class names are not static bytecode references.
JVM boot and test coverage for services without the extensions remains important.

## Configuration

| Key | Default | Meaning |
|---|---|---|
| `openbank.shutdown.quiesce.enabled` | `true` | Off switch. |
| `openbank.shutdown.quiesce.timeout` | `PT10S` | Upper bound of the drain wait. Keep well inside the pod's `terminationGracePeriodSeconds` (Kubernetes default 30 s). |

## Shutdown budget

Everything below must fit inside the pod's `terminationGracePeriodSeconds`, after which the kubelet
sends SIGKILL:

`quarkus.shutdown.timeout` (graceful phase, waits for in-flight HTTP requests)
\+ `openbank.shutdown.quiesce.timeout` (this drain)
\+ the Kafka connector's close (`graceful-shutdown`, bounded by the consumer's close timeout)
\+ pool and container teardown.

Values on `main` at the time of writing: 55 services set `quarkus.shutdown.timeout: 30S`; the
service Deployments under `openbank-infra/gitops` do not set `terminationGracePeriodSeconds`
(only two pricing workloads set it, to 30), so the Kubernetes default of **30 s** applies. The sum
therefore exceeds the grace period in the worst case. In practice the graceful phase returns as soon
as no HTTP request is in flight, and the quiesce wait as soon as no job is running, so the bounds
are only reached when both are busy at once; a pod that hits them is killed mid-teardown, which is
no worse than before this bean. Raising `terminationGracePeriodSeconds` (e.g. to 45) or lowering
`quarkus.shutdown.timeout` closes that gap; that is a deployment decision, not made here.

## What is measured and what is reasoned

- Measured: the 301/322 split above (Loki), and in `ShutdownQuiesceIT` that after `ShutdownEvent`
  the real scheduler fires no trigger and the quiescer waits for the running one.
- Reasoned from the Quarkus bytecode, **not measured**: that the Agroal / Hibernate Reactive pools
  close after this observer returns. It follows from bean destruction happening in the container
  shutdown task, which runs after the `ShutdownEvent` observers, but no test here stops a real
  application and observes the pool state.
- Count drift: a job that dies without emitting `FailedExecution` leaves the in-flight count one too
  high. The cost is bounded: the drain then waits the full timeout and logs a WARN.

## Health

Health checks are not touched. Liveness stays UP during the wait (the HTTP server closes after
`ShutdownEvent` observers return); readiness is governed by Quarkus' own shutdown delay.

## Limits

- A scheduled execution still running when the timeout elapses is not cancelled; shutdown proceeds
  and that execution can still fail against a closed pool (logged as a WARN by the quiescer first).
- Work started outside the scheduler and messaging (e.g. a fire-and-forget coroutine) is not seen.
- A database outage unrelated to shutdown is out of scope; transient-failure handling in consumers
  is still required for that.
