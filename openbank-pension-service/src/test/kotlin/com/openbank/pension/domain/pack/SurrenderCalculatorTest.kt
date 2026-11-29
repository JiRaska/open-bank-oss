// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.pack

import com.openbank.pension.domain.model.ContributionFrequency
import com.openbank.pension.domain.model.ContributionSchedule
import com.openbank.pension.domain.model.PayoutForm
import com.openbank.pension.domain.model.PensionContract
import com.openbank.pension.domain.model.ProductLine
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The early-exit preview (ADR-0334 §1/S5): payout conditions met means NO fee and NO
 * clawback; otherwise the pack's early-exit fee applies and each incentive is clawed back
 * per its own mode. The net payout never goes negative, and a pack pending legal review
 * always says so in the notes.
 */
class SurrenderCalculatorTest {

    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val exitDate = LocalDate.parse("2026-11-01")

    private fun contract(
        birthDate: LocalDate = LocalDate.parse("1990-01-01"),
        startDate: LocalDate? = LocalDate.parse("2020-01-01"),
    ) = PensionContract.draft(
        participantPartyId = UUID.randomUUID(), productLine = ProductLine.DPS, jurisdiction = "CZ",
        packVersion = 1, providerEntityId = UUID.randomUUID(), providerType = ProviderType.PENSION_COMPANY,
        participantBirthDate = birthDate,
        schedule = ContributionSchedule(BigDecimal("1000"), "CZK", ContributionFrequency.MONTHLY),
        initialStrategy = "balanced", beneficiaries = emptyList(), today = LocalDate.parse("2020-01-01"), now = now,
    ).let { draft ->
        if (startDate != null) draft.submit(now).activate(startDate, now) else draft
    }

    private fun pack(
        minAge: Int = 60,
        minDurationMonths: Int = 120,
        feeRate: BigDecimal? = BigDecimal("0.05"),
        incentives: List<IncentiveRule> = emptyList(),
        review: LegalReviewStatus = LegalReviewStatus.REQUIRES_LEGAL_REVIEW,
    ) = JurisdictionPack(
        jurisdiction = "CZ", productLine = ProductLine.DPS, version = 1,
        effectiveFrom = LocalDate.parse("2020-01-01"), currency = "CZK",
        legalReview = LegalReview(review),
        eligibility = Eligibility(minAge = 18, residency = ResidencyRule(required = false)),
        permittedProviderTypes = setOf(ProviderType.PENSION_COMPANY),
        incentives = incentives,
        payout = PayoutConditions(
            minAge,
            minDurationMonths,
            setOf(PayoutForm.LUMP_SUM),
            earlyWithdrawalAllowed = true,
            earlyExitFeeRate = feeRate,
        ),
        transfer = TransferRules(allowed = true),
    )

    private fun clawedRule(id: String, mode: ClawbackMode, years: Int? = null) = IncentiveRule(
        id = id,
        type = IncentiveType.FLAT,
        flatAmount = BigDecimal("100"),
        clawback = ClawbackRule(mode, years),
    )

    private fun preview(
        pack: JurisdictionPack,
        contract: PensionContract = contract(),
        value: String = "100000",
        received: Map<String, Map<Int, BigDecimal>> = emptyMap(),
    ) = SurrenderCalculator.preview(contract, pack, SurrenderInputs(BigDecimal(value), received), exitDate)

    @Test
    fun `met payout conditions mean no fee and no clawback`() {
        val rule = clawedRule("state", ClawbackMode.RETURN_ALL)
        val result = preview(
            pack(minAge = 30, minDurationMonths = 60, incentives = listOf(rule)),
            value = "100000",
            received = mapOf("state" to mapOf(2025 to BigDecimal("5000"))),
        )
        assertThat(result.payoutConditionsMet).isTrue
        assertThat(result.ageAtExit).isEqualTo(36)
        assertThat(result.durationMonths).isEqualTo(82)
        assertThat(result.fee).isEqualByComparingTo("0")
        assertThat(result.clawbacks).isEmpty()
        assertThat(result.estimatedNetPayout).isEqualByComparingTo("100000.00")
        assertThat(result.notes).anyMatch { it.contains("payout conditions are met") }
        assertThat(result.notes).anyMatch { it.contains("pending legal review") }
    }

