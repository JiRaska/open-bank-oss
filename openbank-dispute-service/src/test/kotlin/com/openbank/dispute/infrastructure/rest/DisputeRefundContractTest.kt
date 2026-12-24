// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.RefundStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.time.LocalDate

/** The refund on the wire is the one openapi.yaml describes. */
class DisputeRefundContractTest {
    private val contract: JsonNode = checkNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
        ObjectMapper().valueToTree(Yaml().load<Any>(it))
    }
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
    fun `withdraw and escalate take nobody's name from the client`() {
        listOf("withdraw", "escalate", "refund/approve").forEach {
            val parameters = contract.path("paths").path("/api/v1/disputes/{id}/$it").path("post").path("parameters")
            assertThat(parameters.map { parameter -> parameter.path("\$ref").asText() }).`as`(it)
                .containsExactly("#/components/parameters/disputeId")
        }
    }
}
