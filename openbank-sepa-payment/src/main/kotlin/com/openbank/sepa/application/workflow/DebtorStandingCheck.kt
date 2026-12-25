// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AccountStandingPort
import com.openbank.sepa.application.port.out.DebtorStanding
import com.openbank.sepa.application.port.out.DebtorStandingMetricsPort
import com.openbank.sepa.domain.model.SepaPayment
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.withTimeoutOrNull
import org.jboss.logging.Logger

/** Only ends a lookup that hangs; the next attempt belongs to [DebtorStandingRetry]. */
private const val LOOKUP_TIMEOUT_MS = 8_000L

/**
 * Checks debtor standing before submission (ADR-0374 step 1). The answer is read afresh on every call and
 * never kept, because a payment can wait between its creation and its submission.
 */
@ApplicationScoped
class DebtorStandingCheck(private val accounts: AccountStandingPort, private val metrics: DebtorStandingMetricsPort) {

    private val log = Logger.getLogger(DebtorStandingCheck::class.java)

    suspend fun check(payment: SepaPayment): DebtorStanding {
        val lookup = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { accounts.debtorStanding(payment.debtorAccountId) }
            ?: AccountStandingLookup.Unavailable(UnavailableCause.BUDGET_EXCEEDED)
        val standing = when (lookup) {
            is AccountStandingLookup.Known ->
                if (lookup.mayDebit) DebtorStanding.MAY_DEBIT else DebtorStanding.MAY_NOT_DEBIT
            is AccountStandingLookup.Unavailable -> {
                log.warnf("No usable debtor standing for payment %s (%s)", payment.id, lookup.cause)
                DebtorStanding.UNAVAILABLE
            }
        }
        metrics.record(standing)
        return standing
    }

    fun recordGivenUp() = metrics.recordGivenUp()
}
