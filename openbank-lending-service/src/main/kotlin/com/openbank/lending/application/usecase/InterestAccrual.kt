// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.libs.domain.calendar.AccountingClock
import io.smallrye.mutiny.Uni
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Recognizes one installment's whole interest as income through its durable intent. The scheduled pass
 * and a repayment of not yet accrued interest both come here, so whichever is first books the income and
 * the other finds it done: one reference, one request, one receipt per installment.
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
}.flatMap { intent ->
    if (intent.completed) {
        Uni.createFrom().item(installment)
    } else if (intent.posting == null) {
        complete(intent, null, OffsetDateTime.now(clock)).replaceWith(installment)
    } else {
        ledger.postPreparedAccrual(intent.posting).flatMap { receipt ->
            complete(intent, receipt, OffsetDateTime.now(clock))
        }.replaceWith(installment)
    }
}
