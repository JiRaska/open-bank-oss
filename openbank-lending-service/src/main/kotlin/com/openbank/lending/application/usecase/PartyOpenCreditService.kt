// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.PartyOpenCreditUseCase
import com.openbank.lending.application.port.out.DeclineReviewRepository
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.domain.model.LoanStatus
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Credit moves one way: an overturned review becomes an application, an application becomes a loan.
 * Each step commits the new row together with the end of the old one. The three reads are separate
 * transactions, so they run in that same order. Credit that moves between two reads is then seen in
 * its new place; read the other way round, it would be missed in both.
 */
@ApplicationScoped
class PartyOpenCreditService(
    private val reviews: DeclineReviewRepository,
    private val applications: LoanApplicationRepository,
    private val loans: LoanRepository,
) : PartyOpenCreditUseCase {

    override fun partyHasOpenCredit(partyId: UUID): Uni<Boolean> = reviews.hasPending(partyId)
        .orElseAsk { applications.findByParty(partyId).map { all -> all.any { !it.status.isTerminal } } }
        .orElseAsk { loans.findByParty(partyId).map { book -> book.any { it.status !in FINISHED } } }

    private fun Uni<Boolean>.orElseAsk(next: () -> Uni<Boolean>): Uni<Boolean> =
        flatMap { open -> if (open) Uni.createFrom().item(true) else next() }

    private companion object {
        val FINISHED = setOf(LoanStatus.CLOSED, LoanStatus.UNWOUND)
    }
}
