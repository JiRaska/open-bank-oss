// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.domain

/**
 * DORA ICT-incident classification (Regulation (EU) 2022/2554 Art. 17(4), RTS (EU) 2025/301)
 * as reference DATA, not behaviour — first slice of issue #15752.
 *
 * The six materiality criteria named by the issue — clients affected, duration, geographic
 * spread, data loss, criticality of affected services, and economic impact — are modelled as
 * a threshold table ([IncidentClassificationCriteria]) plus an ordered rule table
 * ([IncidentCategoryRules]). The classifier ([IncidentClassifier]) is a pure function over
 * that data: same assessment in, same classification out, no clocks, no I/O, no framework
 * imports. Threshold values are indicative placeholders pending the ADR that owns them; the
 * ADR and the three report stages with deadline alerts land in later slices.
 */

/** One of the six DORA materiality criteria. */
enum class IncidentCriterion {
    CLIENTS_AFFECTED,
    DURATION_MINUTES,
    /** Share of the operating footprint (in percent) affected by the incident. */
    GEOGRAPHIC_SPREAD_PERCENT,
    DATA_LOSS_RECORDS,
    /** Count of T0 / money-path services whose operation is impaired. */
    CRITICAL_SERVICES_AFFECTED,
    ECONOMIC_IMPACT_EUR,
}

/** Graduated materiality of a single criterion. Descriptive names, not numeric ranks. */
enum class CriterionLevel { NONE, LIMITED, SIGNIFICANT, EXTENSIVE, SEVERE }

/**
 * One threshold row: [criterion] reaches at least [level] when its measured value is
 * >= [minimum]. The table is the only place thresholds live.
 */
data class CriterionThreshold(
    val criterion: IncidentCriterion,
    val level: CriterionLevel,
    val minimum: Long,
    val description: String,
)

/**
 * Threshold minimums as named constants — this is reference data, so every number is
 * labelled. Literal 1 ("any impact at all") and 2 stay inline: they are the fleet-ignored
 * defaults, not tuned values.
 */
private const val CLIENTS_SIGNIFICANT_MINIMUM = 100L
private const val CLIENTS_EXTENSIVE_MINIMUM = 10_000L
private const val CLIENTS_SEVERE_MINIMUM = 100_000L

private const val DURATION_LIMITED_MINIMUM = 5L
private const val DURATION_SIGNIFICANT_MINIMUM = 30L
private const val DURATION_EXTENSIVE_MINIMUM = 240L
private const val DURATION_SEVERE_MINIMUM = 1_440L

private const val SPREAD_SIGNIFICANT_MINIMUM = 10L
private const val SPREAD_EXTENSIVE_MINIMUM = 25L
private const val SPREAD_SEVERE_MINIMUM = 50L

private const val DATA_LOSS_SIGNIFICANT_MINIMUM = 100L
private const val DATA_LOSS_EXTENSIVE_MINIMUM = 10_000L
private const val DATA_LOSS_SEVERE_MINIMUM = 1_000_000L

private const val CRITICAL_SERVICES_EXTENSIVE_MINIMUM = 4L
private const val CRITICAL_SERVICES_SEVERE_MINIMUM = 8L

private const val ECONOMIC_LIMITED_MINIMUM = 10_000L
private const val ECONOMIC_SIGNIFICANT_MINIMUM = 100_000L
private const val ECONOMIC_EXTENSIVE_MINIMUM = 1_000_000L
private const val ECONOMIC_SEVERE_MINIMUM = 10_000_000L

object IncidentClassificationCriteria {
    val thresholds: List<CriterionThreshold> = listOf(
        CriterionThreshold(IncidentCriterion.CLIENTS_AFFECTED, CriterionLevel.LIMITED, 1, "any client affected"),
        CriterionThreshold(IncidentCriterion.CLIENTS_AFFECTED, CriterionLevel.SIGNIFICANT, CLIENTS_SIGNIFICANT_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.CLIENTS_AFFECTED, CriterionLevel.EXTENSIVE, CLIENTS_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.CLIENTS_AFFECTED, CriterionLevel.SEVERE, CLIENTS_SEVERE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DURATION_MINUTES, CriterionLevel.LIMITED, DURATION_LIMITED_MINIMUM, "minutes of service impairment"),
        CriterionThreshold(IncidentCriterion.DURATION_MINUTES, CriterionLevel.SIGNIFICANT, DURATION_SIGNIFICANT_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DURATION_MINUTES, CriterionLevel.EXTENSIVE, DURATION_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DURATION_MINUTES, CriterionLevel.SEVERE, DURATION_SEVERE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.GEOGRAPHIC_SPREAD_PERCENT, CriterionLevel.LIMITED, 1, "percent of the operating footprint"),
        CriterionThreshold(IncidentCriterion.GEOGRAPHIC_SPREAD_PERCENT, CriterionLevel.SIGNIFICANT, SPREAD_SIGNIFICANT_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.GEOGRAPHIC_SPREAD_PERCENT, CriterionLevel.EXTENSIVE, SPREAD_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.GEOGRAPHIC_SPREAD_PERCENT, CriterionLevel.SEVERE, SPREAD_SEVERE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DATA_LOSS_RECORDS, CriterionLevel.LIMITED, 1, "any lost or corrupted record"),
        CriterionThreshold(IncidentCriterion.DATA_LOSS_RECORDS, CriterionLevel.SIGNIFICANT, DATA_LOSS_SIGNIFICANT_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DATA_LOSS_RECORDS, CriterionLevel.EXTENSIVE, DATA_LOSS_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.DATA_LOSS_RECORDS, CriterionLevel.SEVERE, DATA_LOSS_SEVERE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.CRITICAL_SERVICES_AFFECTED, CriterionLevel.LIMITED, 1, "one T0 / money-path service impaired"),
        CriterionThreshold(IncidentCriterion.CRITICAL_SERVICES_AFFECTED, CriterionLevel.SIGNIFICANT, 2, ""),
        CriterionThreshold(IncidentCriterion.CRITICAL_SERVICES_AFFECTED, CriterionLevel.EXTENSIVE, CRITICAL_SERVICES_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.CRITICAL_SERVICES_AFFECTED, CriterionLevel.SEVERE, CRITICAL_SERVICES_SEVERE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.ECONOMIC_IMPACT_EUR, CriterionLevel.LIMITED, ECONOMIC_LIMITED_MINIMUM, "direct cost in EUR"),
        CriterionThreshold(IncidentCriterion.ECONOMIC_IMPACT_EUR, CriterionLevel.SIGNIFICANT, ECONOMIC_SIGNIFICANT_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.ECONOMIC_IMPACT_EUR, CriterionLevel.EXTENSIVE, ECONOMIC_EXTENSIVE_MINIMUM, ""),
        CriterionThreshold(IncidentCriterion.ECONOMIC_IMPACT_EUR, CriterionLevel.SEVERE, ECONOMIC_SEVERE_MINIMUM, ""),
    )
}

