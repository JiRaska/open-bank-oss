// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.incentive

import com.openbank.pension.domain.contribution.Contribution
import com.openbank.pension.domain.contribution.ContributionChannel
import com.openbank.pension.domain.contribution.ContributionSource
import com.openbank.pension.domain.model.PayoutForm
import com.openbank.pension.domain.model.ProductLine
import com.openbank.pension.domain.pack.ClaimChannel
import com.openbank.pension.domain.pack.ClawbackMode
import com.openbank.pension.domain.pack.ClawbackRule
import com.openbank.pension.domain.pack.Eligibility
import com.openbank.pension.domain.pack.IncentiveBand
import com.openbank.pension.domain.pack.IncentivePeriod
import com.openbank.pension.domain.pack.IncentiveRule
import com.openbank.pension.domain.pack.IncentiveType
import com.openbank.pension.domain.pack.JurisdictionPack
import com.openbank.pension.domain.pack.LegalReview
import com.openbank.pension.domain.pack.LegalReviewStatus
import com.openbank.pension.domain.pack.PayoutConditions
import com.openbank.pension.domain.pack.ProviderType
import com.openbank.pension.domain.pack.ResidencyRule
import com.openbank.pension.domain.pack.TransferRules
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/**
 * The generic incentive engine against ACTUAL contributions (ADR-0334 §3, S3): only
 * participant money earns a state match, progressive bands and the per-period cap compose,
 * shared annual caps allocate deterministically in contract order, and clawback respects
 * the recapture window. The boundary amounts are the mutants' hunting ground — each is
 * asserted to the crown.
 */
class IncentiveEngineTest {

    private val contractId = UUID.randomUUID()
    private val employer = UUID.randomUUID()
    private val receivedAt = Instant.parse("2026-11-01T10:00:00Z")

    private fun contribution(
        amount: String,
        source: ContributionSource = ContributionSource.PARTICIPANT,
        date: LocalDate = LocalDate.parse("2026-05-15"),
        employerId: UUID? = if (source == ContributionSource.EMPLOYER) employer else null,
    ) = Contribution(
        id = UUID.randomUUID(), contractId = contractId, paymentId = UUID.randomUUID().toString(),
        source = source, channel = ContributionChannel.BANK_TRANSFER,
        amount = BigDecimal(amount), currency = "CZK", valueDate = date,
        employerPartyId = employerId, receivedAt = receivedAt,
    )

    private fun matching(
        id: String = "state-match",
        rate: String? = "0.2",
        min: String? = null,
        cap: String = "340",
        period: IncentivePeriod = IncentivePeriod.MONTH,
        channel: ClaimChannel = ClaimChannel.STATE_AGENCY_BATCH,
        bands: List<IncentiveBand>? = null,
        roundDownToUnit: BigDecimal? = null,
        clawback: ClawbackRule? = null,
    ) = IncentiveRule(
        id = id, type = IncentiveType.MATCHING, period = period,
        rate = rate?.let(::BigDecimal), minContribution = min?.let(::BigDecimal),
        amountCap = BigDecimal(cap), claimChannel = channel, bands = bands,
        roundDownToUnit = roundDownToUnit, clawback = clawback,
    )

    private fun pack(incentives: List<IncentiveRule>) = JurisdictionPack(
        jurisdiction = "CZ", productLine = ProductLine.DPS, version = 1,
        effectiveFrom = LocalDate.parse("2026-01-01"), currency = "CZK",
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        eligibility = Eligibility(minAge = 18, residency = ResidencyRule(required = false)),
        permittedProviderTypes = setOf(ProviderType.PENSION_COMPANY),
        incentives = incentives,
        payout = PayoutConditions(
            minAge = 60,
            minDurationMonths = 120,
            allowedForms = setOf(PayoutForm.ANNUITY),
            earlyWithdrawalAllowed = false,
        ),
        transfer = TransferRules(allowed = true),
    )

