// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.domain

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.util.stream.Stream

/** Delegated Regulation (EU) 2024/1772, Articles 1–9. */
class IncidentClassifierTest {

    @Test
    fun `reference table exposes all nine Article 9 numeric boundaries`() {
        val thresholds = IncidentClassificationCriteria.numericThresholds

        assertThat(thresholds).hasSize(9)
        assertThat(thresholds.map { it.legalReference }).containsExactly(
            "Article 9(1)(a)",
            "Article 9(1)(b)",
            "Article 9(1)(c)",
            "Article 9(1)(d)",
            "Article 9(1)(e)",
            "Article 9(3)(a)",
            "Article 9(3)(b)",
            "Article 9(4)",
            "Article 9(6)",
        )
        assertThat(thresholds.map { it.limit }).containsExactly(
            eur(10),
            eur(100_000),
            eur(30),
            eur(10),
            eur(10),
            eur(1_440),
            eur(120),
            eur(2),
            eur(100_000),
        )
        assertThat(thresholds.map { it.comparison }).containsExactly(
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.STRICTLY_GREATER,
            ThresholdComparison.AT_LEAST,
            ThresholdComparison.STRICTLY_GREATER,
        )
    }

    @ParameterizedTest
    @MethodSource("numericBoundaryCases")
    fun `numeric DORA thresholds use their legal boundary and comparison`(
        criterion: IncidentCriterion,
        assessment: IncidentImpactAssessment,
        expected: ThresholdAssessment,
    ) {
        assertThat(IncidentClassifier.classify(assessment).materiality[criterion]).isEqualTo(expected)
    }

    @ParameterizedTest
    @EnumSource(ReputationalImpactCondition::class)
    fun `each Article 2 condition meets the reputational threshold`(condition: ReputationalImpactCondition) {
        val assessment = completeAssessment().copy(reputationalImpact = ReputationalImpact(setOf(condition)))

        assertThat(IncidentClassifier.classify(assessment).materiality[IncidentCriterion.REPUTATIONAL_IMPACT])
            .isEqualTo(ThresholdAssessment.MET)
    }

    @ParameterizedTest
    @EnumSource(DataImpactType::class)
    fun `each Article 5 impact with adverse effect meets the data threshold`(impact: DataImpactType) {
        val assessment = completeAssessment().copy(
            dataImpact = DataImpactAssessment(
                impacts = setOf(impact),
                adverseBusinessOrRegulatoryImpact = true,
                successfulMaliciousUnauthorizedAccessMayCauseDataLoss = false,
                personalDataBreach = false,
            ),
        )

        assertThat(IncidentClassifier.classify(assessment).materiality[IncidentCriterion.DATA_LOSSES])
            .isEqualTo(ThresholdAssessment.MET)
    }

