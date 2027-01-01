// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import au.com.dius.pact.core.model.Pact
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.delegation.infrastructure.client.ApprovalScaRestClient
import com.openbank.delegation.infrastructure.client.RestApprovalScaVerifier
import com.openbank.delegation.integration.FakeMandateDirectory
import com.openbank.delegation.integration.SwitchableApprovalSca
import com.openbank.delegation.integration.SwitchableMandateDirectory
import com.sun.net.httpserver.HttpServer
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.restassured.RestAssured
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A held company payment to a payee known only by a payment session, with every request and answer read
 * from the committed contracts: what customer-edge sends here, and what sca-service answers. The real
 * sca-service client reads that answer over HTTP, so nothing in between is a copy that could drift.
 */
class HeldPaymentProviderFixture(
    private val mandates: SwitchableMandateDirectory,
    private val sca: SwitchableApprovalSca,
) : AutoCloseable {
    private val challenges = ConcurrentHashMap<String, String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/v1/sca/challenges/") { exchange ->
            val body = challenges[exchange.requestURI.path.substringAfterLast('/')]
            val bytes = (body ?: "{}").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (body == null) NOT_FOUND else OK, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    /** A company whose two representatives sign together, and the real client of sca-service. */
    fun twoSignatures(company: UUID = COMPANY) {
        mandates.delegate = FakeMandateDirectory().apply { joint(company, 2, INITIATOR, COSIGNER) }
        val base = URI("http://127.0.0.1:${server.address.port}")
        sca.delegate = RestApprovalScaVerifier(
            QuarkusRestClientBuilder.newBuilder().baseUri(base).build(ApprovalScaRestClient::class.java),
        )
    }

    fun answerChallenge(id: UUID, challenge: JsonNode) {
        challenges[id.toString()] = json.writeValueAsString(challenge)
    }

    /**
     * The company's submission is bound with the request customer-edge sends first, read from the contract
     * being replayed. A broker may write a number with fewer digits than the committed file, and a claim
     * and its payment must state the same payload, so both come from one source.
     */
    fun claimedAndSigned(replayed: Pact) {
        twoSignatures()
        val challenge = request(replayed, HOLD).path("initiatorSignature").path("scaChallengeId").asText()
        answerChallenge(UUID.fromString(challenge), signedChallenge().put("id", challenge))
        val claimed = post("/approval-requests/submissions/claim", request(replayed, CLAIM))
        assertThat(claimed.statusCode).describedAs(claimed.body.asString()).isEqualTo(OK)
        assertThat(claimed.jsonPath().getString("mode")).isEqualTo("HELD")
    }

    override fun close() = server.stop(0)

    companion object {
        const val EDGE = "service-account-openbank-edge"
        const val STATES = ".*held payment.*"
        const val TWO_SIGNATURES = "a company needs two signatures for a held payment"
        const val CLAIMED_AND_SIGNED = "a held payment is bound to its submission and signed by its initiator"

        private const val OK = 200
        private const val NOT_FOUND = 404
        private const val CLAIM = "POST bind a held payment to its submission key"
        private const val HOLD = "POST hold a payment whose payee came from a payment session"
        private const val EDGE_PACT = "openbank-customer-edge-openbank-delegation-service"
        private const val SCA_PACT = "openbank-delegation-service-openbank-sca-service"

        // Amounts keep their digits: a claim and its payment must state the same payload.
        private val json = jacksonObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))

        val COMPANY: UUID = UUID.fromString("c1575900-1111-4000-8000-000000000001")
        val INITIATOR: UUID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        private val COSIGNER = UUID.fromString("c1575900-5555-4000-8000-000000000001")

        fun claimRequest() = request(CLAIM)

        fun holdRequest() = request(HOLD)

        /** The payment [replayed] sends, in the digits that contract is written in. */
        fun holdRequest(replayed: Pact) = request(replayed, HOLD)

        private fun request(replayed: Pact, description: String): ObjectNode {
            val interaction = replayed.interactions.single { it.description == description }
            val http = checkNotNull(interaction.asSynchronousRequestResponse()) { "$description is not an HTTP call" }
            return json.readTree(http.request.body.valueAsString()) as ObjectNode
        }

        fun signedChallenge() = interaction(
            SCA_PACT,
            "GET what the initiator of a held payment to a masked payee signed",
        ).path("response").path("body").deepCopy<ObjectNode>()

        fun post(path: String, body: JsonNode, company: UUID = COMPANY) = RestAssured.given()
            .contentType(ContentType.JSON).body(json.writeValueAsString(body))
            .post("/api/v1/entities/$company$path")

        private fun request(description: String) =
            interaction(EDGE_PACT, description).path("request").path("body").deepCopy<ObjectNode>()

        private fun interaction(pact: String, description: String): JsonNode =
            json.readTree(File("../pacts/$pact.json")).path("interactions")
                .single { it.path("description").asText() == description }
    }
}
