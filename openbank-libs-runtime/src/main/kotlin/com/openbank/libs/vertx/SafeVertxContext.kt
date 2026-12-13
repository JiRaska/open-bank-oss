// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.vertx

import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Context
import io.vertx.core.Vertx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlin.coroutines.CoroutineContext

/**
 * Runs a suspending [block] from a NON-Vert.x thread (a Temporal activity, a startup hook) on the
 * safe duplicated Vert.x context `VertxContextSupport.subscribeAndAwait` provides, and keeps EVERY
 * continuation of the block on that context.
 *
 * The shape this replaces — `subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { … }.asUni() }`
 * — only starts on the safe context. `Unconfined` resumes each continuation on whatever thread
 * completed the awaited future: an async REST client completes on its own Vert.x context, an
 * `HttpClient.sendAsync` on a JDK executor thread. The next Hibernate Reactive call then sees a
 * context that is not flagged safe (or none at all) and refuses with
 * `IllegalStateException: The current operation requires a safe (isolated) Vert.x sub-context`.
 * It only fires when an await precedes a `withTransaction`, which is why it can sit latent until
 * a blocking client becomes async.
 */
fun <T> runOnSafeVertxContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
    uniOnCurrentContext(block)
}

/** The body of [runOnSafeVertxContext]: fails fast when called with no current Vert.x context. */
internal fun <T> uniOnCurrentContext(block: suspend () -> T): Uni<T> {
    val ctx = checkNotNull(Vertx.currentContext()) { "runOnSafeVertxContext: no current Vert.x context" }
    return asUniOnContext(ctx, block)
}

/** Starts [block] on [ctx] and confines all of its continuations to [ctx]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> asUniOnContext(ctx: Context, block: suspend () -> T): Uni<T> =
    CoroutineScope(VertxContextDispatcher(ctx)).async { block() }.asUni()

/**
 * Dispatches every continuation back onto one captured Vert.x [Context].
 *
 * If the context refuses the task (event loop shut down), the coroutine is CANCELLED with that
 * failure as the cause and the continuation is run on [Dispatchers.IO] so it can observe the
 * cancellation and complete the Uni. Dropping the task instead would leave the caller's
 * `subscribeAndAwait` blocked forever — a hung shutdown.
 */
internal class VertxContextDispatcher(private val ctx: Context) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = Vertx.currentContext() !== ctx

    @Suppress("TooGenericExceptionCaught") // any refusal must fail the coroutine, never strand it
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        try {
            ctx.runOnContext { block.run() }
        } catch (refused: Throwable) {
            context[Job]?.cancel(CancellationException("Vert.x context refused a continuation", refused))
            Dispatchers.IO.dispatch(context, block)
        }
    }
}
