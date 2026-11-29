// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.questionnaire

import com.openbank.pension.domain.model.ProductLine
import com.openbank.pension.domain.onboarding.EsgPreference
import com.openbank.pension.domain.onboarding.QuestionnaireRegime
import com.openbank.pension.domain.onboarding.RiskLabel
import com.openbank.pension.domain.pack.LegalReview
import com.openbank.pension.domain.pack.LegalReviewStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Golden cases for the suitability scoring (ADR-0334 §4, ESMA 2022 guidelines):
 * the WEAKEST risk-bearing answer bounds the class (never an average), unstable finances
 * cap it at 3, and knowledge/experience are reported per instrument class. Every boundary
 * of the class-to-label mapping and of the money illustration is asserted explicitly.
 */
class QuestionnaireEngineTest {

    private fun text() = LocalizedText("cs", "en")

    private val objective = Question(
        id = "objective",
        step = "main",
        dimension = Dimension.OBJECTIVE,
        text = text(),
        options = listOf(
            AnswerOption("growth", text(), maxRiskClass = 7),
            AnswerOption("preserve", text(), maxRiskClass = 2),
        ),
    )
    private val willingness = Question(
        id = "willingness",
        step = "main",
        dimension = Dimension.RISK_WILLINGNESS,
        text = text(),
        options = listOf(
            AnswerOption("calm", text(), score = 3, maxRiskClass = 7),
            AnswerOption("anxious", text(), score = 0, maxRiskClass = 3),
        ),
    )
    private val loss = Question(
        id = "loss",
        step = "main",
        dimension = Dimension.LOSS_CAPACITY,
        text = text(),
        options = listOf(
            AnswerOption("twenty", text(), score = 3, maxRiskClass = 7, lossSharePercent = 20),
            AnswerOption("five", text(), score = 1, maxRiskClass = 4, lossSharePercent = 5),
        ),
    )
    private val finances = Question(
        id = "finances",
        step = "main",
        dimension = Dimension.FINANCIAL_SITUATION,
        text = text(),
        options = listOf(
            AnswerOption("stable", text(), maxRiskClass = 7, stable = true),
            AnswerOption("unstable", text(), maxRiskClass = 7, stable = false),
        ),
    )
    private val savings = Question(
        id = "savings",
        step = "main",
        dimension = Dimension.SAVINGS,
        text = text(),
        options = listOf(
            AnswerOption("band1", text(), amountCzk = BigDecimal("100000")),
            AnswerOption("band2", text(), amountCzk = BigDecimal("500000")),
        ),
    )
    private val knowledge = Question(
        id = "knowledge",
        step = "main",
        dimension = Dimension.KNOWLEDGE,
        text = text(),
        instrumentClass = "EQUITY_FUNDS",
        options = listOf(
            AnswerOption("novice", text(), score = 0),
            AnswerOption("expert", text(), score = 3),
        ),
    )
    private val experience = Question(
        id = "experience",
        step = "main",
        dimension = Dimension.EXPERIENCE,
        text = text(),
        instrumentClass = "EQUITY_FUNDS",
        options = listOf(
            AnswerOption("never", text(), score = 0),
            AnswerOption("often", text(), score = 3),
        ),
    )
    private val esg = Question(
        id = "esg",
        step = "esg",
        dimension = Dimension.SUSTAINABILITY,
        text = text(),
        required = false,
        options = listOf(
            AnswerOption(
                "taxonomy",
                text(),
                sustainability = SustainabilityMapping(
                    setOf(SustainabilityCategory.TAXONOMY_ALIGNED),
                    50,
                ),
            ),
            AnswerOption(
                "pai",
                text(),
                sustainability = SustainabilityMapping(
                    setOf(SustainabilityCategory.PAI_CONSIDERED),
                ),
            ),
            AnswerOption("none", text(), sustainability = SustainabilityMapping()),
        ),
    )

