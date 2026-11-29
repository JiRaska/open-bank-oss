// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.questionnaire

import com.openbank.pension.domain.model.ProductLine
import com.openbank.pension.domain.onboarding.QuestionnaireRegime
import com.openbank.pension.domain.pack.LegalReview
import com.openbank.pension.domain.pack.LegalReviewStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * The ESMA suitability design rules the question-set DATA model enforces (ADR-0334 §4):
 * closed options only, per-answer risk ceilings, and a MiFID set that always asks every
 * required dimension. A dropped `require` here silently weakens the suitability evidence,
 * so each rule has its own failing case.
 */
class QuestionSetValidationTest {

    private fun text() = LocalizedText("cesky", "english")

    private fun option(code: String, maxRisk: Int? = 7) =
        AnswerOption(code = code, text = text(), maxRiskClass = maxRisk)

    private fun question(
        id: String,
        dimension: Dimension = Dimension.OBJECTIVE,
        step: String = "main",
        required: Boolean = true,
        instrumentClass: String? = null,
        options: List<AnswerOption> = listOf(option("a"), option("b", 3)),
    ) = Question(
        id = id,
        step = step,
        dimension = dimension,
        text = text(),
        options = options,
        required = required,
        instrumentClass = instrumentClass,
    )

    private fun warnings() = WarningCode.entries.map { WarningText(it, text()) }

    private fun questionSet(
        questions: List<Question>,
        regime: QuestionnaireRegime = QuestionnaireRegime.RISK_PROFILE_ONLY,
        steps: List<QuestionStep> = listOf(QuestionStep("main", text())),
        rules: List<ConsistencyRule> = emptyList(),
    ) = QuestionSet(
        id = "cz-dps",
        version = 1,
        jurisdiction = "CZ",
        productLine = ProductLine.DPS,
        regime = regime,
        legalReview = LegalReview(LegalReviewStatus.REQUIRES_LEGAL_REVIEW),
        steps = steps,
        questions = questions,
        consistencyRules = rules,
        warnings = warnings(),
    )

    private fun mifidQuestions() = listOf(
        question("objective", Dimension.OBJECTIVE),
        question("willingness", Dimension.RISK_WILLINGNESS),
        question(
            "loss",
            Dimension.LOSS_CAPACITY,
            options = listOf(
                AnswerOption("a", text(), maxRiskClass = 7, lossSharePercent = 20),
                AnswerOption("b", text(), maxRiskClass = 3, lossSharePercent = 5),
            ),
        ),
        question("finances", Dimension.FINANCIAL_SITUATION),
        question("knowledge", Dimension.KNOWLEDGE, instrumentClass = "EQUITY_FUNDS"),
        question("experience", Dimension.EXPERIENCE, instrumentClass = "EQUITY_FUNDS"),
    )

    @Test
    fun `a complete light-regime set builds and finds its questions and warnings`() {
        val set = questionSet(listOf(question("objective")))
        assertThat(set.question("objective")).isNotNull
        assertThat(set.question("missing")).isNull()
        assertThat(set.warning(WarningCode.STRATEGY_ABOVE_PROFILE).code).isEqualTo(WarningCode.STRATEGY_ABOVE_PROFILE)
    }

