// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.ProposalFraudAssessment
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentRequest
import com.openbank.delegation.domain.model.FraudVerdictMode
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.delegation.domain.model.ProposalFraudEvidence.UnavailableCause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ProposalFraudGateTest {

    private val outcomes = mutableListOf<Pair<String, String>>()

    private fun gate(port: ProposalFraudAssessmentPort, timeout: Duration = Duration.ofMillis(200)) =
        ProposalFraudGate(port, { mode, outcome -> outcomes += mode to outcome }, FraudVerdictMode.SHADOW, timeout)

    private val request = ProposalFraudAssessmentRequest(
        proposalId = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        debtorAccountId = UUID.randomUUID(),
        mcpClientId = "client-a",
        amount = BigDecimal("10.00"),
        currency = "EUR",
        creditorIban = "CZ6508000000192000145399",
        connectedAt = Instant.parse("2026-12-01T00:00:00Z"),
        proposedAt = Instant.parse("2026-12-02T00:00:00Z"),
        keyNovel = false,
        synthetic = false,
    )

    @Test
    fun `a verdict is recorded as ASSESSED evidence with its model version`() = runBlocking<Unit> {
        val e = gate {
            ProposalFraudAssessment("REVIEW", "mcp-channel-rules-v1", listOf("NEW_PAYEE"))
        }.evidenceFor(request)
        assertThat(e).isEqualTo(
            ProposalFraudEvidence.Assessed(
                FraudVerdictMode.SHADOW,
                "REVIEW",
                "mcp-channel-rules-v1",
                listOf("NEW_PAYEE"),
            ),
        )
        assertThat(outcomes).containsExactly("shadow" to "review")
    }

    @Test
    fun `a fraud-service error is verdict_unavailable and never throws`() = runBlocking<Unit> {
        val e = gate { throw IllegalStateException("503") }.evidenceFor(request)
        assertThat(e).isEqualTo(ProposalFraudEvidence.Unavailable(FraudVerdictMode.SHADOW, UnavailableCause.ERROR))
    }

    @Test
    fun `an Error from the client is contained too`() = runBlocking<Unit> {
        val e = gate { throw LinkageError("boom") }.evidenceFor(request)
        assertThat(e).isInstanceOf(ProposalFraudEvidence.Unavailable::class.java)
    }

    @Test
    fun `a slow fraud-service is cut at the timeout`() = runBlocking<Unit> {
        val started = System.nanoTime()
        val e = gate({
            delay(5_000)
            ProposalFraudAssessment("ALLOW", "v", emptyList())
        }).evidenceFor(request)
        assertThat(e).isEqualTo(ProposalFraudEvidence.Unavailable(FraudVerdictMode.SHADOW, UnavailableCause.TIMEOUT))
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))
    }

    @Test
    fun `UNKNOWN, blank or out-of-vocabulary answers are malformed, never a clean ALLOW`() = runBlocking<Unit> {
        listOf("UNKNOWN", "", "allow ", "HOLD").forEach { v ->
            val e = gate { ProposalFraudAssessment(v, "v", emptyList()) }.evidenceFor(request)
            assertThat(
                e,
            ).isEqualTo(ProposalFraudEvidence.Unavailable(FraudVerdictMode.SHADOW, UnavailableCause.MALFORMED_RESPONSE))
        }
        val badReasons = gate { ProposalFraudAssessment("ALLOW", "v", listOf("iban CZ65...")) }.evidenceFor(request)
        assertThat(badReasons).isInstanceOf(ProposalFraudEvidence.Unavailable::class.java)
    }

    @Test
    fun `a failure building the request is verdict_unavailable, not an approval failure`() = runBlocking<Unit> {
        val e = gate { error("unreached") }.evidenceFor(request.proposalId) { error("grant lookup failed") }
        assertThat(e).isEqualTo(ProposalFraudEvidence.Unavailable(FraudVerdictMode.SHADOW, UnavailableCause.ERROR))
    }

    @Test
    fun `caller cancellation propagates instead of being recorded as unavailable`() = runBlocking<Unit> {
        val job = async {
            gate({
                delay(5_000)
                ProposalFraudAssessment("ALLOW", "v", emptyList())
            }, Duration.ofSeconds(2)).evidenceFor(request)
        }
        delay(50)
        job.cancel()
        assertThatThrownBy { runBlocking { job.await() } }.isInstanceOf(CancellationException::class.java)
        assertThat(outcomes).isEmpty()
    }

    @Test
    fun `SHADOW lets every verdict and every outage through`() {
        val g = gate { error("unused") }
        val all = ProposalFraudEvidence.VERDICTS.map {
            ProposalFraudEvidence.Assessed(FraudVerdictMode.SHADOW, it, "v", emptyList())
        } + UnavailableCause.entries.map { ProposalFraudEvidence.Unavailable(FraudVerdictMode.SHADOW, it) }
        all.forEach { assertThat(g.decide(it)).describedAs("$it").isTrue() }
    }

    @Test
    fun `ENFORCE is refused at construction - the enforcement path is OFF`() {
        assertThatThrownBy {
            ProposalFraudGate({ error("unused") }, { _, _ -> }, FraudVerdictMode.ENFORCE, Duration.ofMillis(100))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("only SHADOW")
    }

    @Test
    fun `an unbounded timeout is refused because the approval waits for it`() {
        assertThatThrownBy {
            gate({ error("unused") }, Duration.ofSeconds(3))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
