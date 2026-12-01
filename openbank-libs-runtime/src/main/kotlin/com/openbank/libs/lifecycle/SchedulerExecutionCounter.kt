// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import io.quarkus.scheduler.FailedExecution
import io.quarkus.scheduler.StartedExecution
import io.quarkus.scheduler.SuccessfulExecution
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject

/**
 * Feeds [ShutdownQuiescer.inFlight] from the scheduler's own synchronous execution events
 * (`StatusEmitterInvoker` wraps every job unconditionally and fires them with `Event.fire`).
 *
 * Kept apart from [ShutdownQuiescer] so the scheduler types are named by THIS class only: the
 * quiescer itself never links them, and in a service without `quarkus-scheduler` these observers
 * are never notified. Typed observers, not `@Observes Any`, so no other CDI event reaches them.
 *
 * A job that dies without emitting `FailedExecution` (e.g. the JVM thread is killed) leaves the
 * count one too high; the drain wait is bounded by the quiesce timeout, so the cost is that wait.
 */
@ApplicationScoped
class SchedulerExecutionCounter {
    @Inject
    lateinit var quiescer: ShutdownQuiescer

    fun onStarted(@Observes @Suppress("UNUSED_PARAMETER") event: StartedExecution) = quiescer.inFlight.started()

    fun onSucceeded(@Observes @Suppress("UNUSED_PARAMETER") event: SuccessfulExecution) = quiescer.inFlight.finished()

    fun onFailed(@Observes @Suppress("UNUSED_PARAMETER") event: FailedExecution) = quiescer.inFlight.finished()
}
