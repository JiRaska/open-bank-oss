// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.domain.report

import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanExposureGap
import java.time.OffsetDateTime

enum class LoanCoverageStatus {
    /** Nobody captured the loan book for this date: the return says nothing about loans. */
    NOT_CAPTURED,

    /** Captured, but a loan is missing or lacks a value: the return understates the loan book. */
    INCOMPLETE,
    COMPLETE,
}

/** An instrument, nearly always a loan, that the return could not place among its records or exclusions. */
data class UnresolvedLoan(val instrumentId: String, val debtorId: String, val gaps: Set<LoanExposureGap>)

/** Whether the return covers the loan book of its reference date, and what it is missing. */
data class LoanCoverage(
    val status: LoanCoverageStatus,
    val capturedAt: OffsetDateTime?,
    val loanBookCount: Int?,
    val loanExposureCount: Int,
    val unresolved: List<UnresolvedLoan>,
) {
    companion object {
        val NOT_CAPTURED = LoanCoverage(LoanCoverageStatus.NOT_CAPTURED, null, null, 0, emptyList())

        fun of(capture: LoanExposureCapture) = LoanCoverage(
            status = if (capture.complete) LoanCoverageStatus.COMPLETE else LoanCoverageStatus.INCOMPLETE,
            capturedAt = capture.capturedAt,
            loanBookCount = capture.loanBookCount,
            loanExposureCount = capture.capturedFromBook,
            unresolved = capture.exposures.filter { it.gaps.isNotEmpty() }
                .map { UnresolvedLoan(it.loanId.toString(), it.debtorId.toString(), it.gaps) },
        )
    }
}
