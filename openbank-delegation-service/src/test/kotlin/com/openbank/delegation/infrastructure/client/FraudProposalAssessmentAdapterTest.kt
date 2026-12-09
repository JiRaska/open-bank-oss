// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.libs.fincrime.FraudVerdict
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

class FraudProposalAssessmentAdapterTest {

    private val client = mockk<FraudServiceRestClient>()
    private val now = OffsetDateTime.of(2026, 12, 8, 10, 0, 0, 0, ZoneOffset.UTC)
    private val proposal = run {
        val id = UUID.randomUUID()
        val party = UUID.randomUUID()
        val payload = PaymentProposalPayload(
            PaymentProposalOperationType.DOMESTIC_PAYMENT,
            UUID.randomUUID(),
            "CZ6508000000192000145399",
            "Payee",
            BigDecimal("1250.50"),
            "CZK",
        )
        PaymentProposal(
            id,
            party,
            UUID.randomUUID(),
            "client-a",
            payload,
            PaymentProposal.canonicalSha256(id, party, payload),
            PaymentProposalStatus.PENDING,
            now.minusSeconds(5),
            now.plusHours(1),
        )
    }

    private fun answer() = FraudScoreClientResponse(
        verdict = "ALLOW",
        score = 0,
        reasons = listOf("baseline-allow"),
        ruleVersion = "v4",
        mcpShadow = FraudMcpShadowClientResponse(
            verdict = "CHALLENGE",
            score = 40,
            reasons = listOf("NEW_PAYEE", "PROPOSAL_BURST"),
            modelVersion = "mcp-channel-rules-v1",
        ),
    )

    @Test
    fun `maps the ordinary score and its additive shadow observation`(): Unit = runBlocking {
        val request = slot<FraudScoreClientRequest>()
        coEvery { client.score(capture(request)) } returns answer()
        val adapter = FraudProposalAssessmentAdapter(client, Duration.ofMillis(200))

        val result = adapter.assess(proposal, now)

        assertThat(result).isInstanceOf(ProposalFraudEvidence.Assessed::class.java)
        val assessed = result as ProposalFraudEvidence.Assessed
        assertThat(assessed.verdict).isEqualTo(FraudVerdict.ALLOW)
        assertThat(assessed.shadowVerdict).isEqualTo(FraudVerdict.CHALLENGE)
        assertThat(request.captured.origin).isEqualTo("MCP_CLIENT_PROPOSAL")
        assertThat(request.captured.originClientId).isEqualTo("client-a")
        assertThat(request.captured.proposalAgeSeconds).isEqualTo(5)
        assertThat(request.captured.initiationMode).isEqualTo("CUSTOMER_PRESENT")
        assertThat(request.captured.channel).isEqualTo("MOBILE_APP")
        assertThat(request.captured.rail).isEqualTo("DOMESTIC")
        assertThat(request.captured.counterparty?.value).isEqualTo("CZ6508000000192000145399")
    }

    @Test
    fun `timeout becomes explicit unavailable evidence`(): Unit = runBlocking {
        coEvery { client.score(any()) } coAnswers {
            delay(10_000)
            answer()
        }

        val result = FraudProposalAssessmentAdapter(client, Duration.ofMillis(10)).assess(proposal, now)

        assertThat(result).isEqualTo(
            ProposalFraudEvidence.Unavailable(ProposalFraudEvidence.UnavailableCause.TIMEOUT),
        )
    }

    @Test
    fun `transport errors become explicit unavailable evidence`(): Unit = runBlocking {
        coEvery { client.score(any()) } throws IllegalStateException("connection refused")

        val result = FraudProposalAssessmentAdapter(client, Duration.ofMillis(200)).assess(proposal, now)

        assertThat(result).isEqualTo(
            ProposalFraudEvidence.Unavailable(ProposalFraudEvidence.UnavailableCause.ERROR),
        )
    }

    @Test
    fun `missing or invalid shadow response is malformed rather than a clean score`(): Unit = runBlocking {
        coEvery { client.score(any()) } returnsMany listOf(
            answer().copy(mcpShadow = null),
            answer().copy(verdict = "SOMETHING"),
            answer().copy(mcpShadow = answer().mcpShadow?.copy(reasons = listOf("raw text"))),
        )
        val adapter = FraudProposalAssessmentAdapter(client, Duration.ofMillis(200))

        repeat(3) {
            assertThat(adapter.assess(proposal, now)).isEqualTo(
                ProposalFraudEvidence.Unavailable(ProposalFraudEvidence.UnavailableCause.MALFORMED_RESPONSE),
            )
        }
    }

    @Test
    fun `caller cancellation is never converted into evidence`() {
        coEvery { client.score(any()) } throws CancellationException("caller cancelled")
        val adapter = FraudProposalAssessmentAdapter(client, Duration.ofMillis(200))

        assertThatThrownBy { runBlocking { adapter.assess(proposal, now) } }
            .isInstanceOf(CancellationException::class.java)
    }
}
