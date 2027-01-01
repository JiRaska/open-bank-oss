// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.domain.report

import com.openbank.anacredit.Fixtures
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.InstrumentType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanExposureGap
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** How a captured loan book enters the return (#9890). */
class LoanReturnTest {
    private val date = LocalDate.parse("2026-11-30")

    private fun loan(
        debtorType: CounterpartyType? = CounterpartyType.LEGAL_ENTITY,
        outstanding: String = "750000.00",
        eur: String? = "30000.00",
        defaulted: Boolean? = false,
        debtorId: UUID = UUID.randomUUID(),
    ) = LoanExposure(
        loanId = UUID.randomUUID(),
        debtorId = debtorId,
        currency = "CZK",
        onLoanBook = true,
        outstandingPrincipal = BigDecimal(outstanding),
        arrearsAmount = BigDecimal("1250.50"),
        debtorType = debtorType,
        commitmentEur = eur?.let(::BigDecimal),
        defaulted = defaulted,
        disbursedOn = LocalDate.parse("2025-03-01"),
    )

    private fun capture(vararg loans: LoanExposure, bookCount: Int = loans.size) = LoanExposureCapture(
        UUID.randomUUID(),
        date,
        OffsetDateTime.parse("2026-12-01T08:30:00Z"),
        bookCount,
        loans.toList(),
    )

    @Test
    fun `a loan and an overdraft are reported side by side`() {
        val loan = loan(defaulted = true)
        val result = AnaCreditReturnBuilder.build(listOf(Fixtures.exposure()), capture(loan), date)

        assertThat(result.records.map { it.instrumentType })
            .containsExactlyInAnyOrder(InstrumentType.OVERDRAFT, InstrumentType.LOAN)
        val record = result.records.single { it.instrumentType == InstrumentType.LOAN }
        assertThat(record.instrumentId).isEqualTo(loan.loanId.toString())
        assertThat(record.outstandingNominalAmount).isEqualByComparingTo("750000.00")
        assertThat(record.offBalanceSheetAmount).isEqualByComparingTo("0")
        assertThat(record.arrearsAmount).isEqualByComparingTo("1250.50")
        assertThat(record.defaultStatus).isEqualTo("DEFAULT")
        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.COMPLETE)
    }

    @Test
    fun `a loan and an overdraft of one debtor reach the threshold together`() {
        val debtor = UUID.randomUUID()
        val overdraft = Fixtures.exposure(debtorId = debtor.toString(), committedAmountEur = BigDecimal("10000.00"))
        val loan = loan(debtorId = debtor, eur = "15000.00")

        assertThat(AnaCreditReturnBuilder.build(listOf(overdraft), capture(loan), date).records).hasSize(2)
        val belowTogether = loan.copy(commitmentEur = BigDecimal("14999.99"))
        assertThat(AnaCreditReturnBuilder.build(listOf(overdraft), capture(belowTogether), date).records).isEmpty()
    }

    @Test
    fun `a loan without a needed value is unresolved, not reported and not excluded`() {
        val noType = loan(debtorType = null)
        val noValues = loan(eur = null, defaulted = null)
        val result = AnaCreditReturnBuilder.build(emptyList(), capture(noType, noValues), date)

        assertThat(result.records).isEmpty()
        assertThat(result.exclusions).isEmpty()
        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.INCOMPLETE)
        assertThat(result.loanCoverage.unresolved.associate { it.instrumentId to it.gaps }).isEqualTo(
            mapOf(
                noType.loanId.toString() to setOf(LoanExposureGap.DEBTOR_TYPE),
                noValues.loanId.toString() to setOf(LoanExposureGap.COMMITMENT_EUR, LoanExposureGap.DEFAULT_STATUS),
            ),
        )
    }

    @Test
    fun `an unresolved loan with a known commitment still counts towards the threshold`() {
        val debtor = UUID.randomUUID()
        val overdraft = Fixtures.exposure(debtorId = debtor.toString(), committedAmountEur = BigDecimal("10000.00"))
        val loan = loan(debtorId = debtor, eur = "20000.00", defaulted = null)
        val result = AnaCreditReturnBuilder.build(listOf(overdraft), capture(loan), date)

        assertThat(result.records.single().instrumentId).isEqualTo(overdraft.instrumentId)
        assertThat(result.exclusions).isEmpty()
    }

    @Test
    fun `an unknown commitment leaves the debtor's other instruments undetermined, unless they reach it alone`() {
        val debtor = UUID.randomUUID()
        fun build(overdraftEur: String): AnaCreditReturn {
            val overdraft = Fixtures.exposure(
                debtorId = debtor.toString(),
                committedAmountEur = BigDecimal(overdraftEur),
            )
            return AnaCreditReturnBuilder.build(listOf(overdraft), capture(loan(debtorId = debtor, eur = null)), date)
        }

        val below = build("24999.99")
        assertThat(below.exclusions).isEmpty()
        assertThat(below.records).isEmpty()
        assertThat(below.loanCoverage.unresolved.map { it.gaps })
            .containsExactly(setOf(LoanExposureGap.COMMITMENT_EUR), setOf(LoanExposureGap.DEBTOR_COMMITMENT))
        assertThat(build("25000.00").records).hasSize(1)
    }

    @Test
    fun `a household loan is excluded and needs neither the rate nor the default status`() {
        val household = loan(debtorType = CounterpartyType.NATURAL_PERSON, eur = null, defaulted = null)
        val result = AnaCreditReturnBuilder.build(emptyList(), capture(household), date)

        assertThat(result.exclusions.single().reason).isEqualTo("HOUSEHOLD_OUT_OF_SCOPE")
        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.COMPLETE)
    }

    @Test
    fun `a loan repaid by the date has no exposure`() {
        val repaid = loan(outstanding = "0.00", eur = "0.00", defaulted = null)
        val result = AnaCreditReturnBuilder.build(emptyList(), capture(repaid), date)

        assertThat(result.exclusions.single().reason).isEqualTo("NO_EXPOSURE")
        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.COMPLETE)
    }

    @Test
    fun `fewer captured loans than the book held is incomplete`() {
        val result = AnaCreditReturnBuilder.build(emptyList(), capture(loan(), bookCount = 2), date)

        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.INCOMPLETE)
        assertThat(result.loanCoverage.loanBookCount).isEqualTo(2)
        assertThat(result.loanCoverage.loanExposureCount).isEqualTo(1)
    }

    @Test
    fun `a registered exposure of a captured loan is not counted twice`() {
        val loan = loan()
        val registered = Fixtures.exposure(instrumentId = loan.loanId.toString(), instrumentType = InstrumentType.LOAN)
        val result = AnaCreditReturnBuilder.build(listOf(registered), capture(loan), date)

        assertThat(result.records.single().outstandingNominalAmount).isEqualByComparingTo("750000.00")
    }

    @Test
    fun `without a capture the return says so`() {
        val result = AnaCreditReturnBuilder.build(listOf(Fixtures.exposure()), null, date)

        assertThat(result.records).hasSize(1)
        assertThat(result.loanCoverage.status).isEqualTo(LoanCoverageStatus.NOT_CAPTURED)
    }
}
