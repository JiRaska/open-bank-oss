// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import tools.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerMcpMandateResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/**
 * ADR-0400 — the edge half of the mandate routes. Each test names a caller or a party the route must
 * NOT serve and proves nothing reaches delegation-service for it.
 */
class CustomerMcpMandateResourceTest {
    private val caller = UUID.randomUUID()
    private val grant = UUID.randomUUID()
    private val svc = "http://delegation-service.delegation.svc:8126"

    private fun resource(
        upstream: UpstreamClient,
        azp: String = "openbank-app",
        act: Boolean = false,
        actingFor: String? = null,
        enabled: Boolean = true,
        partyClaim: String? = caller.toString(),
    ) = CustomerMcpMandateResource(upstream, mockk { every { resolve(any()) } answers { firstArg() } }, ObjectMapper())
        .apply {
            jwt = mockk(relaxed = true) {
                every { getClaim<String>("party_id") } returns partyClaim
                every { subject } returns caller.toString()
                every { getClaim<Any?>("azp") } returns azp
                every { containsClaim("act") } returns act
                every { audience } returns setOf("openbank-edge")
            }
            requestHeaders = mockk<HttpHeaders> { every { getHeaderString(any()) } returns actingFor }
            delegationServiceUrl = svc
            mcpConnectEnabled = enabled
        }

    @Test
    fun `the party comes from the token and only known fields are forwarded`() {
        val upstream = mockk<UpstreamClient>()
        val party = slot<String>()
        val body = slot<String>()
        every { upstream.put(any(), capture(party), capture(body)) } returns Response.ok("{}").build()

        val request = CustomerMcpMandateResource.MandateRequest(currency = "CZK", maxPerPayment = BigDecimal("10.00"))
        val status = resource(upstream).putMandate(grant, request).status

        assertThat(status).isEqualTo(200)
        assertThat(party.captured).isEqualTo(caller.toString())
        assertThat(ObjectMapper().readTree(body.captured).properties().map { it.key }.asSequence().toSet())
            .isSubsetOf(
                "currency",
                "maxPerPayment",
                "maxPerPeriod",
                "periodDays",
                "payeePolicy",
                "listedPayeeIbans",
                "expiresAt",
                "scaChallengeId",
            )
    }

    @Test
    fun `an assistant token, an exchanged token or acting for a company never reaches the store`() {
        val upstream = mockk<UpstreamClient>()
        listOf(
            resource(upstream, azp = "third-party-assistant"),
            resource(upstream, act = true),
            resource(upstream, actingFor = UUID.randomUUID().toString()),
        ).forEach { assertThat(it.getMandate(grant).status).isEqualTo(403) }
        assertThat(resource(upstream, enabled = false).getMandate(grant).status).isEqualTo(404)
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `a token without a party_id claim is refused even when its subject is a uuid`() {
        val upstream = mockk<UpstreamClient>()
        listOf(null, "", "not-a-uuid").forEach { claim ->
            assertThat(resource(upstream, partyClaim = claim).getMandate(grant).status).isEqualTo(403)
        }
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `removal forwards the SCA challenge and an upstream outage is not relayed as a decision`() {
        val upstream = mockk<UpstreamClient>()
        val headers = slot<Map<String, String>>()
        val challenge = UUID.randomUUID()
        every { upstream.deleteWithHeaders(any(), any(), capture(headers)) } returns Response.noContent().build()
        every { upstream.get(any(), any()) } returns Response.status(500).entity("boom").build()

        assertThat(resource(upstream).deleteMandate(grant, challenge).status).isEqualTo(204)
        assertThat(headers.captured).containsEntry("X-SCA-Challenge-Id", challenge.toString())
        assertThat(resource(upstream).getMandate(grant).status).isEqualTo(503)
    }

    @Test
    fun `a refusal the customer can act on is relayed with its status`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.put(any(), any(), any()) } returns
            Response.status(403).entity("""{"code":"MANDATE_WIDENING_REQUIRES_SCA"}""").build()
        val response = resource(upstream).putMandate(grant, CustomerMcpMandateResource.MandateRequest(currency = "CZK"))
        assertThat(response.status).isEqualTo(403)
        assertThat(response.entity as String).contains("MANDATE_WIDENING_REQUIRES_SCA")
    }
}
