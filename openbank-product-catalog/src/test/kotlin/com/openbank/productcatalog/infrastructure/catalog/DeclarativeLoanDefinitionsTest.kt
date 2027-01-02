// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional

class DeclarativeLoanDefinitionsTest {
    private val mapper = ObjectMapper().findAndRegisterModules().registerKotlinModule()
    private val catalogJson = CatalogJson(mapper)
    private val validator = JsonSchemaCatalogValidator(catalogJson, CatalogSchemaProfile())

    private fun definitions(resource: String?) =
        DeclarativeLoanDefinitions(mapper, catalogJson, validator, Optional.ofNullable(resource)).definitions

    private fun sandbox() = mapper.readTree(javaClass.getResourceAsStream(SANDBOX))

    @Test
    fun `no file is loaded unless one is named`() {
        assertThat(definitions(null)).isEmpty()
    }

    @Test
    fun `the sandbox file and the test fixture load`() {
        assertThat(definitions(SANDBOX).map { it.code }).containsExactly("LOAN_SBX_IR_CZK")
        assertThat(definitions("/catalog-seeds/banking/loans-test.json")).hasSize(1)
    }

    @Test
    fun `a behaviour that contradicts its loan is refused`() {
        fun check(change: (ObjectNode) -> Unit) {
            val copy = sandbox()
            change(copy[0] as ObjectNode)
            DeclarativeLoanDefinitions.parse(mapper, copy, "test.json").single().validateBehaviour()
        }
        fun behaviour(node: ObjectNode) = node["behaviour"] as ObjectNode

        check { }
        assertThatThrownBy { check { behaviour(it).put("productCode", "OTHER") } }.hasMessageContaining("productCode")
        assertThatThrownBy { check { behaviour(it).put("currency", "EUR") } }.hasMessageContaining("currency")
        assertThatThrownBy {
            check {
                (it["attributes"] as ObjectNode).putArray("allocationOrder")
                    .add("INTEREST").add("FEES").add("PENALTY").add("PRINCIPAL")
            }
        }.hasMessageContaining("allocation order")
        assertThatThrownBy {
            check {
                behaviour(it).remove("repayment")
                behaviour(it).putObject("hooks")
            }
        }.hasMessageContaining("allocation order null")
        assertThatThrownBy { check { behaviour(it).put("irVersion", 99) } }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a code or a name the catalog would refuse later is refused now`() {
        fun check(field: String, value: String) {
            val copy = sandbox()
            (copy[0] as ObjectNode).put(field, value)
            DeclarativeLoanDefinitions.parse(mapper, copy, "test.json").single().validateIdentity()
        }

        check("name", "Loan")
        assertThatThrownBy { check("code", "loan-x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { check("name", " ") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `attributes outside the loan schema fail at load and name the loan`() {
        assertThatThrownBy { definitions("/catalog-seeds/banking/loans-missing-tenor.json") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("MISSING_TENOR")
            .hasMessageContaining("tenorMonths")
    }

    @Test
    fun `a missing, misshapen or ambiguous file is refused`() {
        assertThatThrownBy { definitions("/catalog-seeds/banking/no-such-file.json") }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("no-such-file.json")
        assertThatThrownBy { DeclarativeLoanDefinitions.parse(mapper, mapper.createObjectNode(), "test.json") }
            .hasMessageContaining("must be an array")
        val twice = mapper.createArrayNode().add(sandbox()[0]).add(sandbox()[0])
        assertThatThrownBy { DeclarativeLoanDefinitions.parse(mapper, twice, "test.json") }
            .hasMessageContaining("duplicate")
    }

    private companion object {
        const val SANDBOX = "/catalog-seeds/banking/loans-sandbox.json"
    }
}
