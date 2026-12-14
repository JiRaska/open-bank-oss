// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.clients.productcatalog

import com.openbank.clients.productcatalog.api.CatalogEventsApi
import com.openbank.clients.productcatalog.api.CatalogV2Api
import com.openbank.clients.productcatalog.model.CatalogEventPage
import com.openbank.clients.productcatalog.model.Offering
import com.openbank.clients.productcatalog.model.OfferingLegalTerms
import com.openbank.clients.productcatalog.model.ProductRevision
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.io.File
import java.lang.reflect.Method

/**
 * ADR-0319 D3: the generated client is bound to the contract by LITERAL paths.
 *
 * The expected paths below are written out, never derived from the generated annotations — a
 * test that read both sides off `@Path` would move with the generator and could not fail (root
 * CLAUDE.md, Pact section, "the asymmetry IS the test"). The second half deserialises the
 * provider responses a real consumer pact recorded into the generated DTOs, so a spec change that
 * makes the generated types reject what the provider is known to send fails here, at build time.
 */
class GeneratedClientContractBindingTest {

    private val mapper: ObjectMapper = jacksonMapperBuilder()
        // Strict on purpose: the generated DTOs must cover the recorded bodies field for field.
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()

    @Test
    fun `generated operations resolve to the literal provider routes`() {
        assertThat(route(CatalogEventsApi::class.java, "listCatalogEvents")).isEqualTo("GET /api/v2/events")
        assertThat(route(CatalogV2Api::class.java, "getRevisionV2")).isEqualTo("GET /api/v2/revisions/{id}")
        assertThat(route(CatalogV2Api::class.java, "getOfferingV2")).isEqualTo("GET /api/v2/offerings/{id}")
    }

    @Test
    fun `the legal-terms read resolves to its literal route and binds the provider body (ADR-0405)`() {
        assertThat(route(CatalogV2Api::class.java, "getOfferingLegalTermsV2"))
            .isEqualTo("GET /api/v2/offerings/{id}/legal-terms")
        val body = """
            {"offeringId":"00000000-0000-0000-0000-000000000405","bound":true,
             "requiredRequirement":"protected-account-link",
             "priceRules":[{"requirement":"protected-account-fees","forbidNonZeroRoles":["FEE"],"exemptCadences":["USAGE"]}],
             "jurisdictions":[{"country":"CZ","packPresent":true,"packRevision":2,"packState":"design",
               "packSha256":"ab","currency":"CZK",
               "requirements":[{"id":"protected-account-establishment","provision":"s.304c(1)","expected":"5 days",
                 "deadline":{"rule":"working-days-after","amount":5}}],
               "parameters":[{"id":"subsistence-minimum-individual","unit":"CZK/month"}]}]}
        """.trimIndent()
        val terms = mapper.readValue(body, OfferingLegalTerms::class.java)
        assertThat(terms.bound).isTrue()
        assertThat(terms.priceRules.single().forbidNonZeroRoles).containsExactly("FEE")
        val cz = terms.jurisdictions.single()
        assertThat(cz.country).isEqualTo("CZ")
        assertThat(cz.packRevision).isEqualTo(2)
        assertThat(cz.requirements.single().deadline).containsEntry("rule", "working-days-after")
        assertThat(cz.parameters.single()).containsEntry("unit", "CZK/month")
    }

    @Test
    fun `generated operations use the fleet's Mutiny client mode`() {
        assertThat(method(CatalogEventsApi::class.java, "listCatalogEvents").returnType).isEqualTo(Uni::class.java)
        assertThat(method(CatalogV2Api::class.java, "getRevisionV2").returnType).isEqualTo(Uni::class.java)
    }

    @Test
    fun `generated DTOs accept every provider response the interest-service pact recorded`() {
        val bodies = interactions("openbank-interest-service-openbank-product-catalog.json")
        assertThat(bodies).containsOnlyKeys("/api/v2/events", REVISION_PATH, OFFERING_PATH)

        val page = mapper.treeToValue(bodies.getValue("/api/v2/events"), CatalogEventPage::class.java)
        assertThat(page.items).hasSize(1)
        assertThat(page.nextCursor).isEqualTo("MQ")

        val revision = mapper.treeToValue(bodies.getValue(REVISION_PATH), ProductRevision::class.java)
        assertThat(revision.state).isEqualTo(ProductRevision.State.PUBLISHED)
        assertThat(revision.content.attributes).containsKey("interest")

        val offering = mapper.treeToValue(bodies.getValue(OFFERING_PATH), Offering::class.java)
        assertThat(offering.specificationId.toString()).isEqualTo("10000000-0000-0000-0000-000000000010")
    }

    private fun interactions(pact: String): Map<String, JsonNode> {
        val dir = System.getProperty("openbank.pacts.dir") ?: error("openbank.pacts.dir not set by the build")
        val root = mapper.readTree(File(dir, pact))
        // Only successful responses carry a DTO body; a recorded 401/403/404 (ADR-0279 negative
        // case) has none and is asserted by the consumer and provider tests instead.
        return root.path("interactions").values()
            .filter { it.path("response").path("status").asInt() in SUCCESS }
            .associate { it.path("request").path("path").asText() to it.path("response").path("body") }
    }

    private fun method(type: Class<*>, name: String): Method = type.methods.single { it.name == name }

    private fun route(type: Class<*>, name: String): String {
        val m = method(type, name)
        assertThat(m.isAnnotationPresent(GET::class.java)).`as`("$name is a GET").isTrue()
        val prefix = type.getAnnotation(Path::class.java)?.value.orEmpty()
        return "GET " + prefix + m.getAnnotation(Path::class.java)?.value.orEmpty()
    }

    private companion object {
        const val REVISION_PATH = "/api/v2/revisions/30000000-0000-0000-0000-000000000010"
        const val OFFERING_PATH = "/api/v2/offerings/20000000-0000-0000-0000-000000000010"
        val SUCCESS = 200..299
    }
}