    @Test
    fun `an early exit charges the pack fee on the current value`() {
        val result = preview(pack()) // 36 years old, 82 months: neither 60 nor 120 met
        assertThat(result.payoutConditionsMet).isFalse
        assertThat(result.fee).isEqualByComparingTo("5000.00")
        assertThat(result.estimatedNetPayout).isEqualByComparingTo("95000.00")
        assertThat(result.earlyWithdrawalAllowed).isTrue
        assertThat(result.notes).anyMatch { it.contains("early exit") }
        // No fee rate in the pack: the fee is zero even on an early exit.
        assertThat(preview(pack(feeRate = null)).fee).isEqualByComparingTo("0.00")
        // A reviewed pack drops the legal-review note.
        assertThat(preview(pack(review = LegalReviewStatus.REVIEWED)).notes)
            .noneMatch { it.contains("pending legal review") }
    }

    @Test
    fun `age or duration alone is not enough — both conditions must hold`() {
        // Old enough (66) but only 82 of 120 months served.
        val shortDuration = preview(pack(), contract(birthDate = LocalDate.parse("1960-01-01")))
        assertThat(shortDuration.payoutConditionsMet).isFalse
        // Long enough (240 months) but only 56 years old.
        val tooYoung = preview(
            pack(),
            contract(
                birthDate = LocalDate.parse("1970-01-01"),
                startDate = LocalDate.parse("2006-11-01"),
            ),
        )
        assertThat(tooYoung.durationMonths).isEqualTo(240)
        assertThat(tooYoung.payoutConditionsMet).isFalse
    }

    @Test
    fun `return-all claws back every received year, recapture only the window`() {
        val rules = listOf(
            clawedRule("all", ClawbackMode.RETURN_ALL),
            clawedRule("recent", ClawbackMode.RECAPTURE_YEARS, 2),
            IncentiveRule(id = "kept", type = IncentiveType.FLAT, flatAmount = BigDecimal("100")),
        )
        val received = mapOf(
            "all" to mapOf(2020 to BigDecimal("1000"), 2025 to BigDecimal("2000")),
            "recent" to mapOf(2023 to BigDecimal("1000"), 2024 to BigDecimal("1000"), 2025 to BigDecimal("1000")),
            // An incentive the pack does not rule on is ignored, not clawed back by accident.
            "unknown" to mapOf(2025 to BigDecimal("9999")),
        )
        val result = preview(pack(incentives = rules), received = received)
        assertThat(result.clawbacks).containsExactlyInAnyOrder(
            Clawback("all", ClawbackMode.RETURN_ALL, BigDecimal("3000.00")),
            // 2026 - 2 = 2024: only 2025 falls inside the window.
            Clawback("recent", ClawbackMode.RECAPTURE_YEARS, BigDecimal("1000.00")),
        )
        assertThat(result.estimatedNetPayout).isEqualByComparingTo("91000.00") // 100000 - 5000 fee - 4000
    }

    @Test
    fun `the net payout floors at zero when the fee and clawbacks exceed the value`() {
        val rules = listOf(clawedRule("all", ClawbackMode.RETURN_ALL))
        val result = preview(
            pack(incentives = rules),
            value = "1000",
            received = mapOf("all" to mapOf(2025 to BigDecimal("5000"))),
        )
        assertThat(result.fee).isEqualByComparingTo("50.00")
        assertThat(result.estimatedNetPayout).isEqualByComparingTo("0.00")
    }

    @Test
    fun `a contract that never started previews zero served months`() {
        val result = preview(pack(), contract(startDate = null))
        assertThat(result.durationMonths).isEqualTo(0)
        assertThat(result.payoutConditionsMet).isFalse
    }

    @Test
    fun `inputs are bounded like every caller-supplied amount`() {
        assertThatThrownBy { preview(pack(), value = "-1") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            preview(pack(), received = (1..21).associate { "i$it" to mapOf(2026 to BigDecimal.ONE) })
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("too many incentive entries")
        assertThatThrownBy {
            preview(pack(), received = mapOf("state" to (1980..2026).associateWith { BigDecimal.ONE }))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("too many years")
        assertThatThrownBy {
            preview(pack(), received = mapOf("state" to mapOf(2026 to BigDecimal("-1"))))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
