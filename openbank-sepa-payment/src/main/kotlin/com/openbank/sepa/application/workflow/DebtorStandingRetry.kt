// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import io.temporal.activity.Activity
import io.temporal.failure.ApplicationFailure
import java.time.Duration
import java.util.UUID

/** Where the running activity stands in the attempts and the time the workflow gives it. */
data class ActivityProgress(val attempt: Int, val elapsed: Duration, val limit: Duration?) {
    companion object {
        /**
         * Must be called on the activity's own thread. A direct call outside Temporal is a first attempt.
         * Both timestamps are the server's, so the clock of this pod does not matter.
         */
        fun current(): ActivityProgress = runCatching {
            val info = Activity.getExecutionContext().info
            ActivityProgress(
                attempt = info.attempt,
                elapsed = Duration.ofMillis((info.startedTimestamp - info.scheduledTimestamp).coerceAtLeast(0)),
                limit = info.scheduleToCloseTimeout?.takeIf { it > Duration.ZERO },
            )
        }.getOrDefault(ActivityProgress(attempt = 1, elapsed = Duration.ZERO, limit = null))
    }
}

/**
 * How long `submitToScheme` waits for a debtor standing it could not read.
 *
 * The workflow gives the activity [MAX_ATTEMPTS] attempts within ten minutes, two and four seconds apart,
 * which is too short to outlast a restart of account-service. The failure therefore names its own next
 * delay, which Temporal applies instead of the policy's backoff. No worker thread is occupied meanwhile.
 *
 * The attempts start at about 0, 1 and 7 minutes. Temporal starts no attempt after the activity's deadline,
 * so if an attempt started late, the next delay is cut to what the deadline allows, and an attempt after
 * which no other fits is the last one.
 */
internal object DebtorStandingRetry {
    const val MAX_ATTEMPTS = SepaPaymentWorkflowImpl.MAX_ATTEMPTS
    const val FAILURE_TYPE = "DebtorStandingUnavailable"
    private val AFTER_FIRST: Duration = Duration.ofMinutes(1)
    private val AFTER_LATER: Duration = Duration.parse("PT6M")
    private val SHORTEST: Duration = Duration.parse("PT10S")

    /** What this attempt still needs to end, and the next one to check, submit and store the answer. */
    private val RESERVE: Duration = Duration.ofMinutes(2)

    /** Null when no further attempt may follow. */
    fun delayAfter(progress: ActivityProgress): Duration? {
        if (progress.attempt >= MAX_ATTEMPTS) return null
        val planned = if (progress.attempt <= 1) AFTER_FIRST else AFTER_LATER
        val room = progress.limit?.minus(progress.elapsed)?.minus(RESERVE) ?: planned
        return minOf(planned, room).takeIf { it >= SHORTEST }
    }

    fun failure(paymentId: UUID, delay: Duration): ApplicationFailure = ApplicationFailure.newFailureWithCauseAndDelay(
        "Payment $paymentId is not submitted: its debtor standing could not be read",
        FAILURE_TYPE,
        null,
        delay,
    )
}