    @Test
    fun `a MiFID set without every required dimension is refused`() {
        val questions = mifidQuestions()
        assertThat(questionSet(questions, QuestionnaireRegime.MIFID_SUITABILITY).regime)
            .isEqualTo(QuestionnaireRegime.MIFID_SUITABILITY)
        questions.forEachIndexed { index, _ ->
            val incomplete = questions.filterIndexed { i, _ -> i != index }
            assertThatThrownBy { questionSet(incomplete, QuestionnaireRegime.MIFID_SUITABILITY) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("must ask a required")
        }
    }

    @Test
    fun `a MiFID dimension answered by an optional question does not count`() {
        val questions = mifidQuestions().map {
            if (it.dimension == Dimension.OBJECTIVE) it.copy(required = false) else it
        }
        assertThatThrownBy { questionSet(questions, QuestionnaireRegime.MIFID_SUITABILITY) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("OBJECTIVE")
    }

    @Test
    fun `blank id, zero version and empty steps are refused`() {
        val questions = listOf(question("objective"))
        assertThatThrownBy { questionSet(questions).copy(id = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { questionSet(questions).copy(version = 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { questionSet(questions).copy(steps = emptyList()) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `duplicate step codes and duplicate question ids are refused`() {
        assertThatThrownBy {
            questionSet(
                listOf(
                    question("objective", step = "a"),
                    question("willingness", Dimension.RISK_WILLINGNESS, step = "b"),
                ),
                steps = listOf(QuestionStep("a", text()), QuestionStep("a", text()), QuestionStep("b", text())),
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("step codes must be unique")
        assertThatThrownBy {
            questionSet(listOf(question("same"), question("same")))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("question ids must be unique")
    }

    @Test
    fun `a question naming an unknown step is refused`() {
        assertThatThrownBy { questionSet(listOf(question("objective", step = "ghost"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("unknown step ghost")
    }

    @Test
    fun `more than one SAVINGS question is refused`() {
        val savings = question(
            "savings",
            Dimension.SAVINGS,
            options = listOf(
                AnswerOption("a", text(), amountCzk = BigDecimal("1000")),
                AnswerOption("b", text(), amountCzk = BigDecimal("2000")),
            ),
        )
        assertThatThrownBy { questionSet(listOf(savings, savings.copy(id = "savings2"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("at most one SAVINGS question")
    }

    @Test
    fun `a consistency rule naming an unknown question or option is refused`() {
        val questions = listOf(question("objective"), question("willingness", Dimension.RISK_WILLINGNESS))
        val unknownQuestion = ConsistencyRule("c1", "ghost", setOf("a"), "willingness", setOf("a"), text())
        assertThatThrownBy { questionSet(questions, rules = listOf(unknownQuestion)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("unknown question ghost")
        val unknownOption = ConsistencyRule("c1", "objective", setOf("ghost"), "willingness", setOf("a"), text())
        assertThatThrownBy { questionSet(questions, rules = listOf(unknownOption)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("unknown option")
        val valid = ConsistencyRule("c1", "objective", setOf("a"), "willingness", setOf("b"), text())
        assertThat(questionSet(questions, rules = listOf(valid)).consistencyRules).hasSize(1)
    }

    @Test
    fun `every warning code must be worded`() {
        val questions = listOf(question("objective"))
        val incomplete = warnings().filter { it.code != WarningCode.PRODUCT_NOT_APPROPRIATE }
        assertThatThrownBy { questionSet(questions).copy(warnings = incomplete) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("must word every warning code")
    }

    @Test
    fun `localized text needs both languages and falls back to czech`() {
        assertThatThrownBy { LocalizedText(" ", "en") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { LocalizedText("cs", " ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(text().text("en")).isEqualTo("english")
        assertThat(text().text("EN-GB")).isEqualTo("english")
        assertThat(text().text("cs")).isEqualTo("cesky")
        assertThat(text().text(null)).isEqualTo("cesky")
        assertThat(text().text("de")).isEqualTo("cesky")
    }

    @Test
    fun `a question needs at least two unique options`() {
        assertThatThrownBy { question("q", options = listOf(option("a"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("at least two options")
        assertThatThrownBy { question("q", options = listOf(option("a"), option("a"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("option codes must be unique")
        assertThat(question("q").option("a")).isNotNull
        assertThat(question("q").option("ghost")).isNull()
    }

    @Test
    fun `instrumentClass is required for and only for knowledge and experience`() {
        assertThatThrownBy { question("q", Dimension.KNOWLEDGE) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("instrumentClass")
        assertThatThrownBy { question("q", Dimension.OBJECTIVE, instrumentClass = "EQUITY_FUNDS") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("instrumentClass")
        assertThat(question("q", Dimension.KNOWLEDGE, instrumentClass = "EQUITY_FUNDS").instrumentClass)
            .isEqualTo("EQUITY_FUNDS")
    }

    @Test
    fun `risk-bearing questions need a maxRiskClass on every option`() {
        assertThatThrownBy {
            question("q", Dimension.RISK_WILLINGNESS, options = listOf(option("a", null), option("b")))
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("every option needs maxRiskClass")
        assertThat(
            question(
                "q",
                Dimension.SUSTAINABILITY,
                options = listOf(
                    AnswerOption("a", text(), sustainability = SustainabilityMapping()),
                    AnswerOption("b", text(), sustainability = SustainabilityMapping()),
                ),
            ).dimension,
        ).isEqualTo(Dimension.SUSTAINABILITY)
    }

    @Test
    fun `loss capacity, savings and sustainability options need their payloads`() {
        assertThatThrownBy { question("q", Dimension.LOSS_CAPACITY) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("lossSharePercent")
        assertThatThrownBy { question("q", Dimension.SAVINGS) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("amountCzk")
        assertThatThrownBy { question("q", Dimension.SUSTAINABILITY) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("options need a mapping")
    }

    @Test
    fun `instrument scores must stay on the 0 to 3 scale`() {
        val scoring = { score: Int ->
            question(
                "q",
                Dimension.KNOWLEDGE,
                instrumentClass = "X",
                options = listOf(
                    AnswerOption("a", text(), score = score),
                    AnswerOption("b", text(), score = 1),
                ),
            )
        }
        assertThatThrownBy { scoring(-1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { scoring(4) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(scoring(0).options[0].score).isEqualTo(0)
        assertThat(scoring(Question.MAX_SCORE).options[0].score).isEqualTo(3)
    }

    @Test
    fun `answer option bounds are enforced`() {
        assertThatThrownBy { option(" ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { option("a", maxRisk = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { option("a", maxRisk = 8) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(option("a", maxRisk = 1).maxRiskClass).isEqualTo(1)
        assertThat(option("a", maxRisk = 7).maxRiskClass).isEqualTo(7)
        assertThatThrownBy { AnswerOption("a", text(), lossSharePercent = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { AnswerOption("a", text(), lossSharePercent = 101) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(AnswerOption("a", text(), lossSharePercent = 0).lossSharePercent).isEqualTo(0)
        assertThat(AnswerOption("a", text(), lossSharePercent = 100).lossSharePercent).isEqualTo(100)
        assertThatThrownBy { AnswerOption("a", text(), amountCzk = BigDecimal("-1")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(AnswerOption("a", text(), amountCzk = BigDecimal.ZERO).amountCzk).isEqualByComparingTo("0")
    }

    @Test
    fun `a taxonomy or SFDR preference needs a minimum share, PAI and none do not`() {
        assertThatThrownBy { SustainabilityMapping(setOf(SustainabilityCategory.TAXONOMY_ALIGNED)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { SustainabilityMapping(setOf(SustainabilityCategory.SFDR_SUSTAINABLE), 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { SustainabilityMapping(setOf(SustainabilityCategory.SFDR_SUSTAINABLE), 101) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(
            SustainabilityMapping(setOf(SustainabilityCategory.TAXONOMY_ALIGNED), 1).minSharePercent,
        ).isEqualTo(1)
        assertThat(
            SustainabilityMapping(setOf(SustainabilityCategory.SFDR_SUSTAINABLE), 100).minSharePercent,
        ).isEqualTo(100)
        assertThat(SustainabilityMapping(setOf(SustainabilityCategory.PAI_CONSIDERED)).minSharePercent).isNull()
        assertThat(SustainabilityMapping().categories).isEmpty()
    }
}
