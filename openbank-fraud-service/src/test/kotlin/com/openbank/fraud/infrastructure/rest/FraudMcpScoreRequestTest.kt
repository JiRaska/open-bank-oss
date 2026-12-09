// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.rest

import com.openbank.fraud.domain.mcp.McpRiskReason
import com.openbank.fraud.domain.mcp.McpShadowAssessment
import com.openbank.fraud.domain.model.FraudScore
import com.openbank.fraud.domain.model.FraudVerdict
import com.openbank.libs.fincrime.InstructionOrigin
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class FraudMcpScoreRequestTest {

    private fun request() = ScoreFraudRequest(
        amount = BigDecimal("12.00"),
        currency = "EUR",
        rail = "SEPA",
        accountId = UUID.randomUUID(),
        initiationMode = "CUSTOMER_PRESENT",
        channel = "MOBILE_APP",
        origin = "MCP_CLIENT_PROPOSAL",
        originClientId = "client-a",
        proposalAgeSeconds = 42,
    )

    @Test
    fun `typed origin is mapped into common risk evidence with server-derived taint`() {
        val domain = request().toDomain(synthetic = true)

        assertThat(domain.evidence.origin).isEqualTo(InstructionOrigin.MCP_CLIENT_PROPOSAL)
        assertThat(domain.evidence.originClientId).isEqualTo("client-a")
        assertThat(domain.evidence.proposalAgeSeconds).isEqualTo(42)
        assertThat(domain.synthetic).isTrue()
    }

    @Test
    fun `incomplete or orphaned origin details are rejected at validation`() {
        assertThatThrownBy { request().copy(originClientId = null).validated() }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { request().copy(origin = null).validated() }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { request().copy(proposalAgeSeconds = -1).validated() }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { request().copy(origin = "MODEL_DREAM").validated() }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `shadow observation is additive on the existing score response`() {
        val shadow = McpShadowAssessment(
            verdict = FraudVerdict.CHALLENGE,
            score = 40,
            reasons = setOf(McpRiskReason.NEW_PAYEE, McpRiskReason.PROPOSAL_BURST),
            modelVersion = "mcp-channel-rules-v1",
        )
        val response = FraudScore(FraudVerdict.ALLOW, 0, listOf("baseline-allow"), "v4", mcpShadow = shadow)
            .toResponse()

        assertThat(response.verdict).isEqualTo("ALLOW")
        assertThat(response.mcpShadow?.verdict).isEqualTo("CHALLENGE")
        assertThat(response.mcpShadow?.reasons).containsExactly("NEW_PAYEE", "PROPOSAL_BURST")
        assertThat(response.mcpShadow?.modelVersion).isEqualTo("mcp-channel-rules-v1")
    }
}
