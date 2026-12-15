// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Issue #15752 (first slice): the DORA classification criteria as reference data and the
 * deterministic classifier over them.
 */

// Sample magnitudes as named constants — detekt MagicNumber applies to src/test as well.
private const val JUST_BELOW_EXTENSIVE_CLIENTS = 9_999L
private const val EXTENSIVE_CLIENTS = 10_000L
private const val SEVERE_CLIENTS = 500_000L
private const val SEVERE_DOWNTIME_MINUTES = 2_000L
private const val SEVERE_CRITICAL_SERVICES = 8L
private const val SOME_CRITICAL_SERVICES = 3L
private const val SEVERE_CLIENT_SPREAD = 150_000L
private const val DETERMINISM_SAMPLE_CLIENTS = 5_000L
private const val DETERMINISM_SAMPLE_DOWNTIME = 300L
private const val DETERMINISM_SAMPLE_SPREAD = 30L
private const val DETERMINISM_SAMPLE_EUR = 250_000L

class IncidentClassifierTest {

    @Test
    fun `levelOf returns NONE below the first threshold`() {
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, 0))
            .isEqualTo(CriterionLevel.NONE)
    }

    @Test
    fun `levelOf returns the highest level whose threshold the value reaches`() {
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, 1))
            .isEqualTo(CriterionLevel.LIMITED)
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, JUST_BELOW_EXTENSIVE_CLIENTS))
            .isEqualTo(CriterionLevel.SIGNIFICANT)
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, EXTENSIVE_CLIENTS))
            .isEqualTo(CriterionLevel.EXTENSIVE)
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, SEVERE_CLIENTS))
            .isEqualTo(CriterionLevel.SEVERE)
    }

    @Test
    fun `criteria table covers every criterion with a graduated scale`() {
        IncidentCriterion.entries.forEach { criterion ->
            val levels = IncidentClassificationCriteria.thresholds
                .filter { it.criterion == criterion }
                .map { it.level }
            assertThat(levels).contains(CriterionLevel.LIMITED, CriterionLevel.SEVERE)
        }
    }

    @Test
    fun `a severe critical-service outage classifies as P1 availability major incident`() {
        val classification = IncidentClassifier.classify(
            IncidentImpactAssessment(
                downtimeMinutes = SEVERE_DOWNTIME_MINUTES,
                criticalServicesAffected = SEVERE_CRITICAL_SERVICES,
                clientsAffected = SEVERE_CLIENT_SPREAD,
            ),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.AVAILABILITY)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P1_CRITICAL)
        assertThat(classification.majorIncident).isTrue()
        assertThat(classification.levels[IncidentCriterion.CRITICAL_SERVICES_AFFECTED])
            .isEqualTo(CriterionLevel.SEVERE)
    }

    @Test
    fun `any data loss takes the data breach branch even alongside a critical-service outage`() {
        val classification = IncidentClassifier.classify(
            IncidentImpactAssessment(
                dataLossRecords = 1,
                criticalServicesAffected = SOME_CRITICAL_SERVICES,
            ),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.DATA_BREACH)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P3_MEDIUM)
        assertThat(classification.majorIncident).isFalse()
    }

    @Test
    fun `widespread impact without data loss or critical-service outage is an operational outage`() {
        val classification = IncidentClassifier.classify(
            IncidentImpactAssessment(clientsAffected = EXTENSIVE_CLIENTS),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.OPERATIONAL_OUTAGE)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P2_HIGH)
        assertThat(classification.majorIncident).isTrue()
    }

    @Test
    fun `a single data-loss record breaches at the LIMITED level and stays below major`() {
        val classification = IncidentClassifier.classify(IncidentImpactAssessment(dataLossRecords = 1))

        assertThat(classification.category).isEqualTo(IncidentCategory.DATA_BREACH)
        assertThat(classification.levels[IncidentCriterion.DATA_LOSS_RECORDS])
            .isEqualTo(CriterionLevel.LIMITED)
        assertThat(classification.majorIncident).isFalse()
    }

    @Test
    fun `an incident below every threshold classifies as P4 OTHER and is not major`() {
        val classification = IncidentClassifier.classify(IncidentImpactAssessment())

        assertThat(classification.category).isEqualTo(IncidentCategory.OTHER)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P4_LOW)
        assertThat(classification.majorIncident).isFalse()
        assertThat(classification.levels.values).containsOnly(CriterionLevel.NONE)
    }

    @Test
    fun `classify is deterministic for the same assessment`() {
        val assessment = IncidentImpactAssessment(
            clientsAffected = DETERMINISM_SAMPLE_CLIENTS,
            downtimeMinutes = DETERMINISM_SAMPLE_DOWNTIME,
            geographicSpreadPercent = DETERMINISM_SAMPLE_SPREAD,
            dataLossRecords = 0,
            criticalServicesAffected = 1,
            economicImpactEur = DETERMINISM_SAMPLE_EUR,
        )

        assertThat(IncidentClassifier.classify(assessment))
            .isEqualTo(IncidentClassifier.classify(assessment))
    }
}