/** Measured impact of an incident along the six criteria. Absent dimensions default to zero. */
data class IncidentImpactAssessment(
    val clientsAffected: Long = 0,
    val downtimeMinutes: Long = 0,
    val geographicSpreadPercent: Long = 0,
    val dataLossRecords: Long = 0,
    val criticalServicesAffected: Long = 0,
    val economicImpactEur: Long = 0,
) {
    fun valueOf(criterion: IncidentCriterion): Long = when (criterion) {
        IncidentCriterion.CLIENTS_AFFECTED -> clientsAffected
        IncidentCriterion.DURATION_MINUTES -> downtimeMinutes
        IncidentCriterion.GEOGRAPHIC_SPREAD_PERCENT -> geographicSpreadPercent
        IncidentCriterion.DATA_LOSS_RECORDS -> dataLossRecords
        IncidentCriterion.CRITICAL_SERVICES_AFFECTED -> criticalServicesAffected
        IncidentCriterion.ECONOMIC_IMPACT_EUR -> economicImpactEur
    }
}

/**
 * One row of the category rule table. [matches] is a pure predicate over the assessment and
 * the highest criterion level reached; rules are evaluated in list order and the first
 * match wins, which is what makes the category assignment deterministic.
 */
data class CategoryRule(
    val category: IncidentCategory,
    val description: String,
    val matches: (IncidentImpactAssessment, CriterionLevel) -> Boolean,
)

object IncidentCategoryRules {
    val rules: List<CategoryRule> = listOf(
        CategoryRule(
            IncidentCategory.DATA_BREACH,
            "any data loss takes the personal-data branch, regardless of other dimensions",
        ) { assessment, _ -> assessment.dataLossRecords > 0 },
        CategoryRule(
            IncidentCategory.AVAILABILITY,
            "a T0 / money-path service down without data loss is an availability incident",
        ) { assessment, _ -> assessment.criticalServicesAffected > 0 },
        CategoryRule(
            IncidentCategory.OPERATIONAL_OUTAGE,
            "widespread impact (any criterion at EXTENSIVE or worse) with no data loss and no critical-service outage",
        ) { _, highest -> highest >= CriterionLevel.EXTENSIVE },
        CategoryRule(
            IncidentCategory.OTHER,
            "fallback for incidents that clear no earlier rule",
        ) { _, _ -> true },
    )
}

/** Outcome of [IncidentClassifier.classify]. */
data class IncidentClassification(
    val category: IncidentCategory,
    val severity: IncidentSeverity,
    /** P1/P2 — mirrors the admin-ui treatment of P1/P2 as "major" (issue #15752). */
    val majorIncident: Boolean,
    val levels: Map<IncidentCriterion, CriterionLevel>,
)

object IncidentClassifier {

    /** Highest [level] whose [minimum] the value reaches; NONE below the first threshold. */
    fun levelOf(criterion: IncidentCriterion, value: Long): CriterionLevel =
        IncidentClassificationCriteria.thresholds
            .filter { it.criterion == criterion && value >= it.minimum }
            .maxByOrNull { it.level.ordinal }
            ?.level ?: CriterionLevel.NONE

    /**
     * Deterministic mapping from an impact assessment to (category, severity, major flag).
     * Severity is driven by the highest criterion level; the category comes from the first
     * matching rule in [IncidentCategoryRules].
     */
    fun classify(assessment: IncidentImpactAssessment): IncidentClassification {
        val levels = IncidentCriterion.entries.associateWith { levelOf(it, assessment.valueOf(it)) }
        val highest = levels.values.maxBy { it.ordinal }
        val severity = when (highest) {
            CriterionLevel.SEVERE -> IncidentSeverity.P1_CRITICAL
            CriterionLevel.EXTENSIVE -> IncidentSeverity.P2_HIGH
            CriterionLevel.SIGNIFICANT -> IncidentSeverity.P3_MEDIUM
            else -> IncidentSeverity.P4_LOW
        }
        val category = IncidentCategoryRules.rules.first { it.matches(assessment, highest) }.category
        return IncidentClassification(
            category = category,
            severity = severity,
            majorIncident = severity == IncidentSeverity.P1_CRITICAL || severity == IncidentSeverity.P2_HIGH,
            levels = levels,
        )
    }
}
