// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.application

import com.openbank.anacredit.application.port.`in`.CaptureLoanExposuresUseCase
import com.openbank.anacredit.application.port.`in`.LoanCaptureResult
import com.openbank.anacredit.application.port.out.AnaCreditMetricsPort
import com.openbank.anacredit.application.port.out.DebtorTypePort
import com.openbank.anacredit.application.port.out.EurRatePort
import com.openbank.anacredit.application.port.out.LoanBookPort
import com.openbank.anacredit.application.port.out.LoanBookPosition
import com.openbank.anacredit.application.port.out.LoanExposureCaptureRepository
import com.openbank.anacredit.application.port.out.LoanLifecyclePort
import com.openbank.anacredit.domain.error.AnaCreditErrorCode
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanLifecycle
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.error.ValidationFailure
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Captures the loan book of a closed month as AnaCredit exposures (#9890).
 *
 * The position comes from lending's book as of the reference date, because only the book covers loans
 * older than the lifecycle facts and partly paid installments. The facts are the independent check: lending
 * keeps no status history, so a loan that ended after the reference date is gone from the book, and only
 * its facts still prove that it belonged to the month.
 *
 * Debtor type and EUR rate are read from their owners. A value nobody supplies stays null, and the loan is
 * then reported as unresolved.
 */
@ApplicationScoped
class LoanExposureCaptureService(
    private val loanBook: LoanBookPort,
    private val lifecycle: LoanLifecyclePort,
    private val debtors: DebtorTypePort,
    private val rates: EurRatePort,
    private val captures: LoanExposureCaptureRepository,
    private val metrics: AnaCreditMetricsPort,
    private val clock: Clock,
) : CaptureLoanExposuresUseCase {

    override suspend fun capture(referenceDate: LocalDate): LoanCaptureResult {
        requireClosedMonthEnd(referenceDate)
        captures.findLatest(referenceDate)?.takeIf { it.complete }
            ?.let { return LoanCaptureResult(checked(it), created = false) }
        requireFactsCover(referenceDate)

        val book = loanBook.loanBook(referenceDate)
        // After the book, so that a fact which could have changed it is never taken for a later one.
        val capturedAt = OffsetDateTime.now(clock)
        val facts = lifecycle.lifecycleAt(referenceDate)
        val draft = LoanExposureCapture(
            id = Ids.newId(),
            referenceDate = referenceDate,
            capturedAt = capturedAt,
            loanBookCount = book.size,
            exposures = positions(book, facts),
        ).checkedAgainst(facts)
        val created = captures.saveUnlessComplete(
            draft.copy(exposures = enrich(draft.exposures, referenceDate)),
        )
        // Counted from what was stored, not from what was meant to be: a dropped row must show.
        val stored = captures.findLatest(referenceDate) ?: throw Unavailable(
            clientMessage = AnaCreditErrorCode.LOAN_CAPTURE_NOT_STORED.title,
            errorCode = AnaCreditErrorCode.LOAN_CAPTURE_NOT_STORED,
        )
        if (created) metrics.loanBookCaptured(stored.complete)
        return LoanCaptureResult(checked(stored), created)
    }

    private suspend fun checked(capture: LoanExposureCapture) =
        capture.checkedAgainst(lifecycle.lifecycleAt(capture.referenceDate))

    private fun requireFactsCover(referenceDate: LocalDate) {
        val since = lifecycle.completeSince
        if (!loanBook.enabled || since == null) {
            throw Conflict(
                clientMessage = AnaCreditErrorCode.LOAN_BOOK_READ_DISABLED.title,
                errorCode = AnaCreditErrorCode.LOAN_BOOK_READ_DISABLED,
            )
        }
        if (referenceDate.isBefore(since)) {
            throw ValidationFailure("referenceDate must not be before $since: loans that ended earlier left no trace")
        }
    }

    private fun requireClosedMonthEnd(referenceDate: LocalDate) {
        val today = LocalDate.now(clock.withZone(AccountingClock.BANK_ZONE))
        if (referenceDate != referenceDate.withDayOfMonth(referenceDate.lengthOfMonth()) ||
            !referenceDate.isBefore(today)
        ) {
            throw ValidationFailure("referenceDate must be the last day of a month that has ended")
        }
    }

    private fun positions(book: List<LoanBookPosition>, facts: List<LoanLifecycle>): List<LoanExposure> {
        val ended = facts.filterNot { it.openAtDate }.map { it.loanId }.toSet()
        return book.map {
            LoanExposure(
                loanId = it.loanId,
                debtorId = it.debtorId,
                currency = it.currency,
                onLoanBook = true,
                outstandingPrincipal = it.outstandingPrincipal,
                arrearsAmount = it.arrearsAmount,
                defaulted = it.defaulted,
                disbursedOn = it.disbursedOn,
                lifecycleConflict = it.loanId in ended,
            )
        }
    }

    private suspend fun enrich(loans: List<LoanExposure>, referenceDate: LocalDate): List<LoanExposure> {
        val types = debtorTypes(loans.map { it.debtorId }.distinct())
        val eurPerUnit = loans
            .filter { types[it.debtorId] == CounterpartyType.LEGAL_ENTITY && it.outstandingPrincipal != null }
            .map { it.currency }.distinct()
            .associateWith { rates.eurPerUnit(it, referenceDate) }
        return loans.map { loan ->
            // Out of scope, so the loan is only counted and its amounts are not kept (GDPR Art. 5(1)(c)).
            if (types[loan.debtorId] == CounterpartyType.NATURAL_PERSON) return@map household(loan)
            loan.copy(
                debtorType = types[loan.debtorId],
                commitmentEur = eurPerUnit[loan.currency]?.let { rate ->
                    loan.outstandingPrincipal?.multiply(rate)?.setScale(EUR_SCALE, RoundingMode.HALF_UP)
                },
            )
        }
    }

    private fun household(loan: LoanExposure) = LoanExposure(
        loanId = loan.loanId,
        debtorId = loan.debtorId,
        currency = loan.currency,
        onLoanBook = loan.onLoanBook,
        debtorType = CounterpartyType.NATURAL_PERSON,
    )

    /** A few at a time: a book has thousands of debtors, and the register serves customers too. */
    private suspend fun debtorTypes(partyIds: List<UUID>): Map<UUID, CounterpartyType?> =
        partyIds.chunked(PARALLEL_LOOKUPS).flatMap { chunk ->
            coroutineScope { chunk.map { id -> async { id to debtors.typeOf(id) } }.awaitAll() }
        }.toMap()

    private companion object {
        const val EUR_SCALE = 2
        const val PARALLEL_LOOKUPS = 8
    }
}
