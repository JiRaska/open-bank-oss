// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.CustomerFactoringResource
import com.openbank.customeredge.infrastructure.rest.FactoringReadEntitlement
import com.openbank.customeredge.infrastructure.rest.PartyMergeResolver
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.UUID

class CustomerFactoringResourceTest {
    private val actor = UUID.randomUUID()
    private val business = UUID.randomUUID()
    private val party = listOf(business.toString())
    private val client = mockk<UpstreamClient>()
    private val profiles = mockk<ActingForResolver>()
    private val grants = mockk<Instance<FactoringReadEntitlement>>()
    private val profile = mapOf("partyId" to business, "partyType" to "COMPANY", "status" to "ACTIVE")
    private val path = "/api/v1/factoring/customer/receivables"
    private val mapper = ObjectMapper()
    private val token = mockk<JsonWebToken> {
        every { getClaim<String>("party_id") } returns actor.toString()
        every { getClaim<Any?>("azp") } returns "openbank-app"
        every { containsClaim("act") } returns false
        every { subject } returns actor.toString()
        every { audience } returns setOf("openbank-edge")
    }
    private val resource = CustomerFactoringResource(
        token,
        mockk<PartyMergeResolver> { every { resolveVerified(actor) } returns actor },
        profiles,
        grants,
        client,
        mapper,
        Optional.of("http://factoring"),
    )

    private fun allow() {
        every { grants.isResolvable } returns true
        every { grants.get() } returns
            FactoringReadEntitlement { human, seller -> human == actor && seller == business }
        every { profiles.profilesOf(actor) } returns listOf(profile)
        every { profiles.resolve(actor, business.toString()) } returns business
    }

