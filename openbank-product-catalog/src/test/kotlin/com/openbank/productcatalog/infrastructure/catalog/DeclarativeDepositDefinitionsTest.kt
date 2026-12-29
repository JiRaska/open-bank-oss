// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.productcatalog.domain.catalog.SchemaRef
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class DeclarativeDepositDefinitionsTest {
    private val mapper = ObjectMapper().findAndRegisterModules().registerKotlinModule()
    private val catalogJson = CatalogJson(mapper)
    private val validator = JsonSchemaCatalogValidator(catalogJson, CatalogSchemaProfile())

    private fun definitions(resource: String) = DeclarativeDepositDefinitions(mapper, catalogJson, validator, resource)

    private fun deposit(code: String = "FIXED_SAVER", rate: String = "\"0.025\"", type: String = "SAVINGS") = """
        {"code":"$code","name":"Fixed saver","effectiveDate":"2025-01-01",
         "attributes":{"currency":"EUR","productType":"$type",
                       "interest":{"rateType":"FIXED","annualRate":$rate}},
         "prices":[]}
    """

    private fun parse(json: String) = DeclarativeDepositDefinitions.parse(mapper, json.byteInputStream(), "test.json")

    @Test
    fun `the shipped definitions file and the test fixture both validate`() {
        listOf(
            "/catalog-seeds/banking/deposits.json",
            "/catalog-seeds/banking/deposits-sandbox.json",
            "/catalog-seeds/banking/deposits-test.json",
        ).forEach {
            assertThat(
                definitions(it).definitions.map { d ->
                    d.code
                },
            ).doesNotHaveDuplicates()
        }
        assertThat(parse("[${deposit()}]").single().productId).isNotNull()
    }

    @Test
    fun `a malformed annual rate fails at load with the code and value named`() {
        listOf("\"abc\"", "\"NaN\"", "\"1e400\"", "\"\"", "0.025", "\"-0.01\"").forEach { rate ->
            assertThatThrownBy { parse("[${deposit(rate = rate)}]") }
                .`as`("annualRate %s", rate)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("FIXED_SAVER")
                .hasMessageContaining("annualRate")
        }
    }

    @Test
    fun `an annual rate outside the finite v1 range fails during definition loading`() {
        val tooLargeForDouble = "9".repeat(400)

        assertThatThrownBy { parse("[${deposit(rate = "\"$tooLargeForDouble\"") }]") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("FIXED_SAVER")
            .hasMessageContaining("finite v1 rate")
    }

    @Test
    fun `a missing deposit schema field fails at startup even when the rate is valid`() {
        assertThatThrownBy { definitions("/catalog-seeds/banking/deposits-missing-currency.json") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("MISSING_CURRENCY")
            .hasMessageContaining("deposits-missing-currency.json")
            .hasMessageContaining("currency")
    }

    @Test
    fun `a behaviour that contradicts its deposit fails at load`() {
        val sandbox = mapper.readTree(javaClass.getResourceAsStream("/catalog-seeds/banking/deposits-sandbox.json"))
        val schema = mapper.readTree(javaClass.getResourceAsStream("/catalog-packs/banking/deposit-v3.schema.json"))
        val schemaRef = SchemaRef("org.openbank.banking.deposit", 3)
        fun load(change: (ObjectNode) -> Unit) {
            val copy = sandbox.deepCopy<JsonNode>()
            change(copy[0]["behaviour"] as ObjectNode)
            parse(copy.toString()).first().validate(schemaRef, schema, catalogJson, validator)
        }

        load { }
        assertThatThrownBy { load { it.put("productCode", "OTHER") } }.hasMessageContaining("productCode")
        assertThatThrownBy { load { it.put("currency", "EUR") } }.hasMessageContaining("currency")
        assertThatThrownBy { load { (it["interest"] as ObjectNode).put("rate", "0.0400000000") } }
            .hasMessageContaining("interest rate")
        assertThatThrownBy { load { (it["interest"] as ObjectNode).put("dayCount", "ACT_360") } }
            .hasMessageContaining("day count")
        assertThatThrownBy { load { it.put("irVersion", 99) } }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `behaviour fees that differ from the fee price components fail at load`() {
        val sandbox = mapper.readTree(javaClass.getResourceAsStream("/catalog-seeds/banking/deposits-sandbox.json"))
        val schema = mapper.readTree(javaClass.getResourceAsStream("/catalog-packs/banking/deposit-v3.schema.json"))
        val schemaRef = SchemaRef("org.openbank.banking.deposit", 3)
        val source = sandbox.single { it["code"].asText() == "FEE_DEPOSIT_SBX_IR_CZK" }
        fun load(change: (ObjectNode) -> Unit) {
            val copy = source.deepCopy<ObjectNode>()
            change(copy)
            parse("[$copy]").single().validate(schemaRef, schema, catalogJson, validator)
        }
        fun price(node: ObjectNode) = node["prices"][0] as ObjectNode

        load { }
        listOf<(ObjectNode) -> Unit>(
            { price(it).put("value", "50.00") },
            { price(it).put("code", "OTHER") },
            { price(it).put("cadence", "QUARTERLY") },
            { price(it).put("role", "LIMIT") },
            { it.putArray("prices") },
        ).forEach { change ->
            assertThatThrownBy { load(change) }.hasMessageContaining("contradict the FEE price components")
        }
    }

    @Test
    fun `a bad file fails at construction, the startup bean, not on a scheduler tick`() {
        assertThatThrownBy { definitions("/catalog-seeds/banking/no-such-file.json") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("no-such-file.json")
        assertThatThrownBy { parse("{}") }.hasMessageContaining("must be an array")
        assertThatThrownBy { parse("[${deposit()},${deposit()}]") }.hasMessageContaining("duplicate")
        assertThatThrownBy { parse("[${deposit(type = "CURRENT")}]") }.hasMessageContaining("only savings")
    }
}
