// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerVerificationView
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** `/kyc` and `/profile` answer one overall state. */
class CustomerVerificationViewTest {

    private val caller = UUID.randomUUID()
    private val upstream = mockk<UpstreamClient>()
    private val mapper = ObjectMapper()

    private val resource = CustomerEdgeResource(
        upstream,
        mockk(relaxed = true),
        inMemoryPaymentSessionStore(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
        jwt = mockk {
            every { getClaim<String>("party_id") } returns caller.toString()
            every { subject } returns caller.toString()
        }
        objectMapper = mapper
        partyServiceUrl = "http://party"
        kycServiceUrl = "http://kyc"
    }

    private fun party(status: String, kyc: String = "IN_PROGRESS", extra: String = "") {
        every { upstream.get("http://party/api/v1/parties/$caller", any()) } returns
            Response.ok("""{"id":"$caller","status":"$status","kycStatus":"$kyc"$extra}""").build()
    }

    private fun case(status: String, checkStatus: String) {
        every { upstream.get("http://kyc/api/v1/kyc/cases/party/$caller", any()) } returns Response.ok(
            """{"status":"$status","riskLevel":"HIGH","notes":"marker","reviewedBy":"marker",
                "reviewedAt":"2026-12-01T10:00:00Z",
                "checks":[{"checkType":"IDENTITY","status":"PASSED"},
                          {"checkType":"SANCTIONS_SCREENING","status":"$checkStatus"}]}""",
        ).build()
    }

    private fun kyc() = resource.getKycStatus().entity.toString()

    @Test
    fun `a case that waits for a person reads the same as one that waits for its approval`() {
        party("PENDING_KYC")
        case("UNDER_REVIEW", "PASSED")
        val clear = kyc()
        case("OPEN", "MANUAL_REVIEW")
        val held = kyc()

        assertThat(held).isEqualTo(clear)
        assertThat(mapper.readTree(held)).isEqualTo(
            mapper.readTree("""{"status":"UNDER_REVIEW","nextStep":"WAIT","checks":[]}"""),
        )
    }

    @Test
    fun `no answer lists a check, its result or its time`() {
        val answers = listOf("ACTIVE", "SUSPENDED", "PENDING_KYC").flatMap { party ->
            listOf("OPEN", "UNDER_REVIEW", "APPROVED", "REJECTED", "EXPIRED").map { case ->
                party(party)
                case(case, "FAILED")
                mapper.readTree(kyc())
            }
        }
        assertThat(answers).allSatisfy {
            assertThat(it["checks"]).isEmpty()
            assertThat(it.toString()).doesNotContain("marker", "HIGH", "SANCTIONS", "performedAt")
            assertThat(it.has("verifiedAt")).isFalse()
        }
    }

    @Test
    fun `an active customer reads as approved`() {
        assertThat(kycForEveryCause("ACTIVE"))
            .containsExactly(200 to """{"status":"APPROVED","nextStep":"NONE","checks":[]}""")
        assertThat(partyKyc.map { mapper.readTree(profile("ACTIVE", it, ""))["kycStatus"].asText() }.toSet())
            .containsExactly("APPROVED")
    }

    @Test
    fun `a verification that only ran out reads as expired, so the customer can start a new one`() {
        party("PENDING_KYC", "EXPIRED")
        case("EXPIRED", "PASSED")

        assertThat(mapper.readTree(kyc())["status"].asText()).isEqualTo("EXPIRED")
        val profile = mapper.readTree(resource.getProfile().entity.toString())
        assertThat(profile["kycStatus"].asText()).isEqualTo("EXPIRED")
        assertThat(profile.has("nextStep")).isFalse()
    }

    /** Every case state, no case, and no readable answer. */
    private val caseAnswers: List<Response> =
        listOf("OPEN", "UNDER_REVIEW", "DOCUMENTS_REQUIRED", "APPROVED", "REJECTED", "EXPIRED").map {
            Response.ok("""{"status":"$it","reviewedAt":"2026-12-01T10:00:00Z"}""").build()
        } + listOf(404, 403, 502, 503).map { Response.status(it).build() } + Response.ok("not json").build()

    private val partyKyc = listOf("APPROVED", "REJECTED", "EXPIRED", "IN_PROGRESS", "NOT_STARTED")

    private fun kycForEveryCause(status: String): Set<Pair<Int, String>> = partyKyc.flatMap { raw ->
        caseAnswers.map { answer ->
            party(status, raw)
            every { upstream.get(match { it.startsWith("http://kyc") }, any()) } returns answer
            resource.getKycStatus().let { it.status to it.entity.toString() }
        }
    }.toSet()

    @Test
    fun `a suspended customer reads one answer`() {
        assertThat(kycForEveryCause("SUSPENDED"))
            .containsExactly(200 to """{"status":"UNDER_REVIEW","nextStep":"CONTACT_BANK","checks":[]}""")
    }

    @Test
    fun `a closed or merged party has one answer`() {
        assertThat(kycForEveryCause("CLOSED") + kycForEveryCause("MERGED"))
            .containsExactly(200 to """{"status":"NONE","nextStep":"NONE","checks":[]}""")
    }

    @Test
    fun `a rejection the party record does not show yet reads as under review`() {
        party("PENDING_KYC")
        case("REJECTED", "FAILED")
        assertThat(mapper.readTree(kyc())).isEqualTo(
            mapper.readTree("""{"status":"UNDER_REVIEW","nextStep":"WAIT","checks":[]}"""),
        )
    }

    @Test
    fun `a customer without a case has not started`() {
        party("PENDING_KYC")
        every { upstream.get(match { it.startsWith("http://kyc") }, any()) } returns Response.status(404).build()

        assertThat(mapper.readTree(kyc())).isEqualTo(
            mapper.readTree("""{"status":"NONE","nextStep":"START_VERIFICATION","checks":[]}"""),
        )
    }

    @Test
    fun `a needed record that cannot be read is a 503 and never a missing case`() {
        val customers = listOf("PENDING_KYC" to "APPROVED", "PENDING_KYC" to "IN_PROGRESS")
        val failures = listOf(Response.status(502), Response.status(503), Response.status(403), Response.ok("not json"))
        val answers = customers.flatMap { (status, kyc) ->
            failures.flatMap { failure ->
                party(status, kyc)
                every { upstream.get(match { it.startsWith("http://kyc") }, any()) } returns failure.build()
                val withoutCase = resource.getKycStatus()
                case("APPROVED", "PASSED")
                every { upstream.get(match { it.startsWith("http://party") }, any()) } returns failure.build()
                listOf(withoutCase, resource.getKycStatus())
            }
        }

        assertThat(answers.map { it.status to it.entity }.toSet())
            .containsExactly(503 to """{"error":"verification state unavailable"}""")
    }

    @Test
    fun `profile drops nested values under scalar fields including address lines`() {
        val body = """{"status":"ACTIVE","legalName":{"review":"internal-marker"},
            "address":{"line1":{"review":"internal-marker"},"city":"Prague","line2":["internal-marker"]}}"""
        val response = CustomerVerificationView.profile(mapper, Response.ok(body).build())
        val shown = mapper.readTree(response.entity as String)
        assertThat(shown.path("status").asText()).isEqualTo("ACTIVE")
        assertThat(shown.path("address").path("city").asText()).isEqualTo("Prague")
        assertThat(shown.toString()).doesNotContain("internal-marker")
        val structured = CustomerVerificationView.profile(
            mapper,
            Response.ok(mapOf("status" to "internal-marker")).build(),
        )
        assertThat(structured.entity).isEqualTo("{}")
    }

    private fun profile(status: String, kyc: String, extra: String): String {
        party(status, kyc, ""","legalName":"Jana"$extra""")
        return resource.getProfile().entity.toString()
    }

    @Test
    fun `the profile carries its named fields only`() {
        val hit = ""","pepFlag":true,"pepCategory":"marker","amlStatus":"BLOCKED"""" +
            ""","addedLater":"marker","updatedAt":"2026-12-02T10:00:00Z""""
        val none = ""","pepFlag":null,"pepCategory":null,"updatedAt":"2026-12-01T10:00:00Z""""

        val active = setOf(profile("ACTIVE", "APPROVED", hit), profile("ACTIVE", "APPROVED", none))
        val waiting = setOf(
            profile("PENDING_KYC", "APPROVED", hit),
            profile("PENDING_KYC", "IN_PROGRESS", none),
            profile("PENDING_KYC", "NOT_STARTED", none),
        )

        assertThat(active).hasSize(1)
        assertThat(waiting).hasSize(1)
        assertThat(active.single()).contains("Jana", "APPROVED")
        assertThat(waiting.single()).contains("Jana", "IN_PROGRESS")
        assertThat(active.single() + waiting.single() + profile("SUSPENDED", "APPROVED", hit))
            .doesNotContain("pep", "marker", "amlStatus", "updatedAt")
    }

    @Test
    fun `the profile of a suspended customer names the next step`() {
        val hit = ""","pepFlag":true,"amlStatus":"BLOCKED","addedLater":"marker","updatedAt":"2026-12-02T10:00:00Z""""
        val none = ""","pepFlag":null,"amlStatus":"CLEARED","updatedAt":"2026-12-01T10:00:00Z""""
        val answers = partyKyc.flatMap { listOf(profile("SUSPENDED", it, hit), profile("SUSPENDED", it, none)) }.toSet()

        assertThat(answers).hasSize(1)
        val json = mapper.readTree(answers.single())
        assertThat(json["kycStatus"].asText()).isEqualTo("IN_PROGRESS")
        assertThat(json["nextStep"].asText()).isEqualTo("CONTACT_BANK")
        assertThat(mapper.readTree(profile("ACTIVE", "APPROVED", none)).has("nextStep")).isFalse()
    }

    @Test
    fun `the profile of a closed or merged party has one state`() {
        val hit = ""","pepFlag":true,"amlStatus":"BLOCKED","updatedAt":"2026-12-02T10:00:00Z""" + "\""
        listOf("CLOSED", "MERGED").forEach { status ->
            val answers = partyKyc.flatMap { listOf(profile(status, it, hit), profile(status, it, "")) }.toSet()

            assertThat(answers).hasSize(1)
            val json = mapper.readTree(answers.single())
            assertThat(json["kycStatus"].asText()).isEqualTo("NOT_STARTED")
            assertThat(json.has("nextStep")).isFalse()
        }
    }

    @Test
    fun `an address carries its named fields only`() {
        val lines = """"line1":"Street 1","line2":null,"city":"Praha","postalCode":"11000","countryCode":"CZ""" + "\""
        val full = profile("ACTIVE", "APPROVED", ""","address":{$lines,"addedLater":"marker","geo":{"x":1}}""")

        assertThat(mapper.readTree(full)["address"]).isEqualTo(mapper.readTree("{$lines}"))
        val text = profile("ACTIVE", "APPROVED", ""","address":"marker""" + "\"")
        assertThat(mapper.readTree(text)["address"].isNull).isTrue()
    }

    @Test
    fun `every other state names its own step`() {
        val steps = listOf("OPEN", "DOCUMENTS_REQUIRED", "REJECTED", "EXPIRED", "APPROVED").map {
            party(if (it == "APPROVED") "ACTIVE" else "PENDING_KYC")
            case(it, "PASSED")
            mapper.readTree(kyc())["nextStep"].asText()
        }
        assertThat(steps).containsExactly("WAIT", "PROVIDE_DOCUMENTS", "WAIT", "START_VERIFICATION", "NONE")
    }

    @Test
    fun `an upstream error on the profile passes through unchanged`() {
        every { upstream.get(any(), any()) } returns Response.status(404).entity("""{"error":"x"}""").build()
        val response = resource.getProfile()
        assertThat(response.status).isEqualTo(404)
        assertThat(response.entity).isEqualTo("""{"error":"x"}""")
    }
}
