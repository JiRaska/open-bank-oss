// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AmlCasePort
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.OpenAmlCaseCommand
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole.CREDITOR
import com.openbank.libs.fincrime.ScreeningRole.DEBTOR
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** The screening activity on a transfer between two customers, by completeness of the match list. */
class IncompleteScreeningActivityTest {
    private val repository: DomesticPaymentRepository = mockk()
    private val screeningPort: SanctionsScreeningPort = mockk()
    private val amlCasePort: AmlCasePort = mockk()

    private val activities = object : DomesticPaymentActivitiesImpl(
        paymentRepository = repository,
        bookingWrites = mockk(),
        eventPublisher = mockk(),
        screeningPort = screeningPort,
        amlCasePort = amlCasePort,
        fraudScoringPort = mockk(),
        schemeGatewayPort = mockk(),
        settlementPort = mockk(),
        accountLookupPort = mockk(),
        customerNotificationPort = mockk(),
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = false,
        fraudEnforcementMetrics = mockk(relaxed = true),
        fraudEnforcementEnabled = false,
        debtorStanding = debtorStandingCheck(),
        noticeRetry = mockk(relaxed = true),
        paymentLimits = noPaymentLimits(),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    @Test
    fun `an incomplete match list holds a transfer between two customers and opens a case`() {
        val payment = payment()
        coEvery { repository.findById(payment.id) } returns payment
        coEvery { screeningPort.screen(payment.debtorName, DEBTOR, any()) } returns
            ScreenedName(ScreeningResult(payment.debtorName, DEBTOR, ScreeningMatchStatus.CLEAR, 0.0, null), false)
        coEvery { screeningPort.screen(payment.creditorName, CREDITOR, any()) } returns
            ScreenedName(
                ScreeningResult(payment.creditorName, CREDITOR, ScreeningMatchStatus.POTENTIAL_HIT, 0.5, "Entry 1"),
                truncated = true,
            )
        val captured = slot<OpenAmlCaseCommand>()
        coJustRun { amlCasePort.openCase(capture(captured)) }

        assertThat(activities.screenPayment(payment.id)).isEqualTo(ScreeningDecision.REVIEW)
        assertThat(captured.captured.riskLevel).isEqualTo(AmlCaseSeverity.HIGH)
        assertThat(captured.captured.alertDetail).endsWith("; match list incomplete")
    }

    @Test
    fun `a potential match on a complete list does not hold a transfer between two customers`() {
        val payment = payment()
        coEvery { repository.findById(payment.id) } returns payment
        coEvery { screeningPort.screen(any(), any(), any()) } answers {
            ScreenedName(ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.POTENTIAL_HIT, 0.5, "E"), false)
        }

        assertThat(activities.screenPayment(payment.id)).isEqualTo(ScreeningDecision.CLEAR)
        coVerify(exactly = 0) { amlCasePort.openCase(any()) }
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-incomplete",
        status = DomesticPaymentStatus.RECEIVED,
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice Example",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Brno Utility",
        amount = Money.of(BigDecimal("1500.00"), "CZK"),
        variableSymbol = "2026001",
        specificSymbol = null,
        constantSymbol = "0308",
        messageForPayee = "Utility bill",
        priority = DomesticPaymentPriority.URGENT,
        transferScope = DomesticTransferScope.INTERNAL_CLIENT,
        technicalAccountCode = null,
        statementLabel = "Monthly settlement",
        endToEndId = "DOMU123",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )
}
