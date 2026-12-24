// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.vertx

import io.mockk.every
import io.mockk.mockk
import io.quarkus.vertx.core.runtime.context.VertxContextSafetyToggle
import io.smallrye.common.vertx.VertxContext
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Context
import io.vertx.core.Vertx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

class SafeVertxContextTest {

    private val vertx: Vertx = Vertx.vertx()

    @AfterEach
    fun close() {
        vertx.close().toCompletionStage().toCompletableFuture().get()
    }

    private data class Seen(val context: Context?, val safe: Boolean, val thread: String)

    private fun observe(): Seen {
        val c = Vertx.currentContext()
        return Seen(c, c != null && VertxContextSafetyToggle.isExplicitlyMarkedAsSafe(c), Thread.currentThread().name)
    }

    private fun safeDuplicatedContext(): Context {
        val dup = VertxContext.createNewDuplicatedContext(vertx.orCreateContext)
        VertxContextSafetyToggle.setContextSafe(dup, true)
        return dup
    }

    /**
     * Returns once a caller is suspended on [f]. A fixed delay is not enough: on a loaded machine the
     * stage could complete before `await()` was reached, and `await()` then returns without suspending,
     * so there is no resume to test.
     */
    private fun awaitSuspendedCaller(f: CompletableFuture<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (f.numberOfDependents == 0 && System.nanoTime() < deadline) Thread.sleep(1)
    }

    /** Stands in for an async REST client: completes on ANOTHER Vert.x context's thread. */
    private fun completedOnAnotherContext(): CompletionStage<String> {
        val f = CompletableFuture<String>()
        val other = VertxContext.createNewDuplicatedContext(vertx.orCreateContext)
        Thread({
            awaitSuspendedCaller(f)
            other.runOnContext { f.complete("rest") }
        }, "rest-client-like").start()
        return f
    }

    /** Stands in for `HttpClient.sendAsync`: completes on a plain non-Vert.x thread. */
    private fun completedOnPlainThread(): CompletionStage<String> {
        val f = CompletableFuture<String>()
        Thread({
            awaitSuspendedCaller(f)
            f.complete("jdk")
        }, "jdk-http-like").start()
        return f
    }

