// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.domain

import java.math.BigDecimal

/**
 * DORA ICT-incident materiality under Commission Delegated Regulation (EU) 2024/1772,
 * Articles 1–9: https://eur-lex.europa.eu/eli/reg_del/2024/1772/oj/eng .
 *
 * Regulatory major-incident classification is deliberately independent of operational P1–P4
 * severity. Null measurements mean UNKNOWN, never zero. Invalid measurements are rejected.
 */
enum class IncidentCriterion {
    CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
    REPUTATIONAL_IMPACT,
    DURATION_AND_SERVICE_DOWNTIME,
    GEOGRAPHICAL_SPREAD,
    DATA_LOSSES,
    ECONOMIC_IMPACT,
}

enum class ThresholdAssessment { NOT_MET, MET, UNKNOWN }
enum class IncidentClassificationStatus { COMPLETE, UNKNOWN }

/** Numeric boundaries from Article 9. STRICTLY_GREATER is material only above the limit. */
enum class ThresholdComparison { STRICTLY_GREATER, AT_LEAST }

data class NumericMaterialityThreshold(
    val criterion: IncidentCriterion,
    val metric: String,
    val limit: BigDecimal,
    val comparison: ThresholdComparison,
    val legalReference: String,
)

private const val TEN_PERCENT = 10L
private const val THIRTY_PERCENT = 30L
private const val CLIENT_COUNT_LIMIT = 100_000L
private const val INCIDENT_DURATION_LIMIT_MINUTES = 1_440L
private const val CRITICAL_DOWNTIME_LIMIT_MINUTES = 120L
private const val MEMBER_STATES_LIMIT = 2L
private const val ECONOMIC_IMPACT_LIMIT_EUR = 100_000L
private const val FULL_PERCENTAGE = 100L
private const val P1_MATERIALITY_COUNT = 4
private const val REQUIRED_ORDINARY_THRESHOLDS = 2

object IncidentClassificationCriteria {
    val numericThresholds: List<NumericMaterialityThreshold> = listOf(
        threshold(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
            "affected clients / all clients of service (%)",
            TEN_PERCENT,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(1)(a)",
        ),
        threshold(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
            "affected clients",
            CLIENT_COUNT_LIMIT,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(1)(b)",
        ),
        threshold(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
            "affected financial counterparts / all financial counterparts (%)",
            THIRTY_PERCENT,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(1)(c)",
        ),
        threshold(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
            "affected transactions / daily average count (%)",
            TEN_PERCENT,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(1)(d)",
        ),
        threshold(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS,
            "affected transaction amount / daily average value (%)",
            TEN_PERCENT,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(1)(e)",
        ),
        threshold(
            IncidentCriterion.DURATION_AND_SERVICE_DOWNTIME,
            "incident duration (minutes)",
            INCIDENT_DURATION_LIMIT_MINUTES,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(3)(a)",
        ),
        threshold(
            IncidentCriterion.DURATION_AND_SERVICE_DOWNTIME,
            "critical service downtime (minutes)",
            CRITICAL_DOWNTIME_LIMIT_MINUTES,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(3)(b)",
        ),
        threshold(
            IncidentCriterion.GEOGRAPHICAL_SPREAD,
            "affected Member States",
            MEMBER_STATES_LIMIT,
            ThresholdComparison.AT_LEAST,
            "Article 9(4)",
        ),
        threshold(
            IncidentCriterion.ECONOMIC_IMPACT,
            "costs and losses (EUR)",
            ECONOMIC_IMPACT_LIMIT_EUR,
            ThresholdComparison.STRICTLY_GREATER,
            "Article 9(6)",
        ),
    )

    private fun threshold(
        criterion: IncidentCriterion,
        metric: String,
        limit: Long,
        comparison: ThresholdComparison,
        legalReference: String,
    ) = NumericMaterialityThreshold(criterion, metric, BigDecimal.valueOf(limit), comparison, legalReference)
}

data class ClientImpact(val affected: Long? = null, val totalUsingService: Long? = null)

