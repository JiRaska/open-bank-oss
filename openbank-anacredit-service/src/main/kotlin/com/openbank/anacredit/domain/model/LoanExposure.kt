// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.domain.model

import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Why a loan cannot be reported yet. The value is missing at its source; nothing is filled in for it. */
enum class LoanExposureGap {
    /** The party register does not say whether the debtor is a natural person. */
    DEBTOR_TYPE,

    /** No central-bank fixing converts the commitment to EUR on the reference date. */
    COMMITMENT_EUR,

    /** Lending's provisioning cycle of the reference date did not assess the loan. */
    DEFAULT_STATUS,

    /** A lifecycle fact says the loan was open on the reference date, but the loan book no longer carries it. */
    LOAN_BOOK_POSITION,

    /** The loan book carries the loan although a lifecycle fact ended it on or before the reference date. */
    LIFECYCLE_CONFLICT,
}

/**
 * One loan as of a reference date. A `null` is a value its source did not supply, or one that is not kept
 * because the debtor is a natural person.
 *
 * A disbursed term loan has no undrawn part and a repaid amount cannot be drawn again, so its commitment
 * is what is outstanding, never the original principal.
 */
data class LoanExposure(
    val loanId: UUID,
    val debtorId: UUID,
    val currency: String,
    /** False for a loan known only from its lifecycle facts. */
    val onLoanBook: Boolean,
    val outstandingPrincipal: BigDecimal? = null,
    /** Principal and interest of the installments due before the reference date and not paid by then. */
    val arrearsAmount: BigDecimal? = null,
    val debtorType: CounterpartyType? = null,
    val commitmentEur: BigDecimal? = null,
    val defaulted: Boolean? = null,
    val disbursedOn: LocalDate? = null,
    val lifecycleConflict: Boolean = false,
) {
    /**
     * What keeps the loan out of the return. A natural person's loan is out of scope whatever its amounts
     * are, and a loan with nothing outstanding has no exposure, so neither needs the remaining attributes.
     */
    val gaps: Set<LoanExposureGap>
        get() = when {
            debtorType == CounterpartyType.NATURAL_PERSON -> emptySet()

            !onLoanBook -> setOf(LoanExposureGap.LOAN_BOOK_POSITION)

            lifecycleConflict -> setOf(LoanExposureGap.LIFECYCLE_CONFLICT)

            debtorType == null -> setOf(LoanExposureGap.DEBTOR_TYPE)

            outstandingPrincipal?.signum() == 0 -> emptySet()

            else -> buildSet {
                if (commitmentEur == null) add(LoanExposureGap.COMMITMENT_EUR)
                if (defaulted == null) add(LoanExposureGap.DEFAULT_STATUS)
            }
        }
}

/** Every loan exposure of one reference date, as captured once; a later month never changes it. */
data class LoanExposureCapture(
    val id: UUID,
    val referenceDate: LocalDate,
    val capturedAt: OffsetDateTime,
    /** How many loans lending's book held at [referenceDate]. */
    val loanBookCount: Int,
    val exposures: List<LoanExposure>,
) {
    val capturedFromBook: Int get() = exposures.count { it.onLoanBook }

    /** Every loan of the book is here, and none lacks a value the return needs. */
    val complete: Boolean get() = capturedFromBook == loanBookCount && exposures.all { it.gaps.isEmpty() }
}
