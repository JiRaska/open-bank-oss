// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ShutdownQuiescerTest {

    private fun quiescer(enabled: Boolean = true, timeout: Duration = Duration.ofSeconds(2)) =
        ShutdownQuiescer(enabled, timeout)

    /** Fakes the three scheduler events by class name, exactly as the observer sees them. */
    private class StartedExecution
    private class SuccessfulExecution
    private class FailedExecution

    @Test
    fun `observer counts started and finished executions by class name`() {
        val q = quiescer()
        // The real events live in io.quarkus.scheduler; the observer matches the FQCN, so the
        // in-package fakes must NOT count — that is the negative case for the name match.
        q.onEvent(StartedExecution())
        assertThat(q.inFlight.current()).isZero()

        val started = io.quarkus.scheduler.StartedExecution(null)
        q.onEvent(started)
        q.onEvent(started)
        assertThat(q.inFlight.current()).isEqualTo(2)
        q.onEvent(io.quarkus.scheduler.SuccessfulExecution(null))
        q.onEvent(io.quarkus.scheduler.FailedExecution(null, RuntimeException("x")))
        assertThat(q.inFlight.current()).isZero()
    }

    @Test
    fun `targets are paused BEFORE the drain wait and the wait returns once in-flight work ends`() {
        val order = CopyOnWriteArrayList<String>()
        val inFlight = InFlightWork().apply { started() }
        val target = QuiesceTarget {
            order += "pause"
            "fake: paused"
        }
        val release = CountDownLatch(1)
        thread {
            release.await(5, TimeUnit.SECONDS)
            order += "job-finished"
            inFlight.finished()
        }
        val result = CompletableResult()
        val t = thread { result.value = ShutdownQuiescer.quiesce(listOf(target), inFlight, Duration.ofSeconds(5)) }
        Thread.sleep(100)
        assertThat(order).containsExactly("pause") // paused, still waiting for the running job
        assertThat(t.isAlive).isTrue()
        release.countDown()
        t.join(5_000)
        assertThat(result.value).isTrue()
        assertThat(order).containsExactly("pause", "job-finished")
    }

    @Test
    fun `the wait is bounded - a job that never finishes does not block shutdown`() {
        val inFlight = InFlightWork().apply { started() }
        val t0 = System.nanoTime()
        val drained = ShutdownQuiescer.quiesce(emptyList(), inFlight, Duration.ofMillis(200))
        val ms = Duration.ofNanos(System.nanoTime() - t0).toMillis()
        assertThat(drained).isFalse()
        assertThat(ms).isBetween(150L, 3_000L)
    }

    @Test
    fun `a target that throws is skipped and the rest still pause`() {
        val paused = CopyOnWriteArrayList<String>()
        val boom = QuiesceTarget { error("closing") }
        val ok = QuiesceTarget {
            paused += "ok"
            "ok"
        }
        assertThat(ShutdownQuiescer.quiesce(listOf(boom, ok), InFlightWork(), Duration.ofMillis(50))).isTrue()
        assertThat(paused).containsExactly("ok")
    }

    @Test
    fun `finish without start never drives the count negative`() {
        val w = InFlightWork()
        w.finished()
        w.started()
        assertThat(w.current()).isEqualTo(1)
    }

    @Test
    fun `disabled quiescer pauses nothing and returns immediately`() {
        val q = quiescer(enabled = false)
        q.inFlight.started()
        val t0 = System.nanoTime()
        q.onShutdown(io.quarkus.runtime.ShutdownEvent())
        assertThat(Duration.ofNanos(System.nanoTime() - t0).toMillis()).isLessThan(1_000)
    }

    @Test
    fun `class probe answers false for an absent extension`() {
        assertThat(classPresent("io.example.DoesNotExist")).isFalse()
        assertThat(classPresent(SchedulerQuiesce.ENTRY_CLASS)).isTrue()
    }

    private class CompletableResult {
        @Volatile var value: Boolean? = null
    }
}
