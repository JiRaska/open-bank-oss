// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.vertx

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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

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

    /** Stands in for an async REST client: completes on ANOTHER Vert.x context's thread. */
    private fun completedOnAnotherContext(): CompletionStage<String> {
        val f = CompletableFuture<String>()
        val other = VertxContext.createNewDuplicatedContext(vertx.orCreateContext)
        vertx.setTimer(20) { other.runOnContext { f.complete("rest") } }
        return f
    }

    /** Stands in for `HttpClient.sendAsync`: completes on a plain non-Vert.x thread. */
    private fun completedOnPlainThread(): CompletionStage<String> {
        val f = CompletableFuture<String>()
        Thread({
            Thread.sleep(20)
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
}
