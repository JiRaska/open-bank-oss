// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.domain.saga.SagaState
import io.temporal.client.WorkflowStub
import kotlinx.coroutines.future.await
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The outcome of a started payment workflow, or null when it is still open after [wait].
 *
 * Only the caller stops waiting; the workflow is durable and goes on. The wait suspends and holds no
 * thread, because a payment stays open for as long as the ledger cannot be asked, and blocked threads
 * would take down requests that have nothing to do with payments.
 */
internal suspend fun WorkflowStub.outcomeWithin(wait: Duration): SagaState? = try {
    getResultAsync(wait.toMillis(), TimeUnit.MILLISECONDS, SagaState::class.java).await()
} catch (_: TimeoutException) {
    null
}