    @Test
    fun `major incident requires critical services and two ordinary materiality thresholds`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = true,
                durationImpact = DurationImpact(incidentDurationMinutes = 0, criticalServiceDowntimeMinutes = 121),
                economicImpact = EconomicImpact(eur(100_001)),
            ),
        )

        assertThat(classification.majorIncident).isTrue()
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P2_HIGH)
    }

    @Test
    fun `operational severity alone never makes an incident major without critical services`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    clients = ClientImpact(affected = 100_001, totalUsingService = 1_000_000),
                ),
            ),
        )

        assertThat(classification.severity).isEqualTo(IncidentSeverity.P3_MEDIUM)
        assertThat(classification.majorIncident).isFalse()
    }

    @Test
    fun `critical services and only one ordinary threshold are not major`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = true,
                economicImpact = EconomicImpact(eur(100_001)),
            ),
        )

        assertThat(classification.majorIncident).isFalse()
    }

    @Test
    fun `critical services and Article 9 5 b malicious access are independently major`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = true,
                dataImpact = completeData().copy(successfulMaliciousUnauthorizedAccessMayCauseDataLoss = true),
            ),
        )

        assertThat(classification.majorIncident).isTrue()
        assertThat(classification.category).isEqualTo(IncidentCategory.UNAUTHORIZED_ACCESS)
    }

    @Test
    fun `malicious access satisfies Article 6 c without other critical services`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = false,
                dataImpact = completeData().copy(successfulMaliciousUnauthorizedAccessMayCauseDataLoss = true),
            ),
        )

        assertThat(classification.majorIncident).isTrue()
    }

    @Test
    fun `malicious access proves major incident when other critical services are unknown`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = null,
                dataImpact = completeData().copy(successfulMaliciousUnauthorizedAccessMayCauseDataLoss = true),
            ),
        )

        assertThat(classification.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(classification.majorIncident).isTrue()
    }

    @Test
    fun `availability and integrity impacts are not data breaches`() {
        val availability = IncidentClassifier.classify(
            completeAssessment().copy(dataImpact = completeData().copy(impacts = setOf(DataImpactType.AVAILABILITY))),
        )
        val integrity = IncidentClassifier.classify(
            completeAssessment().copy(dataImpact = completeData().copy(impacts = setOf(DataImpactType.INTEGRITY))),
        )

        assertThat(availability.category).isEqualTo(IncidentCategory.AVAILABILITY)
        assertThat(integrity.category).isEqualTo(IncidentCategory.INTEGRITY)
        assertThat(availability.personalDataBreach).isFalse()
        assertThat(integrity.personalDataBreach).isFalse()
    }

    @Test
    fun `confidentiality impact is a data breach but not automatically a personal data breach`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                dataImpact = completeData().copy(impacts = setOf(DataImpactType.CONFIDENTIALITY)),
            ),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.DATA_BREACH)
        assertThat(classification.personalDataBreach).isFalse()
    }

    @Test
    fun `personal data breach is an explicit independent assessment`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                dataImpact = completeData().copy(
                    impacts = setOf(DataImpactType.AVAILABILITY),
                    personalDataBreach = true,
                ),
            ),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.AVAILABILITY)
        assertThat(classification.personalDataBreach).isTrue()
    }

    @Test
    fun `remaining category precedence and P1 policy are explicit`() {
        val authenticity = IncidentClassifier.classify(
            completeAssessment().copy(dataImpact = completeData().copy(impacts = setOf(DataImpactType.AUTHENTICITY))),
        )
        val criticalOutage = IncidentClassifier.classify(
            completeAssessment().copy(criticalServicesAffected = true),
        )
        val operationalOutage = IncidentClassifier.classify(
            completeAssessment().copy(
                reputationalImpact = ReputationalImpact(setOf(ReputationalImpactCondition.MEDIA_COVERAGE)),
            ),
        )
        val p1 = IncidentClassifier.classify(
            completeAssessment().copy(
                reputationalImpact = ReputationalImpact(setOf(ReputationalImpactCondition.MEDIA_COVERAGE)),
                durationImpact = DurationImpact(incidentDurationMinutes = 1_441, criticalServiceDowntimeMinutes = 0),
                geographicalImpact = GeographicalImpact(affectedMemberStates = 2),
                economicImpact = EconomicImpact(eur(100_001)),
            ),
        )

        assertThat(authenticity.category).isEqualTo(IncidentCategory.AUTHENTICITY)
        assertThat(criticalOutage.category).isEqualTo(IncidentCategory.AVAILABILITY)
        assertThat(operationalOutage.category).isEqualTo(IncidentCategory.OPERATIONAL_OUTAGE)
        assertThat(p1.severity).isEqualTo(IncidentSeverity.P1_CRITICAL)
    }

    @Test
    fun `Article 1 relevant party independently meets the parties threshold`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(relevantClientOrCounterpartAffected = true),
            ),
        )

        assertThat(classification.materiality[IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS])
            .isEqualTo(ThresholdAssessment.MET)
    }

    @Test
    fun `default assessment is UNKNOWN instead of P4 OTHER false`() {
        val classification = IncidentClassifier.classify(IncidentImpactAssessment())

        assertThat(classification.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(classification.category).isNull()
        assertThat(classification.severity).isNull()
        assertThat(classification.majorIncident).isNull()
        assertThat(classification.materiality.values).containsOnly(ThresholdAssessment.UNKNOWN)
    }

    @Test
    fun `one missing measurement makes the classification UNKNOWN`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                economicImpact = EconomicImpact(null),
                criticalServicesAffected = true,
                reputationalImpact = ReputationalImpact(setOf(ReputationalImpactCondition.MEDIA_COVERAGE)),
            ),
        )

        assertThat(classification.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(classification.category).isNull()
        assertThat(classification.severity).isNull()
        assertThat(classification.majorIncident).isNull()
        assertThat(classification.materiality[IncidentCriterion.ECONOMIC_IMPACT]).isEqualTo(ThresholdAssessment.UNKNOWN)
    }

    @Test
    fun `known major remains visible when another measurement is unknown`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = true,
                economicImpact = EconomicImpact(null),
                reputationalImpact = ReputationalImpact(setOf(ReputationalImpactCondition.MEDIA_COVERAGE)),
                geographicalImpact = GeographicalImpact(affectedMemberStates = 2),
            ),
        )

        assertThat(classification.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(classification.majorIncident).isTrue()
        assertThat(classification.category).isNull()
        assertThat(classification.severity).isNull()
    }

    @Test
    fun `unknown impact type with Article 9 5 a adverse effect proves major incident`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = true,
                reputationalImpact = ReputationalImpact(
                    setOf(ReputationalImpactCondition.MEDIA_COVERAGE),
                ),
                dataImpact = completeData().copy(
                    impacts = null,
                    adverseBusinessOrRegulatoryImpact = true,
                    successfulMaliciousUnauthorizedAccessMayCauseDataLoss = false,
                ),
            ),
        )

        assertThat(classification.materiality[IncidentCriterion.DATA_LOSSES]).isEqualTo(ThresholdAssessment.MET)
        assertThat(classification.majorIncident).isTrue()
    }

    @ParameterizedTest
    @MethodSource("invalidAssessments")
    fun `invalid or impossible measurements are rejected`(assessment: IncidentImpactAssessment) {
        assertThatThrownBy { IncidentClassifier.classify(assessment) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an unassessed adverse effect or personal breach remains UNKNOWN`() {
        val adverseUnknown = IncidentClassifier.classify(
            completeAssessment().copy(
                dataImpact = completeData().copy(
                    impacts = setOf(DataImpactType.INTEGRITY),
                    adverseBusinessOrRegulatoryImpact = null,
                ),
            ),
        )
        val personalBreachUnknown = IncidentClassifier.classify(
            completeAssessment().copy(dataImpact = completeData().copy(personalDataBreach = null)),
        )

        assertThat(adverseUnknown.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(adverseUnknown.materiality[IncidentCriterion.DATA_LOSSES]).isEqualTo(ThresholdAssessment.UNKNOWN)
        assertThat(personalBreachUnknown.status).isEqualTo(IncidentClassificationStatus.UNKNOWN)
        assertThat(personalBreachUnknown.personalDataBreach).isNull()
    }

    @Test
    fun `unknown criticality cannot prove major even with two ordinary thresholds`() {
        val classification = IncidentClassifier.classify(
            completeAssessment().copy(
                criticalServicesAffected = null,
                reputationalImpact = ReputationalImpact(setOf(ReputationalImpactCondition.MEDIA_COVERAGE)),
                geographicalImpact = GeographicalImpact(affectedMemberStates = 2),
            ),
        )

        assertThat(classification.majorIncident).isNull()
    }

    @Test
    fun `a complete zero assessment is P4 OTHER and not major`() {
        val classification = IncidentClassifier.classify(completeAssessment())

        assertThat(classification.status).isEqualTo(IncidentClassificationStatus.COMPLETE)
        assertThat(classification.category).isEqualTo(IncidentCategory.OTHER)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P4_LOW)
        assertThat(classification.majorIncident).isFalse()
        assertThat(classification.materiality.values).containsOnly(ThresholdAssessment.NOT_MET)
    }

    @Test
    fun `classify is deterministic for the same assessment`() {
        val assessment = completeAssessment().copy(
            criticalServicesAffected = true,
            durationImpact = DurationImpact(incidentDurationMinutes = 1_441, criticalServiceDowntimeMinutes = 121),
            economicImpact = EconomicImpact(eur(250_000)),
        )

        assertThat(IncidentClassifier.classify(assessment)).isEqualTo(IncidentClassifier.classify(assessment))
    }

    companion object {
        private data class NumericThreshold(
            val criterion: IncidentCriterion,
            val threshold: Long,
            val atIsMet: Boolean = false,
            val change: (IncidentImpactAssessment, Long) -> IncidentImpactAssessment,
        )

        private val numericThresholds = listOf(
            NumericThreshold(IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS, 100_000) { a, v ->
                a.copy(clientsCounterpartsTransactions = completeParties().copy(clients = ClientImpact(v, 1_000_000)))
            },
            NumericThreshold(IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS, 10) { a, v ->
                a.copy(clientsCounterpartsTransactions = completeParties().copy(clients = ClientImpact(v, 100)))
            },
            NumericThreshold(IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS, 30) { a, v ->
                a.copy(
                    clientsCounterpartsTransactions = completeParties().copy(
                        financialCounterparts = FinancialCounterpartImpact(v, 100),
                    ),
                )
            },
            NumericThreshold(IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS, 10) { a, v ->
                a.copy(
                    clientsCounterpartsTransactions = completeParties().copy(
                        transactions = completeTransactions().copy(affectedCount = v, dailyAverageCount = 100),
                    ),
                )
            },
            NumericThreshold(IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS, 10) { a, v ->
                a.copy(
                    clientsCounterpartsTransactions = completeParties().copy(
                        transactions = completeTransactions().copy(
                            affectedAmountEur = eur(v),
                            dailyAverageAmountEur = eur(100),
                        ),
                    ),
                )
            },
            NumericThreshold(IncidentCriterion.DURATION_AND_SERVICE_DOWNTIME, 1_440) { a, v ->
                a.copy(durationImpact = DurationImpact(incidentDurationMinutes = v, criticalServiceDowntimeMinutes = 0))
            },
            NumericThreshold(IncidentCriterion.DURATION_AND_SERVICE_DOWNTIME, 120) { a, v ->
                a.copy(durationImpact = DurationImpact(incidentDurationMinutes = 0, criticalServiceDowntimeMinutes = v))
            },
            NumericThreshold(IncidentCriterion.GEOGRAPHICAL_SPREAD, 2, atIsMet = true) { a, v ->
                a.copy(geographicalImpact = GeographicalImpact(affectedMemberStates = v.toInt()))
            },
            NumericThreshold(IncidentCriterion.ECONOMIC_IMPACT, 100_000) { a, v ->
                a.copy(economicImpact = EconomicImpact(eur(v)))
            },
        )

        @JvmStatic
        fun numericBoundaryCases(): Stream<Arguments> = numericThresholds.stream().flatMap { threshold ->
            (-1L..1L).map { delta ->
                val expected = when {
                    delta < 0 -> ThresholdAssessment.NOT_MET
                    delta == 0L && threshold.atIsMet -> ThresholdAssessment.MET
                    delta == 0L -> ThresholdAssessment.NOT_MET
                    else -> ThresholdAssessment.MET
                }
                Arguments.of(
                    threshold.criterion,
                    threshold.change(completeAssessment(), threshold.threshold + delta),
                    expected,
                )
            }.stream()
        }

        @JvmStatic
        fun invalidAssessments(): Stream<Arguments> = listOf(
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(clients = ClientImpact(-1, 100)),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(clients = ClientImpact(101, 100)),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    financialCounterparts = FinancialCounterpartImpact(-1, 100),
                ),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    financialCounterparts = FinancialCounterpartImpact(101, 100),
                ),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    transactions = completeTransactions().copy(affectedCount = -1),
                ),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    transactions = completeTransactions().copy(dailyAverageCount = -1),
                ),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    transactions = completeTransactions().copy(affectedAmountEur = eur(-1)),
                ),
            ),
            completeAssessment().copy(
                clientsCounterpartsTransactions = completeParties().copy(
                    transactions = completeTransactions().copy(dailyAverageAmountEur = eur(-1)),
                ),
            ),
            completeAssessment().copy(durationImpact = DurationImpact(-1, 0)),
            completeAssessment().copy(durationImpact = DurationImpact(0, -1)),
            completeAssessment().copy(geographicalImpact = GeographicalImpact(-1)),
            completeAssessment().copy(economicImpact = EconomicImpact(eur(-1))),
            completeAssessment().copy(dataImpact = completeData().copy(adverseBusinessOrRegulatoryImpact = true)),
        ).map(Arguments::of).stream()

        private fun completeAssessment() = IncidentImpactAssessment(
            clientsCounterpartsTransactions = completeParties(),
            reputationalImpact = ReputationalImpact(emptySet()),
            durationImpact = DurationImpact(incidentDurationMinutes = 0, criticalServiceDowntimeMinutes = 0),
            geographicalImpact = GeographicalImpact(affectedMemberStates = 0),
            dataImpact = completeData(),
            economicImpact = EconomicImpact(eur(0)),
            criticalServicesAffected = false,
        )

        private fun completeParties() = ClientsCounterpartsTransactionsImpact(
            clients = ClientImpact(affected = 0, totalUsingService = 1_000),
            financialCounterparts = FinancialCounterpartImpact(affected = 0, total = 100),
            transactions = completeTransactions(),
            relevantClientOrCounterpartAffected = false,
        )

        private fun completeTransactions() = TransactionImpact(
            affectedCount = 0,
            dailyAverageCount = 100,
            affectedAmountEur = eur(0),
            dailyAverageAmountEur = eur(1_000),
        )

        private fun completeData() = DataImpactAssessment(
            impacts = emptySet(),
            adverseBusinessOrRegulatoryImpact = false,
            successfulMaliciousUnauthorizedAccessMayCauseDataLoss = false,
            personalDataBreach = false,
        )

        private fun eur(value: Long): BigDecimal = BigDecimal.valueOf(value)
    }
}
