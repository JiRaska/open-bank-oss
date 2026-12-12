// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.interceptor

import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.interceptor.InvocationContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * The return-shape dispatch [GuardedInvocation.proceed] promises: a suspend call inherits the
 * caller's continuation, a Uni call guards per subscription, a CompletionStage call bridges the
 * guard into the stage, and only a plain synchronous call pays the blocking bridge. The
 * [com.openbank.libs.authz.AuthorizeInterceptor] tests reach this object only through one shape
 * each; a dispatch mutation on any other shape would silently run the target method without the
 * guard (or hang the caller) with every indirect test still green.
 */
class GuardedInvocationTest {

    // Exists only to hand back java.lang.Method instances whose return types select the dispatch
    // branch under test — the bodies are never invoked.
    @Suppress("FunctionOnlyReturningConstant")
    private class ReturnShapes {
        fun uni(): Uni<String> = Uni.createFrom().item("unused")
        fun stage(): CompletionStage<String> = CompletableFuture.completedFuture("unused")
        fun plain(): String = "unused"
    }

    @Test
    fun `a suspend call runs the guard then resumes the caller continuation with the result`() {
        val callerResult = CompletableFuture<Result<Any?>>()
        val caller = object : Continuation<Any?> {
            override val context: CoroutineContext = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) {
                callerResult.complete(result)
            }
        }
        val parameters = arrayOf<Any?>(caller)
        val ctx = mockk<InvocationContext>()
        every { ctx.parameters } returns parameters
        every { ctx.setParameters(any()) } just Runs
        // proceedSuspending swaps the continuation out of the parameters before proceeding; our
        // stub returns COROUTINE_SUSPENDED and lets the test resume the replacement.
        every { ctx.proceed() } answers { COROUTINE_SUSPENDED }
        val guard = mockk<suspend () -> Unit>()
        coEvery { guard() } just Runs

        val immediate = GuardedInvocation.proceed(ctx, guard)

        assertThat(immediate).isEqualTo(COROUTINE_SUSPENDED)
        coVerifyOrder {
            guard()
            ctx.proceed()
        }
        @Suppress("UNCHECKED_CAST")
        val replacement = parameters[0] as Continuation<Any?>
        replacement.resumeWith(Result.success("done"))
        assertThat(callerResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getOrNull()).isEqualTo("done")
    }

    @Test
    fun `a Uni call guards per subscription and chains the proceed`() {
        val ctx = mockk<InvocationContext>()
        every { ctx.method } returns ReturnShapes::class.java.getMethod("uni")
        every { ctx.parameters } returns emptyArray()
        every { ctx.proceed() } returns Uni.createFrom().item("proceeded")
        var guardRuns = 0

        val result = GuardedInvocation.proceed(ctx) { guardRuns++ }

        assertThat(result).isInstanceOf(Uni::class.java)
        // Assembly alone must not run the guard — Uni semantics: the guard is per subscription.
        assertThat(guardRuns).isZero()
        assertThat((result as Uni<*>).await().indefinitely()).isEqualTo("proceeded")
        assertThat(guardRuns).isEqualTo(1)
    }

    @Test
    fun `a Uni call fails with the guard failure instead of proceeding`() {
        val ctx = mockk<InvocationContext>()
        every { ctx.method } returns ReturnShapes::class.java.getMethod("uni")
        every { ctx.parameters } returns emptyArray()
        every { ctx.proceed() } returns Uni.createFrom().item("must not run")

        val result = GuardedInvocation.proceed(ctx) { throw IllegalStateException("denied by guard") }

        assertThatThrownBy { (result as Uni<*>).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("denied by guard")
        verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `a CompletionStage call bridges the guard into the stage`() {
        val ctx = mockk<InvocationContext>()
        every { ctx.method } returns ReturnShapes::class.java.getMethod("stage")
        every { ctx.parameters } returns emptyArray()
        every { ctx.proceed() } returns CompletableFuture.completedFuture("staged")
        var guardRan = false

        val result = GuardedInvocation.proceed(ctx) { guardRan = true }

        assertThat(result).isInstanceOf(CompletionStage::class.java)
        assertThat((result as CompletionStage<*>).toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            .isEqualTo("staged")
        assertThat(guardRan).isTrue()
    }

    @Test
    fun `a plain synchronous call runs the guard on the blocking bridge then proceeds`() {
        val ctx = mockk<InvocationContext>()
        every { ctx.method } returns ReturnShapes::class.java.getMethod("plain")
        every { ctx.parameters } returns emptyArray()
        every { ctx.proceed() } returns "proceed-result"
        var guardRan = false

        val result = GuardedInvocation.proceed(ctx) { guardRan = true }

        assertThat(result).isEqualTo("proceed-result")
        assertThat(guardRan).isTrue()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
    }
}
