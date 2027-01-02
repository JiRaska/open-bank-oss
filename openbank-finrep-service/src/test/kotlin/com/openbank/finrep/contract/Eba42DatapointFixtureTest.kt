// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.finrep.contract

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.ExposureQuality
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.TrialBalanceLineDto
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.mapper.F0101Mapper
import com.openbank.finrep.domain.mapper.F0102Mapper
import com.openbank.finrep.domain.mapper.F0103Mapper
import com.openbank.finrep.domain.mapper.F0200Mapper
import com.openbank.finrep.domain.mapper.F1201Mapper
import com.openbank.finrep.domain.mapper.F1202Mapper
import com.openbank.finrep.domain.mapper.F1800Mapper
import com.openbank.finrep.domain.mapper.F1900Mapper
import com.openbank.finrep.domain.model.EbaReportingFramework42
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** Regression lock derived from the pinned official EBA Framework 4.2 annotated templates. */
class Eba42DatapointFixtureTest {
    private val fixture = ObjectMapper().readTree(
        requireNotNull(javaClass.getResourceAsStream("/eba/reporting-framework-4.2-datapoints.json")),
    )

    @Test
    fun `official package identity and supported mapper coordinates stay pinned`() {
        assertThat(fixture["reportingFramework"].asText()).isEqualTo("4.2")
        assertThat(fixture["dpmVersion"].asText()).isEqualTo("4.2.1")
        assertThat(fixture["taxonomyVersion"].asText()).isEqualTo("4.2.0.0")
        assertThat(EbaReportingFramework42.REPORTING_FRAMEWORK_VERSION)
            .isEqualTo(fixture["reportingFramework"].asText())
        assertThat(EbaReportingFramework42.DPM_VERSION).isEqualTo(fixture["dpmVersion"].asText())
        assertThat(EbaReportingFramework42.TAXONOMY_VERSION).isEqualTo(fixture["taxonomyVersion"].asText())
        assertThat(fixture["taxonomyPackageSha256"].asText())
            .isEqualTo("0bf9e33720de1472e809417999cfd29e4b5eadb31750c7770622e502590bbdd0")
        assertThat(fixture["annotatedTemplatesSha256"].asText())
            .isEqualTo("e022598f9f98408d6920555a90c899bea5a1a2519b696703c232526a45b7cc07")
        assertThat(fixture["supportedFacts"]).hasSize(114)
        assertThat(fixture["supportedFacts"].map { it["meaning"].asText() })
            .contains("TOTAL ASSETS", "TOTAL LIABILITIES", "TOTAL EQUITY", "PROFIT OR LOSS FOR THE YEAR")

        val snapshot = TrialBalanceSnapshot(
            lines = listOf(
                line("1100", "ASSET", "500000"),
                line("2100", "LIABILITY", "-300000"),
                line("4100", "INCOME", "-260000"),
                line("5100", "EXPENSE", "60000"),
            ),
            ledgerReportsBalanced = true,
        )
        val asOf = LocalDate.of(2026, 6, 30)
        val quality = ExposureQualityLookup.found(ExposureQuality(asOf, "COMPLETE", 0, 0, 0, emptyList()))
        val movements = AllowanceMovementLookup.found(
            AllowanceMovements(asOf.withDayOfYear(1), asOf, "COMPLETE", 0, 0, 0, 0, 0, emptyList(), emptyList()),
        )
        val actual = listOf(
            F0101Mapper.map(snapshot, asOf),
            F0102Mapper.map(snapshot, asOf),
            F0103Mapper.map(snapshot, asOf),
            F0200Mapper.map(snapshot, asOf),
            F1800Mapper.map(snapshot, quality, asOf),
            F1900Mapper.map(snapshot, quality, asOf),
            F1201Mapper.map(snapshot, snapshot, movements, asOf),
            F1202Mapper.map(snapshot, movements, asOf),
        ).flatMap { template -> template.cells.map { Triple(template.templateId, it.rowRef, it.colRef) } }
        val expected = fixture["supportedFacts"].map {
            Triple(it["templateId"].asText(), it["rowRef"].asText(), it["colRef"].asText())
        }

        assertThat(actual).containsExactlyElementsOf(expected)
    }

    @Test
    fun `all emitted datapoint ids are verified against the annotated workbook`() {
        val ids = fixture["supportedFacts"].associate {
            Triple(it["templateId"].asText(), it["rowRef"].asText(), it["colRef"].asText()) to it["datapointId"].asInt()
        }

        assertThat(ids[Triple("F01.01", "r0030", "c0010")]).isEqualTo(32237)
        assertThat(ids[Triple("F01.02", "r0130", "c0010")]).isEqualTo(11437)
        assertThat(ids[Triple("F01.02", "r0150", "c0010")]).isEqualTo(11485)
        assertThat(ids[Triple("F01.03", "r0310", "c0010")]).isEqualTo(32654)
        assertThat(ids[Triple("F18.00", "r0070", "c0060")]).isEqualTo(110280)
        assertThat(ids[Triple("F19.00", "r0070", "c0010")]).isEqualTo(110229)
        assertThat(ids[Triple("F12.01", "r0250", "c0080")]).isEqualTo(150188)
        assertThat(ids[Triple("F12.02", "r0070", "c0030")]).isEqualTo(155774)
        assertThat(EbaReportingFramework42.UNVERIFIED_DATAPOINT_CELLS).isEmpty()
    }

    @Test
    fun `a coordinate outside the pinned fixture is notFound and never a supported fact`() {
        val supported = fixture["supportedFacts"].map { it["templateId"].asText() to it["rowRef"].asText() }

        assertThat(supported).doesNotContain("F99.99" to "r0010", "F01.01" to "r9999")
    }

    private fun line(code: String, accountType: String, net: String) = TrialBalanceLineDto(
        code = code,
        accountType = accountType,
        net = BigDecimal(net),
        currency = "CZK",
    )
}
