// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerProtectedAccountResource
import com.openbank.customeredge.infrastructure.rest.PartyMergeResolver
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID

class CustomerProtectedAccountResourceTest {

    private val human = UUID.randomUUID()
    private val survivor = UUID.randomUUID()
    private val ownAccount = UUID.randomUUID()
    private val strangerAccount = UUID.randomUUID()
    private val base = "http://account-service.accounts.svc:8100"
    private val upstream = mockk<UpstreamClient>()
    private val mapper = ObjectMapper()

    private fun resource(partyClaim: String? = human.toString(), merge: (UUID) -> UUID = { it }) =
        CustomerProtectedAccountResource(
            upstream,
            mockk<PartyMergeResolver> { every { resolve(any()) } answers { merge(firstArg()) } },
        ).apply {
            jwt = mockk {
                every { getClaim<String>("party_id") } returns partyClaim
                every { subject } returns partyClaim
            }
            objectMapper = mapper
            accountServiceUrl = base
        }

    // Everything a richer upstream might carry: the edge must drop all but the client subset.
    private val upstreamBody = """
        {"protected":true,"requestId":"${UUID.randomUUID()}","status":"ESTABLISHED",
         "designatedAccountId":"$ownAccount","designatedAt":"2026-12-01",
         "protectedAmount":{"amount":"23000.00","currency":"CZK","basis":"x"},"remaining":"12000.50",
         "approvedBy":"staff-1","proposedBy":"staff-2","courtNotice":{"courtReference":"12 EXE 1/2026"},
         "executorName":"someone","partyId":"$human"}
    """.trimIndent()

    private fun stubOwn(party: UUID = human, status: Int = 200, body: String = upstreamBody) {
        every { upstream.get("$base/api/v1/parties/$party/protection", party.toString()) } returns
            Response.status(status).entity(body).build()
    }

    @Test
    fun `status is projected to the client subset - no staff, court, executor or request ids`() {
        stubOwn()

        val response = resource().status()

        assertThat(response.status).isEqualTo(200)
        val out = mapper.readTree(response.entity as String)
        assertThat(out.fieldNames().asSequence().toList())
            .containsExactlyInAnyOrder(
                "protected",
                "status",
                "designatedAccountId",
                "designatedAt",
                "protectedAmount",
                "remaining",
            )
        assertThat(
            out.path("protectedAmount").fieldNames().asSequence().toList(),
        ).containsExactlyInAnyOrder("amount", "currency")
        assertThat(out.path("remaining").asText()).isEqualTo("12000.50")
        assertThat(response.entity as String).doesNotContain("staff-1", "EXE", "someone", human.toString())
    }

    @Test
    fun `no protection known upstream reads as protected false`() {
        stubOwn(status = 404, body = """{"error":"NOT_FOUND"}""")

        val out = mapper.readTree(resource().status().entity as String)

        assertThat(out.path("protected").asBoolean(true)).isFalse()
        assertThat(out.path("status").asText()).isEqualTo("NONE")
        assertThat(out.size()).isEqualTo(2)
    }

    @Test
    fun `an upstream error is a bare 502 - its body never reaches the client`() {
        stubOwn(status = 500, body = """{"message":"stack trace with secrets"}""")

        val response = resource().status()

        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity as String).doesNotContain("secrets")
    }

    @Test
    fun `per-account view answers for the caller's own designated account`() {
        stubOwn()
        assertThat(resource().forAccount(ownAccount.toString()).status).isEqualTo(200)
        assertThat(resource().forAccount(ownAccount.toString().uppercase()).status).isEqualTo(200)
    }

    @Test
    fun `per-account view is 404 for another customer's account, a non-protected caller and garbage ids`() {
        stubOwn()
        assertThat(resource().forAccount(strangerAccount.toString()).status).isEqualTo(404)
        assertThat(resource().forAccount("not-a-uuid").status).isEqualTo(404)
        assertThat(resource().forAccount("1-1-1-1-1").status).isEqualTo(404)
        assertThat(resource().forAccount(null).status).isEqualTo(404)

        stubOwn(status = 404, body = "{}")
        assertThat(resource().forAccount(ownAccount.toString()).status).isEqualTo(404)
    }

    @Test
    fun `the upstream is only ever asked about the token's party, following a merge`() {
        stubOwn(party = survivor)

        assertThat(resource(merge = { survivor }).status().status).isEqualTo(200)
        verify(exactly = 0) { upstream.get(match { it.contains(human.toString()) }, any()) }
    }

    @Test
    fun `a token without a party UUID is refused`() {
        assertThatThrownBy { resource(partyClaim = null).status() }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { resource(partyClaim = "nope").status() }.isInstanceOf(ForbiddenException::class.java)
    }

    @ParameterizedTest
    @CsvSource(
        "ESTABLISHED, ACTIVE",
        "AWAITING_COURT_NOTICE, PENDING",
        "READY, PENDING",
        "PENDING_APPROVAL, PENDING",
        "OPENING, PENDING",
        "WITHDRAWN, NONE",
    )
    fun `each account-service status maps to its customer status`(raw: String, expected: String) {
        val active = expected == "ACTIVE"
        val response = mapper.createObjectNode().put("protected", active).put("status", raw)
        if (active) response.put("designatedAccountId", ownAccount.toString())
        stubOwn(body = mapper.writeValueAsString(response))

        val out = mapper.readTree(resource().status().entity as String)

        assertThat(out.path("status").asText()).isEqualTo(expected)
    }

    @Test
    fun `a missing status reads as NONE for a party without protection`() {
        stubOwn(body = """{"protected":false}""")
        assertThat(mapper.readTree(resource().status().entity as String).path("status").asText()).isEqualTo("NONE")
    }

    @Test
    fun `inconsistent upstream data never yields an active party or account`() {
        listOf(
            """{"protected":true}""",
            """{"protected":"true","status":"ESTABLISHED","designatedAccountId":"$ownAccount"}""",
            """{"protected":false,"status":"ESTABLISHED","designatedAccountId":"$ownAccount"}""",
            """{"protected":true,"status":"OPENING","designatedAccountId":"$ownAccount"}""",
            """{"protected":true,"status":"ESTABLISHED"}""",
            """{"protected":true,"status":"ESTABLISHED","designatedAccountId":"1-1-1-1-1"}""",
            """{"protected":false,"status":"READY","designatedAccountId":"$ownAccount"}""",
            """{"protected":false,"status":123}""",
        ).forEach { body ->
            stubOwn(body = body)
            val client = resource()
            assertThat(client.status().status).isEqualTo(502)
            assertThat(client.forAccount(ownAccount.toString()).status).isEqualTo(502)
        }
    }

    @Test
    fun `an unknown status becomes PENDING and never reaches the client`() {
        listOf("SOME_NEW_INTERNAL_STATE", "free text with $human").forEach { raw ->
            stubOwn(body = """{"protected":false,"status":"$raw"}""")

            val body = resource().status().entity as String

            assertThat(mapper.readTree(body).path("status").asText()).isEqualTo("PENDING")
            assertThat(body).doesNotContain(raw).doesNotContain(human.toString())
        }
    }
}
