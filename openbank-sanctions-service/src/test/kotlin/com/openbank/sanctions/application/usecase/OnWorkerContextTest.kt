// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.application.usecase

import io.vertx.core.Context
import io.vertx.core.Vertx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Work sent to a worker thread hands the caller back on its own Vert.x context. */
class OnWorkerContextTest {
    private val vertx = Vertx.vertx()

    @AfterEach
    fun tearDown() {
        vertx.close()
    }

    @Test
    fun `the caller is back on its context after a result`() {
        val (caller, after) = contextsAround { onWorker { 1 } }

        assertThat(after).isSameAs(caller)
    }

    @Test
    fun `the caller is back on its context after a failure`() {
        val (caller, after) = contextsAround { onWorker<Unit> { error("scoring failed") } }

        assertThat(after).isSameAs(caller)
    }

    private fun contextsAround(block: suspend () -> Unit): Pair<Context?, Context?> {
        val result = CompletableFuture<Pair<Context?, Context?>>()
        vertx.orCreateContext.runOnContext {
            val caller = Vertx.currentContext()
            CoroutineScope(Dispatchers.Unconfined).launch {
                runCatching { block() }
                result.complete(caller to Vertx.currentContext())
            }
        }
        return result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