    @Test
    fun `period start snaps to month, quarter and year boundaries`() {
        val may = YearMonth.of(2026, 5)
        assertThat(IncentiveEngine.periodStart(may, IncentivePeriod.MONTH)).isEqualTo(may)
        assertThat(IncentiveEngine.periodStart(may, IncentivePeriod.QUARTER)).isEqualTo(YearMonth.of(2026, 4))
        assertThat(IncentiveEngine.periodStart(YearMonth.of(2026, 1), IncentivePeriod.QUARTER))
            .isEqualTo(YearMonth.of(2026, 1))
        assertThat(IncentiveEngine.periodStart(YearMonth.of(2026, 12), IncentivePeriod.QUARTER))
            .isEqualTo(YearMonth.of(2026, 10))
        assertThat(IncentiveEngine.periodStart(may, IncentivePeriod.YEAR)).isEqualTo(YearMonth.of(2026, 1))
    }

    @Test
    fun `only participant money earns the match`() {
        val contributions = listOf(
            contribution("1000"),
            contribution("2000", ContributionSource.EMPLOYER),
            contribution("3000", ContributionSource.STATE),
            contribution("4000", ContributionSource.TRANSFER_IN),
        )
        // 20% of the participant's 1000 only.
        assertThat(IncentiveEngine.periodAmount(matching(), contributions)).isEqualByComparingTo("200.00")
    }

    @Test
    fun `zero and below-minimum contributions earn nothing`() {
        assertThat(IncentiveEngine.periodAmount(matching(), emptyList())).isEqualByComparingTo("0.00")
        assertThat(IncentiveEngine.periodAmount(matching(min = "1000"), listOf(contribution("999"))))
            .isEqualByComparingTo("0.00")
        assertThat(IncentiveEngine.periodAmount(matching(min = "1000"), listOf(contribution("1000"))))
            .isEqualByComparingTo("200.00")
    }

    @Test
    fun `the match is capped per period and rounded down to the rule unit`() {
        assertThat(IncentiveEngine.periodAmount(matching(), listOf(contribution("5000"))))
            .isEqualByComparingTo("340.00")
        // 0.2 * 1033 = 206.60, rounded down to whole crowns, not to the cap.
        assertThat(
            IncentiveEngine.periodAmount(
                matching(roundDownToUnit = BigDecimal.ONE),
                listOf(contribution("1033")),
            ),
        ).isEqualByComparingTo("206.00")
    }

