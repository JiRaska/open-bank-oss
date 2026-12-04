// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What fraud-service is told about an MCP proposal at approval (ADR-0384 D5). */
data class ProposalFraudAssessmentRequest(
    val proposalId: UUID,
    val partyId: UUID,
    val debtorAccountId: UUID,
    val mcpClientId: String,
    val amount: BigDecimal,
    val currency: String,
    /** Normalised IBAN of an external payee; null for an own-account transfer. fraud-service keys it. */
    val creditorIban: String?,
    val connectedAt: Instant,
    val proposedAt: Instant,
    val keyNovel: Boolean,
    val synthetic: Boolean,
) {
    override fun toString(): String = "ProposalFraudAssessmentRequest(proposalId=$proposalId, creditorIban=<redacted>)"
}

/** fraud-service's answer, already parsed. */
data class ProposalFraudAssessment(val verdict: String, val modelVersion: String, val reasons: List<String>)

/**
 * Outbound port to fraud-service. An implementation MAY throw (timeout, transport, 4xx/5xx); the
 * caller ([com.openbank.delegation.application.usecase.ProposalFraudGate]) owns turning that into
 * `verdict_unavailable`, so the fail-safe lives in one tested place rather than in an adapter.
 */
fun interface ProposalFraudAssessmentPort {
    suspend fun assess(request: ProposalFraudAssessmentRequest): ProposalFraudAssessment
}

/** Bounded counter of approval-time fraud evidence outcomes (no party/client label). */
fun interface ProposalFraudMetrics {
    /** [outcome] is a verdict name or `unavailable_<cause>`; [mode] is shadow|enforce. */
    fun record(mode: String, outcome: String)
}
