// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.contract

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.openbank.customeredge.infrastructure.rest.PayeeOutcome
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The published contract of the payee verification (#15759) against the code that answers it. */
class PayeeVerificationOpenApiTest {
    private val contract = ObjectMapper(YAMLFactory())
        .readTree(requireNotNull(javaClass.getResource("/openapi.yaml")).readText())

    private fun schema(name: String) = contract.path("components").path("schemas").path(name)
    private fun values(node: JsonNode) = node.path("enum").map { it.asText() }

    @Test
    fun `the documented outcomes are the ones the edge answers, and a match is never a confirmation`() {
        val outcomes = PayeeOutcome.entries.map { it.wire }
        val outcome = schema("PayeeVerificationResult").path("properties").path("outcome")
        assertThat(values(outcome)).containsExactlyInAnyOrderElementsOf(outcomes)
        assertThat(values(schema("PayeeConfirmation"))).containsExactlyInAnyOrderElementsOf(outcomes - "match")
    }

    @Test
    fun `a co-signer's approval documents the frozen verification, and unreadable payee details are a 400`() {
        val payload = schema("BusinessApprovalRequest").path("properties").path("payload")
        assertThat(payload.path("properties").path("payeeVerification").path("\$ref").asText())
            .endsWith("/PayeeVerificationResult")
        listOf("/sepa-payments", "/sepa-instant", "/mcp-proposals/{id}/approve").forEach { path ->
            assertThat(
                contract.path("paths").path(path).path("post").path("responses").path("400").path("description")
                    .asText(),
            ).describedAs(path).contains("PAYEE_DETAILS_INVALID")
        }
    }

    @Test
    fun `a challenge the caller does not own is a documented 404, and an unsignable amount a documented 400`() {
        val challenge = contract.path("paths").path("/sca/challenges/{id}").path("get").path("responses")
        assertThat(challenge.path("404").path("description").asText()).isNotBlank()
        val held = listOf("/domestic-payments", "/swift", "/sepa-payments", "/sepa-instant", "/standing-orders")
        held.forEach { path ->
            assertThat(
                contract.path("paths").path(path).path("post").path("responses").path("400").path("description")
                    .asText(),
            ).describedAs(path).contains("AMOUNT_SCALE_EXCEEDED")
        }
    }

    @Test
    fun `every route that can stop for the payee says so and takes the confirmation`() {
        listOf("/sepa-payments", "/sepa-instant", "/mcp-proposals/{id}/approve").forEach { path ->
            val post = contract.path("paths").path(path).path("post")
            assertThat(
                post.path("requestBody").path("content").path("application/json").path("schema")
                    .path("properties").path("payeeConfirmation").path("\$ref").asText(),
            ).describedAs(path).endsWith("/PayeeConfirmation")
            assertThat(post.path("responses").path("409").path("description").asText())
                .describedAs(path).contains("PAYEE_CONFIRMATION_REQUIRED")
        }
        listOf("/sepa-payments", "/sepa-instant").forEach { path ->
            val refused = contract.path("paths").path(path).path("post").path("responses").path("403")
            assertThat(refused.path("description").asText()).describedAs(path).contains("SCA_REQUIRED", "scaLinking")
        }
    }
}
