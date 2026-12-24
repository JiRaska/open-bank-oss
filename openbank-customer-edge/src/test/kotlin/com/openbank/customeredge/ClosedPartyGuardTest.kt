// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.ClosedPartyGuard
import com.openbank.customeredge.infrastructure.rest.PartyMergeResolver
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ClosedPartyGuardTest {

    private val base = "http://party.svc"
    private var now = Instant.parse("2026-01-15T10:00:00Z")
    private val clock = mockk<Clock> { every { instant() } answers { now } }
    private val upstream = mockk<UpstreamClient>()
    private val merges = mockk<PartyMergeResolver> { every { resolve(any()) } answers { firstArg() } }
    private val metrics = SimpleMeterRegistry()
    private val guard = ClosedPartyGuard(upstream, merges, ObjectMapper(), clock, metrics, base)
    private val party = UUID.randomUUID()

    private fun answer(id: UUID, status: Int, body: String) {
        every { upstream.get("$base/api/v1/parties/$id", any()) } answers
            { Response.status(status).entity(body).build() }
    }

    private fun failures() = metrics.counter(ClosedPartyGuard.LOOKUP_FAILED_COUNTER).count()

    @Test
    fun `a closed party gets one neutral refusal`() {
        answer(party, 200, """{"status":"CLOSED"}""")

        val refusal = guard.refusalFor(party.toString())

        assertThat(refusal?.status).isEqualTo(403)
        assertThat(refusal?.entity)
            .isEqualTo(mapOf("code" to "SERVICE_NOT_AVAILABLE", "message" to "This service is not available."))
    }

    @Test
    fun `every other status passes, and so does a caller without a party`() {
        listOf("PENDING_KYC", "ACTIVE", "SUSPENDED", "MERGED").forEach { status ->
            val id = UUID.randomUUID()
            answer(id, 200, """{"status":"$status"}""")
            assertThat(guard.refusalFor(id.toString())).describedAs(status).isNull()
        }
        answer(party, 404, "{}")
        assertThat(guard.refusalFor(party.toString())).isNull()
        assertThat(guard.refusalFor(null)).isNull()
        assertThat(guard.refusalFor("not-a-party-id")).isNull()
        assertThat(failures()).isZero()
    }

    @Test
    fun `a party merged into a closed one is refused`() {
        val survivor = UUID.randomUUID()
        every { merges.resolve(party) } returns survivor
        answer(survivor, 200, """{"status":"CLOSED"}""")

        assertThat(guard.refusalFor(party.toString())?.status).isEqualTo(403)
    }

    @Test
    fun `a failed lookup passes, is counted, and is tried again after thirty seconds`() {
        answer(party, 502, "{}")
        assertThat(guard.refusalFor(party.toString())).isNull()
        assertThat(guard.refusalFor(party.toString())).isNull()
        assertThat(failures()).isEqualTo(1.0)

        answer(party, 200, """{"status":"CLOSED"}""")
        now += Duration.ofSeconds(30)
        assertThat(guard.refusalFor(party.toString())?.status).isEqualTo(403)
    }

    @Test
    fun `an unreadable answer or an exception is a failed lookup`() {
        answer(party, 200, "not json")
        assertThat(guard.refusalFor(party.toString())).isNull()
        val other = UUID.randomUUID()
        every { upstream.get("$base/api/v1/parties/$other", any()) } throws IllegalStateException("down")
        assertThat(guard.refusalFor(other.toString())).isNull()
        assertThat(failures()).isEqualTo(2.0)
    }

    @Test
    fun `an open answer is kept five minutes and a closed one for good`() {
        answer(party, 200, """{"status":"ACTIVE"}""")
        assertThat(guard.refusalFor(party.toString())).isNull()

        answer(party, 200, """{"status":"CLOSED"}""")
        now += Duration.ofSeconds(299)
        assertThat(guard.refusalFor(party.toString())).isNull()
        now += Duration.ofSeconds(1)
        assertThat(guard.refusalFor(party.toString())?.status).isEqualTo(403)

        answer(party, 502, "{}")
        now += Duration.ofDays(30)
        assertThat(guard.refusalFor(party.toString())?.status).isEqualTo(403)
        verify(exactly = 2) { upstream.get(any(), any()) }
    }

    @Test
    fun `nobody can act for a closed entity`() {
        val closed = UUID.randomUUID()
        val open = UUID.randomUUID()
        every { upstream.get("$base/api/v1/parties/$party/acting-for", any()) } answers {
            Response.ok("""[{"partyId":"$closed","status":"CLOSED"},{"partyId":"$open","status":"ACTIVE"}]""").build()
        }
        val actingFor = ActingForResolver(upstream, ObjectMapper(), clock, base, true)

        assertThatThrownBy { actingFor.resolve(party, closed.toString()) }.isInstanceOf(ForbiddenException::class.java)
        assertThat(actingFor.resolve(party, open.toString())).isEqualTo(open)
        assertThat(actingFor.profilesOf(party).map { it["partyId"] }).containsExactly(open)
        assertThat(actingFor.profilesOfStrict(party).map { it["partyId"] }).containsExactly(open)
    }
}
