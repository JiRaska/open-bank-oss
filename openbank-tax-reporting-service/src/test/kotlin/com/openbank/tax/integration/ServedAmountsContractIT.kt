// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.integration

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.sql.DriverManager

/**
 * Every amount this service returns has the JSON type `openapi.yaml` declares for it. The contract
 * once declared the §38d totals as strings while the service wrote numbers, so a client built from
 * it rejected the first real filing (#19214). oasdiff compares a spec only with its predecessor;
 * this compares it with the bytes a real HTTP call returns.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_tax_reporting_amounts_it")],
    restrictToAnnotatedClass = true,
)
@QuarkusTestResource(StatutoryReturnMessagingTestResource::class)
@QuarkusTestResource(PensionProvidersStub::class)
@TestProfile(ServedAmountsContractIT.AmountsProfile::class)
class ServedAmountsContractIT {
    // Force a separate Quarkus boot for this class-scoped database resource.
    class AmountsProfile : QuarkusTestProfile

    private val mapper = ObjectMapper()

    private val spec: JsonNode = checkNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
        mapper.valueToTree(Yaml().load<Map<String, Any>>(it))
    }

    @Test
    @TestSecurity(user = "maker", roles = ["ROLE_OPERATOR"])
    fun `the withholding totals are served as the contract declares them`() {
        execute(
            "insert into tax_filing (id, period_year, period_month, currency) " +
                "values (gen_random_uuid(), 2025, 8, 'CZK')",
            "insert into tax_observed_remittance (remittance_id, period_year, period_month, currency, " +
                "total_tax_amount, item_count, due_date, observed_at) values " +
                "(gen_random_uuid(), 2025, 8, 'CZK', 1234.5, 3, '2025-09-30', now())",
        )
        val filings = "/api/v1/tax/filings"

        val assembled = served("post", "$filings/{period}/assemble", "$filings/2025-08/assemble")
        val amounts = listOf(
            assembled,
            served("get", "$filings/{period}", "$filings/2025-08"),
            served("get", filings, filings).single(),
            served("get", "$filings/overdue", "$filings/overdue").single(),
            served("get", "$filings/{period}/remittances", "$filings/2025-08/remittances").single(),
        ).map { it.path("totalTaxAmount") }

        // Pins the wire itself: the contract follows the service, never the other way round.
        assertThat(amounts).allSatisfy {
            assertThat(it.isNumber).`as`("totalTaxAmount is a JSON number: $it").isTrue()
            assertThat(it.decimalValue()).isEqualByComparingTo("1234.5")
        }
    }

    @Test
    @TestSecurity(user = "maker", roles = ["ROLE_OPERATOR"])
    fun `corporate figures and return datapoints are served as the contract declares them`() {
        val facts = listOf(
            "SHARE_CAPITAL",
            "EMPLOYEES_COUNT",
            "QUALIFYING_SHAREHOLDERS_COUNT",
            "BOARD_OF_DIRECTORS_MEMBERS",
            "SUPERVISORY_BOARD_MEMBERS",
        )
        facts.forEach { fact ->
            execute(
                "insert into corporate_register_entry (id, entity_id, fact, value, effective_from, version, " +
                    "reason, evidence, proposed_by, proposed_at, status, decided_by, decided_at) values " +
                    "(gen_random_uuid(), 'company', '$fact', 7, '2009-01-01', 1, 'r', 'e', 'maker', now(), " +
                    "'APPROVED', 'checker', now())",
            )
        }
        val register = "/api/v1/corporate-register"
        assertThat(served("get", register, "$register?entityId=company")).hasSize(facts.size)
        val effective = served(
            "get",
            "$register/effective",
            "$register/effective?entityId=company&periodStart=2009-01-01&periodEnd=2009-03-31",
        )
        assertThat(effective).hasSize(facts.size)

        val assemble = "/api/v1/statutory-returns/assemble"
        val statutoryReturn = served(
            "post",
            assemble,
            assemble,
            """{"catalogueId":"cz-pension-cnb","returnCode":"PSP50-04","entityId":"company","period":"2009-Q1"}""",
        )
        assertThat(statutoryReturn.path("datapoints").path("share_capital").decimalValue()).isEqualByComparingTo("7")
    }

    /** The stored line is what the assembler writes: figures as plain strings, so their scale survives. */
    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `line amounts are served as strings with their scale intact`() {
        val id = "0f3c6c1e-5d0b-4c57-9d3e-6f1f2a7b8c90"
        val fields = """{"tin":null,"period_end_balance":"100.50","interest_credited":"0.00"}"""
        execute(
            "insert into statutory_return (id, catalogue_id, catalogue_version, return_code, entity_id, periodicity, " +
                "period_end, revision, status, datapoints_json, content_hash, due_date, assembled_by, assembled_at) " +
                "values ('$id', 'cz-tax-information-exchange', 1, 'CRS', 'company', 'YEAR', '2025-12-31', 1, " +
                "'ASSEMBLED', '{}', '${"0".repeat(64)}', '2026-06-30', 'maker', now())",
            "insert into statutory_return_line (return_id, line_index, fields_json) values ('$id', 0, '$fields')",
        )
        val returns = "/api/v1/statutory-returns"
        val line = served("get", "$returns/{id}/lines", "$returns/$id/lines").path("lines").single()

        assertThat(line.path("period_end_balance").textValue()).isEqualTo("100.50")
        assertThat(line.path("interest_credited").textValue()).isEqualTo("0.00")
        assertThat(line.path("tin").isNull).isTrue()
    }

    /** Calls [url] and holds the whole 200 body to the schema `openapi.yaml` gives [route]. */
    private fun served(method: String, route: String, url: String, body: String? = null): JsonNode {
        val request = given().contentType("application/json").apply { body?.let { body(it) } }
        val json = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .readTree(request.request(method, url).then().statusCode(200).extract().asString())
        val schema = spec.path("paths").path(route).path(method).path("responses").path("200")
            .path("content").path("application/json").path("schema")
        assertThat(schema.isMissingNode).`as`("openapi.yaml declares $method $route").isFalse()
        assertThat(mismatches(json, schema, "$method $route")).isEmpty()
        return json
    }

    /** Non-null values only: whether a field may be null is a different question from its type. */
    private fun mismatches(value: JsonNode, declared: JsonNode, at: String): List<String> {
        val schema = declared.path("\$ref").textValue()
            ?.let { spec.at(it.removePrefix("#")) } ?: declared
        val types = schema.path("type").let { if (it.isArray) it.map(JsonNode::asText) else listOf(it.asText()) }
        val servedType = when {
            value.isNull -> return emptyList()
            value.isIntegralNumber && "integer" in types -> "integer"
            else -> value.nodeType.name.lowercase()
        }
        if (servedType !in types) return listOf("$at is served as $servedType, declared $types")
        return when (servedType) {
            "array" -> value.flatMap { mismatches(it, schema.path("items"), "$at[]") }
            "object" -> value.properties().flatMap { (name, field) ->
                val property = schema.path("properties").path(name)
                val fieldSchema = if (property.isMissingNode) schema.path("additionalProperties") else property
                mismatches(field, fieldSchema, "$at.$name")
            }
            else -> emptyList()
        }
    }

    private fun execute(vararg statements: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c -> statements.forEach { sql -> c.createStatement().use { it.executeUpdate(sql) } } }
    }
}
