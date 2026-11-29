// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.pack

import com.openbank.pension.domain.model.PayoutForm
import com.openbank.pension.domain.model.ProductLine
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Pure pack interpretation (ADR-0334 §3, ADR-0212 D2/D3): eligibility never guesses, the
 * registry resolves exactly one effective version per date and refuses a timeline with two
 * overlapping versions, and each incentive type's arithmetic is asserted on its boundaries
 * (below/at/above the minimum, the cap, and the shared-cap remainder).
 */
class PackEvaluatorTest {

    private val on = LocalDate.parse("2026-11-01")

    private fun pack(
        incentives: List<IncentiveRule> = emptyList(),
        eligibility: Eligibility = Eligibility(minAge = 18, residency = ResidencyRule(required = false)),
        version: Int = 1,
        effectiveFrom: LocalDate = LocalDate.parse("2026-01-01"),
        effectiveTo: LocalDate? = null,
    ) = JurisdictionPack(
        jurisdiction = "CZ", productLine = ProductLine.DPS, version = version,
        effectiveFrom = effectiveFrom, effectiveTo = effectiveTo, currency = "CZK",
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        eligibility = eligibility,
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

    private fun eligibility(
        pack: JurisdictionPack,
        birth: String,
        country: String? = "CZ",
        evidence: Set<String> = emptySet(),
        guardian: Boolean = false,
    ) = PackEvaluator.checkEligibility(pack, LocalDate.parse(birth), country, evidence, guardian, on)

    @Test
    fun `age below the minimum is refused unless a minor has a guardian and the pack allows it`() {
        val adultsOnly = pack(eligibility = Eligibility(minAge = 18, residency = ResidencyRule(required = false)))
        val minor = eligibility(adultsOnly, "2020-01-01")
        assertThat(minor.eligible).isFalse
        assertThat(minor.reasons.single()).contains("below the minimum 18")
        // A guardian helps only where the pack allows minors.
        assertThat(eligibility(adultsOnly, "2020-01-01", guardian = true).eligible).isFalse
        val minorsAllowed = pack(
            eligibility = Eligibility(
                minAge = 18,
                residency = ResidencyRule(required = false),
                minorsWithGuardian = true,
            ),
        )
        assertThat(eligibility(minorsAllowed, "2020-01-01", guardian = true).eligible).isTrue
        assertThat(eligibility(minorsAllowed, "2020-01-01", guardian = false).eligible).isFalse
        // The boundary itself is eligible: exactly 18 today.
        assertThat(eligibility(adultsOnly, "2008-11-01").eligible).isTrue
    }

    @Test
    fun `age above the maximum is refused, the boundary passes`() {
        val capped =
            pack(eligibility = Eligibility(minAge = 18, maxAge = 65, residency = ResidencyRule(required = false)))
        assertThat(eligibility(capped, "1960-01-01").eligible).isFalse
        assertThat(eligibility(capped, "1960-01-01").reasons.single()).contains("above the maximum 65")
        assertThat(eligibility(capped, "1961-11-01").eligible).isTrue // exactly 65
    }

    @Test
    fun `required residency accepts a listed country or listed alternative evidence`() {
        val residency = ResidencyRule(
            required = true,
            allowedCountries = setOf("CZ", "SK"),
            alternativeEvidence = setOf("health-insurance"),
        )
        val pack = pack(eligibility = Eligibility(minAge = 18, residency = residency))
        assertThat(eligibility(pack, "1990-01-01", country = "CZ").eligible).isTrue
        assertThat(eligibility(pack, "1990-01-01", country = "SK").eligible).isTrue
        assertThat(eligibility(pack, "1990-01-01", country = "DE").eligible).isFalse
        assertThat(eligibility(pack, "1990-01-01", country = null).eligible).isFalse
        assertThat(
            eligibility(pack, "1990-01-01", country = null, evidence = setOf("health-insurance")).eligible,
        ).isTrue
        assertThat(
            eligibility(pack, "1990-01-01", country = "DE", evidence = setOf("health-insurance")).eligible,
        ).isTrue
        assertThat(eligibility(pack, "1990-01-01", country = "DE", evidence = setOf("unlisted")).eligible).isFalse
        // Not required: residency is never evaluated.
        assertThat(eligibility(pack(), "1990-01-01", country = null).eligible).isTrue
    }

    @Test
    fun `eligibility rule invariants are validated`() {
        assertThatThrownBy { Eligibility(minAge = -1, residency = ResidencyRule(required = false)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { Eligibility(minAge = 18, maxAge = 17, residency = ResidencyRule(required = false)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ResidencyRule(required = true) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { pack().copy(currency = "CZ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { pack().copy(version = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { pack().copy(permittedProviderTypes = emptySet()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { pack(effectiveFrom = on, effectiveTo = on.minusDays(1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { pack().copy(jurisdiction = " ") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the effective-dated registry resolves the version in force and pins exactly`() {
        val v1 = pack(
            version = 1,
            effectiveFrom = LocalDate.parse("2025-01-01"),
            effectiveTo = LocalDate.parse("2025-12-31"),
        )
        val v2 = pack(version = 2, effectiveFrom = LocalDate.parse("2026-01-01"))
        val registry = JurisdictionPackRegistry(listOf(v2, v1)) // input order must not matter
        assertThat(registry.all()).hasSize(2)
        assertThat(registry.resolve("CZ", ProductLine.DPS, LocalDate.parse("2025-06-01")).version).isEqualTo(1)
        assertThat(registry.resolve("CZ", ProductLine.DPS, on).version).isEqualTo(2)
        // effectiveTo is INCLUSIVE: the last day of v1 still resolves v1.
        assertThat(registry.resolve("CZ", ProductLine.DPS, LocalDate.parse("2025-12-31")).version).isEqualTo(1)
        assertThat(registry.pinned("CZ", ProductLine.DPS, 1).version).isEqualTo(1)
        assertThatThrownBy { registry.pinned("CZ", ProductLine.DPS, 9) }
            .isInstanceOf(PackNotFoundException::class.java)
        assertThatThrownBy { registry.resolve("CZ", ProductLine.DPS, LocalDate.parse("2024-12-31")) }
            .isInstanceOf(PackNotFoundException::class.java)
        assertThatThrownBy { registry.resolve("ZZ", ProductLine.DPS, on) }
            .isInstanceOf(PackNotFoundException::class.java)
    }

    @Test
    fun `overlapping or gapped pack timelines are refused at load`() {
        val v1 = pack(version = 1, effectiveFrom = LocalDate.parse("2025-01-01"))
        val v2 = pack(version = 2, effectiveFrom = LocalDate.parse("2026-01-01"))
        // v1 never ends: two versions would be effective at once.
        assertThatThrownBy { JurisdictionPackRegistry(listOf(v1, v2)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("must end the day before")
        val gapped = v1.copy(effectiveTo = LocalDate.parse("2025-11-30"))
        assertThatThrownBy { JurisdictionPackRegistry(listOf(gapped, v2)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val seamless = v1.copy(effectiveTo = LocalDate.parse("2025-12-31"))
        JurisdictionPackRegistry(listOf(seamless, v2))
        assertThatThrownBy { JurisdictionPackRegistry(listOf(v1, v1.copy(effectiveTo = on))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("duplicate pack version")
    }

    private fun matchingRule(
        min: String? = null,
        cap: String = "340",
        period: IncentivePeriod = IncentivePeriod.MONTH,
    ) = IncentiveRule(
        id = "match",
        type = IncentiveType.MATCHING,
        period = period,
        rate = BigDecimal("0.2"),
        minContribution = min?.let(::BigDecimal),
        amountCap = BigDecimal(cap),
        claimChannel = ClaimChannel.STATE_AGENCY_BATCH,
    )

    private fun result(
        rule: IncentiveRule,
        contribution: String,
        period: IncentivePeriod,
        employerAnnual: BigDecimal = BigDecimal.ZERO,
        used: Map<String, BigDecimal> = emptyMap(),
    ) = PackEvaluator.evaluateIncentives(pack(listOf(rule)), BigDecimal(contribution), period, employerAnnual, used)
        .single()

    @Test
    fun `matching evaluates the contribution converted into the rule period`() {
        val monthly = result(matchingRule(), "1000", IncentivePeriod.MONTH)
        assertThat(monthly.amount).isEqualByComparingTo("200.00")
        // The same 1000 monthly is a 3000 quarter under a quarterly rule.
        val quarterly = result(matchingRule(period = IncentivePeriod.QUARTER), "1000", IncentivePeriod.MONTH)
        assertThat(quarterly.amount).isEqualByComparingTo("340.00") // 0.2 * 3000 = 600, capped at 340
        val yearly = result(matchingRule(cap = "100000", period = IncentivePeriod.YEAR), "1000", IncentivePeriod.MONTH)
        assertThat(yearly.amount).isEqualByComparingTo("2400.00")
    }

    @Test
    fun `matching below the minimum explains itself, at the minimum it pays`() {
        val below = result(matchingRule(min = "1000"), "999", IncentivePeriod.MONTH)
        assertThat(below.amount).isEqualByComparingTo("0.00")
        assertThat(below.explanation).contains("below the minimum 1000")
        val at = result(matchingRule(min = "1000"), "1000", IncentivePeriod.MONTH)
        assertThat(at.amount).isEqualByComparingTo("200.00")
        assertThat(at.explanation).contains("capped at 340")
        assertThat(at.indicativeSaving).isNull()
        assertThat(at.claimChannel).isEqualTo(ClaimChannel.STATE_AGENCY_BATCH)
    }

    @Test
    fun `flat pays the flat amount once the minimum is reached`() {
        val flat = IncentiveRule(
            id = "flat",
            type = IncentiveType.FLAT,
            period = IncentivePeriod.MONTH,
            flatAmount = BigDecimal("100"),
            minContribution = BigDecimal("500"),
        )
        assertThat(result(flat, "499", IncentivePeriod.MONTH).amount).isEqualByComparingTo("0.00")
        assertThat(result(flat, "500", IncentivePeriod.MONTH).amount).isEqualByComparingTo("100.00")
        assertThat(result(flat, "500", IncentivePeriod.MONTH).explanation).contains("flat 100")
    }

    @Test
    fun `tax relief deducts above the threshold up to the shared-cap remainder`() {
        val tax = IncentiveRule(
            id = "tax",
            type = IncentiveType.TAX_RELIEF,
            threshold = BigDecimal("24000"),
            annualCap = BigDecimal("12000"),
            sharedCapGroup = "shared",
            indicativeTaxRate = BigDecimal("0.15"),
        )
        assertThat(result(tax, "2000", IncentivePeriod.MONTH).amount).isEqualByComparingTo("0.00") // 24000 annual
        val above = result(tax, "3000", IncentivePeriod.MONTH) // 36000 annual: 12000 above threshold
        assertThat(above.amount).isEqualByComparingTo("12000.00")
        assertThat(above.indicativeSaving).isEqualByComparingTo("1800.00")
        assertThat(above.explanation).contains("shared across group 'shared'")
        val partlyUsed = result(tax, "3000", IncentivePeriod.MONTH, used = mapOf("shared" to BigDecimal("9000")))
        assertThat(partlyUsed.amount).isEqualByComparingTo("3000.00")
        val exhausted = result(tax, "3000", IncentivePeriod.MONTH, used = mapOf("shared" to BigDecimal("20000")))
        assertThat(exhausted.amount).isEqualByComparingTo("0.00")
    }

    @Test
    fun `employer exemption exempts up to the annual cap remainder`() {
        val rule = IncentiveRule(
            id = "employer",
            type = IncentiveType.EMPLOYER_EXEMPTION,
            annualCap = BigDecimal("50000"),
            sharedCapGroup = "employer-shared",
        )
        val exempt = result(rule, "1000", IncentivePeriod.MONTH, employerAnnual = BigDecimal("60000"))
        assertThat(exempt.amount).isEqualByComparingTo("50000.00")
        val remainder = result(
            rule,
            "1000",
            IncentivePeriod.MONTH,
            employerAnnual = BigDecimal("60000"),
            used = mapOf("employer-shared" to BigDecimal("45000")),
        )
        assertThat(remainder.amount).isEqualByComparingTo("5000.00")
        val none = result(rule, "1000", IncentivePeriod.MONTH)
        assertThat(none.amount).isEqualByComparingTo("0.00")
    }

    @Test
    fun `input bounds apply to every amount and the shared-cap map`() {
        assertThatThrownBy { result(matchingRule(), "-1", IncentivePeriod.MONTH) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            result(matchingRule(), "1000", IncentivePeriod.MONTH, used = mapOf("g" to BigDecimal("-1")))
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            result(
                matchingRule(),
                "1000",
                IncentivePeriod.MONTH,
                used = (1..21).associate { "g$it" to BigDecimal.ONE },
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("too many shared-cap entries")
    }
}
