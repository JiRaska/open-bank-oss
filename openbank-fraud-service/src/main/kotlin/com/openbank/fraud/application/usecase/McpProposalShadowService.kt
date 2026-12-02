// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.usecase

import com.openbank.fraud.application.port.out.CounterpartyKeyPort
import com.openbank.fraud.application.port.out.McpShadowMetricsPort
import com.openbank.fraud.application.port.out.McpShadowSummary
import com.openbank.fraud.application.port.out.McpShadowVerdictRepository
import com.openbank.fraud.application.port.out.PayeeHistoryRepository
import com.openbank.fraud.application.port.out.RecordedMcpShadowVerdict
import com.openbank.fraud.domain.mcp.McpProposalShadowRules
import com.openbank.fraud.domain.mcp.McpProposalSignals
import com.openbank.libs.fincrime.CounterpartyAccount
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** What delegation-service knows about the proposal when the customer approves it. */
data class McpProposalAssessmentCommand(
    val proposalId: UUID,
    val partyId: UUID,
    val debtorAccountId: UUID,
    val mcpClientId: String,
    val amount: BigDecimal,
    val currency: String,
    val counterparty: CounterpartyAccount?,
    val connectedAt: Instant,
    val proposedAt: Instant,
    val keyNovel: Boolean,
    val synthetic: Boolean,
)

/**
 * ADR-0384 D5, shadow only. Derives the payee-novelty and burst signals fraud-service owns, runs
 * [McpProposalShadowRules], persists the decision once per proposal and records bounded metrics.
 * Nothing here can refuse or delay anything: the caller treats the answer as evidence.
 */
@ApplicationScoped
class McpProposalShadowService(
    private val verdicts: McpShadowVerdictRepository,
    private val payees: PayeeHistoryRepository,
    private val keyer: CounterpartyKeyPort,
    private val metrics: McpShadowMetricsPort,
    private val clock: Clock,
) {
    suspend fun assess(command: McpProposalAssessmentCommand): RecordedMcpShadowVerdict {
        verdicts.find(command.proposalId)?.let { return it }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val newPayee = command.counterparty?.let { keyer.key(it) }
            ?.let { payees.findHistory(command.debtorAccountId, it) == null }
        val counts = verdicts.countForParty(command.partyId, now.minus(WINDOW), command.proposalId)
        val assessment = McpProposalShadowRules.assess(
            McpProposalSignals(
                amount = command.amount,
                currency = command.currency,
                newPayee = newPayee,
                connectionAgeAtProposalSeconds = secondsBetween(command.connectedAt, command.proposedAt),
                proposalAgeSeconds = secondsBetween(command.proposedAt, now),
                keyNovel = command.keyNovel,
                partyProposalsLast24h = counts.total,
                partyNewPayeeProposalsLast24h = counts.newPayee,
            ),
        )
        val stored = verdicts.insertIfAbsent(
            RecordedMcpShadowVerdict(
                proposalId = command.proposalId,
                partyId = command.partyId,
                mcpClientId = command.mcpClientId,
                assessment = assessment,
                newPayee = newPayee,
                synthetic = command.synthetic,
                assessedAt = now,
            ),
        )
        // Count only the decision this call wrote; a lost insert race read back the winner's row.
        if (stored.assessedAt == now && stored.assessment == assessment) metrics.recordShadowDecision(assessment)
        return stored
    }

    suspend fun summary(window: Duration): McpShadowSummary {
        require(!window.isNegative && window <= MAX_SUMMARY_WINDOW) { "window must be within (0, $MAX_SUMMARY_WINDOW]" }
        return verdicts.summarySince(clock.instant().minus(window))
    }

    private fun secondsBetween(from: Instant, to: Instant): Long = Duration.between(from, to).seconds.coerceAtLeast(0)

    companion object {
        val WINDOW: Duration = Duration.ofHours(24)
        val MAX_SUMMARY_WINDOW: Duration = Duration.ofDays(90)
    }
}
