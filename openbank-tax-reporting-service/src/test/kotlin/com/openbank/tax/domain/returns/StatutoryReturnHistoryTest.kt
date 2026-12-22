// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.domain.returns

import com.openbank.tax.domain.model.TaxValidationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate

class StatutoryReturnHistoryTest {
    private val definition = ReturnDefinition(
        code = "CRS",
        name = "crs",
        scope = ReturnScope.COMPANY,
        periodicity = Periodicity.YEAR,
        deadlineDaysAfterPeriodEnd = 180,
        datapoints = listOf("accounts"),
        rules = emptyList(),
        legalBasis = "test",
        lineSchema = listOf("account", "balance"),
    )
    private val catalogue = ReturnCatalogue("cz-tie", 1, "CZ", false, listOf(definition))
    private val t0 = Instant.parse("2027-01-10T09:00:00Z")

    private fun assembled() = StatutoryReturn.assemble(
        catalogue,
        definition,
        "company",
        ReportingPeriod(Periodicity.YEAR, LocalDate.of(2026, 12, 31)),
        1,
        mapOf("accounts" to BigDecimal("2")),
        listOf(
            ReturnLine(mapOf("account" to "CZ01", "balance" to "10.00")),
            ReturnLine(mapOf("account" to "CZ02", "balance" to "20.00")),
        ),
        by = "maker",
        at = t0,
    )

    @Test
    fun `timeline lists each lifecycle step once its actor is recorded, in order`() {
        val assembled = assembled()
        assertThat(assembled.timeline().map { it.kind }).containsExactly(ReturnEventKind.ASSEMBLED)

        val acked = assembled
            .approve("checker", t0.plusSeconds(60))
            .submit("CNB-REF-1", "maker", t0.plusSeconds(120))
            .acknowledge(true, "ACK-1", "officer", t0.plusSeconds(180))

        assertThat(acked.timeline()).containsExactly(
            ReturnEvent(ReturnEventKind.ASSEMBLED, "maker", t0, "content ${assembled.contentHash}"),
            ReturnEvent(ReturnEventKind.APPROVED, "checker", t0.plusSeconds(60), "attested ${assembled.contentHash}"),
            ReturnEvent(ReturnEventKind.SUBMITTED, "maker", t0.plusSeconds(120), "CNB-REF-1"),
            ReturnEvent(ReturnEventKind.ACKNOWLEDGED, "officer", t0.plusSeconds(180), "ACK-1"),
        )
    }

    @Test
    fun `a rejection reads as REJECTED with the regulator's reason`() {
        val rejected = assembled()
            .approve("checker", t0)
            .submit("REF", "maker", t0)
            .acknowledge(false, "XSD error line 4", "officer", t0)
        assertThat(rejected.timeline().last())
            .isEqualTo(ReturnEvent(ReturnEventKind.REJECTED, "officer", t0, "XSD error line 4"))
    }

    @Test
    fun `the downloadable artefact hashes to the attested content hash, lines included`() {
        val ret = assembled()
        val sha = MessageDigest.getInstance("SHA-256").digest(ret.attestedArtefact())
            .joinToString("") { "%02x".format(it) }
        assertThat(sha).isEqualTo(ret.contentHash)
        assertThat(String(ret.attestedArtefact())).contains("line[1].account=CZ02")
    }

    @Test
    fun `an inverted period range is refused, not silently empty`() {
        assertThatThrownBy {
            ReturnHistoryFilter(periodFrom = LocalDate.of(2026, 2, 1), periodTo = LocalDate.of(2026, 1, 1))
        }.isInstanceOf(TaxValidationException::class.java)
    }
}