    private fun runFrom(ctx: Context, body: (Context) -> io.smallrye.mutiny.Uni<Seen>): Seen {
        val out = CompletableFuture<Seen>()
        ctx.runOnContext { body(ctx).subscribe().with(out::complete, out::completeExceptionally) }
        return out.get(Duration.ofSeconds(5).toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    @Test
    fun `continuation after an await completed on another Vert_x context stays on the captured safe context`() {
        val ctx = safeDuplicatedContext()
        val seen = runFrom(ctx) { c ->
            asUniOnContext(c) {
                completedOnAnotherContext().await()
                observe()
            }
        }
        assertThat(seen.context).isSameAs(ctx)
        assertThat(seen.safe).isTrue()
    }

    @Test
    fun `continuation after an await completed on a plain thread returns to the captured safe context`() {
        val ctx = safeDuplicatedContext()
        val seen = runFrom(ctx) { c ->
            asUniOnContext(c) {
                completedOnPlainThread().await()
                completedOnAnotherContext().await()
                observe()
            }
        }
        assertThat(seen.context).isSameAs(ctx)
        assertThat(seen.safe).isTrue()
    }

    // Negative control: proves the two stand-ins above really do move the continuation, so the
    // tests above would fail against the Unconfined shape this helper replaces.
    @Test
    fun `the Unconfined shape loses the safe context after the same await`() {
        val ctx = safeDuplicatedContext()
        val onOther = runFrom(ctx) {
            CoroutineScope(Dispatchers.Unconfined).async {
                completedOnAnotherContext().await()
                observe()
            }.asUni()
        }
        assertThat(onOther.context).isNotSameAs(ctx)
        assertThat(onOther.safe).isFalse()
        val onPlain = runFrom(ctx) {
            CoroutineScope(Dispatchers.Unconfined).async {
                completedOnPlainThread().await()
                observe()
            }.asUni()
        }
        assertThat(onPlain.context).isNull()
        assertThat(onPlain.thread).startsWith("jdk-http-like")
    }

    /** The Uni's failure, or null if it succeeded; times out (fails the test) if it never completes. */
    private fun failureOf(uni: io.smallrye.mutiny.Uni<*>): Throwable? {
        val out = CompletableFuture<Throwable?>()
        uni.subscribe().with({ out.complete(null) }, { out.complete(it) })
        return out.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `an exception thrown after an await fails the Uni with that exception`() {
        val ctx = safeDuplicatedContext()
        val out = CompletableFuture<Any>()
        ctx.runOnContext {
            asUniOnContext<Any>(ctx) {
                completedOnPlainThread().await()
                throw IllegalArgumentException("boom")
            }.subscribe().with(out::complete, out::completeExceptionally)
        }
        assertThatThrownBy { out.get(5, TimeUnit.SECONDS) }
            .isInstanceOf(ExecutionException::class.java)
            .hasCauseInstanceOf(IllegalArgumentException::class.java)
            .hasRootCauseMessage("boom")
    }

    @Test
    fun `a cancelled block fails the Uni instead of hanging`() {
        val ctx = safeDuplicatedContext()
        val out = CompletableFuture<Any>()
        ctx.runOnContext {
            asUniOnContext<Any>(ctx) {
                completedOnAnotherContext().await()
                throw CancellationException("cancelled")
            }.subscribe().with(out::complete, out::completeExceptionally)
        }
        // Completes (does not hang) and carries the cancellation as the failure.
        assertThat(out.handle { _, t -> t }.get(5, TimeUnit.SECONDS)).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `a context that refuses the continuation fails the Uni instead of stranding the caller`() {
        val closed = mockk<Context>()
        every { closed.runOnContext(any()) } throws RejectedExecutionException("event loop shut down")
        val failure = failureOf(asUniOnContext(closed) { completedOnPlainThread().await() })
        assertThat(failure).isInstanceOf(CancellationException::class.java)
        assertThat(failure).hasRootCauseInstanceOf(RejectedExecutionException::class.java)
    }

    @Test
    fun `no current Vert_x context fails fast`() {
        assertThat(Vertx.currentContext()).isNull()
        assertThatThrownBy { uniOnCurrentContext { 1 } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("no current Vert.x context")
    }

    /** Accepts the FIRST dispatch (the start) and refuses every later one (the resume after await). */
    private fun refusesTheResume(real: Context): Context {
        val calls = AtomicInteger()
        val ctx = mockk<Context>()
        every { ctx.runOnContext(any()) } answers {
            if (calls.getAndIncrement() == 0) {
                real.runOnContext(firstArg())
            } else {
                throw RejectedExecutionException("event loop shut down")
            }
        }
        return ctx
    }

    @Test
    fun `a resume refused after await fails the Uni and the post-await side effect never runs`() {
        val sideEffect = AtomicBoolean(false)
        val failure = failureOf(
            asUniOnContext(refusesTheResume(safeDuplicatedContext())) {
                completedOnPlainThread().await()
                sideEffect.set(true)
            },
        )
        assertThat(failure).isInstanceOf(CancellationException::class.java)
        assertThat(failure).hasRootCauseInstanceOf(RejectedExecutionException::class.java)
        assertThat(sideEffect.get()).isFalse()
    }

    @Test
    fun `a catch that rethrows cancellation keeps the post-await side effect from running`() {
        val sideEffect = AtomicBoolean(false)
        val failure = failureOf(
            asUniOnContext(refusesTheResume(safeDuplicatedContext())) {
                @Suppress("TooGenericExceptionCaught", "SwallowedException")
                try {
                    completedOnPlainThread().await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ignored: Exception) {
                    // the adapters' degrade-to-a-value shape
                }
                sideEffect.set(true)
            },
        )
        assertThat(failure).isInstanceOf(CancellationException::class.java)
        assertThat(sideEffect.get()).isFalse()
    }
}
