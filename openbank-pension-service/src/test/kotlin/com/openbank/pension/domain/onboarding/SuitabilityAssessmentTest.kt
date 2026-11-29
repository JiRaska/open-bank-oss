// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.onboarding

import com.openbank.pension.domain.model.ProductLine
import com.openbank.pension.domain.pack.LegalReview
import com.openbank.pension.domain.pack.LegalReviewStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The legacy 0..3 scoring and the strategy recommender (ADR-0334 §4): the weaker of
 * willingness and loss tolerance bounds the class, unstable finances cap it at 3, the
 * lifecycle default wins when suitable, and a REQUIRED sustainability preference either
 * filters to sustainable strategies or records that none is available.
 */
class SuitabilityAssessmentTest {

    private val today = LocalDate.parse("2026-11-01")
    private val now = Instant.parse("2026-11-01T10:00:00Z")

    private fun answers(
        appetite: Int = 3,
        tolerance: Int = 3,
        stable: Boolean = true,
        knowledge: Int? = 3,
        experience: Int? = 3,
        esg: EsgPreference? = null,
    ) = QuestionnaireAnswers(knowledge, experience, appetite, tolerance, stable, esg)

    private fun rules(
        regime: QuestionnaireRegime = QuestionnaireRegime.RISK_PROFILE_ONLY,
        appropriatenessTest: Boolean = false,
        minScore: Int = 4,
        esgRequired: Boolean = false,
        validityDays: Int = 365,
    ) = QuestionnaireRules(
        regime = regime,
        appropriatenessTest = appropriatenessTest,
        appropriatenessMinScore = minScore,
        esgPreferenceRequired = esgRequired,
        allowUnsuitableWithWarning = true,
        validityDays = validityDays,
    )

