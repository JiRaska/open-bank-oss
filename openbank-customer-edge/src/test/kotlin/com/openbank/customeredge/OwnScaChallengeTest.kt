// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** A customer reads only their own SCA challenge. */
class OwnScaChallengeTest {

    private val human = UUID.randomUUID()
    private val company = UUID.randomUUID()
    private val id = UUID.randomUUID()

    private fun read(reply: Response, actingFor: UUID? = null): Response {
        val upstream = mockk<UpstreamClient>(relaxed = true)
        every { upstream.get("$SCA/api/v1/sca/challenges/$id", human.toString()) } returns reply
        every { upstream.get("$PARTY/api/v1/parties/$human/acting-for", human.toString()) } returns
            Response.ok("""[{"partyId":"$company","partyType":"COMPANY","status":"ACTIVE"}]""").build()
        return CustomerEdgeResource(
            upstream,
            mockk(relaxed = true),
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            Clock.systemUTC(),
        ).apply {
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            actingForResolver = ActingForResolver(upstream, ObjectMapper(), Clock.systemUTC(), PARTY, true)
            requestHeaders = mockk { every { getHeaderString("X-Acting-For") } returns actingFor?.toString() }
            jwt = mockk {
                every { getClaim<String>("party_id") } returns human.toString()
                every { subject } returns human.toString()
            }
            objectMapper = ObjectMapper()
            partyServiceUrl = PARTY
            scaServiceUrl = SCA
        }.getChallenge(id)
    }

    private fun challengeOf(party: UUID) = """{"id":"$id","partyId":"$party","status":"PENDING"}"""

    @Test
    fun `the customer's own challenge is returned as sca-service sent it`() {
        val answer = read(Response.ok(challengeOf(human)).build())

        assertThat(answer.status).isEqualTo(200)
        assertThat(answer.entity).isEqualTo(challengeOf(human))
    }

    @Test
    fun `any other challenge answers exactly like an unknown id`() {
        val unknown = read(Response.status(404).entity("""{"error":"no challenge $id"}""").build())
        assertThat(unknown.status).isEqualTo(404)
        assertThat(unknown.entity.toString()).doesNotContain(id.toString())

        listOf(challengeOf(UUID.randomUUID()), """{"id":"$id"}""", """{"partyId":null}""", "[]", "", "not json")
            .forEach { body ->
                val answer = read(Response.ok(body).build())
                assertThat(answer.status).`as`(body).isEqualTo(404)
                assertThat(answer.entity).`as`(body).isEqualTo(unknown.entity)
                assertThat(answer.mediaType).`as`(body).isEqualTo(unknown.mediaType)
            }
    }

    @Test
    fun `under X-Acting-For the owner is still the person`() {
        assertThat(read(Response.ok(challengeOf(human)).build(), actingFor = company).status).isEqualTo(200)
        assertThat(read(Response.ok(challengeOf(company)).build(), actingFor = company).status).isEqualTo(404)
    }

    @Test
    fun `an unavailable sca-service is not reported as a missing challenge`() {
        listOf(500, 502, 503).forEach {
            assertThat(read(Response.status(it).entity("""{"error":"upstream unavailable"}""").build()).status)
                .isEqualTo(it)
        }
    }

    private companion object {
        const val PARTY = "http://party"
        const val SCA = "http://sca"
    }
}
