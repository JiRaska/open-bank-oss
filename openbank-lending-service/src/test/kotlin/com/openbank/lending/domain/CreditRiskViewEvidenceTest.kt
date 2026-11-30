// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain

import com.openbank.lending.domain.model.AffordabilityRatios
import com.openbank.lending.domain.model.ApplicationStateSummary
import com.openbank.lending.domain.model.CreditDecisionView
import com.openbank.lending.domain.model.CreditPolicyView
import com.openbank.lending.domain.model.CreditPortfolioSummary
import com.openbank.lending.domain.model.DecisionEvidenceCodec
import com.openbank.lending.domain.model.DecisionOutcomeSummary
import com.openbank.lending.domain.model.DecisionReasonView
import com.openbank.lending.domain.model.LoanRiskAssessmentView
import com.openbank.lending.domain.model.LoanRiskView
import com.openbank.lending.domain.model.LoanStateSummary
import com.openbank.lending.domain.model.MoneyTotal
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class CreditRiskViewEvidenceTest {
    private val applicationId = UUID.fromString("00000000-0000-0000-0000-000000001001")
    private val partyId = UUID.fromString("00000000-0000-0000-0000-000000001002")
    private val loanId = UUID.fromString("00000000-0000-0000-0000-000000001003")
    private val createdAt = OffsetDateTime.parse("2026-11-01T08:30:00Z")
    private val decidedAt = OffsetDateTime.parse("2026-11-02T09:45:00Z")
    private val asOf = LocalDate.parse("2026-11-30")

    @Test
    fun `decision view retains every pinned engine and human evidence field`() {
        val view = CreditDecisionView(
            applicationId = applicationId,
            partyId = partyId,
            status = "DECLINED",
            createdAt = createdAt,
            requestedAmount = BigDecimal("250000.00"),
            currency = "CZK",
            termPeriods = 84,
            nominalAnnualRate = BigDecimal("0.0899"),
            jurisdiction = "CZ",
            productType = "CONSUMER_LOAN",
            productKind = "UNSECURED",
            packVersion = 7,
            engineOutcome = "DECLINE",
            priceBand = "HIGH",
            reasons = listOf(DecisionReasonView("AFFORDABILITY_FAILED", "dsti-rule")),
            matchedRuleIds = listOf("dsti-rule"),
            policyVersions = mapOf("AFFORDABILITY" to 3),
            inputSnapshotHash = "a".repeat(64),
            decidedEngineAt = decidedAt,
            affordability = AffordabilityRatios(
                BigDecimal("0.46"),
                BigDecimal("3.20"),
                BigDecimal("0.51"),
            ),
            verifiedIncomeMonthly = BigDecimal("70000.00"),
            existingDebtServiceMonthly = BigDecimal("5000.00"),
            ageYears = 42,
            residency = "CZ_RESIDENT",
            employmentTenureMonths = 18,
            humanDecidedBy = "officer-17",
            humanDecisionReason = "evidence reviewed",
            humanDecidedAt = decidedAt.plusHours(2),
        )

        assertThat(view.applicationId).isEqualTo(applicationId)
        assertThat(view.partyId).isEqualTo(partyId)
        assertThat(view.status).isEqualTo("DECLINED")
        assertThat(view.currency).isEqualTo("CZK")
        assertThat(view.termPeriods).isEqualTo(84)
        assertThat(view.jurisdiction).isEqualTo("CZ")
        assertThat(view.productType).isEqualTo("CONSUMER_LOAN")
        assertThat(view.productKind).isEqualTo("UNSECURED")
        assertThat(view.packVersion).isEqualTo(7)
        assertThat(view.reasons).containsExactly(DecisionReasonView("AFFORDABILITY_FAILED", "dsti-rule"))
        assertThat(view.policyVersions).containsExactlyEntriesOf(mapOf("AFFORDABILITY" to 3))
        assertThat(view.inputSnapshotHash).isEqualTo("a".repeat(64))
        assertThat(view.decidedEngineAt).isEqualTo(decidedAt)
        assertThat(view.verifiedIncomeMonthly).isEqualByComparingTo("70000.00")
        assertThat(view.existingDebtServiceMonthly).isEqualByComparingTo("5000.00")
        assertThat(view.ageYears).isEqualTo(42)
        assertThat(view.residency).isEqualTo("CZ_RESIDENT")
        assertThat(view.employmentTenureMonths).isEqualTo(18)
        assertThat(view.humanDecidedBy).isEqualTo("officer-17")
        assertThat(view.humanDecisionReason).isEqualTo("evidence reviewed")
        assertThat(view.humanDecidedAt).isEqualTo(decidedAt.plusHours(2))
    }

    @Test
    fun `risk views retain arrears model provenance and portfolio counters`() {
        val assessment = LoanRiskAssessmentView(
            period = "2026-11",
            asOf = asOf,
            outstandingBalance = BigDecimal("180000.00"),
            daysPastDue = 47,
            bucket = "DPD_31_60",
            stage = "STAGE_2",
            expectedCreditLoss = BigDecimal("7200.00"),
            modelVersion = "cz-ifrs9-2026.11",
        )
        val loan = LoanRiskView(
            loanId = loanId,
            applicationId = applicationId,
            partyId = partyId,
            status = "DELINQUENT",
            principal = BigDecimal("250000.00"),
            currency = "CZK",
            nominalAnnualRate = BigDecimal("0.0899"),
            termPeriods = 84,
            disbursedAt = createdAt,
            assessment = assessment,
        )
        val portfolio = CreditPortfolioSummary(
            currency = "CZK",
            asOf = asOf,
            loans = 12,
            unassessed = 2,
            stale = 3,
            demonstration = 4,
            pending = 5,
            outstanding = BigDecimal("1000000.00"),
            ecl = BigDecimal("40000.00"),
            stage23Outstanding = BigDecimal("200000.00"),
            over90Outstanding = BigDecimal("30000.00"),
        )

        assertThat(assessment.period).isEqualTo("2026-11")
        assertThat(assessment.daysPastDue).isEqualTo(47)
        assertThat(loan.status).isEqualTo("DELINQUENT")
        assertThat(loan.currency).isEqualTo("CZK")
        assertThat(loan.termPeriods).isEqualTo(84)
        assertThat(loan.assessment).isSameAs(assessment)
        assertThat(portfolio.currency).isEqualTo("CZK")
        assertThat(portfolio.loans).isEqualTo(12)
        assertThat(portfolio.unassessed).isEqualTo(2)
        assertThat(portfolio.stale).isEqualTo(3)
        assertThat(portfolio.demonstration).isEqualTo(4)
        assertThat(portfolio.pending).isEqualTo(5)
    }

    @Test
    fun `backoffice summaries retain uncapped counts and per-currency totals`() {
        val requested = MoneyTotal("CZK", BigDecimal("750000.00"))
        val principal = MoneyTotal("EUR", BigDecimal("125000.00"))
        val applications = ApplicationStateSummary("FOUR_EYES", 9, createdAt, listOf(requested))
        val loans = LoanStateSummary("ACTIVE", 11, listOf(principal))
        val decisions = DecisionOutcomeSummary("REFER", "STANDARD", 13)
        val policy = CreditPolicyView(asOf, "STARTER_CODE", codeSeeded = false, tables = emptyList())

        assertThat(applications.status).isEqualTo("FOUR_EYES")
        assertThat(applications.count).isEqualTo(9)
        assertThat(applications.oldestCreatedAt).isEqualTo(createdAt)
        assertThat(applications.requested).containsExactly(requested)
        assertThat(loans.status).isEqualTo("ACTIVE")
        assertThat(loans.count).isEqualTo(11)
        assertThat(loans.principal).containsExactly(principal)
        assertThat(decisions.engineOutcome).isEqualTo("REFER")
        assertThat(decisions.priceBand).isEqualTo("STANDARD")
        assertThat(decisions.count).isEqualTo(13)
        assertThat(requested.currency).isEqualTo("CZK")
        assertThat(policy.codeSeeded).isFalse()
    }

    @Test
    fun `evidence codec distinguishes an empty reason code and a blank rule`() {
        val reason = DecisionReasonView("CODE", "rule-id")
        assertThat(reason.code).isEqualTo("CODE")
        assertThat(reason.ruleId).isEqualTo("rule-id")
        assertThat(DecisionEvidenceCodec.reasons(":rule-with-empty-code,CODE: "))
            .containsExactly(
                DecisionReasonView("", "rule-with-empty-code"),
                DecisionReasonView("CODE", null),
            )
        assertThat(DecisionEvidenceCodec.policyVersions("AFFORDABILITY=7"))
            .containsExactlyEntriesOf(mapOf("AFFORDABILITY" to 7))
    }
}
