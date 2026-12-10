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
}
