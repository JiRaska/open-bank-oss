// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain

import com.openbank.lending.domain.model.AccrualOutcome
import com.openbank.lending.domain.model.CatalogLoanSnapshot
import com.openbank.lending.domain.model.Collateral
import com.openbank.lending.domain.model.CollateralDecisionRequest
import com.openbank.lending.domain.model.CollateralType
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanApplicationRequest
import com.openbank.lending.domain.model.LoanProvisioningRecord
import com.openbank.lending.domain.model.LoanRateIndex
import com.openbank.lending.domain.model.LoanRateTerms
import com.openbank.lending.domain.model.LoanRateType
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.ProvisioningRunOutcome
import com.openbank.lending.domain.model.ProvisioningSnapshot
import com.openbank.lending.domain.model.RescheduleRequest
import com.openbank.lending.domain.model.WriteOffRequest
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.DelinquencyBucket
import com.openbank.libs.lending.EclHorizon
import com.openbank.libs.lending.Ifrs9Stage
import com.openbank.libs.lending.origination.CreditProductKind
import com.openbank.libs.lending.origination.OriginationState
import com.openbank.libs.market.PassportMode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class LendingModelStateEvidenceTest {
    private val partyId = UUID.fromString("00000000-0000-0000-0000-000000001201")
    private val applicationId = LoanApplicationId(UUID.fromString("00000000-0000-0000-0000-000000001202"))
    private val loanId = LoanId(UUID.fromString("00000000-0000-0000-0000-000000001203"))
    private val now = OffsetDateTime.parse("2026-11-30T10:15:00Z")
    private val firstDue = LocalDate.parse("2027-01-15")
    private val principal = Money.of("250000.00", "CZK")
    private val floating = LoanRateTerms(
        rateType = LoanRateType.FLOATING,
        rateIndex = LoanRateIndex.PRIBOR_3M,
        spread = BigDecimal("0.025"),
        resetFrequencyMonths = 3,
        nextResetDate = firstDue,
    )

    @Test
    fun `application intake and aggregate retain affordability and passport evidence`() {
        val request = LoanApplicationRequest(
            partyId = partyId,
            requestedAmount = principal,
            nominalAnnualRate = BigDecimal("0.0799"),
            rateTerms = floating,
            termPeriods = 84,
            firstDueDate = firstDue,
            jurisdiction = "CZ",
            productType = "CONSUMER_LOAN",
            verifiedIncomeMonthly = Money.of("70000.00", "CZK"),
            existingDebtServiceMonthly = Money.of("5000.00", "CZK"),
            existingDebtOutstanding = Money.of("120000.00", "CZK"),
            ageYears = 42,
            residency = "CZ_RESIDENT",
            employmentTenureMonths = 18,
            passportGrantId = UUID.fromString("00000000-0000-0000-0000-000000001204"),
            passportMode = PassportMode.FOS,
        )
        val application = LoanApplication(
            id = applicationId,
            partyId = request.partyId,
            requestedAmount = request.requestedAmount,
            nominalAnnualRate = request.nominalAnnualRate,
            rateTerms = request.rateTerms,
            termPeriods = request.termPeriods,
            firstDueDate = request.firstDueDate,
            status = OriginationState.FOUR_EYES,
            proposedBy = "officer-11",
            createdAt = now.minusDays(1),
            verifiedIncomeMonthly = request.verifiedIncomeMonthly,
            existingDebtServiceMonthly = request.existingDebtServiceMonthly,
            existingDebtOutstanding = request.existingDebtOutstanding,
            ageYears = request.ageYears,
            residency = request.residency,
            employmentTenureMonths = request.employmentTenureMonths,
            productKind = CreditProductKind.UNSECURED,
        )

        assertThat(request.productType).isEqualTo("CONSUMER_LOAN")
        assertThat(request.verifiedIncomeMonthly).isEqualTo(Money.of("70000.00", "CZK"))
        assertThat(request.existingDebtServiceMonthly).isEqualTo(Money.of("5000.00", "CZK"))
        assertThat(request.existingDebtOutstanding).isEqualTo(Money.of("120000.00", "CZK"))
        assertThat(request.ageYears).isEqualTo(42)
        assertThat(request.residency).isEqualTo("CZ_RESIDENT")
        assertThat(request.employmentTenureMonths).isEqualTo(18)
        assertThat(request.passportGrantId).isEqualTo(UUID.fromString("00000000-0000-0000-0000-000000001204"))
        assertThat(request.passportMode).isEqualTo(PassportMode.FOS)
        assertThat(application.employmentTenureMonths).isEqualTo(18)
        assertThat(application.rateTerms).isEqualTo(floating)
        assertThat(application.status).isEqualTo(OriginationState.FOUR_EYES)
    }

    @Test
    fun `servicing records retain termination collateral and posting evidence`() {
        val loan = Loan(
            id = loanId,
            applicationId = applicationId,
            partyId = partyId,
            principal = principal,
            nominalAnnualRate = BigDecimal("0.0799"),
            rateTerms = floating,
            termPeriods = 84,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            status = LoanStatus.CLOSED,
            disbursedAt = now.minusYears(1),
            createdAt = now.minusYears(1),
            terminatedBy = "officer-12",
            terminatedAt = now,
        )
        val collateral = Collateral(
            loanId = loanId,
            type = CollateralType.REAL_ESTATE,
            description = "apartment",
            marketValue = Money.of("4000000.00", "CZK"),
            haircut = BigDecimal("0.20"),
            valuedAt = now.minusDays(2),
            registeredBy = "officer-11",
            decidedBy = "officer-12",
            decidedAt = now.minusDays(1),
            createdAt = now.minusDays(3),
            releasedAt = now,
        )
        val accrual = AccrualOutcome(now.toLocalDate(), installmentsAccrued = 7, journalsPosted = 6, truncated = true)

        assertThat(loan.terminatedAt).isEqualTo(now)
        assertThat(loan.terminatedBy).isEqualTo("officer-12")
        assertThat(collateral.decidedAt).isEqualTo(now.minusDays(1))
        assertThat(collateral.releasedAt).isEqualTo(now)
        assertThat(accrual.journalsPosted).isEqualTo(6)
        assertThat(accrual.installmentsAccrued).isEqualTo(7)
        assertThat(accrual.truncated).isTrue()
    }

    @Test
    fun `provisioning evidence retains arrears model version and batch counters`() {
        val snapshot = ProvisioningSnapshot(
            loanId = loanId,
            asOf = now.toLocalDate(),
            outstandingBalance = principal,
            daysPastDue = 47,
            bucket = DelinquencyBucket.DPD_31_60,
            stage = Ifrs9Stage.STAGE_2,
            horizon = EclHorizon.LIFETIME,
            expectedCreditLoss = Money.of("12000.00", "CZK"),
            modelVersion = "cz-ifrs9-2026.11",
        )
        val record = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-11",
            asOf = snapshot.asOf,
            outstandingBalance = principal,
            daysPastDue = 47,
            bucket = snapshot.bucket,
            stage = snapshot.stage,
            expectedCreditLoss = snapshot.expectedCreditLoss,
            createdAt = now,
            modelVersion = snapshot.modelVersion,
        )
        val outcome = ProvisioningRunOutcome("2026-11", loansAssessed = 17, journalsQueued = 13)

        assertThat(snapshot.modelVersion).isEqualTo("cz-ifrs9-2026.11")
        assertThat(record.daysPastDue).isEqualTo(47)
        assertThat(record.modelVersion).isEqualTo("cz-ifrs9-2026.11")
        assertThat(outcome.period).isEqualTo("2026-11")
        assertThat(outcome.loansAssessed).isEqualTo(17)
        assertThat(outcome.journalsQueued).isEqualTo(13)
    }

    @Test
    fun `catalog and servicing requests retain their complete audit fields`() {
        val catalog = CatalogLoanSnapshot(
            offeringId = UUID.fromString("00000000-0000-0000-0000-000000001205"),
            revisionId = UUID.fromString("00000000-0000-0000-0000-000000001206"),
            contentHash = "b".repeat(64),
            schemaVersion = 4,
        )
        val collateralDecision = CollateralDecisionRequest(approve = false, reason = "valuation is stale")
        val writeOff = WriteOffRequest(writtenOffBy = "officer-20", reason = "uncollectible after recovery")
        val reschedule = RescheduleRequest(
            newNominalAnnualRate = BigDecimal("0.0699"),
            newTermPeriods = 96,
            newFirstDueDate = firstDue,
            principalForgiveness = Money.of("10000.00", "CZK"),
            reason = "documented hardship",
        )

        assertThat(catalog.contentHash).isEqualTo("b".repeat(64))
        assertThat(catalog.schemaVersion).isEqualTo(4)
        assertThat(collateralDecision.reason).isEqualTo("valuation is stale")
        assertThat(writeOff.writtenOffBy).isEqualTo("officer-20")
        assertThat(writeOff.reason).isEqualTo("uncollectible after recovery")
        assertThat(reschedule.reason).isEqualTo("documented hardship")
    }
}
