// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.DebtorStanding
import com.openbank.domestic.application.port.out.DebtorStandingMetricsPort
import io.temporal.activity.Activity
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.withTimeoutOrNull
import org.jboss.logging.Logger
import java.time.Duration
import java.util.UUID

/** Longer than one read may take (2 s to connect, 5 s to answer), so it only ends a lookup that hangs. */
private const val STANDING_LOOKUP_TIMEOUT_MS = 8_000L

/**
 * Checks debtor standing before submission, whether or not the admission chain is on. It reads the same
 * port and the same rule (`standing.mayDebit`) as the chain's standing step, so the two cannot disagree
 * about one state of the account. The answer is read afresh every time: a payment can wait for hours
 * between its admission and its submission.
 */
@ApplicationScoped
class DebtorStandingCheck(
    private val standingPort: AccountStandingPort,
    private val metrics: DebtorStandingMetricsPort,
) {
    private val log = Logger.getLogger(DebtorStandingCheck::class.java)

    suspend fun check(paymentId: UUID, debtorAccountId: UUID): DebtorStanding {
        val lookup = withTimeoutOrNull(STANDING_LOOKUP_TIMEOUT_MS) { standingPort.debtorStanding(debtorAccountId) }
        val standing = when (lookup) {
            is AccountStandingLookup.Known ->
                if (lookup.mayDebit) DebtorStanding.MAY_DEBIT else DebtorStanding.MAY_NOT_DEBIT
            AccountStandingLookup.NoSuchAccount -> DebtorStanding.MAY_NOT_DEBIT
            is AccountStandingLookup.Unavailable, null -> DebtorStanding.UNAVAILABLE
        }
        if (standing == DebtorStanding.UNAVAILABLE) {
            log.warnf("No usable debtor standing for payment %s; it is not submitted", paymentId)
        }
        metrics.recordCheck(standing)
        return standing
    }

    fun recordGivenUp() = metrics.recordGivenUp()
}

/**
 * Where a running activity stands within its limits: the attempt, from 1, and how much of its schedule-to-close
 * time was left when the attempt started. Null when the activity is called directly, outside Temporal. Both
 * timestamps are the server's, so the clock of this pod does not matter.
 */
data class ActivityAttempt(val number: Int, val left: Duration?) {
    companion object {
        /** Read it on the activity's own thread. */
        fun current(): ActivityAttempt = runCatching {
            val info = Activity.getExecutionContext().info
            val elapsed = Duration.ofMillis((info.startedTimestamp - info.scheduledTimestamp).coerceAtLeast(0))
            ActivityAttempt(info.attempt, info.scheduleToCloseTimeout?.takeIf { it > Duration.ZERO }?.minus(elapsed))
        }.getOrDefault(ActivityAttempt(1, null))
    }
}

/**
 * How long `submitScheme` waits for a debtor standing it could not read.
 *
 * The workflow gives the activity [MAX_ATTEMPTS] attempts within ten minutes, two and four seconds apart.
 * That is too short to outlast a restart of account-service. The failure therefore names its own next delay,
 * which Temporal applies instead of the policy's backoff. The workflow and its history stay as they are, and
 * no worker thread is occupied while the payment waits.
 *
 * The attempts start at about 0, 1 and 7 minutes. The ten minutes run from the moment the activity was
 * scheduled, also while no worker is there, and the server starts no attempt after them. So a delay is
 * shortened to what is left, and an attempt with too little left for another one is the last. The last one
 * ends the payment as rejected: nothing was sent, and nothing would pick up a payment left VALIDATED.
 */
internal object DebtorStandingRetry {
    const val MAX_ATTEMPTS = DomesticPaymentWorkflowImpl.MAX_ATTEMPTS
    private const val MINUTES_AFTER_LATER = 6L
    private const val SHORTEST_DELAY_SECONDS = 10L
    const val FAILURE_TYPE = "DebtorStandingUnavailable"
    private val AFTER_FIRST: Duration = Duration.ofMinutes(1)

    private val AFTER_LATER: Duration = Duration.ofMinutes(MINUTES_AFTER_LATER)

    /** What this attempt still needs to end, and the next one to check, claim and submit. */
    private val RESERVE: Duration = Duration.ofMinutes(2)

    private val SHORTEST_DELAY: Duration = Duration.ofSeconds(SHORTEST_DELAY_SECONDS)

    /** The delay before the next attempt, or null when [attempt] is the last one there will be. */
    fun nextDelay(attempt: ActivityAttempt): Duration? {
        if (attempt.number >= MAX_ATTEMPTS) return null
        val planned = if (attempt.number <= 1) AFTER_FIRST else AFTER_LATER
        val room = attempt.left?.minus(RESERVE) ?: planned
        return minOf(planned, room).takeIf { it >= SHORTEST_DELAY }
    }

    fun failure(paymentId: UUID, attempt: ActivityAttempt, delay: Duration): ApplicationFailure =
        ApplicationFailure.newFailureWithCauseAndDelay(
            "Payment $paymentId is not submitted: its debtor standing could not be read (attempt ${attempt.number})",
            FAILURE_TYPE,
            null,
            delay,
        )
}
