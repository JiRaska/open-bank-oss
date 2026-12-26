// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.RefundStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The refund on the wire is the one openapi.yaml describes. */
class DisputeRefundContractTest {
    private val contract: JsonNode = checkNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
        ObjectMapper().valueToTree(Yaml().load<Any>(it))
    }
    private val mapper = ObjectMapper().findAndRegisterModules()
    private val schemas = contract.path("components").path("schemas")

    @Test
    fun `the refund has exactly the published fields and statuses`() {
        val refund = ObjectMapper().findAndRegisterModules()
            .valueToTree<JsonNode>(DisputeRefund.reportedOn(LocalDate.of(2026, 12, 3)))
        val published = schemas.path("DisputeRefund").path("properties")
        assertThat(refund.fieldNames().asSequence().toList())
            .containsExactlyInAnyOrderElementsOf(published.fieldNames().asSequence().toList())
        assertThat(published.path("status").path("enum").map { it.asText() })
            .containsExactlyElementsOf(RefundStatus.entries.map { it.name })
        assertThat(schemas.path("Dispute").path("properties").path("status").path("enum").map { it.asText() })
            .containsExactlyInAnyOrderElementsOf(DisputeStatus.entries.map { it.name })
    }

    @Test
    fun `the customer sees exactly the published view, without staff and internal reasons`() {
        RefundStatus.entries.forEach { status ->
            val view = mapper.valueToTree<JsonNode>(CustomerDispute.of(disputeWithSecrets(status)))
            assertThat(names(view)).containsExactlyInAnyOrderElementsOf(names(properties("CustomerDispute")))
            assertThat(names(view.path("refund"))).containsExactlyInAnyOrder("status", "dueDate")
            assertThat(view.toString()).`as`("$status").doesNotContain("secret")
        }
        assertThat(properties("CustomerRefund").path("status").path("enum").map { it.asText() })
            .containsExactlyElementsOf(CustomerRefundStatus.entries.map { it.name })
    }

    @Test
    fun `the two answers a customer-facing caller forwards are the customer view`() {
        val paths = contract.path("paths")
        fun schema(operation: JsonNode, code: String) =
            operation.path("responses").path(code).path("content").path("application/json").path("schema")
        val opened = schema(paths.path("/api/v1/disputes").path("post"), "201")
        val listed = schema(paths.path("/api/v1/disputes/account/{accountId}").path("get"), "200").path("items")
        listOf(opened, listed).forEach {
            assertThat(it.path("\$ref").asText()).isEqualTo("#/components/schemas/CustomerDispute")
        }
    }

    /** Every field a customer must not see carries the word "secret". */
    private fun disputeWithSecrets(status: RefundStatus) = Dispute(
        reference = "DSP-1",
        transactionId = UUID.randomUUID(),
        accountId = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        disputeType = DisputeType.UNAUTHORIZED,
        amount = BigDecimal("700.00"),
        transactionDate = LocalDate.of(2026, 12, 1),
        filingDate = LocalDate.of(2026, 12, 2),
        resolutionDeadline = LocalDate.of(2027, 1, 16),
        resolvedBy = "secret",
        refund = DisputeRefund(
            status = status,
            dueDate = LocalDate.of(2026, 12, 3),
            decidedBy = "secret",
            approvedBy = "secret",
            reason = "secret",
            manualReference = "secret",
            manualRecordedBy = "secret",
            manualConfirmedBy = "secret",
            changedBy = setOf("secret"),
        ),
        createdAt = OffsetDateTime.parse("2026-12-02T09:00:00Z"),
        updatedAt = OffsetDateTime.parse("2026-12-02T09:00:00Z"),
    )

    private fun properties(schema: String): JsonNode = schemas.path(schema).path("properties")

    private fun names(node: JsonNode): List<String> = node.fieldNames().asSequence().toList()

    @Test
    fun `withdraw and escalate take nobody's name from the client`() {
        listOf("withdraw", "escalate", "refund/approve", "refund/manual-payment/confirm").forEach {
            val parameters = contract.path("paths").path("/api/v1/disputes/{id}/$it").path("post").path("parameters")
            assertThat(parameters.map { parameter -> parameter.path("\$ref").asText() }).`as`(it)
                .containsExactly("#/components/parameters/disputeId")
        }
    }
}
