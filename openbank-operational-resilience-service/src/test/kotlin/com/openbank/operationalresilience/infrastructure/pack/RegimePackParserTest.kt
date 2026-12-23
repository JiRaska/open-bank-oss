// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.pack

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.operationalresilience.domain.ScopeDimension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RegimePackParserTest {
    private val parser = RegimePackParser(jacksonObjectMapper())
    private val valid = """
        {
          "regimeId":"synthetic-eu", "authorityId":"synthetic-authority", "profileKind":"NATIONAL",
          "scope":[{"dimension":"INSTITUTION_TYPE","allowedValues":["bank"]}],
          "sources":[{"id":"src","authorityId":"synthetic-authority","revision":"v1","locator":"synthetic"}],
          "requirements":[{"id":"synthetic-eu.review","nature":"LAW","sourceRevisionIds":["src"],"controlRefs":["review"],"conflictsWith":[]}]
        }
    """.trimIndent()

    @Test
    fun `closed schema and domain admit typed synthetic profile`() {
        val pack = parser.parse(valid.toByteArray())
        assertEquals("synthetic-eu", pack.regimeId)
        assertEquals(ScopeDimension.INSTITUTION_TYPE, pack.scope.single().dimension)
    }

    @Test
    fun `arbitrary expression duplicate members and unknown dimensions are rejected`() {
        val withExpression = valid.replace("\"allowedValues\"", "\"expression\":\"exec()\",\"allowedValues\"")
        val duplicate = valid.replace("\"regimeId\"", "\"regimeId\":\"other\",\"regimeId\"")
        val unknownDimension = valid.replace("INSTITUTION_TYPE", "ARBITRARY_FIELD")
        for (invalid in listOf(withExpression, duplicate, unknownDimension)) {
            assertThrows(IllegalArgumentException::class.java) { parser.parse(invalid.toByteArray()) }
        }
    }
}