data class FinancialCounterpartImpact(val affected: Long? = null, val total: Long? = null)

data class TransactionImpact(
    val affectedCount: Long? = null,
    val dailyAverageCount: Long? = null,
    val affectedAmountEur: BigDecimal? = null,
    val dailyAverageAmountEur: BigDecimal? = null,
)

data class ClientsCounterpartsTransactionsImpact(
    val clients: ClientImpact = ClientImpact(),
    val financialCounterparts: FinancialCounterpartImpact = FinancialCounterpartImpact(),
    val transactions: TransactionImpact = TransactionImpact(),
    /** Relevance is assessed under Article 1(3), not inferred from the affected count. */
    val relevantClientOrCounterpartAffected: Boolean? = null,
)

/** Article 2(1)(a)–(d); an empty set means affirmatively no reputational impact. */
enum class ReputationalImpactCondition {
    MEDIA_COVERAGE,
    REPETITIVE_COMPLAINTS,
    REGULATORY_REQUIREMENTS_AT_RISK,
    MATERIAL_LOSS_OF_CLIENTS_OR_COUNTERPARTS,
}

data class ReputationalImpact(val conditions: Set<ReputationalImpactCondition>? = null)

data class DurationImpact(val incidentDurationMinutes: Long? = null, val criticalServiceDowntimeMinutes: Long? = null)

data class GeographicalImpact(val affectedMemberStates: Int? = null)

/** Article 5 impact types; availability and integrity do not imply confidentiality loss. */
enum class DataImpactType { AVAILABILITY, AUTHENTICITY, INTEGRITY, CONFIDENTIALITY }

data class DataImpactAssessment(
    val impacts: Set<DataImpactType>? = null,
    /** Article 9(5)(a): adverse business-objective or regulatory effect of an Article 5 impact. */
    val adverseBusinessOrRegulatoryImpact: Boolean? = null,
    /** Article 9(5)(b): successful, malicious, unauthorised access which may result in data losses. */
    val successfulMaliciousUnauthorizedAccessMayCauseDataLoss: Boolean? = null,
    /** Independent GDPR/ePrivacy assessment; never inferred from [impacts] or [category]. */
    val personalDataBreach: Boolean? = null,
)

data class EconomicImpact(val costsAndLossesEur: BigDecimal? = null)

/** All values are nullable so an omitted measurement remains UNKNOWN rather than becoming zero. */
data class IncidentImpactAssessment(
    val clientsCounterpartsTransactions: ClientsCounterpartsTransactionsImpact =
        ClientsCounterpartsTransactionsImpact(),
    val reputationalImpact: ReputationalImpact = ReputationalImpact(),
    val durationImpact: DurationImpact = DurationImpact(),
    val geographicalImpact: GeographicalImpact = GeographicalImpact(),
    val dataImpact: DataImpactAssessment = DataImpactAssessment(),
    val economicImpact: EconomicImpact = EconomicImpact(),
    /** Article 6(a)/(b) input; Article 6(c) is independently derived from malicious access. */
    val criticalServicesAffected: Boolean? = null,
)

data class IncidentClassification(
    val status: IncidentClassificationStatus,
    /** Null during UNKNOWN so incomplete input cannot be mistaken for a benign category. */
    val category: IncidentCategory?,
    /** Operational severity only; null during UNKNOWN. It never determines [majorIncident]. */
    val severity: IncidentSeverity?,
    /** Article 8(1), evaluated with three-valued logic. Null means the result cannot be determined. */
    val majorIncident: Boolean?,
    val materiality: Map<IncidentCriterion, ThresholdAssessment>,
    val personalDataBreach: Boolean?,
)

object IncidentClassifier {

