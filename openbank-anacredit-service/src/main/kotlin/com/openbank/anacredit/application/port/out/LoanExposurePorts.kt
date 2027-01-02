// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.application.port.out

import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanLifecycle
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One loan of lending's book at the date that was asked for. */
data class LoanBookPosition(
    val loanId: UUID,
    val debtorId: UUID,
    val currency: String,
    /** Null, like [arrearsAmount], when the loan has no schedule: nothing says what is owed. */
    val outstandingPrincipal: BigDecimal?,
    val arrearsAmount: BigDecimal?,
    val disbursedOn: LocalDate,
    /** Null when lending has no assessment for that date. */
    val defaulted: Boolean?,
)

interface LoanBookPort {
    /** False while the read is switched off; then nothing may be captured. */
    val enabled: Boolean

    /** The whole book as of [asOf], or a failure; never a part of it. */
    suspend fun loanBook(asOf: LocalDate): List<LoanBookPosition>
}

interface DebtorTypePort {
    /** Null when the party register does not know the party or its type. */
    suspend fun typeOf(partyId: UUID): CounterpartyType?
}

interface EurRatePort {
    /** How many EUR one unit of [currency] was worth at the central bank's fixing of [asOf]; null without one. */
    suspend fun eurPerUnit(currency: String, asOf: LocalDate): BigDecimal?
}

interface LoanLifecyclePort {
    /**
     * From this day on every end and every reschedule has a fact. An earlier month can lack a loan with
     * nothing to show for it. Null = nobody declared the day, so no month can be captured.
     */
    val completeSince: LocalDate?

    /** Loans whose facts prove they were open, or had ended, at the end of [asOf]. */
    suspend fun lifecycleAt(asOf: LocalDate): List<LoanLifecycle>
}

interface LoanExposureCaptureRepository {
    /**
     * Stores the capture with all its exposures in one transaction. Nothing is ever updated. False, and
     * nothing is stored, when a concurrent capture already completed the month.
     */
    suspend fun saveUnlessComplete(capture: LoanExposureCapture): Boolean

    /** The last stored capture of [referenceDate]. */
    suspend fun findLatest(referenceDate: LocalDate): LoanExposureCapture?
}
