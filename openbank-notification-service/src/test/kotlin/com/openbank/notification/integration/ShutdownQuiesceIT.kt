// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.notification.integration

import com.openbank.libs.lifecycle.ShutdownQuiescer
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.runtime.ShutdownEvent
import io.quarkus.scheduler.Scheduled
import io.quarkus.scheduler.Scheduler
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Drives libs-runtime's [ShutdownQuiescer] against the REAL Quarkus scheduler with the real outbox
 * dispatcher ticking (dispatch + scheduler enabled): at `ShutdownEvent` no new trigger may fire and
 * the execution already running must be waited for, while the datasource is still open.
 *
 * What this cannot do: stop the application mid-test. The observer is invoked directly with the
 * event the container would fire; the end-to-end claim (no `[Error Occurred After Shutdown]` from
 * `StatusEmitterInvoker` during a pod roll) is measured on the cluster logs, not here.
 * Requires Docker (Postgres Testcontainer) — runs in CI.
 */
@QuarkusTest
@TestProfile(ShutdownQuiesceIT.SchedulerOnProfile::class)
@QuarkusTestResource(PostgresTestResource::class)
class ShutdownQuiesceIT {

    class SchedulerOnProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.outbox.dispatch-enabled" to "true",
            // Far above any drain this test causes: the join below must never race the quiescer's own
            // timeout, or a loaded runner reads "quiescer gave up" as "quiescer never returned".
            "openbank.shutdown.quiesce.timeout" to "PT60S",
            "shutdown-quiesce-probe.every" to "0.2s",
        )
    }

    @Inject
    lateinit var quiescer: ShutdownQuiescer

    @Inject
    lateinit var scheduler: Scheduler

    private companion object {
        // Above the 60 s quiesce timeout, so a slow drain fails on the drain, not on this join.
        const val QUIESCE_JOIN_MILLIS = 75_000L
    }

    @AfterEach
    fun resume() {
        ShutdownQuiesceProbeJob.release()
        scheduler.resume()
    }

    @Test
    fun `shutdown pauses the scheduler and waits for the running execution`() {
        ShutdownQuiesceProbeJob.arm()
        assertThat(ShutdownQuiesceProbeJob.entered.await(10, TimeUnit.SECONDS)).isTrue()

        val done = AtomicBoolean(false)
        val shutdown = thread {
            quiescer.onShutdown(ShutdownEvent())
            done.set(true)
        }

        Thread.sleep(500)
        assertThat(scheduler.isRunning).describedAs("no trigger may fire after ShutdownEvent").isFalse()
        assertThat(done.get()).describedAs("quiescer must wait for the in-flight execution").isFalse()

        val runsAtRelease = ShutdownQuiesceProbeJob.runs.get()
        ShutdownQuiesceProbeJob.release()
        shutdown.join(QUIESCE_JOIN_MILLIS)
        assertThat(done.get()).describedAs("quiescer must return once the in-flight execution ends").isTrue()

        Thread.sleep(1_000) // five probe intervals
        assertThat(ShutdownQuiesceProbeJob.runs.get()).isEqualTo(runsAtRelease)
    }
}

/**
 * Negative control: the same sequence with the quiescer switched off. If the assertions above
 * could pass without the bean, this test would fail — it proves the scheduler keeps firing.
 */
@QuarkusTest
@TestProfile(ShutdownQuiesceDisabledIT.QuiesceOffProfile::class)
@QuarkusTestResource(PostgresTestResource::class)
class ShutdownQuiesceDisabledIT {

    class QuiesceOffProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.shutdown.quiesce.enabled" to "false",
            "shutdown-quiesce-probe.every" to "0.2s",
        )
    }

    @Inject
    lateinit var quiescer: ShutdownQuiescer

    @Inject
    lateinit var scheduler: Scheduler

    @AfterEach
    fun cleanup() = ShutdownQuiesceProbeJob.release()

    @Test
    fun `without the quiescer triggers keep firing after ShutdownEvent`() {
        ShutdownQuiesceProbeJob.release()
        quiescer.onShutdown(ShutdownEvent())
        assertThat(scheduler.isRunning).isTrue()
        val before = ShutdownQuiesceProbeJob.runs.get()
        Thread.sleep(1_000)
        assertThat(ShutdownQuiesceProbeJob.runs.get()).isGreaterThan(before)
    }
}

/**
 * Test-only scheduled job. Off by default (`every` resolves to `off` unless a profile sets it), so
 * it never ticks in the module's other `@QuarkusTest` applications.
 */
@ApplicationScoped
class ShutdownQuiesceProbeJob {
    @Scheduled(
        identity = "shutdown-quiesce-probe",
        every = "\${shutdown-quiesce-probe.every:off}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun tick() {
        runs.incrementAndGet()
        val gate = hold ?: return
        entered.countDown()
        gate.await(15, TimeUnit.SECONDS)
    }

    companion object {
        val runs = AtomicInteger()

        @Volatile
        var entered = CountDownLatch(1)

        @Volatile
        private var hold: CountDownLatch? = null

        fun arm() {
            entered = CountDownLatch(1)
            hold = CountDownLatch(1)
        }

        fun release() {
            hold?.countDown()
            hold = null
        }
    }
}
