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
import jakarta.ws.rs.core.HttpHeaders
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

    private companion object {
        const val UNKNOWN_PARTY = """{"status":404,"code":"PROTECTION_PARTY_NOT_FOUND","message":"Unknown party"}"""
    }

    private fun resource(
        partyClaim: String? = human.toString(),
        sub: String = "kc-user",
        azp: String = "openbank-app",
        act: Boolean = false,
        aud: Set<String> = setOf("openbank-edge"),
        actingFor: String? = null,
        merge: (UUID) -> UUID? = { it },
    ) =
        CustomerProtectedAccountResource(
            upstream,
            mockk<PartyMergeResolver> { every { resolveVerified(any()) } answers { merge(firstArg()) } },
        ).apply {
            jwt = mockk {
                every { getClaim<Any?>("azp") } returns azp
                every { getClaim<String>("party_id") } returns partyClaim
                every { containsClaim("act") } returns act
                every { audience } returns aud
                every { subject } returns sub
            }
            requestHeaders = mockk<HttpHeaders> { every { getHeaderString("X-Acting-For") } returns actingFor }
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
    fun `a party account-service does not know reads as NONE`() {
        stubOwn(status = 404, body = UNKNOWN_PARTY)

        val out = mapper.readTree(resource().status().entity as String)

        assertThat(out.path("protected").asBoolean(true)).isFalse()
        assertThat(out.path("status").asText()).isEqualTo("NONE")
        assertThat(out.size()).isEqualTo(2)
    }

    @Test
    fun `any other 404 is a failure, never NONE`() {
        listOf(
            "",
            "{}",
            "<html>not found</html>",
            """{"error":"NOT_FOUND"}""",
            """{"code":"NOT_FOUND","message":"Unknown party"}""",
            """{"code":"PROTECTION_ACCOUNT_NOT_FOUND"}""",
            """{"message":"PROTECTION_PARTY_NOT_FOUND"}""",
        ).forEach { body ->
            stubOwn(status = 404, body = body)
            assertThat(resource().status().status).describedAs(body).isEqualTo(502)
            assertThat(resource().forAccount(ownAccount.toString()).status).describedAs(body).isEqualTo(502)
        }
    }

    @Test
    fun `an unverifiable merge is a failure and account-service is not asked`() {
        assertThat(resource(merge = { null }).status().status).isEqualTo(502)
        assertThat(resource(merge = { null }).forAccount(ownAccount.toString()).status).isEqualTo(502)
        verify(exactly = 0) { upstream.get(any(), any()) }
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

        stubOwn(status = 404, body = UNKNOWN_PARTY)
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

    @Test
    fun `a valid UUID subject never stands in for a missing party claim`() {
        stubOwn()
        val client = resource(partyClaim = null, sub = human.toString())

        assertThatThrownBy { client.status() }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { client.forAccount(ownAccount.toString()) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `acting-for, delegated and third-party sessions are refused before any upstream call`() {
        stubOwn()
        mapOf(
            "acting for a company" to resource(actingFor = UUID.randomUUID().toString()),
            "acting for, unreadable value" to resource(actingFor = "nope"),
            "delegated token" to resource(act = true),
            "third-party client" to resource(azp = "mcp-hosted-reference"),
            "other audience" to resource(aud = setOf("mcp-service")),
        ).forEach { (case, client) ->
            assertThatThrownBy { client.status() }.describedAs(case).isInstanceOf(ForbiddenException::class.java)
            assertThatThrownBy { client.forAccount(ownAccount.toString()) }.describedAs(case)
                .isInstanceOf(ForbiddenException::class.java)
        }
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `both first-party app clients are admitted`() {
        stubOwn()
        listOf("openbank-app", "openbank-edge-webauthn").forEach {
            assertThat(resource(azp = it).status().status).describedAs(it).isEqualTo(200)
        }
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
    fun `an explicit null status is NONE, an absent one is a failure`() {
        stubOwn(body = """{"protected":false,"status":null}""")
        assertThat(customerStatus()).isEqualTo("NONE")

        stubOwn(body = """{"protected":false}""")
        assertThat(resource().status().status).isEqualTo(502)
    }

    @Test
    fun `an in-progress request with a pending withdrawal is ENDING`() {
        listOf("AWAITING_COURT_NOTICE", "READY", "PENDING_APPROVAL").forEach { raw ->
            stubOwn(body = """{"protected":false,"status":"$raw","withdrawalPending":true}""")
            assertThat(customerStatus()).describedAs(raw).isEqualTo("ENDING")
            stubOwn(body = """{"protected":false,"status":"$raw","withdrawalPending":false}""")
            assertThat(customerStatus()).describedAs(raw).isEqualTo("PENDING")
        }
        // it never ends what is established, revives what is withdrawn, or reaches the client
        stubOwn(
            body = """{"protected":true,"status":"ESTABLISHED","designatedAccountId":"$ownAccount",
                "withdrawalPending":true}""",
        )
        assertThat(customerStatus()).isEqualTo("ACTIVE")
        stubOwn(body = """{"protected":false,"status":"WITHDRAWN","withdrawalPending":true}""")
        assertThat(customerStatus()).isEqualTo("NONE")
        assertThat(resource().status().entity as String).doesNotContain("withdrawalPending")
    }

    private fun customerStatus() = mapper.readTree(resource().status().entity as String).path("status").asText()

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
            """{"protected":false,"status":"READY","withdrawalPending":"true"}""",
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
