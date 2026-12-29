// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import java.util.concurrent.atomic.AtomicReference

/**
 * Whether one gateway call may have sent its pacs.008 (#19423).
 *
 * The state closes as well as reports: a timeout does not prove that the abandoned attempt has stopped.
 * If it is still waiting for a token when the call ends, [closeUnsent] makes its later [begin] fail, so
 * "nothing was sent" stays true after the payment is released for another submission.
 */
class SchemeTransmission {
    private enum class State { NOT_SENT, MAY_HAVE_LEFT, CLOSED_UNSENT }

    private val state = AtomicReference(State.NOT_SENT)

    /** Must be called immediately before the request is written. */
    fun begin() {
        check(state.compareAndSet(State.NOT_SENT, State.MAY_HAVE_LEFT)) { "this submission is already closed or sent" }
    }

    /** The attempt failed before a connection existed. */
    fun provenNotSent() {
        state.compareAndSet(State.MAY_HAVE_LEFT, State.NOT_SENT)
    }

    /** True when nothing was sent; from then on nothing can be. */
    fun closeUnsent(): Boolean = state.compareAndSet(State.NOT_SENT, State.CLOSED_UNSENT)
}

/** An attempt that provably sent nothing, and the only failure the gateway call retries. */
class SchemeNotReachedException(cause: Throwable) : RuntimeException("scheme gateway not reached", cause)
