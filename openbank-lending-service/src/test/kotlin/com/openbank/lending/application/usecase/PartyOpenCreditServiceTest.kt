// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.DeclineReviewRepository
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.domain.model.AmortizationMethod
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.origination.OriginationState
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class PartyOpenCreditServiceTest {

    private val party = UUID.randomUUID()

    /** What is committed. Each read answers from it, and [afterRead] may commit something right after. */
    private var pendingReview = false
    private var application: OriginationState? = null
    private var loan: LoanStatus? = null
    private var reads = 0
    private var afterRead: (Int) -> Unit = {}

    private val service = PartyOpenCreditService(
        mockk<DeclineReviewRepository> { every { hasPending(party) } answers { read { pendingReview } } },
        mockk<LoanApplicationRepository> {
            every { findByParty(party) } answers { read { listOfNotNull(application?.let(::applicationIn)) } }
        },
        mockk<LoanRepository> { every { findByParty(party) } answers { read { listOfNotNull(loan?.let(::loanIn)) } } },
    )

    private fun <T> read(stored: () -> T): Uni<T> = Uni.createFrom().item { stored().also { afterRead(++reads) } }

    private fun isOpen(): Boolean = service.partyHasOpenCredit(party).await().indefinitely()

    @Test
    fun `every loan state but closed and unwound is open credit, a written-off loan included`() {
        val open = LoanStatus.entries.filter {
            loan = it
            isOpen()
        }
        assertThat(LoanStatus.entries - open.toSet()).containsExactlyInAnyOrder(LoanStatus.CLOSED, LoanStatus.UNWOUND)
    }

    @Test
    fun `an unfinished application is open credit and a finished one is not`() {
        OriginationState.entries.forEach {
            application = it
            assertThat(isOpen()).describedAs(it.name).isEqualTo(!it.isTerminal)
        }
    }

    @Test
    fun `a pending review of a declined application is open credit`() {
        application = OriginationState.DECLINED
        assertThat(isOpen()).isFalse()
        pendingReview = true
        assertThat(isOpen()).isTrue()
    }

    @Test
    fun `a disbursement that commits between two reads is still seen`() {
        (1..2).forEach { moment ->
            application = OriginationState.READY_TO_DISBURSE
            loan = null
            commitAfterRead(moment) {
                application = OriginationState.DISBURSED
                loan = LoanStatus.ACTIVE
            }
            assertThat(isOpen()).describedAs("committed after read $moment").isTrue()
        }
    }

    @Test
    fun `an overturned review that commits between two reads is still seen`() {
        (1..2).forEach { moment ->
            pendingReview = true
            application = OriginationState.DECLINED
            commitAfterRead(moment) {
                pendingReview = false
                application = OriginationState.FOUR_EYES
            }
            assertThat(isOpen()).describedAs("committed after read $moment").isTrue()
        }
    }

    private fun commitAfterRead(moment: Int, commit: () -> Unit) {
        reads = 0
        afterRead = { if (it == moment) commit() }
    }

    private fun applicationIn(state: OriginationState) = LoanApplication(
        partyId = party,
        requestedAmount = PRINCIPAL,
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        firstDueDate = LocalDate.parse("2026-07-01"),
        proposedBy = "alice",
        status = state,
        createdAt = NOW,
    )

    private fun loanIn(status: LoanStatus) = Loan(
        id = LoanId.random(),
        applicationId = LoanApplicationId.random(),
        partyId = party,
        principal = PRINCIPAL,
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        method = AmortizationMethod.ANNUITY,
        firstDueDate = LocalDate.parse("2026-07-01"),
        status = status,
        disbursedAt = NOW,
        createdAt = NOW,
    )

    private companion object {
        val PRINCIPAL = Money.of("12000.00", "EUR")
        val NOW: OffsetDateTime = OffsetDateTime.parse("2026-06-01T09:00:00Z")
    }
}
