// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.scheduler.Scheduler
import io.smallrye.reactive.messaging.ChannelRegistry
import io.smallrye.reactive.messaging.PausableChannel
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

    private class StartedExecution

    @Test
    fun `observer counts the real scheduler events by name and ignores look-alikes`() {
        val q = quiescer()
        q.onEvent(StartedExecution()) // same simple name, wrong package: must not count
        assertThat(q.inFlight.current()).isZero()
        q.onEvent(io.quarkus.scheduler.StartedExecution(null))
        q.onEvent(io.quarkus.scheduler.StartedExecution(null))
        assertThat(q.inFlight.current()).isEqualTo(2)
        q.onEvent(io.quarkus.scheduler.SuccessfulExecution(null))
        q.onEvent(io.quarkus.scheduler.FailedExecution(null, RuntimeException("x")))
        assertThat(q.inFlight.current()).isZero()
    }

    @Test
    fun `per-event cost of the by-name match for an unrelated event is sub-microsecond`() {
        val q = quiescer()
        val unrelated = io.quarkus.runtime.StartupEvent()
        repeat(200_000) { q.onEvent(unrelated) } // warm-up
        val n = 2_000_000
        val t0 = System.nanoTime()
        repeat(n) { q.onEvent(unrelated) }
        val nsPerEvent = (System.nanoTime() - t0).toDouble() / n
        println("ShutdownQuiescer.onEvent unrelated event: %.1f ns/event".format(nsPerEvent))
        assertThat(nsPerEvent).isLessThan(1_000.0)
    }

    @Test
    fun `scheduler target pauses a started scheduler and leaves an inactive one alone`() {
        val scheduler = mockk<Scheduler>(relaxed = true)
        every { scheduler.isStarted } returnsMany listOf(false, true)
        assertThat(SchedulerQuiesce.pauseScheduler(scheduler)).isEqualTo("scheduler: not started")
        verify(exactly = 0) { scheduler.pause() }
        assertThat(SchedulerQuiesce.pauseScheduler(scheduler)).isEqualTo("scheduler: paused")
        verify(exactly = 1) { scheduler.pause() }
    }

    @Test
    fun `messaging target pauses every pausable incoming channel only`() {
        val registry = mockk<ChannelRegistry>()
        val one = mockk<PausableChannel>(relaxed = true)
        val two = mockk<PausableChannel>(relaxed = true)
        every { registry.incomingNames } returns setOf("one", "not-pausable", "two")
        every { registry.getPausable("one") } returns one
        every { registry.getPausable("not-pausable") } returns null
        every { registry.getPausable("two") } returns two

        assertThat(MessagingQuiesce.pauseChannels(registry)).isEqualTo(2)
        verify(exactly = 1) { one.pause() }
        verify(exactly = 1) { two.pause() }
        verify(exactly = 1) { registry.getPausable("not-pausable") }
    }

    @Test
    fun `reachable quiesce bytecode has no static optional framework type references`() {
        // JVM binary names in class constants and method descriptors use slashes, whereas the
        // deliberate reflective lookups use dotted names. The old ChannelRegistry::class.java
        // passed the JVM presence check but failed native-image's eager type linking (#19349).
        val targets = listOf(
            ShutdownQuiescer::class.java,
            SchedulerQuiesce::class.java,
            MessagingQuiesce::class.java,
        )
        for (target in targets) {
            val resource = "/${target.name.replace('.', '/')}.class"
            val bytecode = checkNotNull(target.getResourceAsStream(resource)).use { it.readBytes() }
            assertThat(String(bytecode, Charsets.ISO_8859_1))
                .`as`(target.name)
                .doesNotContain("io/quarkus/scheduler/", "io/smallrye/reactive/messaging/")
        }
    }

    @Test
    fun `kafka pause shares ONE budget across consumers and counts the stragglers as failed`() {
        val never = List(5) { java.util.concurrent.CompletableFuture<Any>() }
        val ok = java.util.concurrent.CompletableFuture.completedFuture<Any>(null)
        val bad = java.util.concurrent.CompletableFuture.failedFuture<Any>(IllegalStateException("closing"))
        val t0 = System.nanoTime()
        val r = MessagingQuiesce.awaitAll(never + ok + bad, Duration.ofMillis(300))
        val ms = Duration.ofNanos(System.nanoTime() - t0).toMillis()
        assertThat(r).isEqualTo(MessagingQuiesce.KafkaPause(paused = 1, failed = 6))
        // Five hung consumers cost one budget, not five.
        assertThat(ms).isLessThan(1_200L)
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

    @Test
    fun `no lifecycle bean method names an optional-extension type (a scheduler-less service must boot)`() {
        // ArC keeps every bean that declares observers and loads their parameter types at boot,
        // so one typed observer of io.quarkus.scheduler.* broke vop-service's boot (#17848 review)
        // while quarkusBuild stayed green. Bean classes here may only name always-present types.
        val allowed =
            listOf("java.", "kotlin.", "io.quarkus.runtime.", "org.jboss.logging.", "com.openbank.libs.lifecycle.")
        val beans = listOf(ShutdownQuiescer::class.java)
        val offenders = beans.flatMap { bean ->
            bean.declaredMethods.flatMap { m -> m.parameterTypes.toList() + m.returnType }
                .plus(bean.declaredFields.map { it.type })
                .filterNot { it.isPrimitive || it.isArray }
                .map { it.name }
                .filter { name -> allowed.none { name.startsWith(it) } }
                .map { "${bean.simpleName}: $it" }
        }
        assertThat(offenders).isEmpty()
    }

    private class CompletableResult {
        @Volatile var value: Boolean? = null
    }
}