    fun classify(assessment: IncidentImpactAssessment): IncidentClassification {
        IncidentAssessmentValidator.validate(assessment)
        val evaluation = IncidentMateriality.evaluate(assessment)
        val materiality = evaluation.materiality
        val complete = assessment.criticalServicesAffected != null &&
            assessment.dataImpact.personalDataBreach != null &&
            materiality.values.none { it == ThresholdAssessment.UNKNOWN }
        if (!complete) {
            return IncidentClassification(
                status = IncidentClassificationStatus.UNKNOWN,
                category = null,
                severity = null,
                majorIncident = evaluation.majorIncident,
                materiality = materiality,
                personalDataBreach = assessment.dataImpact.personalDataBreach,
            )
        }
        return IncidentClassification(
            status = IncidentClassificationStatus.COMPLETE,
            category = IncidentMateriality.categoryOf(assessment, materiality),
            severity = IncidentMateriality.operationalSeverity(
                materiality.values.count {
                    it == ThresholdAssessment.MET
                },
            ),
            majorIncident = evaluation.majorIncident,
            materiality = materiality,
            personalDataBreach = assessment.dataImpact.personalDataBreach,
        )
    }
}

private data class MaterialityEvaluation(
    val materiality: Map<IncidentCriterion, ThresholdAssessment>,
    val majorIncident: Boolean?,
)

private object IncidentMateriality {
    fun evaluate(assessment: IncidentImpactAssessment): MaterialityEvaluation = with(ThresholdLogic) {
        val parties = partiesThreshold(assessment.clientsCounterpartsTransactions)
        val reputation = stateOf(assessment.reputationalImpact.conditions?.isNotEmpty())
        val duration = anyOf(
            strictlyGreater(assessment.durationImpact.incidentDurationMinutes, INCIDENT_DURATION_LIMIT_MINUTES),
            strictlyGreater(assessment.durationImpact.criticalServiceDowntimeMinutes, CRITICAL_DOWNTIME_LIMIT_MINUTES),
        )
        val geography = atLeast(assessment.geographicalImpact.affectedMemberStates, MEMBER_STATES_LIMIT.toInt())
        val adverseData = adverseDataThreshold(assessment.dataImpact)
        val maliciousDataAccess = stateOf(assessment.dataImpact.successfulMaliciousUnauthorizedAccessMayCauseDataLoss)
        val economic = strictlyGreater(
            assessment.economicImpact.costsAndLossesEur,
            BigDecimal.valueOf(ECONOMIC_IMPACT_LIMIT_EUR),
        )
        val materiality = linkedMapOf(
            IncidentCriterion.CLIENTS_FINANCIAL_COUNTERPARTS_TRANSACTIONS to parties,
            IncidentCriterion.REPUTATIONAL_IMPACT to reputation,
            IncidentCriterion.DURATION_AND_SERVICE_DOWNTIME to duration,
            IncidentCriterion.GEOGRAPHICAL_SPREAD to geography,
            IncidentCriterion.DATA_LOSSES to anyOf(adverseData, maliciousDataAccess),
            IncidentCriterion.ECONOMIC_IMPACT to economic,
        )
        MaterialityEvaluation(
            materiality = materiality,
            majorIncident = majorIncident(
                assessment.criticalServicesAffected,
                maliciousDataAccess,
                adverseData,
                materiality,
            ),
        )
    }

    private fun partiesThreshold(impact: ClientsCounterpartsTransactionsImpact): ThresholdAssessment =
        with(ThresholdLogic) {
            anyOf(
                percentageGreater(impact.clients.affected, impact.clients.totalUsingService, TEN_PERCENT),
                strictlyGreater(impact.clients.affected, CLIENT_COUNT_LIMIT),
                percentageGreater(
                    impact.financialCounterparts.affected,
                    impact.financialCounterparts.total,
                    THIRTY_PERCENT,
                ),
                percentageGreater(
                    impact.transactions.affectedCount,
                    impact.transactions.dailyAverageCount,
                    TEN_PERCENT,
                ),
                percentageGreater(
                    impact.transactions.affectedAmountEur,
                    impact.transactions.dailyAverageAmountEur,
                    TEN_PERCENT,
                ),
                stateOf(impact.relevantClientOrCounterpartAffected),
            )
        }

