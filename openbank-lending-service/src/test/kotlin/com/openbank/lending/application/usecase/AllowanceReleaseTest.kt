// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanProvisioningRecord
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.DelinquencyBucket
import com.openbank.libs.lending.Ifrs9Stage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class AllowanceReleaseTest {

    @Test
    fun `a release just after midnight in Prague is dated by the bank's day, not the UTC one`() {
        val loan = Loan(
            id = LoanId.random(),
            applicationId = LoanApplicationId.random(),
            partyId = UUID.randomUUID(),
            principal = Money.of("1000.00", "CZK"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = LocalDate.of(2026, 7, 1),
            status = LoanStatus.CLOSED,
            disbursedAt = ASSESSED_AT,
            createdAt = ASSESSED_AT,
        )
        val assessment = LoanProvisioningRecord(
            loanId = loan.id,
            period = "2026-06-30",
            asOf = LocalDate.of(2026, 6, 30),
            outstandingBalance = loan.principal,
            daysPastDue = 0,
            bucket = DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = Money.of("60.00", "CZK"),
            createdAt = ASSESSED_AT,
            modelVersion = "calibrated-v1",
        )
        val provisioning = mockk<ProvisioningRepository> {
            every { findLatestByLoan(loan.id) } returns Uni.createFrom().item(assessment)
        }
        val message = slot<LendingOutboxMessage>()
        val events = mockk<LoanEventEmitter> {
            every { emit(capture(message)) } returns Uni.createFrom().item(Unit)
        }
        val clock = Clock.fixed(Instant.parse("2026-06-30T22:30:00Z"), ZoneOffset.UTC)

        provisioning.releaseAllowance(loan, events, clock).await().indefinitely()

        val command = ObjectMapper().readTree(message.captured.payload)
        assertThat(command["accountingDate"].asText()).isEqualTo("2026-07-01")
        assertThat(command["amount"].decimalValue()).isEqualByComparingTo("-60.00")
    }

    private companion object {
        val ASSESSED_AT: OffsetDateTime = OffsetDateTime.parse("2026-06-30T05:00:00Z")
    }
}
