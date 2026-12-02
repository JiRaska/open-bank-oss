// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.port.out

import com.openbank.fraud.domain.mcp.McpShadowAssessment
import java.time.Instant
import java.util.UUID

/**
 * ADR-0384 D5 shadow decisions for MCP-originated proposals, one immutable row per proposal id.
 * The proposal id is the idempotency key: a retried approval reads back the first decision instead
 * of producing a second, possibly different, one.
 */
interface McpShadowVerdictRepository {

    /** The decision already recorded for [proposalId], or null. */
    suspend fun find(proposalId: UUID): RecordedMcpShadowVerdict?

    /**
     * Insert [assessment] for [proposalId] unless one exists; returns whichever row won (an
     * insert race resolves on the primary key, never as a second row).
     */
    suspend fun insertIfAbsent(record: RecordedMcpShadowVerdict): RecordedMcpShadowVerdict

    /** Party's decisions since [since] as (total, newPayee) counts, excluding [excludeProposalId]. */
    suspend fun countForParty(partyId: UUID, since: Instant, excludeProposalId: UUID): PartyProposalCounts

    /** Bounded aggregate for the operator panel (stream G2): counts by verdict and reason since [since]. */
    suspend fun summarySince(since: Instant): McpShadowSummary
}

data class RecordedMcpShadowVerdict(
    val proposalId: UUID,
    val partyId: UUID,
    val mcpClientId: String,
    val assessment: McpShadowAssessment,
    val newPayee: Boolean?,
    val synthetic: Boolean,
    val assessedAt: Instant,
)

data class PartyProposalCounts(val total: Long, val newPayee: Long)

data class McpShadowSummary(
    val since: Instant,
    val total: Long,
    val byVerdict: Map<String, Long>,
    val byReason: Map<String, Long>,
    val byModelVersion: Map<String, Long>,
)