    private fun adverseDataThreshold(impact: DataImpactAssessment): ThresholdAssessment = when {
        impact.adverseBusinessOrRegulatoryImpact == true -> ThresholdAssessment.MET
        impact.impacts == null -> ThresholdAssessment.UNKNOWN
        impact.impacts.isEmpty() -> ThresholdAssessment.NOT_MET
        else -> ThresholdLogic.stateOf(impact.adverseBusinessOrRegulatoryImpact)
    }

    private fun majorIncident(
        criticalServicesAffected: Boolean?,
        maliciousDataAccess: ThresholdAssessment,
        adverseData: ThresholdAssessment,
        materiality: Map<IncidentCriterion, ThresholdAssessment>,
    ): Boolean? {
        // Article 8(1)(b)'s "other" thresholds exclude Article 9(5)(b), but include 9(5)(a).
        val ordinary = materiality.filterKeys { it != IncidentCriterion.DATA_LOSSES }.values + adverseData
        val met = ordinary.count { it == ThresholdAssessment.MET }
        val unknown = ordinary.count { it == ThresholdAssessment.UNKNOWN }
        val twoOrdinary = when {
            met >= REQUIRED_ORDINARY_THRESHOLDS -> ThresholdAssessment.MET
            met + unknown < REQUIRED_ORDINARY_THRESHOLDS -> ThresholdAssessment.NOT_MET
            else -> ThresholdAssessment.UNKNOWN
        }
        return with(ThresholdLogic) {
            val article6Criticality = anyOf(stateOf(criticalServicesAffected), maliciousDataAccess)
            and(article6Criticality, anyOf(maliciousDataAccess, twoOrdinary)).toBoolean()
        }
    }

    fun categoryOf(
        assessment: IncidentImpactAssessment,
        materiality: Map<IncidentCriterion, ThresholdAssessment>,
    ): IncidentCategory {
        val impacts = assessment.dataImpact.impacts.orEmpty()
        return when {
            DataImpactType.CONFIDENTIALITY in impacts -> IncidentCategory.DATA_BREACH
            DataImpactType.AVAILABILITY in impacts -> IncidentCategory.AVAILABILITY
            DataImpactType.INTEGRITY in impacts -> IncidentCategory.INTEGRITY
            DataImpactType.AUTHENTICITY in impacts -> IncidentCategory.AUTHENTICITY
            assessment.dataImpact.successfulMaliciousUnauthorizedAccessMayCauseDataLoss == true ->
                IncidentCategory.UNAUTHORIZED_ACCESS
            assessment.criticalServicesAffected == true -> IncidentCategory.AVAILABILITY
            materiality.values.any { it == ThresholdAssessment.MET } -> IncidentCategory.OPERATIONAL_OUTAGE
            else -> IncidentCategory.OTHER
        }
    }

    /** Internal operational policy, not a DORA threshold or major-incident rule. */
    fun operationalSeverity(materialThresholdsMet: Int): IncidentSeverity = when {
        materialThresholdsMet >= P1_MATERIALITY_COUNT -> IncidentSeverity.P1_CRITICAL
        materialThresholdsMet >= 2 -> IncidentSeverity.P2_HIGH
        materialThresholdsMet == 1 -> IncidentSeverity.P3_MEDIUM
        else -> IncidentSeverity.P4_LOW
    }
}

