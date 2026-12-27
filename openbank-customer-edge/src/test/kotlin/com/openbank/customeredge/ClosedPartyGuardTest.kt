// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ClosedPartyGuardTest {

    private val base = "http://party.svc"
    private var now = Instant.parse("2026-01-15T10:00:00Z")
    private val clock = mockk<Clock> { every { instant() } answers { now } }
    private val upstream = mockk<UpstreamClient>()
    private val merges = PartyMergeResolver(upstream, ObjectMapper(), clock, base, true)
    private val metrics = SimpleMeterRegistry()
    private val guard = ClosedPartyGuard(upstream, merges, ObjectMapper(), clock, metrics, base)
    private val party = UUID.randomUUID()

    private fun answer(id: UUID, status: Int, body: String) {
        val url = "$base/api/v1/parties/$id"
        every { upstream.get(url, any()) } answers { Response.status(status).entity(body).build() }
        every { upstream.get(url, any(), any()) } answers { Response.status(status).entity(body).build() }
    }

    private fun mergedInto(survivor: UUID, status: String) = """{"status":"$status","mergedIntoPartyId":"$survivor"}"""

    private fun failures() = metrics.counter(ClosedPartyGuard.LOOKUP_FAILED_COUNTER).count()

    @Test
    fun `a closed party gets one neutral refusal`() {
        answer(party, 200, """{"status":"CLOSED"}""")

        val refusal = guard.refusalFor(party.toString())

        assertThat(refusal?.status).isEqualTo(403)
        val text = "This service is not available."
        assertThat(refusal?.entity)
            .isEqualTo(mapOf("error" to text, "code" to "SERVICE_NOT_AVAILABLE", "message" to text))
    }

    @Test
    fun `the refusal is a valid instance of every documented 403 schema`() {
        answer(party, 200, """{"status":"CLOSED"}""")
        val body = ObjectMapper().valueToTree<JsonNode>(guard.refusalFor(party.toString())?.entity)
        val documented = contract.path("paths").flatMap { path -> path.map { it.path("responses").path("403") } }
            .map { it.path("content").path("application/json").path("schema").path("\$ref").asText() }
            .filter { it.isNotEmpty() }
            .map { it.substringAfterLast('/') }
            .toSet()

        // A schema that appears here later has to accept the refusal too.
        assertThat(documented).containsExactlyInAnyOrder("PayeeVerificationRefusal", "CardError")
        assertThat(violations("PayeeVerificationRefusal", body)).isEmpty()
        val code = schema("PayeeVerificationRefusal").path("properties").path("code")
        assertThat(code.path("description").asText()).contains(ClosedPartyGuard.REFUSAL_CODE)

        // CardError lists its codes, and adding one is a breaking API change. Everything else must fit.
        assertThat(violations("CardError", body)).singleElement().asString().startsWith("\$.code:")
    }

    private val contract: JsonNode = ObjectMapper(YAMLFactory())
        .readTree(requireNotNull(javaClass.getResource("/openapi.yaml")).readText())

    private fun schema(name: String) = contract.path("components").path("schemas").path(name)

    private fun violations(schema: String, body: JsonNode): List<String> {
        val root = ObjectMapper().createObjectNode().put("\$ref", "#/components/schemas/$schema")
        root.set<JsonNode>("components", contract.path("components"))
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(root).validate(body)
            .map { it.message }
    }

    @Test
    fun `every other status passes, and so does a caller without a party`() {
        listOf("PENDING_KYC", "ACTIVE", "SUSPENDED").forEach { status ->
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
    fun `a duplicate is judged by its surviving party, also when the duplicate itself was closed later`() {
        listOf("MERGED", "CLOSED").forEach { status ->
            val served = UUID.randomUUID()
            val active = UUID.randomUUID()
            answer(served, 200, mergedInto(active, status))
            answer(active, 200, """{"status":"ACTIVE"}""")
            assertThat(guard.refusalFor(served.toString())).describedAs(status).isNull()
            assertThat(merges.resolve(served)).describedAs(status).isEqualTo(active)

            val refused = UUID.randomUUID()
            val closed = UUID.randomUUID()
            answer(refused, 200, mergedInto(closed, status))
            answer(closed, 200, """{"status":"CLOSED"}""")
            assertThat(guard.refusalFor(refused.toString())?.status).describedAs(status).isEqualTo(403)
        }
    }

    @Test
    fun `closed duplicates that point at each other end the walk and count as not read`() {
        val other = UUID.randomUUID()
        answer(party, 200, mergedInto(other, "CLOSED"))
        answer(other, 200, mergedInto(party, "CLOSED"))

        assertThat(guard.refusalFor(party.toString())).isNull()
        assertThat(failures()).isEqualTo(1.0)
    }

    @Test
    fun `a closed duplicate is not refused while its merge cannot be followed`() {
        val url = "$base/api/v1/parties/$party"
        answer(party, 200, mergedInto(UUID.randomUUID(), "CLOSED"))
        every { upstream.get(url, any(), 2000L) } answers { Response.status(502).build() }

        assertThat(guard.refusalFor(party.toString())).isNull()
        assertThat(failures()).isEqualTo(1.0)
    }

    @Test
    fun `parallel first requests of a party share one lookup`() {
        val url = "$base/api/v1/parties/$party"
        answer(party, 200, """{"status":"CLOSED"}""")
        merges.resolve(party)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { upstream.get(url, any(), any()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            Response.ok("""{"status":"CLOSED"}""").build()
        }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val first = pool.submit<Int?> { guard.refusalFor(party.toString())?.status }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue()
            val arrived = CountDownLatch(3)
            val rest = (1..3).map {
                pool.submit<Int?> {
                    arrived.countDown()
                    guard.refusalFor(party.toString())?.status
                }
            }
            assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue()
            Thread.sleep(200) // lets the three reach the running lookup
            release.countDown()
            assertThat((rest + first).map { it.get(10, TimeUnit.SECONDS) }).containsOnly(403)
        } finally {
            pool.shutdownNow()
        }
        verify(exactly = 1) { upstream.get(url, any(), 1000L) }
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
        answer(other, 200, """{"status":"ACTIVE"}""")
        every { upstream.get("$base/api/v1/parties/$other", any(), any()) } throws IllegalStateException("down")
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
        verify(exactly = 2) { upstream.get(any(), any(), 1000L) }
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
