// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccrualIntent
import com.openbank.lending.application.port.out.AccrualPostingReceipt
import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.PreparedAccrualPosting
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.libs.domain.identifiers.LoanId
import io.smallrye.mutiny.Uni
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Keeps intents as the repository does: the first request is stored and replayed, and only a re-date moves it. */
internal class InMemoryAccrualProgress(private val onAccrued: (UUID) -> Unit) : AccrualProgressPort {
    val intents = mutableMapOf<UUID, AccrualIntent>()

    override fun hasUnfinished(loanId: LoanId): Uni<Boolean> = findUnfinished(loanId).map { it.isNotEmpty() }

    /** For tests with one loan: an intent does not name its own. */
    override fun findUnfinished(loanId: LoanId): Uni<List<AccrualIntent>> =
        Uni.createFrom().item { intents.values.filter { !it.completed } }

    override fun begin(
        installment: LoanInstallment,
        businessDate: LocalDate,
        prepare: () -> PreparedAccrualPosting?,
    ): Uni<AccrualIntent> = Uni.createFrom().item {
        intents.getOrPut(installment.id) { AccrualIntent(installment.id, businessDate, prepare(), false) }
    }

    override fun redate(intent: AccrualIntent, posting: PreparedAccrualPosting): Uni<AccrualIntent> =
        Uni.createFrom().item {
            val stored = intents.getValue(intent.installmentId)
            if (stored == intent) intents[intent.installmentId] = stored.copy(posting = posting)
            intents.getValue(intent.installmentId)
        }

    override fun complete(intent: AccrualIntent, receipt: AccrualPostingReceipt?, at: OffsetDateTime): Uni<Unit> =
        Uni.createFrom().item {
            intents[intent.installmentId] = intents.getValue(intent.installmentId).copy(completed = true)
            onAccrued(intent.installmentId)
        }
}
