// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.DebtorStanding
import com.openbank.domestic.application.port.out.DebtorStandingMetricsPort
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.withTimeoutOrNull
import org.jboss.logging.Logger
import java.time.Duration
import java.util.UUID

/** Longer than the client's own connect and read timeouts together, so it only ends a lookup that hangs. */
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
 * How long `submitScheme` waits for a debtor standing it could not read.
 *
 * The workflow gives the activity [MAX_ATTEMPTS] attempts within ten minutes, two and four seconds apart.
 * That is too short to outlast a restart of account-service. The failure therefore names its own next delay,
 * which Temporal applies instead of the policy's backoff. The workflow and its history stay as they are, and
 * no worker thread is occupied while the payment waits.
 *
 * The attempts start at about 0, 1 and 7 minutes, which leaves the last one time to submit inside the ten.
 * If that one has no answer either, the payment ends as rejected: nothing was sent, and nothing would pick
 * up a payment left VALIDATED.
 */
internal object DebtorStandingRetry {
    const val MAX_ATTEMPTS = DomesticPaymentWorkflowImpl.MAX_ATTEMPTS
    const val FAILURE_TYPE = "DebtorStandingUnavailable"
    private const val MINUTES_AFTER_FIRST = 1L
    private const val MINUTES_AFTER_LATER = 6L

    fun isLast(attempt: Int): Boolean = attempt >= MAX_ATTEMPTS

    fun delayAfter(attempt: Int): Duration =
        Duration.ofMinutes(if (attempt <= 1) MINUTES_AFTER_FIRST else MINUTES_AFTER_LATER)

    fun failure(paymentId: UUID, attempt: Int): ApplicationFailure = ApplicationFailure.newFailureWithCauseAndDelay(
        "Payment $paymentId is not submitted: its debtor standing could not be read (attempt $attempt)",
        FAILURE_TYPE,
        null,
        delayAfter(attempt),
    )
}
