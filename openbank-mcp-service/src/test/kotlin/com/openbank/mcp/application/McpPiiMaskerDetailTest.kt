// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** #16620: a statement entry's payer-typed `detail` can carry a name with no shape to match on. */
class McpPiiMaskerDetailTest {

    private val mapper = ObjectMapper()

    @Test
    fun `a statement entry detail is redacted wholesale`() {
        val tree = mapper.readTree("""{"entries":[{"detail":"Questions? Call Jana Testova","amount":"-1.00"}]}""")

        val out = McpPiiMasker(mapper).mask(tree)

        assertEquals("***", out.path("entries").path(0).path("detail").asText())
        assertEquals("-1.00", out.path("entries").path(0).path("amount").asText(), "amounts are never masked")
    }

    @Test
    fun `a restriction reason passes only as a code`() {
        val masker = McpPiiMasker(mapper)
        val code = masker.mask(mapper.readTree("""{"standing":{"restrictionReason":"ACCOUNT_RESTRICTION_UNKNOWN"}}"""))
        val text = masker.mask(mapper.readTree("""{"standing":{"restrictionReason":"Exekuce, Jana Testova"}}"""))

        assertEquals("ACCOUNT_RESTRICTION_UNKNOWN", code.path("standing").path("restrictionReason").asText())
        assertEquals("***", text.path("standing").path("restrictionReason").asText())
    }

    @Test
    fun `exchange legs keep amount, currency and direction code but never free text`() {
        val out = McpPiiMasker(mapper).mask(
            mapper.readTree(
                """{"exchangeLegs":[{"currencyCode":"EUR","amount":10.00,"direction":"DBIT"},
                    {"currencyCode":"CZK","amount":250.00,"direction":"Paid by Jana Testova"}]}""",
            ),
        )

        val legs = out.path("exchangeLegs")
        assertEquals("EUR", legs.path(0).path("currencyCode").asText())
        assertEquals("10.0", legs.path(0).path("amount").asDouble().toString())
        assertEquals("DBIT", legs.path(0).path("direction").asText())
        assertEquals("***", legs.path(1).path("direction").asText())
    }
}
