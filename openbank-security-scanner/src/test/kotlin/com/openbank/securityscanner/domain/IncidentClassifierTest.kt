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
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, 9_999))
            .isEqualTo(CriterionLevel.SIGNIFICANT)
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, 10_000))
            .isEqualTo(CriterionLevel.EXTENSIVE)
        assertThat(IncidentClassifier.levelOf(IncidentCriterion.CLIENTS_AFFECTED, 500_000))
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
                downtimeMinutes = 2_000,
                criticalServicesAffected = 8,
                clientsAffected = 150_000,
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
                criticalServicesAffected = 3,
            ),
        )

        assertThat(classification.category).isEqualTo(IncidentCategory.DATA_BREACH)
        assertThat(classification.severity).isEqualTo(IncidentSeverity.P4_LOW)
        assertThat(classification.majorIncident).isFalse()
    }

    @Test
    fun `widespread impact without data loss or critical-service outage is an operational outage`() {
        val classification = IncidentClassifier.classify(
            IncidentImpactAssessment(clientsAffected = 10_000),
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
            clientsAffected = 5_000,
            downtimeMinutes = 300,
            geographicSpreadPercent = 30,
            dataLossRecords = 0,
            criticalServicesAffected = 1,
            economicImpactEur = 250_000,
        )

        assertThat(IncidentClassifier.classify(assessment))
            .isEqualTo(IncidentClassifier.classify(assessment))
    }
}
