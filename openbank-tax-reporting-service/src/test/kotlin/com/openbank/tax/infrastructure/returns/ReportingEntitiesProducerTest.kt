// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.infrastructure.returns

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.Optional

/** The declared opening of the company's books, applied to the real pension catalogue. */
class ReportingEntitiesProducerTest {
    private val catalogue = CatalogueParser.parse(ObjectMapper(), "statutory-returns/cz/pension-cnb.v1.json")

    private fun starts(opened: Optional<String>): Map<LocalDate?, Set<String>> {
        val entities = ReportingEntitiesProducer().reportingEntities(
            "company",
            Optional.of(listOf("fund-a")),
            Optional.of("2025-01-01"),
            Optional.empty(),
            opened,
        )
        return catalogue.returns.groupBy({
            entities.startFor(catalogue, it)
        }, { it.code }).mapValues { it.value.toSet() }
    }

    @Test
    fun `only the returns summed from the books wait for their opening`() {
        val starts = starts(Optional.of("2027-01-01"))
        assertThat(starts[LocalDate.of(2027, 1, 1)])
            .containsExactlyInAnyOrder("PSP10-12-PS", "PSP20-12-PS", "PEF12-04-PS")
        assertThat(starts[LocalDate.of(2025, 1, 1)])
            .contains("PSP31-04", "PSP32-04", "PSP50-04", "PSP40-01", "PSP34-12-PS", "PSP10-12-FUND")
        assertThat(starts).hasSize(2)
    }

    @Test
    fun `an undeclared opening hides nothing`() {
        assertThat(starts(Optional.empty()).keys).containsExactly(LocalDate.of(2025, 1, 1))
    }
}
