// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.questionnaire

import com.openbank.pension.domain.model.ProductLine
import com.openbank.pension.domain.onboarding.AssessmentStatus
import com.openbank.pension.domain.onboarding.EsgPreference
import com.openbank.pension.domain.onboarding.OnboardingRules
import com.openbank.pension.domain.onboarding.QuestionnaireAnswers
import com.openbank.pension.domain.onboarding.QuestionnaireRegime
import com.openbank.pension.domain.onboarding.QuestionnaireRules
import com.openbank.pension.domain.onboarding.RecommendationReason
import com.openbank.pension.domain.onboarding.RiskProfile
import com.openbank.pension.domain.onboarding.StrategyRecommendation
import com.openbank.pension.domain.onboarding.SuitabilityAssessment
import com.openbank.pension.domain.pack.LegalReview
import com.openbank.pension.domain.pack.LegalReviewStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The acknowledgement duties around a strategy choice (issue #12384): a warning binds to
 * the exact wording shown, a superseded/expired assessment is never reused, and a changed
 * published instrument mapping never inherits the aggregate's appropriateness.
 */
class WarningAndGateTest {

    private val assessmentId = UUID.randomUUID()
    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val today = LocalDate.parse("2026-11-01")

    private fun assessment(
        appropriate: Boolean? = true,
        esg: EsgPreference = EsgPreference.NONE,
        status: AssessmentStatus = AssessmentStatus.CURRENT,
        validUntil: LocalDate = today.plusDays(10),
        maxRiskClass: Int = 5,
        questionnaire: QuestionnaireRecord? = null,
    ) = SuitabilityAssessment(
        id = assessmentId,
        partyId = UUID.randomUUID(),
        applicationId = UUID.randomUUID(),
        productLine = ProductLine.DIP,
        regime = QuestionnaireRegime.MIFID_SUITABILITY,
        answers = QuestionnaireAnswers(
            knowledgeLevel = 3,
            experienceLevel = 3,
            riskAppetite = 3,
            lossTolerance = 3,
            financialSituationStable = true,
            esgPreference = esg,
        ),
        riskProfile = RiskProfile(maxRiskClass, QuestionnaireEngine.label(maxRiskClass)),
        appropriate = appropriate,
        status = status,
        assessedAt = now,
        validUntil = validUntil,
        questionnaire = questionnaire,
    )

    private fun recommendation(
        recommended: String = "balanced",
        suitable: List<String> = listOf("balanced"),
        reasons: List<RecommendationReason> = emptyList(),
    ) = StrategyRecommendation(recommended, suitable, maxRiskClass = 5, yearsToRetirement = 20, reasons = reasons)

    @Test
    fun `a strategy outside the suitable list needs the above-profile warning`() {
        val required = WarningPolicy.required("aggressive", assessment(), recommendation())
        assertThat(required).containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        // The recommended strategy itself never warns, even when it is the only suitable one.
        assertThat(WarningPolicy.required("balanced", assessment(), recommendation())).isEmpty()
    }

    @Test
    fun `a failed appropriateness test needs the product warning`() {
        val required = WarningPolicy.required("balanced", assessment(appropriate = false), recommendation())
        assertThat(required).containsExactly(WarningCode.PRODUCT_NOT_APPROPRIATE)
        // A null appropriateness (regime without the test) is not a failure.
        assertThat(WarningPolicy.required("balanced", assessment(appropriate = null), recommendation())).isEmpty()
    }

    @Test
    fun `an unmet required sustainability preference warns only with the fallback reason`() {
        val reasons = listOf(RecommendationReason.NO_SUSTAINABLE_STRATEGY_AVAILABLE)
        val required = WarningPolicy.required(
            "balanced",
            assessment(esg = EsgPreference.REQUIRED),
            recommendation(reasons = reasons),
        )
        assertThat(required).containsExactly(WarningCode.SUSTAINABILITY_PREFERENCE_NOT_MET)
        assertThat(
            WarningPolicy.required("balanced", assessment(esg = EsgPreference.REQUIRED), recommendation()),
        ).isEmpty()
        assertThat(
            WarningPolicy.required(
                "balanced",
                assessment(esg = EsgPreference.CONSIDER),
                recommendation(reasons = reasons),
            ),
        ).isEmpty()
    }

    @Test
    fun `only the above-profile warning can be non-overridable, per the pack`() {
        val strict = rules(allowUnsuitable = false)
        val lenient = rules(allowUnsuitable = true)
        assertThat(WarningPolicy.overridable(WarningCode.STRATEGY_ABOVE_PROFILE, strict)).isFalse
        assertThat(WarningPolicy.overridable(WarningCode.STRATEGY_ABOVE_PROFILE, lenient)).isTrue
        assertThat(WarningPolicy.overridable(WarningCode.PRODUCT_NOT_APPROPRIATE, strict)).isTrue
        assertThat(WarningPolicy.overridable(WarningCode.SUSTAINABILITY_PREFERENCE_NOT_MET, strict)).isTrue
    }

    private fun rules(allowUnsuitable: Boolean) = OnboardingRules(
        jurisdiction = "CZ", productLine = ProductLine.DIP, packVersion = 1,
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        coolingOffDays = 14,
        activation = com.openbank.pension.domain.onboarding.ActivationRule(
            com.openbank.pension.domain.onboarding.ActivationTrigger.FIRST_CONTRIBUTION,
            90,
        ),
        applicationExpiryDays = 60,
        questionnaire = QuestionnaireRules(
            regime = QuestionnaireRegime.MIFID_SUITABILITY,
            appropriatenessTest = true,
            appropriatenessMinScore = 4,
            esgPreferenceRequired = false,
            allowUnsuitableWithWarning = allowUnsuitable,
            validityDays = 365,
        ),
        keyInformationDocument = com.openbank.pension.domain.onboarding.KeyInformationDocumentRule(
            com.openbank.pension.domain.onboarding.KeyInformationDocumentType.PRIIPS_KID,
            "kid-dip",
        ),
        strategies = listOf(com.openbank.pension.domain.onboarding.StrategyOption("balanced", 4)),
        transferIn = com.openbank.pension.domain.onboarding.TransferInRules(fundsGraceDays = 30),
    )

    private fun acknowledgement(
        code: WarningCode,
        text: String,
        language: String = "cs",
        strategy: String = "balanced",
        id: UUID = assessmentId,
    ) = WarningAcknowledgement(code, id, strategy, WarningPolicy.sha256(text), language, now)

    @Test
    fun `an acknowledgement counts only for the same assessment, strategy, language and wording`() {
        val required = setOf(WarningCode.STRATEGY_ABOVE_PROFILE)
        val textFor = { _: WarningCode, _: String -> "wording v1" }
        val ack = acknowledgement(WarningCode.STRATEGY_ABOVE_PROFILE, "wording v1")
        assertThat(WarningPolicy.missing(required, listOf(ack), assessmentId, "balanced", textFor)).isEmpty()
        // A wording change invalidates the acknowledgement: it was given for different words.
        val changedWording = { _: WarningCode, _: String -> "wording v2" }
        assertThat(WarningPolicy.missing(required, listOf(ack), assessmentId, "balanced", changedWording))
            .containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        assertThat(
            WarningPolicy.missing(required, listOf(ack), UUID.randomUUID(), "balanced", textFor),
        ).containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        assertThat(
            WarningPolicy.missing(required, listOf(ack), assessmentId, "aggressive", textFor),
        ).containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        assertThat(
            WarningPolicy.missing(required, listOf(ack.copy(language = "de")), assessmentId, "balanced", textFor),
        ).containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        assertThat(
            WarningPolicy.missing(required, listOf(ack), assessmentId, "balanced", textFor, language = "en"),
        ).containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
        assertThat(WarningPolicy.missing(required, emptyList(), assessmentId, "balanced", textFor))
            .containsExactly(WarningCode.STRATEGY_ABOVE_PROFILE)
    }

    @Test
    fun `the sha256 binding is stable and content-sensitive`() {
        assertThat(WarningPolicy.sha256("wording")).isEqualTo(WarningPolicy.sha256("wording"))
        assertThat(WarningPolicy.sha256("wording")).isNotEqualTo(WarningPolicy.sha256("wording v2"))
        assertThat(WarningPolicy.sha256("wording")).hasSize(64)
    }

    @Test
    fun `a superseded assessment is refreshed before an expired one`() {
        val superseded = assessment(status = AssessmentStatus.SUPERSEDED, validUntil = today.minusDays(1))
        assertThat(ReassessmentPolicy.refreshReason(superseded, today)).isEqualTo(RefreshReason.SUPERSEDED)
    }

    @Test
    fun `an assessment is refreshed when expired, on a life event, or above-profile change`() {
        assertThat(ReassessmentPolicy.refreshReason(assessment(validUntil = today.minusDays(1)), today))
            .isEqualTo(RefreshReason.EXPIRED)
        assertThat(ReassessmentPolicy.refreshReason(assessment(validUntil = today), today)).isNull()
        assertThat(
            ReassessmentPolicy.refreshReason(assessment(), today, lifeEvent = LifeEvent.JOB_LOSS),
        ).isEqualTo(RefreshReason.LIFE_EVENT)
        assertThat(
            ReassessmentPolicy.refreshReason(assessment(), today, requestedStrategyRiskClass = 6),
        ).isEqualTo(RefreshReason.STRATEGY_CHANGE_ABOVE_PROFILE)
        assertThat(
            ReassessmentPolicy.refreshReason(assessment(), today, requestedStrategyRiskClass = 5),
        ).isNull()
    }

    private fun mapping(
        revision: String = "rev-1",
        classes: Set<String> = setOf("EQUITY_FUNDS"),
        jurisdiction: String = "CZ",
        strategy: String = "balanced",
        productLine: ProductLine = ProductLine.DIP,
    ) = StrategyInstrumentMapping(jurisdiction, productLine, strategy, revision, classes)

    private fun record(competence: List<InstrumentCompetence>) = QuestionnaireRecord(
        questionSetId = "cz-dip", questionSetVersion = 1, answers = emptyMap(), riskClass = 5,
        bindingReasons = emptyList(), competence = competence,
        sustainability = SustainabilityPreference.NONE,
        savingsCzk = null, lossSharePercent = null, lossCapacityCzk = null,
        confirmedInconsistencies = emptyList(),
    )

    @Test
    fun `appropriateness is per instrument class against the minimum combined score`() {
        val strong = assessment(questionnaire = record(listOf(InstrumentCompetence("EQUITY_FUNDS", 3, 3))))
        val decision = StrategyInstrumentGate.evaluate(strong, "CZ", "balanced", listOf(mapping()), 4)
        assertThat(decision.appropriate).isTrue
        assertThat(decision.mappingRevision).isEqualTo("rev-1")

        val weak = assessment(questionnaire = record(listOf(InstrumentCompetence("EQUITY_FUNDS", 2, 1))))
        assertThat(StrategyInstrumentGate.evaluate(weak, "CZ", "balanced", listOf(mapping()), 4).appropriate).isFalse
        // The boundary is inclusive: 2 + 2 meets the minimum of 4.
        val boundary = assessment(questionnaire = record(listOf(InstrumentCompetence("EQUITY_FUNDS", 2, 2))))
        assertThat(StrategyInstrumentGate.evaluate(boundary, "CZ", "balanced", listOf(mapping()), 4).appropriate).isTrue
    }

    @Test
    fun `a missing or ambiguous mapping and a scope mismatch fail closed`() {
        val assessed = assessment(questionnaire = record(listOf(InstrumentCompetence("EQUITY_FUNDS", 3, 3))))
        assertThatThrownBy { StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", emptyList(), 4) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", listOf(mapping(), mapping()), 4)
        }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", listOf(mapping(jurisdiction = "DE")), 4)
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("scope mismatch")
        assertThatThrownBy {
            StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", listOf(mapping(strategy = "other")), 4)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            StrategyInstrumentGate.evaluate(
                assessed,
                "CZ",
                "balanced",
                listOf(mapping(productLine = ProductLine.DPS)),
                4,
            )
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", listOf(mapping()), 7) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a choice without per-class questionnaire evidence is refused`() {
        val legacy = assessment(questionnaire = null)
        assertThatThrownBy { StrategyInstrumentGate.evaluate(legacy, "CZ", "balanced", listOf(mapping()), 4) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("questionnaire evidence")
        val partial = assessment(questionnaire = record(listOf(InstrumentCompetence("BOND_FUNDS", 3, 3))))
        assertThatThrownBy { StrategyInstrumentGate.evaluate(partial, "CZ", "balanced", listOf(mapping()), 4) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("did not assess every instrument class")
        val duplicated = assessment(
            questionnaire = record(
                listOf(
                    InstrumentCompetence("EQUITY_FUNDS", 3, 3),
                    InstrumentCompetence("EQUITY_FUNDS", 0, 0),
                ),
            ),
        )
        assertThatThrownBy { StrategyInstrumentGate.evaluate(duplicated, "CZ", "balanced", listOf(mapping()), 4) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("duplicate instrument-class")
    }

    @Test
    fun `a mapping pinned at choice must still be published, identical, at later verification`() {
        val assessed = assessment(questionnaire = record(listOf(InstrumentCompetence("EQUITY_FUNDS", 3, 3))))
        val pinned = StrategyInstrumentGate.evaluate(assessed, "CZ", "balanced", listOf(mapping()), 4)
        StrategyInstrumentGate.requireCurrent(pinned, listOf(mapping()))
        assertThatThrownBy { StrategyInstrumentGate.requireCurrent(pinned, emptyList()) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { StrategyInstrumentGate.requireCurrent(pinned, listOf(mapping(revision = "rev-2"))) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("changed after choice")
        assertThatThrownBy {
            StrategyInstrumentGate.requireCurrent(pinned, listOf(mapping(classes = setOf("BOND_FUNDS"))))
        }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { StrategyInstrumentGate.requireCurrent(pinned, listOf(mapping(), mapping())) }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