    @Test
    fun `the weaker of appetite and tolerance bounds the class`() {
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 3, tolerance = 1)).maxRiskClass).isEqualTo(3)
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 0, tolerance = 3)).maxRiskClass).isEqualTo(1)
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 2, tolerance = 2)).maxRiskClass).isEqualTo(5)
        assertThat(SuitabilityAssessment.riskProfile(answers()).maxRiskClass).isEqualTo(7)
    }

    @Test
    fun `unstable finances cap the class at 3 and the label follows the cap`() {
        val profile = SuitabilityAssessment.riskProfile(answers(stable = false))
        assertThat(profile.maxRiskClass).isEqualTo(3)
        assertThat(profile.label).isEqualTo(RiskLabel.BALANCED)
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 1, stable = false)).label)
            .isEqualTo(RiskLabel.BALANCED)
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 0, stable = false)).label)
            .isEqualTo(RiskLabel.CONSERVATIVE)
        assertThat(SuitabilityAssessment.riskProfile(answers(appetite = 2)).label).isEqualTo(RiskLabel.DYNAMIC)
    }

    @Test
    fun `answers outside the 0 to 3 scale are refused`() {
        assertThatThrownBy { answers(appetite = 4) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { answers(tolerance = -1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { answers(knowledge = 4) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { answers(experience = -1) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a MiFID regime requires knowledge and experience answers`() {
        assertThatThrownBy {
            assess(rules(regime = QuestionnaireRegime.MIFID_SUITABILITY), answers(knowledge = null))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("knowledgeLevel")
        assertThatThrownBy {
            assess(rules(regime = QuestionnaireRegime.MIFID_SUITABILITY), answers(experience = null))
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            assess(rules(appropriatenessTest = true), answers(knowledge = null))
        }.isInstanceOf(IllegalArgumentException::class.java)
        // The light regime without the appropriateness test accepts their absence.
        assertThat(assess(rules(), answers(knowledge = null, experience = null)).appropriate).isNull()
    }

    @Test
    fun `an ESG preference is required only when the pack says so`() {
        assertThatThrownBy { assess(rules(esgRequired = true), answers()) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("esgPreference")
        assertThat(assess(rules(esgRequired = true), answers(esg = EsgPreference.CONSIDER)).esgPreference)
            .isEqualTo(EsgPreference.CONSIDER)
        assertThat(assess(rules(), answers()).esgPreference).isEqualTo(EsgPreference.NONE)
    }

    @Test
    fun `the appropriateness threshold is inclusive on the combined score`() {
        val justEnough = assess(rules(appropriatenessTest = true), answers(knowledge = 2, experience = 2))
        assertThat(justEnough.appropriate).isTrue
        val notEnough = assess(rules(appropriatenessTest = true), answers(knowledge = 2, experience = 1))
        assertThat(notEnough.appropriate).isFalse
    }

    @Test
    fun `an assessment is current at creation and valid through the validity window`() {
        val assessment = assess(rules(validityDays = 30), answers())
        assertThat(assessment.status).isEqualTo(AssessmentStatus.CURRENT)
        assertThat(assessment.assessedAt).isEqualTo(now)
        assertThat(assessment.validUntil).isEqualTo(today.plusDays(30))
        assertThat(assessment.isValidOn(today.plusDays(30))).isTrue
        assertThat(assessment.isValidOn(today.plusDays(31))).isFalse
    }

    @Test
    fun `superseding is one-way and a superseded assessment is never valid`() {
        val assessment = assess(rules(), answers())
        val superseded = assessment.supersede()
        assertThat(superseded.status).isEqualTo(AssessmentStatus.SUPERSEDED)
        assertThat(superseded.isValidOn(today)).isFalse
        assertThatThrownBy { superseded.supersede() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("already SUPERSEDED")
    }

    @Test
    fun `a data-driven profile overrides the legacy risk class and keeps the record`() {
        val record = questionnaireRecord()
        val profile = com.openbank.pension.domain.questionnaire.QuestionnaireProfile(
            riskClass = 2,
            label = RiskLabel.CONSERVATIVE,
            bindingReasons = emptyList(),
            financialSituationStable = true,
            competence = emptyList(),
            sustainability = com.openbank.pension.domain.questionnaire.SustainabilityPreference.NONE,
            savingsCzk = null,
            lossSharePercent = null,
            lossCapacityCzk = null,
            inconsistencies = emptyList(),
            legacyAnswers = answers(),
        )
        val assessment = SuitabilityAssessment.fromQuestionnaire(
            partyId = UUID.randomUUID(),
            applicationId = UUID.randomUUID(),
            productLine = ProductLine.DIP,
            rules = rules(),
            profile = profile,
            record = record,
            today = today,
            now = now,
        )
        assertThat(assessment.riskProfile.maxRiskClass).isEqualTo(2)
        assertThat(assessment.riskProfile.label).isEqualTo(RiskLabel.CONSERVATIVE)
        assertThat(assessment.questionnaire).isEqualTo(record)
    }

    private fun questionnaireRecord() = com.openbank.pension.domain.questionnaire.QuestionnaireRecord(
        questionSetId = "cz-dip", questionSetVersion = 1, answers = emptyMap(), riskClass = 2,
        bindingReasons = emptyList(), competence = emptyList(),
        sustainability = com.openbank.pension.domain.questionnaire.SustainabilityPreference.NONE,
        savingsCzk = null, lossSharePercent = null, lossCapacityCzk = null,
        confirmedInconsistencies = emptyList(),
    )

    private fun assess(rules: QuestionnaireRules, answers: QuestionnaireAnswers) = SuitabilityAssessment.assess(
        partyId = UUID.randomUUID(),
        applicationId = UUID.randomUUID(),
        productLine = ProductLine.DIP,
        rules = rules,
        answers = answers,
        today = today,
        now = now,
    )

    private fun onboardingRules(
        strategies: List<StrategyOption>,
        lifecycleDefault: String? = null,
        horizonCaps: List<HorizonCap> = emptyList(),
    ) = OnboardingRules(
        jurisdiction = "CZ", productLine = ProductLine.DIP, packVersion = 1,
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        coolingOffDays = 14,
        activation = ActivationRule(ActivationTrigger.FIRST_CONTRIBUTION, 90),
        applicationExpiryDays = 60,
        questionnaire = rules(),
        keyInformationDocument = KeyInformationDocumentRule(KeyInformationDocumentType.PRIIPS_KID, "kid"),
        strategies = strategies,
        lifecycleDefault = lifecycleDefault,
        horizonCaps = horizonCaps,
        transferIn = TransferInRules(fundsGraceDays = 30),
    )

    private fun assessmentFor(maxRiskClass: Int, esg: EsgPreference = EsgPreference.NONE) = SuitabilityAssessment(
        id = UUID.randomUUID(), partyId = UUID.randomUUID(), applicationId = UUID.randomUUID(),
        productLine = ProductLine.DIP, regime = QuestionnaireRegime.RISK_PROFILE_ONLY,
        answers = answers(esg = esg),
        riskProfile = RiskProfile(maxRiskClass, RiskLabel.DYNAMIC),
        appropriate = null, status = AssessmentStatus.CURRENT, assessedAt = now,
        validUntil = today.plusDays(365),
    )

    private val conservative = StrategyOption("conservative", 1)
    private val balanced = StrategyOption("balanced", 4)
    private val growth = StrategyOption("growth", 7)
    private val sustainableGrowth = StrategyOption("green-growth", 6, sustainable = true)
    private val lifecycle = StrategyOption("lifecycle", 5, lifecycle = true)

    @Test
    fun `the lifecycle default wins whenever it is suitable`() {
        val rules = onboardingRules(listOf(conservative, balanced, growth, lifecycle), lifecycleDefault = "lifecycle")
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(7),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("lifecycle")
        assertThat(recommendation.reasons).containsExactly(RecommendationReason.LIFECYCLE_DEFAULT)
        assertThat(recommendation.suitable).containsExactlyInAnyOrder("conservative", "balanced", "growth", "lifecycle")
    }

    @Test
    fun `without a suitable lifecycle the highest suitable risk wins`() {
        val rules = onboardingRules(listOf(conservative, balanced, growth))
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(4),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("balanced")
        assertThat(recommendation.reasons).containsExactly(RecommendationReason.HIGHEST_SUITABLE_RISK)
        assertThat(recommendation.maxRiskClass).isEqualTo(4)
    }

    @Test
    fun `the horizon cap binds below the profile class`() {
        // Caps are evaluated ascending, the FIRST matching cap wins: a pack therefore
        // lists the strictest (nearest-retirement) cap first.
        val rules = onboardingRules(
            listOf(conservative, balanced, growth),
            horizonCaps = listOf(
                HorizonCap(maxYears = 5, maxRiskClass = 2),
                HorizonCap(maxYears = 10, maxRiskClass = 4),
            ),
        )
        // 46 years old at 65 retirement age: 19 years to retirement, no cap applies.
        val young = StrategyRecommender.recommend(rules, assessmentFor(7), LocalDate.parse("1980-01-01"), 65, today)
        assertThat(young.maxRiskClass).isEqualTo(7)
        assertThat(young.yearsToRetirement).isEqualTo(19)
        // 57 years old: 8 years left, only the wider cap (10 years) matches.
        val mid = StrategyRecommender.recommend(rules, assessmentFor(7), LocalDate.parse("1969-11-01"), 65, today)
        assertThat(mid.yearsToRetirement).isEqualTo(8)
        assertThat(mid.maxRiskClass).isEqualTo(4)
        assertThat(mid.recommended).isEqualTo("balanced")
        // 60 years old: 5 years left, the strictest cap (2) applies.
        val nearRetirement = StrategyRecommender.recommend(
            rules,
            assessmentFor(7),
            LocalDate.parse("1966-11-01"),
            65,
            today,
        )
        assertThat(nearRetirement.maxRiskClass).isEqualTo(2)
        assertThat(nearRetirement.recommended).isEqualTo("conservative")
        assertThat(nearRetirement.yearsToRetirement).isEqualTo(5)
        // Past retirement age the years floor at zero.
        val retired = StrategyRecommender.recommend(rules, assessmentFor(7), LocalDate.parse("1950-01-01"), 65, today)
        assertThat(retired.yearsToRetirement).isEqualTo(0)
        assertThat(retired.maxRiskClass).isEqualTo(2)
    }

    @Test
    fun `nothing suitable falls back to the most conservative strategy`() {
        val rules = onboardingRules(listOf(balanced, growth))
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(1),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("balanced")
        assertThat(
            recommendation.reasons,
        ).containsExactly(RecommendationReason.NO_SUITABLE_STRATEGY_FALLBACK_MOST_CONSERVATIVE)
        assertThat(recommendation.suitable).isEmpty()
    }

    @Test
    fun `a REQUIRED sustainability preference filters to sustainable strategies`() {
        val rules = onboardingRules(listOf(conservative, balanced, growth, sustainableGrowth))
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(7, EsgPreference.REQUIRED),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("green-growth")
        assertThat(recommendation.suitable).containsExactly("green-growth")
        assertThat(recommendation.reasons).containsExactly(RecommendationReason.HIGHEST_SUITABLE_RISK)
    }

    @Test
    fun `a REQUIRED preference with no sustainable strategy records the fallback`() {
        val rules = onboardingRules(listOf(conservative, balanced, growth))
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(7, EsgPreference.REQUIRED),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("growth")
        assertThat(recommendation.reasons).containsExactly(
            RecommendationReason.NO_SUSTAINABLE_STRATEGY_AVAILABLE,
            RecommendationReason.HIGHEST_SUITABLE_RISK,
        )
    }

    @Test
    fun `a CONSIDER preference prefers the sustainable among the suitable`() {
        val rules = onboardingRules(listOf(conservative, balanced, growth, sustainableGrowth))
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(6, EsgPreference.CONSIDER),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("green-growth")
        assertThat(recommendation.reasons).containsExactly(RecommendationReason.SUSTAINABLE_PREFERRED)
        // With nothing sustainable on offer, the highest suitable risk wins as usual.
        val noGreen = onboardingRules(listOf(conservative, balanced, growth))
        assertThat(
            StrategyRecommender.recommend(
                noGreen,
                assessmentFor(6, EsgPreference.CONSIDER),
                LocalDate.parse("1980-01-01"),
                65,
                today,
            )
                .recommended,
        ).isEqualTo("balanced")
    }

    @Test
    fun `a non-sustainable lifecycle default is skipped under a REQUIRED preference`() {
        val rules = onboardingRules(listOf(conservative, lifecycle, sustainableGrowth), lifecycleDefault = "lifecycle")
        val recommendation = StrategyRecommender.recommend(
            rules,
            assessmentFor(7, EsgPreference.REQUIRED),
            LocalDate.parse("1980-01-01"),
            65,
            today,
        )
        assertThat(recommendation.recommended).isEqualTo("green-growth")
        assertThat(recommendation.reasons).doesNotContain(RecommendationReason.LIFECYCLE_DEFAULT)
    }

    @Test
    fun `a lifecycle default must name a lifecycle strategy and caps must ascend`() {
        assertThatThrownBy { onboardingRules(listOf(conservative), lifecycleDefault = "conservative") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("lifecycleDefault")
        assertThatThrownBy {
            onboardingRules(
                listOf(conservative),
                horizonCaps = listOf(HorizonCap(10, 4), HorizonCap(10, 2)),
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("ascending")
        assertThat(onboardingRules(listOf(conservative)).strategy("conservative")).isNotNull
        assertThat(onboardingRules(listOf(conservative)).strategy("ghost")).isNull()
    }

    @Test
    fun `strategy options and rule bounds are validated`() {
        assertThatThrownBy { StrategyOption("x", 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StrategyOption("x", 8) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StrategyOption(" ", 3) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { HorizonCap(-1, 4) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { HorizonCap(5, 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ActivationRule(ActivationTrigger.SIGNATURE, 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { TransferInRules(0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { KeyInformationDocumentRule(KeyInformationDocumentType.PRIIPS_KID, " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { rules(validityDays = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { rules(minScore = 7) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            onboardingRules(listOf(conservative, conservative.copy(riskClass = 2)))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("unique")
        assertThatThrownBy {
            onboardingRules(listOf(conservative)).copy(applicationExpiryDays = 0)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            onboardingRules(listOf(conservative)).copy(coolingOffDays = -1)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
