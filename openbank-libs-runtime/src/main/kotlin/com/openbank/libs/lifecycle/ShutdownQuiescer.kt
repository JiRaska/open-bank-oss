// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import io.quarkus.runtime.ShutdownEvent
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Stops admitting new background work at shutdown and drains what is running, BEFORE the
 * datasources close.
 *
 * ## The defect it removes
 * Quarkus stops in this order (quarkus-core/arc 3.40, read from the bytecode): the graceful
 * `ShutdownListener` phase (which also flips logging into the mode that suffixes every ERROR with
 * `[Error Occurred After Shutdown]`), then `ShutdownEvent` observers, then container destruction —
 * `@BeforeDestroyed(ApplicationScoped)` (SmallRye Kafka's `terminate`, priority 50) and then the
 * beans themselves, in no defined order: the scheduler's `@PreDestroy stop()`, Hibernate Reactive's
 * session factory, the reactive / Agroal pools. Nothing pauses the scheduler before the pools go, so
 * every interval trigger that fires in that window runs an outbox claim or gauge refresh against a
 * closed pool (`HR000092`, `UnknownServiceException ... ReactiveConnectionPool`). Of 322 such
 * ERRORs in 72 h across the fleet, 301 were logged by `StatusEmitterInvoker` for an `IntervalTrigger`.
 *
 * ## What it does, on `ShutdownEvent` at [PRIORITY] (before any default-priority observer)
 * 1. pauses the Quarkus scheduler — no trigger fires after this ([SchedulerQuiesce]);
 * 2. pauses incoming messaging channels ([MessagingQuiesce]);
 * 3. waits, at most `openbank.shutdown.quiesce.timeout`, for scheduled executions already running
 *    to finish ([InFlightWork], fed by [onEvent]).
 * The pools are still open throughout, so in-flight work completes normally instead of failing.
 *
 * Optional extensions stay optional: scheduler and messaging targets use reflective public API
 * names after a class-presence probe, keeping their static types off native-image's reachable
 * class graph. Execution events are matched by class NAME in [onEvent]. A typed
 * observer is NOT an option in a library: ArC never removes a bean that declares observers, and its
 * generated observer class loads the event type, so a service without `quarkus-scheduler` fails to
 * BOOT with `ClassNotFoundException: io.quarkus.scheduler.SuccessfulExecution` (reproduced on
 * vop-service; `quarkusBuild` alone stays green).
 *
 * Health is not touched. Readiness going DOWN at shutdown is Quarkus' own pre-shutdown delay
 * (`quarkus.shutdown.delay-enabled`); liveness stays UP because the HTTP server is closed only
 * after this observer returns. The timeout must stay well inside the pod's
 * `terminationGracePeriodSeconds` (default 30 s) — hence a 10 s default.
 */
@ApplicationScoped
class ShutdownQuiescer(
    @ConfigProperty(name = "openbank.shutdown.quiesce.enabled", defaultValue = "true")
    internal val enabled: Boolean,
    @ConfigProperty(name = "openbank.shutdown.quiesce.timeout", defaultValue = "PT10S")
    internal val timeout: Duration,
) {
    internal val inFlight = InFlightWork()

    /**
     * Counts scheduled executions from the scheduler's own synchronous `StartedExecution` /
     * `SuccessfulExecution` / `FailedExecution` events. Observes `Any` so no scheduler type is
     * linked; every other synchronous event costs one cached `Class.getName()` and at most three
     * string comparisons (measured in `ShutdownQuiescerTest`: well under a microsecond per event).
     * A job that dies without `FailedExecution` leaves the count one too high; the drain is
     * bounded by the timeout, so that costs the wait and a WARN.
     */
    fun onEvent(@Observes event: Any) {
        when (event.javaClass.name) {
            STARTED -> inFlight.started()
            SUCCEEDED, FAILED -> inFlight.finished()
        }
    }

    fun onShutdown(@Observes @Priority(PRIORITY) @Suppress("UNUSED_PARAMETER") event: ShutdownEvent) {
        if (!enabled) {
            LOG.info("shutdown quiesce disabled (openbank.shutdown.quiesce.enabled=false)")
            return
        }
        quiesce(defaultTargets(), inFlight, timeout)
    }

    companion object {
        /**
         * Earlier than every default (2500) and platform-range observer, so the scheduler is
         * paused before any other `ShutdownEvent` work — including work that itself needs the DB.
         */
        const val PRIORITY = -100_000

        internal const val STARTED = "io.quarkus.scheduler.StartedExecution"
        internal const val SUCCEEDED = "io.quarkus.scheduler.SuccessfulExecution"
        internal const val FAILED = "io.quarkus.scheduler.FailedExecution"

        private val LOG: Logger = Logger.getLogger(ShutdownQuiescer::class.java)

        internal fun defaultTargets(): List<QuiesceTarget> = buildList {
            if (classPresent(SchedulerQuiesce.ENTRY_CLASS)) add(SchedulerQuiesce)
            if (classPresent(MessagingQuiesce.ENTRY_CLASS)) add(MessagingQuiesce)
        }

        /**
         * Pauses every target (a failing one is logged and skipped — shutdown must not abort), then
         * waits for in-flight work. Returns true when the drain finished inside [timeout].
         */
        internal fun quiesce(targets: List<QuiesceTarget>, inFlight: InFlightWork, timeout: Duration): Boolean {
            val started = System.nanoTime()
            val summaries = if (targets.isEmpty()) {
                listOf("no scheduler or messaging present")
            } else {
                targets.map { target ->
                    try {
                        target.pause()
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        LOG.warnf(e, "shutdown quiesce: pausing %s failed", target)
                        "${target.javaClass.simpleName}: failed"
                    }
                }
            }
            val running = inFlight.current()
            val drained = inFlight.awaitIdle(timeout)
            val tookMs = Duration.ofNanos(System.nanoTime() - started).toMillis()
            if (drained) {
                LOG.infof(
                    "shutdown quiesce: %s; %d in-flight scheduled execution(s) drained in %d ms",
                    summaries.joinToString(", "),
                    running,
                    tookMs,
                )
            } else {
                LOG.warnf(
                    "shutdown quiesce: %s; %d scheduled execution(s) still running after %s — continuing shutdown",
                    summaries.joinToString(", "),
                    inFlight.current(),
                    timeout,
                )
            }
            return drained
        }
    }
}