    @Test
    fun `a non-periodic rule cannot be scored as a period amount`() {
        val taxRule = IncentiveRule(id = "tax", type = IncentiveType.TAX_RELIEF, annualCap = BigDecimal("12000"))
        assertThatThrownBy { IncentiveEngine.periodAmount(taxRule, listOf(contribution("1000"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("not a periodic incentive")
    }

    @Test
    fun `progressive bands match each portion at its own rate`() {
        val bands = listOf(
            IncentiveBand(BigDecimal.ZERO, BigDecimal("1000"), BigDecimal("0.2")),
            IncentiveBand(BigDecimal("1000"), BigDecimal("2000"), BigDecimal("0.1")),
            IncentiveBand(BigDecimal("2000"), null, BigDecimal("0.05")),
        )
        val rule = matching(rate = null, cap = "10000", bands = bands)
        // 1000*0.2 + 500*0.1 = 250; the open band is untouched.
        assertThat(IncentiveEngine.periodAmount(rule, listOf(contribution("1500"))))
            .isEqualByComparingTo("250.00")
        // All three bands: 200 + 100 + 500*0.05 = 325.
        assertThat(IncentiveEngine.periodAmount(rule, listOf(contribution("2500"))))
            .isEqualByComparingTo("325.00")
    }

    @Test
    fun `bands are validated against overlap, gaps downward and empty lists`() {
        val band = IncentiveBand(BigDecimal.ZERO, BigDecimal("1000"), BigDecimal("0.2"))
        assertThatThrownBy { IncentiveBand.validate("r", emptyList()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val overlapping = IncentiveBand(BigDecimal("900"), BigDecimal("2000"), BigDecimal("0.1"))
        assertThatThrownBy { IncentiveBand.validate("r", listOf(band, overlapping)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("not overlap")
        val openNotLast = IncentiveBand(BigDecimal("1000"), null, BigDecimal("0.1"))
        assertThatThrownBy { IncentiveBand.validate("r", listOf(openNotLast, band)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        IncentiveBand.validate("r", listOf(band, openNotLast))
        assertThatThrownBy { IncentiveBand(BigDecimal("-1"), null, BigDecimal.ONE) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { IncentiveBand(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { IncentiveBand(BigDecimal.ZERO, null, BigDecimal("-0.1")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a rule needs its type's fields and non-negative amounts`() {
        assertThatThrownBy { matching(rate = null) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("rate")
        assertThatThrownBy { IncentiveRule("f", IncentiveType.FLAT) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("flatAmount")
        assertThatThrownBy { IncentiveRule("t", IncentiveType.TAX_RELIEF) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("annualCap")
        assertThatThrownBy { IncentiveRule("e", IncentiveType.EMPLOYER_EXEMPTION) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { matching(rate = "-0.1") }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("negative")
        assertThatThrownBy { matching(roundDownToUnit = BigDecimal.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { matching(id = " ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { matching(clawback = ClawbackRule(ClawbackMode.RECAPTURE_YEARS)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `claimable rules are the state-agency periodic ones`() {
        val rules = listOf(
            matching(),
            matching(id = "payroll-match", channel = ClaimChannel.PAYROLL),
            IncentiveRule(
                "flat",
                IncentiveType.FLAT,
                flatAmount = BigDecimal("100"),
                claimChannel = ClaimChannel.STATE_AGENCY_BATCH,
                period = IncentivePeriod.YEAR,
            ),
            IncentiveRule(
                "tax",
                IncentiveType.TAX_RELIEF,
                annualCap = BigDecimal("12000"),
                claimChannel = ClaimChannel.TAX_RETURN,
            ),
        )
        assertThat(IncentiveEngine.claimableRules(pack(rules)).map { it.id })
            .containsExactlyInAnyOrder("state-match", "flat")
    }

    @Test
    fun `claims are drafted per period, only for positive amounts`() {
        val pack = pack(listOf(matching(), matching(id = "annual", period = IncentivePeriod.YEAR)))
        val may = contribution("1000", date = LocalDate.parse("2026-05-15"))
        val june = contribution("1000", date = LocalDate.parse("2026-06-02"))
        val mayClaims = IncentiveEngine.claimsFor(pack, YearMonth.of(2026, 5), listOf(may, june))
        assertThat(mayClaims.map { it.incentiveId }).containsExactly("state-match")
        assertThat(mayClaims[0].amount).isEqualByComparingTo("200.00")
        assertThat(mayClaims[0].basis).isEqualByComparingTo("1000")
        assertThat(mayClaims[0].period).isEqualTo(YearMonth.of(2026, 5))
        // The annual rule claims the whole year in January's period; May drafts nothing for it.
        val january = IncentiveEngine.claimsFor(pack, YearMonth.of(2026, 1), listOf(may, june))
        assertThat(january.map { it.incentiveId }).containsExactly("annual")
        assertThat(january[0].amount).isEqualByComparingTo("340.00") // capped: 20% of 2000 = 400
        assertThat(january[0].basis).isEqualByComparingTo("2000")
        // A period with no contribution drafts nothing.
        assertThat(IncentiveEngine.claimsFor(pack, YearMonth.of(2026, 7), listOf(may, june))).isEmpty()
    }

    private fun taxRule(
        id: String = "tax-relief",
        cap: String = "12000",
        group: String? = "cz-shared",
        threshold: String = "24000",
        taxRate: String? = "0.15",
    ) = IncentiveRule(
        id = id,
        type = IncentiveType.TAX_RELIEF,
        threshold = BigDecimal(threshold),
        annualCap = BigDecimal(cap),
        sharedCapGroup = group,
        indicativeTaxRate = taxRate?.let(::BigDecimal),
    )

    private fun yearInput(
        id: UUID = UUID.randomUUID(),
        annual: String,
        rules: List<IncentiveRule> = listOf(taxRule()),
        employerMoney: List<Contribution> = emptyList(),
    ) = ContractYearInput(id, pack(rules), BigDecimal(annual), employerMoney)

    @Test
    fun `tax relief deducts only the part above the threshold, up to the cap`() {
        val allocation = IncentiveEngine.allocateTaxYear(listOf(yearInput(annual = "30000")), emptyMap())
            .values.single()
        assertThat(allocation.deductible).isEqualByComparingTo("6000.00")
        assertThat(allocation.indicativeSaving).isEqualByComparingTo("900.00") // 15% of 6000
        // Below the threshold nothing is deductible; the indicative saving is an explicit zero.
        val below = IncentiveEngine.allocateTaxYear(listOf(yearInput(annual = "24000")), emptyMap()).values.single()
        assertThat(below.deductible).isEqualByComparingTo("0.00")
        assertThat(below.indicativeSaving).isEqualByComparingTo("0.00")
        // A rule without an indicative rate never invents a saving.
        val noRate = IncentiveEngine.allocateTaxYear(
            listOf(yearInput(annual = "30000", rules = listOf(taxRule(taxRate = null)))),
            emptyMap(),
        ).values.single()
        assertThat(noRate.deductible).isEqualByComparingTo("6000.00")
        assertThat(noRate.indicativeSaving).isNull()
        // The cap binds on large contributions.
        val capped = IncentiveEngine.allocateTaxYear(listOf(yearInput(annual = "100000")), emptyMap()).values.single()
        assertThat(capped.deductible).isEqualByComparingTo("12000.00")
    }

    @Test
    fun `the shared cap is reduced by external usage and allocated in contract order`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val allocations = IncentiveEngine.allocateTaxYear(
            listOf(yearInput(id = first, annual = "30000"), yearInput(id = second, annual = "30000")),
            mapOf("cz-shared" to BigDecimal("9000")),
        )
        // Cap 12000, 9000 used elsewhere: 3000 remains, all of it to the first contract.
        assertThat(allocations[first]!!.deductible).isEqualByComparingTo("3000.00")
        assertThat(allocations[second]!!.deductible).isEqualByComparingTo("0.00")
        // The second contract sees the first one's consumption reported as used-elsewhere evidence.
        assertThat(allocations[first]!!.usedElsewhere["cz-shared"]).isEqualByComparingTo("9000.00")
        assertThat(allocations[second]!!.usedElsewhere["cz-shared"]).isEqualByComparingTo("12000.00")
        // A negative external declaration is clamped, never a cap increase.
        val clamped = IncentiveEngine.allocateTaxYear(
            listOf(yearInput(annual = "30000")),
            mapOf("cz-shared" to BigDecimal("-5000")),
        ).values.single()
        assertThat(clamped.deductible).isEqualByComparingTo("6000.00")
    }

    @Test
    fun `employer exemption is consumed first come first served and split per employer`() {
        val otherEmployer = UUID.randomUUID()
        val rule = IncentiveRule(
            id = "employer-exemption",
            type = IncentiveType.EMPLOYER_EXEMPTION,
            annualCap = BigDecimal("50000"),
            sharedCapGroup = "employer-shared",
        )
        val money = listOf(
            contribution("40000", ContributionSource.EMPLOYER, LocalDate.parse("2026-03-01")),
            contribution("20000", ContributionSource.EMPLOYER, LocalDate.parse("2026-01-01")),
            contribution(
                "1000",
                ContributionSource.EMPLOYER,
                LocalDate.parse("2026-06-01"),
                employerId = otherEmployer,
            ),
        )
        val allocation = IncentiveEngine.allocateTaxYear(
            listOf(yearInput(annual = "0", rules = listOf(rule), employerMoney = money)),
            emptyMap(),
        ).values.single()
        // Value-date order: 20000 (Jan) then 40000 (Mar) then 1000 (Jun, other employer).
        // Cap 50000: January exempt in full, March only 30000, June nothing.
        val byEmployer = allocation.employerExemptions.associateBy { it.employerPartyId }
        assertThat(byEmployer[employer]!!.contributed).isEqualByComparingTo("60000.00")
        assertThat(byEmployer[employer]!!.exempt).isEqualByComparingTo("50000.00")
        assertThat(byEmployer[employer]!!.taxable).isEqualByComparingTo("10000.00")
        assertThat(byEmployer[otherEmployer]!!.exempt).isEqualByComparingTo("0.00")
        assertThat(byEmployer[otherEmployer]!!.taxable).isEqualByComparingTo("1000.00")
        assertThat(allocation.deductible).isEqualByComparingTo("0.00")
    }

    private fun ledgerEntry(incentiveId: String, amount: String, kind: LedgerEntryKind, taxYear: Int) =
        IncentiveLedgerEntry(
            id = UUID.randomUUID(), contractId = contractId, incentiveId = incentiveId, claimId = null,
            kind = kind, amount = BigDecimal(amount), taxYear = taxYear,
            period = YearMonth.of(taxYear, 1), occurredAt = receivedAt,
        )

    @Test
    fun `return-all clawback returns the net ledger balance, never a negative one`() {
        val rule = matching(clawback = ClawbackRule(ClawbackMode.RETURN_ALL))
        val ledger = listOf(
            ledgerEntry("state-match", "2000", LedgerEntryKind.RECEIVED, 2025),
            ledgerEntry("state-match", "2000", LedgerEntryKind.RECEIVED, 2026),
            ledgerEntry("state-match", "500", LedgerEntryKind.RETURNED, 2026),
            ledgerEntry("other", "9000", LedgerEntryKind.RECEIVED, 2026),
        )
        val items = IncentiveEngine.clawback(pack(listOf(rule)), ledger, emptyMap(), 2026)
        assertThat(items).containsExactly(
            ClawbackItem("state-match", ClawbackKind.RETURN_TO_AGENCY, BigDecimal("3500.00"), setOf(2025, 2026)),
        )
        // A fully returned incentive claws back nothing.
        val settled = listOf(
            ledgerEntry("state-match", "2000", LedgerEntryKind.RECEIVED, 2025),
            ledgerEntry("state-match", "2000", LedgerEntryKind.RETURNED, 2025),
        )
        assertThat(IncentiveEngine.clawback(pack(listOf(rule)), settled, emptyMap(), 2026)).isEmpty()
    }

    @Test
    fun `recapture-years clawback windows only the recent years`() {
        val rule = matching(clawback = ClawbackRule(ClawbackMode.RECAPTURE_YEARS, 2))
        val ledger = listOf(
            ledgerEntry("state-match", "1000", LedgerEntryKind.RECEIVED, 2023),
            ledgerEntry("state-match", "1000", LedgerEntryKind.RECEIVED, 2025),
            ledgerEntry("state-match", "1000", LedgerEntryKind.RECEIVED, 2026),
        )
        val items = IncentiveEngine.clawback(pack(listOf(rule)), ledger, emptyMap(), 2026)
        // 2026 - 2 = 2024; only 2025 and 2026 fall inside.
        assertThat(items.single().amount).isEqualByComparingTo("2000.00")
        assertThat(items.single().taxYears).containsExactlyInAnyOrder(2025, 2026)
    }

    @Test
    fun `tax relief clawback recaptures positive deductions of the window only`() {
        val rule = taxRule().copy(clawback = ClawbackRule(ClawbackMode.RECAPTURE_YEARS, 3))
        val items = IncentiveEngine.clawback(
            pack(listOf(rule)),
            emptyList(),
            mapOf(2022 to BigDecimal("5000"), 2024 to BigDecimal("6000")),
            2026,
        )
        assertThat(items.single().kind).isEqualTo(ClawbackKind.TAX_RECAPTURE)
        assertThat(items.single().amount).isEqualByComparingTo("6000.00")
        assertThat(items.single().taxYears).containsExactly(2024)
        assertThat(IncentiveEngine.clawback(pack(listOf(rule)), emptyList(), mapOf(2022 to BigDecimal("5000")), 2026))
            .isEmpty()
        // An employer exemption is never clawed back.
        val employerRule = IncentiveRule(
            id = "employer-exemption",
            type = IncentiveType.EMPLOYER_EXEMPTION,
            annualCap = BigDecimal("50000"),
            clawback = ClawbackRule(ClawbackMode.RETURN_ALL),
        )
        assertThat(
            IncentiveEngine.clawback(
                pack(listOf(employerRule)),
                listOf(ledgerEntry("employer-exemption", "1000", LedgerEntryKind.RECEIVED, 2026)),
                emptyMap(),
                2026,
            ),
        ).isEmpty()
    }

    @Test
    fun `money rounds half even to two decimals`() {
        assertThat(IncentiveEngine.money(BigDecimal("1.005"))).isEqualByComparingTo("1.00")
        assertThat(IncentiveEngine.money(BigDecimal("1.015"))).isEqualByComparingTo("1.02")
        assertThat(IncentiveEngine.money(BigDecimal("2"))).isEqualByComparingTo("2.00")
    }
}
