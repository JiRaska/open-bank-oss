// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.usecase

import com.openbank.fraud.application.port.out.FraudMetricsPort
import com.openbank.fraud.application.port.out.FraudScoreRepository
import com.openbank.fraud.application.port.out.McpProposalCounts
import com.openbank.fraud.application.port.out.MlModelPort
import com.openbank.fraud.application.port.out.PayeeHistoryRepository
import com.openbank.fraud.application.port.out.VelocityAggregateRepository
import com.openbank.fraud.domain.mcp.McpRiskReason
import com.openbank.fraud.domain.model.FraudScore
import com.openbank.fraud.domain.model.FraudVerdict
import com.openbank.fraud.domain.model.ScoreRequest
import com.openbank.fraud.domain.rules.FraudRuleEngine
import com.openbank.fraud.domain.rules.FraudThresholdFixtures
import com.openbank.libs.domain.feature.OnlineFeatureStore
import com.openbank.libs.fincrime.FraudRiskEvidence
import com.openbank.libs.fincrime.InitiationChannel
import com.openbank.libs.fincrime.InstructionOrigin
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class FraudMcpProposalScoringTest {

    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val repository = mockk<FraudScoreRepository>()
    private val velocityRepo = mockk<VelocityAggregateRepository>()
    private val payeeHistoryRepo = mockk<PayeeHistoryRepository>()
    private val service = FraudScoringService(
        repository,
        mockk<FraudMetricsPort>(relaxed = true),
        velocityRepo,
        payeeHistoryRepo,
        mockk<OnlineFeatureStore>(relaxed = true),
        mockk<MlModelPort>(relaxed = true),
        Clock.fixed(now, ZoneOffset.UTC),
        false,
    ).also {
        it.fraudHoldService = mockk(relaxed = true)
        it.thresholdRepo = mockk { coEvery { findActive(any()) } returns FraudThresholdFixtures.SEED_V1 }
        it.counterpartyKeys = mockk(relaxed = true)
    }

    private fun request() = ScoreRequest(
        amount = BigDecimal("100.00"),
        currency = "EUR",
        rail = "SEPA",
        accountId = UUID.randomUUID(),
        evidence = FraudRiskEvidence(
            channel = InitiationChannel.MOBILE_APP,
            origin = InstructionOrigin.MCP_CLIENT_PROPOSAL,
            originClientId = "client-a",
            proposalAgeSeconds = 5,
        ),
    )

    @Test
    fun `origin rules add an observation and leave every normal scoring field unchanged`(): Unit = runBlocking {
        val request = request()
        val savedResult = slot<FraudScore>()
        coEvery { velocityRepo.findAggregate(any(), any(), any()) } returns null
        coEvery { repository.countMcpProposals(any(), any()) } returns McpProposalCounts(0, 0)
        coEvery { repository.save(any(), capture(savedResult)) } returns UUID.randomUUID()

        val result = service.score(request)

        assertThat(
            result.copy(mcpShadow = null),
        ).isEqualTo(FraudRuleEngine.score(request, FraudThresholdFixtures.SEED_V1))
        assertThat(result.mcpShadow?.reasons).containsExactly(
            McpRiskReason.HASTY_APPROVAL,
            McpRiskReason.PAYEE_UNKNOWN,
        )
        assertThat(result.mcpShadow?.verdict).isEqualTo(FraudVerdict.ALLOW)
        assertThat(savedResult.captured).isEqualTo(result)
    }

    @Test
    fun `missing active thresholds fail closed without MCP history or shadow observation`(): Unit = runBlocking {
        val request = request()
        service.thresholdRepo = mockk { coEvery { findActive(any()) } returns null }
        coEvery { velocityRepo.findAggregate(any(), any(), any()) } returns null
        coEvery { repository.save(any(), any()) } returns UUID.randomUUID()

        val result = service.score(request)

        assertThat(result.verdict).isEqualTo(FraudVerdict.REVIEW)
        assertThat(result.mcpShadow).isNull()
        coVerify(exactly = 0) { repository.countMcpProposals(any(), any()) }
    }

    @Test
    fun `ordinary requests neither query MCP history nor gain a shadow observation`(): Unit = runBlocking {
        val request = request().copy(evidence = FraudRiskEvidence(channel = InitiationChannel.WEB))
        coEvery { velocityRepo.findAggregate(any(), any(), any()) } returns null
        coEvery { repository.save(any(), any()) } returns UUID.randomUUID()

        val result = service.score(request)

        assertThat(result.mcpShadow).isNull()
        coVerify(exactly = 0) { repository.countMcpProposals(any(), any()) }
    }

    @Test
    fun `previous origin rows for the same account feed the burst signals before save`(): Unit = runBlocking {
        val request = request()
        coEvery { velocityRepo.findAggregate(any(), any(), any()) } returns null
        coEvery {
            repository.countMcpProposals(request.accountId!!, now.minusSeconds(86400))
        } returns McpProposalCounts(total = 4, newPayees = 2)
        coEvery { repository.save(any(), any()) } returns UUID.randomUUID()

        val result = service.score(request)

        assertThat(result.mcpShadow?.reasons).contains(
            McpRiskReason.HASTY_APPROVAL,
            McpRiskReason.PROPOSAL_BURST,
        )
        coVerify(exactly = 1) { repository.countMcpProposals(request.accountId!!, now.minusSeconds(86400)) }
    }
}
