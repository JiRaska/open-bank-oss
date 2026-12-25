// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccountingDayClosedException
import com.openbank.lending.application.port.out.AccrualIntent
import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.port.out.PreparedAccrualPosting
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.LoanId
import io.smallrye.mutiny.Uni
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Recognizes one installment's whole interest as income through its durable intent. The scheduled pass
 * and a repayment of not yet accrued interest both come here, so whichever is first books the income and
 * the other finds it done: one reference, one amount, one receipt per installment. The request is replayed
 * as stored; only its accounting day moves, and only after the ledger refused that day as closed.
 */
internal fun AccrualProgressPort.accrueInterest(
    installment: LoanInstallment,
    asOf: LocalDate,
    ledger: LedgerPostingPort,
    clock: Clock,
): Uni<LoanInstallment> = begin(installment, asOf) {
    if (!installment.interest.isPositive()) {
        null
    } else {
        ledger.prepareAccrual(
            LedgerPosting(
                "loan:${installment.loanId.value}:inst:${installment.number}:accrual",
                installment.loanId.value,
                installment.interest,
                PostingKind.INTEREST_ACCRUAL,
                accountingDate = AccountingClock.bank(clock).today(),
            ),
        )
    }
}.flatMap { intent -> carryOut(intent, ledger, clock) }.replaceWith(installment)

/** Finishes every accrual of [loanId] that has begun, each with its stored request. It begins none. */
internal fun AccrualProgressPort.finishAccruals(loanId: LoanId, ledger: LedgerPostingPort, clock: Clock): Uni<Unit> =
    findUnfinished(loanId).flatMap { intents ->
        intents.fold(Uni.createFrom().item(Unit)) { prior, intent ->
            prior.flatMap { carryOut(intent, ledger, clock) }
        }
    }

private fun AccrualProgressPort.carryOut(intent: AccrualIntent, ledger: LedgerPostingPort, clock: Clock): Uni<Unit> {
    val posting = intent.posting
    return when {
        intent.completed -> Uni.createFrom().item(Unit)
        posting == null -> complete(intent, null, OffsetDateTime.now(clock))
        else ->
            ledger.postPreparedAccrual(posting)
                .flatMap { receipt -> complete(intent, receipt, OffsetDateTime.now(clock)) }
                .onFailure(AccountingDayClosedException::class.java)
                .recoverWithUni { refusal -> carryOutToday(intent, posting, refusal, ledger, clock) }
    }
}

/**
 * The day an unfinished intent was dated for has closed, and closed days never reopen, so the same request
 * would be refused for ever. The income belongs into the open day then. Ends: each round needs a stored
 * day before today, and a round never moves it back.
 */
private fun AccrualProgressPort.carryOutToday(
    intent: AccrualIntent,
    posting: PreparedAccrualPosting,
    refusal: Throwable,
    ledger: LedgerPostingPort,
    clock: Clock,
): Uni<Unit> {
    val today = AccountingClock.bank(clock).today()
    if (!posting.accountingDate.isBefore(today)) return Uni.createFrom().failure(refusal)
    return redate(intent, ledger.redateAccrual(posting, today)).flatMap { carryOut(it, ledger, clock) }
}