    @Test
    fun `even an authorized customer cannot combine two profile headers`() {
        allow()
        every { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) } returns
            Response.ok("""{"items":[],"hasMore":false}""").build()
        assertThat(resource.receivables(party, emptyList()).status).isEqualTo(200)
        assertThatThrownBy { resource.receivables(party + party, emptyList()) }
            .isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 1) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a delegated or foreign token cannot borrow the human mandate`() {
        allow()
        every { token.containsClaim("act") } returns true
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        every { token.containsClaim("act") } returns false
        every { token.getClaim<Any?>("azp") } returns "other-client"
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 0) { grants.get() }
        verify(exactly = 0) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `missing ambiguous personal and inactive profiles never reach factoring`() {
        allow()
        listOf(emptyList(), listOf(""), party + party, listOf(actor.toString()), listOf("0-1-2-3-4")).forEach {
            assertThatThrownBy { resource.receivables(it, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        }
        every { profiles.profilesOf(actor) } returnsMany listOf(
            emptyList(),
            listOf(profile + ("status" to "SUSPENDED")),
            listOf(profile + ("partyType" to "INDIVIDUAL")),
        )
        repeat(3) {
            assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        }
        verify(exactly = 0) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `profile membership cannot grant product access and duplicate offsets are rejected`() {
        every { grants.isResolvable } returns false
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        allow()
        every { grants.get() } returns FactoringReadEntitlement { _, _ -> false }
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        for (invalid in listOf(listOf("0", "0"), listOf("-1"), listOf("100001"), listOf("abc"))) {
            assertThatThrownBy { resource.receivables(party, invalid) }.isInstanceOf(BadRequestException::class.java)
        }
        verify(exactly = 0) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a stale service cannot advertise an unreachable page at the public offset ceiling`() {
        allow()
        val rows = List(20) {
            """{"id":"invoice-$it","invoiceNumber":"INV-$it","dueDate":"2027-01-31",
                "originalValue":"1000.20","fundedAmount":"0.00","status":"VERIFIED","currency":"CZK"}"""
        }.joinToString(",")
        every { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) } answers {
            Response.ok("""{"items":[$rows],"hasMore":true}""").build()
        }
        fun more(offset: Int): Boolean {
            val result = resource.receivables(party, listOf(offset.toString()))
            assertThat(result.status).isEqualTo(200)
            val page = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(result.entity)
            return page.path("hasMore").booleanValue()
        }
        assertThat(more(99_980)).isTrue()
        assertThat(more(99_981)).isFalse()
        assertThat(more(100_000)).isFalse()
        assertThatThrownBy { more(100_020) }.isInstanceOf(BadRequestException::class.java)
    }

    @Test
    fun `an unavailable profile list denies access before reading any invoices`() {
        allow()
        every { profiles.profilesOf(actor) } returns emptyList()
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 0) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `indicative estimate binds the same actor and seller and never forwards internal terms`() {
        allow()
        val invoice = "invoice-1"
        every {
            client.getToServiceWithHeaders(
                "http://factoring",
                "$path/$invoice/estimate",
                emptyMap(),
                business.toString(),
                mapOf("X-Factoring-Actor-Id" to actor.toString()),
            )
        } returns Response.ok(
            """{"available":true,"currency":"CZK","advance":"90000.00","fee":"1200.00",
                "reserveRelease":"8800.00","riskBand":"staff-only","limitRemaining":"60000.00"}""",
        ).build()
        val result = resource.estimate(party, invoice)
        assertThat(result.status).isEqualTo(200)
        assertThat(result.getHeaderString("Cache-Control")).contains("no-store")
        assertThat(result.entity).isEqualTo(
            mapOf(
                "available" to true,
                "currency" to "CZK",
                "advance" to "90000.00",
                "fee" to "1200.00",
                "reserveRelease" to "8800.00",
            ),
        )
        every { profiles.profilesOf(actor) } returns emptyList()
        assertThatThrownBy { resource.estimate(party, invoice) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 1) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `unavailable price absent invoice and malformed estimate are distinct safe results`() {
        allow()
        every { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) } returnsMany listOf(
            Response.ok("""{"available":false,"currency":"CZK","staffNote":"private"}""").build(),
            Response.status(404).entity("staff diagnostics").build(),
            Response.ok("""{"available":false,"currency":"CZK","fee":"12.34"}""").build(),
        )
        val unavailable = resource.estimate(party, "invoice-1")
        assertThat(unavailable.entity).isEqualTo(mapOf("available" to false, "currency" to "CZK"))
        val absent = resource.estimate(party, "invoice-2")
        assertThat(absent.status).isEqualTo(404)
        assertThat(absent.entity).isNull()
        assertThat(resource.estimate(party, "invoice-3").status).isEqualTo(502)
    }

    @Test
    fun `invalid estimates never leak partial prices or pass numeric JSON in place of exact money`() {
        allow()
        val valid = """{"available":true,"currency":"CZK","advance":"90000.00",
            "fee":"1200.00","reserveRelease":"8800.00"}"""
        val invalid = listOf(
            valid.replace("CZK", "EUR"),
            valid.replace("90000.00", "0.00"),
            valid.replace("90000.00", "-0.01"),
            valid.replace("1200.00", "1200.005"),
            valid.replace("\"8800.00\"", "8800.00"),
            valid.replace("\"advance\"", "\"headroom\""),
        )
        every { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) } returnsMany
            invalid.map { Response.ok(it).build() }
        repeat(invalid.size) {
            val result = resource.estimate(party, "invoice-1")
            assertThat(result.status).isEqualTo(502)
            assertThat(result.entity).isNull()
        }
    }

    @Test
    fun `estimate rejects paths and absent product authority before upstream`() {
        every { grants.isResolvable } returns false
        assertThatThrownBy { resource.estimate(party, "invoice-1") }.isInstanceOf(ForbiddenException::class.java)
        allow()
        assertThatThrownBy { resource.estimate(party, "../seller?offset=0") }
            .isInstanceOf(NotFoundException::class.java)
        verify(exactly = 0) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `business and actor are server scoped and staff data never crosses the public contract`() {
        allow()
        val row = """{"id":"invoice-1","invoiceNumber":"INV-1","dueDate":"2027-01-31","originalValue":"100000.00",
            "fundedAmount":"0.00","status":"VERIFIED","currency":"CZK","approvedBy":"staff","debtorIco":"12345678"}"""
        every {
            client.getToServiceWithHeaders(
                "http://factoring",
                path,
                mapOf("offset" to "20"),
                business.toString(),
                mapOf("X-Factoring-Actor-Id" to actor.toString()),
            )
        } returns Response.ok("""{"items":[$row],"hasMore":false,"staffOnly":true}""").build()
        val result = resource.receivables(party, listOf("20"))
        every { profiles.profilesOf(actor) } returns emptyList()
        assertThatThrownBy { resource.receivables(party, emptyList()) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 1) { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) }
        assertThat(result.getHeaderString("Cache-Control")).contains("no-store")
        val response = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(result.entity)
        val yaml = requireNotNull(javaClass.getResource("/openapi.yaml")).readText()
        val spec = ObjectMapper(YAMLFactory()).readTree(yaml)
        val operation = spec.path("paths").path("/business/factoring/receivables").path("get")
        assertThat(operation.path("security").first().has("customerOidc")).isTrue()
        assertThat(operation.path("responses").has("401")).isTrue()
        assertThat(operation.path("responses").has("403")).isTrue()
        val schema = spec.path("components").path("schemas").path("CustomerFactoringPage")
        assertThat(response.fieldNames().asSequence().toSet()).isEqualTo(setOf("items", "hasMore"))
        val properties = schema.path("properties").path("items").path("items").path("properties")
        assertThat(response.path("items").first().fieldNames().asSequence().toSet())
            .isEqualTo(properties.fieldNames().asSequence().toSet())
        assertThat(response.path("items").first().path("originalValue").asText()).isEqualTo("100000.00")
    }

    @Test
    fun `malformed or failed upstream response cannot become an empty page or leak diagnostics`() {
        allow()
        every { client.getToServiceWithHeaders(any(), any(), any(), any(), any()) } returnsMany listOf(
            Response.ok("""{"items":[{"id":"x"}],"hasMore":false}""").build(),
            Response.ok(
                """{"items":[{"id":"invoice-1","invoiceNumber":"INV-1","dueDate":"2027-01-31",
                "originalValue":"100000.00","fundedAmount":"0.00","status":"VERIFIED",
                "currency":"EUR"}],"hasMore":false}""",
            ).build(),
            Response.ok(
                """{"items":[{"id":"invoice-1","invoiceNumber":"INV-1","dueDate":"2027-01-31",
                "originalValue":"100000.00","fundedAmount":"0.00","status":"STAFF_ESCALATION",
                "currency":"CZK"}],"hasMore":false}""",
            ).build(),
            Response.status(500).entity("upstream diagnostics").build(),
        )
        repeat(4) {
            val result = resource.receivables(party, emptyList())
            assertThat(result.status).isEqualTo(502)
            assertThat(result.entity).isNull()
        }
    }
}