private object IncidentAssessmentValidator {
    fun validate(assessment: IncidentImpactAssessment) {
        val parties = assessment.clientsCounterpartsTransactions
        nonNegative("clients affected", parties.clients.affected)
        nonNegative("total clients", parties.clients.totalUsingService)
        nonNegative("counterparts affected", parties.financialCounterparts.affected)
        nonNegative("total counterparts", parties.financialCounterparts.total)
        nonNegative("transactions affected", parties.transactions.affectedCount)
        nonNegative("daily average transactions", parties.transactions.dailyAverageCount)
        nonNegative("affected transaction amount", parties.transactions.affectedAmountEur)
        nonNegative("daily average transaction amount", parties.transactions.dailyAverageAmountEur)
        nonNegative("incident duration", assessment.durationImpact.incidentDurationMinutes)
        nonNegative("critical service downtime", assessment.durationImpact.criticalServiceDowntimeMinutes)
        nonNegative("affected Member States", assessment.geographicalImpact.affectedMemberStates)
        nonNegative("economic impact", assessment.economicImpact.costsAndLossesEur)
        requireNotGreaterThanAffectedTotal(parties.clients.affected, parties.clients.totalUsingService, "clients")
        requireNotGreaterThanAffectedTotal(
            parties.financialCounterparts.affected,
            parties.financialCounterparts.total,
            "financial counterparts",
        )
        require(
            assessment.dataImpact.impacts == null ||
                assessment.dataImpact.impacts.isNotEmpty() ||
                assessment.dataImpact.adverseBusinessOrRegulatoryImpact != true,
        ) { "Adverse data impact requires at least one Article 5 impact type" }
    }

    private fun requireNotGreaterThanAffectedTotal(affected: Long?, total: Long?, name: String) {
        require(affected == null || total == null || affected <= total) { "Affected $name cannot exceed total $name" }
    }

    private fun nonNegative(name: String, value: Long?) {
        require(value == null || value >= 0) { "$name cannot be negative" }
    }

    private fun nonNegative(name: String, value: Int?) {
        require(value == null || value >= 0) { "$name cannot be negative" }
    }

    private fun nonNegative(name: String, value: BigDecimal?) {
        require(value == null || value >= BigDecimal.ZERO) { "$name cannot be negative" }
    }
}

private object ThresholdLogic {
    fun percentageGreater(affected: Long?, total: Long?, percent: Long): ThresholdAssessment =
        percentageGreater(affected?.let(BigDecimal::valueOf), total?.let(BigDecimal::valueOf), percent)

    fun percentageGreater(affected: BigDecimal?, total: BigDecimal?, percent: Long): ThresholdAssessment {
        if (affected == null || total == null) return ThresholdAssessment.UNKNOWN
        return stateOf(
            affected.multiply(BigDecimal.valueOf(FULL_PERCENTAGE)) > total.multiply(BigDecimal.valueOf(percent)),
        )
    }

    fun strictlyGreater(value: Long?, limit: Long): ThresholdAssessment = stateOf(value?.let { it > limit })

    fun strictlyGreater(value: BigDecimal?, limit: BigDecimal): ThresholdAssessment = stateOf(value?.let { it > limit })

    fun atLeast(value: Int?, limit: Int): ThresholdAssessment = stateOf(value?.let { it >= limit })

    fun stateOf(value: Boolean?): ThresholdAssessment = when (value) {
        true -> ThresholdAssessment.MET
        false -> ThresholdAssessment.NOT_MET
        null -> ThresholdAssessment.UNKNOWN
    }

    fun anyOf(vararg states: ThresholdAssessment): ThresholdAssessment = when {
        states.any { it == ThresholdAssessment.MET } -> ThresholdAssessment.MET
        states.any { it == ThresholdAssessment.UNKNOWN } -> ThresholdAssessment.UNKNOWN
        else -> ThresholdAssessment.NOT_MET
    }

    fun and(left: ThresholdAssessment, right: ThresholdAssessment): ThresholdAssessment = when {
        left == ThresholdAssessment.NOT_MET || right == ThresholdAssessment.NOT_MET -> ThresholdAssessment.NOT_MET
        left == ThresholdAssessment.UNKNOWN || right == ThresholdAssessment.UNKNOWN -> ThresholdAssessment.UNKNOWN
        else -> ThresholdAssessment.MET
    }

    fun ThresholdAssessment.toBoolean(): Boolean? = when (this) {
        ThresholdAssessment.MET -> true
        ThresholdAssessment.NOT_MET -> false
        ThresholdAssessment.UNKNOWN -> null
    }
}
