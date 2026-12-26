// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.customeredge.infrastructure.rest.CustomerPensionTransferResource
import com.openbank.customeredge.infrastructure.rest.EdgeJson
import com.openbank.customeredge.infrastructure.rest.PensionChangeInput
import com.openbank.customeredge.infrastructure.rest.PensionInput
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** An optional pension amount that cannot be used is refused. Dropping it would change what was asked for. */
class PensionAmountBoundsTest {

    @Test
    fun `employerAmount of a schedule`() = optional("employerAmount") { value ->
        runCatching {
            PensionInput.schedule(body(""""amount":"500","currency":"CZK","frequency":"MONTHLY",$value"""))
        }
    }

    @Test
    fun `employerMonthlyContribution of a simulation`() = optional("employerMonthlyContribution") { value ->
        PensionInput.simulation(
            body(""""productLine":"DPS","jurisdiction":"CZ","monthlyContribution":"500","horizonYears":10,$value"""),
        )
    }

    @Test
    fun `amount of a payout quote`() = optional("amount") { value ->
        PensionInput.payoutQuote(body(""""form":"LUMP_SUM",$value"""))
    }

    @Test
    fun `survivorShare of an annuity offer`() = optional("survivorShare") { PensionChangeInput.annuityOffers(body(it)) }

    @Test
    fun `external usage of a tax cap outside the bounds is refused before any upstream call`() {
        val resource = CustomerPensionTransferResource(mockk(), mockk())
        UNUSABLE.forEach { amount ->
            val answer = resource.declareExternalCapUsage(
                UUID.randomUUID().toString(),
                "2025",
                """{"usage":{"GROUP":$amount}}""",
                "key",
                null,
            )
            assertThat(answer.status).`as`(amount).isEqualTo(BAD_REQUEST)
            assertThat(answer.entity.toString()).`as`(amount).contains("usage")
        }
    }

    private fun optional(field: String, read: (String) -> Result<Map<String, Any?>>) {
        UNUSABLE.forEach { value ->
            assertThat(read(""""$field":$value""").exceptionOrNull()).`as`("$field $value")
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining(field)
        }
        listOf(""""other":1""", """"$field":null""", """"$field":"  """").forEach { absent ->
            assertThat(read(absent).getOrThrow()[field]).`as`(absent).isNull()
        }
        assertThat(read(""""$field":"0.50"""").getOrThrow()[field].toString()).isEqualTo("0.5")
    }

    private fun body(fields: String): JsonNode? = EdgeJson.parseObject("{$fields}")

    private companion object {
        const val BAD_REQUEST = 400

        /** Small enough to be harmless where the check is missing. */
        val UNUSABLE = listOf("1E400", "\"1E400\"", "\"1E-400\"", "\"${"1".repeat(101)}\"", "\"1,5\"")
    }
}
