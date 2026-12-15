// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import com.openbank.securityscanner.domain.IncidentCategory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Keeps v1's legacy response enum alongside the complete v2 request/response contract. */
class IncidentCategoryContractTest {

    @Test
    fun `v2 category enums are complete and v1 response retains its legacy enum`() {
        val specification = checkNotNull(javaClass.getResource("/openapi.yaml")).readText()
        val enumBlocks = Regex(
            """category:\s*\n\s*type: string\s*\n\s*enum:\s*\n((?:\s+- [A-Z_]+\s*\n)+)""",
        ).findAll(specification).map { block ->
            block.groupValues[1].lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("- ") }
                .map { it.removePrefix("- ") }
                .toList()
        }.toList()
        val domainValues = IncidentCategory.entries.map { it.name }
        val completeEnums = enumBlocks.filter { IncidentCategory.OPERATIONAL_OUTAGE.name in it }
        val legacyEnums = enumBlocks.filter { IncidentCategory.OPERATIONAL_OUTAGE.name !in it }

        assertThat(enumBlocks).hasSize(3)
        assertThat(completeEnums).hasSize(2)
        completeEnums.forEach { values ->
            assertThat(values).containsExactlyInAnyOrderElementsOf(domainValues)
        }
        assertThat(legacyEnums).hasSize(1)
        assertThat(legacyEnums.single()).containsExactlyInAnyOrderElementsOf(
            domainValues - IncidentCategory.OPERATIONAL_OUTAGE.name,
        )
    }
}