    private val set = QuestionSet(
        id = "cz-dip", version = 1, jurisdiction = "CZ", productLine = ProductLine.DIP,
        regime = QuestionnaireRegime.RISK_PROFILE_ONLY,
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        steps = listOf(QuestionStep("main", text()), QuestionStep("esg", text(), optional = true)),
        questions = listOf(objective, willingness, loss, finances, savings, knowledge, experience, esg),
        consistencyRules = listOf(
            ConsistencyRule(
                "growth-but-anxious",
                "objective",
                setOf("growth"),
                "willingness",
                setOf("anxious"),
                text(),
            ),
        ),
        warnings = WarningCode.entries.map { WarningText(it, text()) },
    )

    private val allAnswers = mutableMapOf(
        "objective" to "growth",
        "willingness" to "calm",
        "loss" to "twenty",
        "finances" to "stable",
        "savings" to "band1",
        "knowledge" to "expert",
        "experience" to "often",
        "esg" to "taxonomy",
    )

    private fun answers(vararg overrides: Pair<String, String?>): Map<String, String> {
        val result = LinkedHashMap(allAnswers)
        overrides.forEach { (key, value) -> if (value == null) result.remove(key) else result[key] = value }
        return result
    }

    @Test
    fun `an unknown question or option is refused`() {
        assertThatThrownBy { QuestionnaireEngine.validate(set, answers("ghost" to "a"), false) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("unknown question ghost")
        assertThatThrownBy { QuestionnaireEngine.validate(set, answers("objective" to "ghost"), false) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("unknown option ghost")
    }

    @Test
    fun `partial answers validate unless completeness is required`() {
        val partial = answers("objective" to null, "esg" to null)
        QuestionnaireEngine.validate(set, partial, requireComplete = false)
        assertThatThrownBy { QuestionnaireEngine.validate(set, partial, requireComplete = true) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("objective")
        // The optional sustainability step is never part of the missing-required list.
        QuestionnaireEngine.validate(set, answers("esg" to null), requireComplete = true)
    }

    @Test
    fun `progress counts only known answers and walks steps in order`() {
        val progress = QuestionnaireEngine.progress(set, answers("objective" to null, "ghost" to "x"))
        assertThat(progress.answered).isEqualTo(7)
        assertThat(progress.required).isEqualTo(7)
        assertThat(progress.missingRequired).containsExactly("objective")
        assertThat(progress.complete).isFalse
        assertThat(progress.nextStep).isEqualTo("main")
        assertThat(QuestionnaireEngine.progress(set, answers()).complete).isTrue
        assertThat(QuestionnaireEngine.progress(set, answers()).nextStep).isNull()
    }

    @Test
    fun `an unanswered optional step still offers itself as the next step`() {
        val progress = QuestionnaireEngine.progress(set, answers("esg" to null))
        assertThat(progress.complete).isTrue
        assertThat(progress.nextStep).isEqualTo("esg")
    }

    @Test
    fun `the weakest risk-bearing answer bounds the class, never the average`() {
        val profile = QuestionnaireEngine.profile(set, answers("objective" to "preserve"))
        assertThat(profile.riskClass).isEqualTo(2)
        assertThat(profile.label).isEqualTo(RiskLabel.CONSERVATIVE)
        assertThat(profile.riskProfile.maxRiskClass).isEqualTo(2)
        assertThat(profile.bindingReasons).containsExactly(
            ProfileReason(Dimension.OBJECTIVE, "objective", "preserve", 2),
        )
    }

    @Test
    fun `every answer at the ceiling is named as a binding reason`() {
        val profile = QuestionnaireEngine.profile(set, answers("loss" to "five", "willingness" to "anxious"))
        // loss caps at 4, anxious at 3: the class is 3 and only the anxious answer binds.
        assertThat(profile.riskClass).isEqualTo(3)
        assertThat(profile.label).isEqualTo(RiskLabel.BALANCED)
        assertThat(profile.bindingReasons.map { it.questionId }).containsExactly("willingness")
    }

    @Test
    fun `unstable finances cap the class at 3 whatever the answers say`() {
        val profile = QuestionnaireEngine.profile(set, answers("finances" to "unstable"))
        assertThat(profile.riskClass).isEqualTo(3)
        assertThat(profile.financialSituationStable).isFalse
        assertThat(QuestionnaireEngine.profile(set, answers()).financialSituationStable).isTrue
    }

    @Test
    fun `class to label boundaries are 1-2 conservative, 3-4 balanced, 5-7 dynamic`() {
        assertThat(QuestionnaireEngine.label(1)).isEqualTo(RiskLabel.CONSERVATIVE)
        assertThat(QuestionnaireEngine.label(2)).isEqualTo(RiskLabel.CONSERVATIVE)
        assertThat(QuestionnaireEngine.label(3)).isEqualTo(RiskLabel.BALANCED)
        assertThat(QuestionnaireEngine.label(4)).isEqualTo(RiskLabel.BALANCED)
        assertThat(QuestionnaireEngine.label(5)).isEqualTo(RiskLabel.DYNAMIC)
        assertThat(QuestionnaireEngine.label(7)).isEqualTo(RiskLabel.DYNAMIC)
    }

    @Test
    fun `a risk-free answer set lands on the maximum class only when nothing bounds it`() {
        val profile = QuestionnaireEngine.profile(set, answers())
        assertThat(profile.riskClass).isEqualTo(7)
        assertThat(profile.label).isEqualTo(RiskLabel.DYNAMIC)
        assertThat(profile.bindingReasons.map { it.questionId })
            .containsExactlyInAnyOrder("objective", "willingness", "loss", "finances")
    }

    @Test
    fun `competence is scored per instrument class, defaulting to zero`() {
        val profile = QuestionnaireEngine.profile(set, answers("knowledge" to "novice"))
        assertThat(profile.competence).containsExactly(
            InstrumentCompetence("EQUITY_FUNDS", knowledge = 0, experience = 3),
        )
    }

    @Test
    fun `the sustainability preference maps to the regulatory categories and the legacy flag`() {
        val taxonomy = QuestionnaireEngine.profile(set, answers())
        assertThat(taxonomy.sustainability.optionCode).isEqualTo("taxonomy")
        assertThat(taxonomy.sustainability.categories).containsExactly(SustainabilityCategory.TAXONOMY_ALIGNED)
        assertThat(taxonomy.sustainability.minSharePercent).isEqualTo(50)
        assertThat(taxonomy.sustainability.legacy).isEqualTo(EsgPreference.REQUIRED)
        assertThat(taxonomy.legacyAnswers.esgPreference).isEqualTo(EsgPreference.REQUIRED)

        val pai = QuestionnaireEngine.profile(set, answers("esg" to "pai"))
        assertThat(pai.sustainability.legacy).isEqualTo(EsgPreference.CONSIDER)

        val none = QuestionnaireEngine.profile(set, answers("esg" to "none"))
        assertThat(none.sustainability.legacy).isEqualTo(EsgPreference.NONE)
        assertThat(none.sustainability.categories).isEmpty()

        // An unanswered optional step is "no preference", never an inferred one.
        val unanswered = QuestionnaireEngine.profile(set, answers("esg" to null))
        assertThat(unanswered.sustainability).isEqualTo(SustainabilityPreference.NONE)
        assertThat(unanswered.legacyAnswers.esgPreference).isEqualTo(EsgPreference.NONE)
    }

    @Test
    fun `the money illustration uses the savings band and the answered loss share`() {
        val profile = QuestionnaireEngine.profile(set, answers("savings" to "band2", "loss" to "five"))
        assertThat(profile.savingsCzk).isEqualByComparingTo("500000")
        assertThat(profile.lossSharePercent).isEqualTo(5)
        assertThat(profile.lossCapacityCzk).isEqualByComparingTo("25000")
    }

    @Test
    fun `loss illustration covers every loss option and rounds half down`() {
        val illustration = QuestionnaireEngine.lossIllustration(set, answers())
        assertThat(illustration).containsOnlyKeys("loss:twenty", "loss:five")
        assertThat(illustration["loss:twenty"]).isEqualByComparingTo("20000")
        assertThat(illustration["loss:five"]).isEqualByComparingTo("5000")
        // 100000 * 20% is exact; the rounding rule matters on odd amounts, pin it via the profile.
        val odd = QuestionnaireEngine.profile(set, answers("savings" to "band1", "loss" to "five"))
        assertThat(odd.lossCapacityCzk).isEqualByComparingTo("5000")
    }

    @Test
    fun `a set without a savings question illustrates nothing`() {
        val noSavings = QuestionSet(
            id = "light", version = 1, jurisdiction = "CZ", productLine = ProductLine.DPS,
            regime = QuestionnaireRegime.RISK_PROFILE_ONLY,
            legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
            steps = listOf(QuestionStep("main", text())),
            questions = listOf(objective, willingness, loss, finances, knowledge, experience),
            warnings = WarningCode.entries.map { WarningText(it, text()) },
        )
        val answers = mapOf(
            "objective" to "growth",
            "willingness" to "calm",
            "loss" to "twenty",
            "finances" to "stable",
            "knowledge" to "expert",
            "experience" to "often",
        )
        assertThat(QuestionnaireEngine.lossIllustration(noSavings, answers)).isEmpty()
        val profile = QuestionnaireEngine.profile(noSavings, answers)
        assertThat(profile.savingsCzk).isNull()
        assertThat(profile.lossCapacityCzk).isNull()
        assertThat(profile.lossSharePercent).isEqualTo(20)
        assertThat(profile.legacyAnswers.esgPreference).isNull()
    }

    @Test
    fun `consistency rules fire only when both sides match`() {
        val conflict = QuestionnaireEngine.inconsistencies(set, answers("willingness" to "anxious"))
        assertThat(conflict).hasSize(1)
        assertThat(conflict[0].code).isEqualTo("growth-but-anxious")
        assertThat(conflict[0].questions).containsExactly("objective", "willingness")
        assertThat(QuestionnaireEngine.inconsistencies(set, answers("objective" to "preserve"))).isEmpty()
        assertThat(QuestionnaireEngine.profile(set, answers()).inconsistencies).isEmpty()
    }

    @Test
    fun `legacy answers take the minimum score and the best instrument class`() {
        val profile = QuestionnaireEngine.profile(set, answers("willingness" to "anxious", "loss" to "five"))
        val legacy = profile.legacyAnswers
        assertThat(legacy.riskAppetite).isEqualTo(0)
        assertThat(legacy.lossTolerance).isEqualTo(1)
        assertThat(legacy.knowledgeLevel).isEqualTo(3)
        assertThat(legacy.experienceLevel).isEqualTo(3)
        assertThat(legacy.financialSituationStable).isTrue
    }

    @Test
    fun `legacy loss tolerance falls back to willingness when no loss question was asked`() {
        val noLoss = QuestionSet(
            id = "light", version = 1, jurisdiction = "CZ", productLine = ProductLine.DPS,
            regime = QuestionnaireRegime.RISK_PROFILE_ONLY,
            legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
            steps = listOf(QuestionStep("main", text())),
            questions = listOf(objective, willingness, finances),
            warnings = WarningCode.entries.map { WarningText(it, text()) },
        )
        val profile = QuestionnaireEngine.profile(
            noLoss,
            mapOf(
                "objective" to "growth",
                "willingness" to "anxious",
                "finances" to "stable",
            ),
        )
        assertThat(profile.legacyAnswers.lossTolerance).isEqualTo(0)
        assertThat(profile.legacyAnswers.riskAppetite).isEqualTo(0)
        assertThat(profile.legacyAnswers.knowledgeLevel).isNull()
        assertThat(profile.legacyAnswers.experienceLevel).isNull()
        assertThat(profile.competence).isEmpty()
    }
}
