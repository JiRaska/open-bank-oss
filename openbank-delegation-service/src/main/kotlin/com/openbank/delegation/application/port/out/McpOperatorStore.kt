// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.event.McpOperatorActionRecorded
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.BreakGlassReview
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.McpClientActionApproval
import com.openbank.delegation.domain.model.McpClientSuspension
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.libs.governance.ProposalState
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** Per-call admission read (ADR-0384 D4): fail closed — an error propagates, never "not suspended". */
interface McpClientSuspensionQuery {
    suspend fun isSuspended(clientId: String): Boolean
}

/** One row per client id that has ever held a connection or a suspension. Counts only, no parties. */
data class McpClientAggregate(
    val clientId: String,
    val activeConnections: Long,
    val activeGrants: Long,
    val connectedParties: Long,
    val revokedLast30Days: Long,
    val lastConnectedAt: OffsetDateTime?,
    val suspension: McpClientSuspension?,
)

data class McpOperatorGrantView(
    val grantId: UUID,
    val resourceType: String,
    val resourceId: UUID,
    val status: String,
    val capabilities: Set<String>,
    val validTo: OffsetDateTime?,
)

/** A connection as an operator sees it: the jkt only as its keyed ref, never raw. */
data class McpOperatorConnectionView(
    val connectionId: UUID,
    val partyId: UUID,
    val clientId: String,
    val status: String,
    val hosted: Boolean,
    val activatedAt: OffsetDateTime?,
    val expiresAt: OffsetDateTime?,
    val revokedAt: OffsetDateTime?,
    val revokedReasonCode: String?,
    val revokedByKind: String?,
    val jktRef: String?,
    val grants: List<McpOperatorGrantView>,
)

sealed interface McpClientActionCreateOutcome {
    val approval: McpClientActionApproval

    data class Created(override val approval: McpClientActionApproval) : McpClientActionCreateOutcome
    data class Replayed(override val approval: McpClientActionApproval) : McpClientActionCreateOutcome
}

/** The plan computed while the approval row (and the client's suspension row) is locked. */
sealed interface McpClientActionDecision {
    val approval: McpClientActionApproval

    data class Replayed(override val approval: McpClientActionApproval) : McpClientActionDecision
    data class Rejected(override val approval: McpClientActionApproval) : McpClientActionDecision
    data class ExecuteUnsuspend(override val approval: McpClientActionApproval) : McpClientActionDecision
    data class ExecuteBulkRevoke(override val approval: McpClientActionApproval) : McpClientActionDecision
}

/** Who did what, recorded with the change in one transaction (McpOperatorActionRecorded). */
data class McpOperatorAudit(val operation: String, val actor: String, val reasonCode: String?, val at: Instant) {
    fun record(clientId: String?, connectionId: UUID? = null, outcome: String): McpOperatorActionRecorded =
        McpOperatorActionRecorded(operation, actor, clientId, connectionId, null, null, reasonCode, outcome, at)
}

data class SuspendOutcome(val suspension: McpClientSuspension, val review: BreakGlassReview?, val changed: Boolean)

interface McpOperatorStore : McpClientSuspensionQuery {
    suspend fun findSuspension(clientId: String): McpClientSuspension?

    /** Single transaction: suspension row, OPEN review and the McpClientSuspended outbox event. */
    suspend fun suspend(clientId: String, actor: String, reason: McpOperatorReasonCode, at: Instant): SuspendOutcome

    /**
     * Revokes one connection (any party) with [reason], rejecting its pending proposals and writing
     * one McpClientGrantRevoked per newly revoked grant. Null when the connection does not exist.
     * Returns the number of grants that transitioned (0 for an already-closed connection).
     */
    suspend fun revokeConnection(connectionId: UUID, reason: McpRevocationReason, audit: McpOperatorAudit): Int?

    suspend fun createApproval(candidate: McpClientActionApproval): McpClientActionCreateOutcome
    suspend fun findApproval(id: UUID): McpClientActionApproval?
    suspend fun findApprovalByRequestKey(actor: String, requestKey: String): McpClientActionApproval?
    suspend fun listApprovals(state: ProposalState?, limit: Int): List<McpClientActionApproval>

    /** Locks the approval and the client's suspension row, applies [decide], persists in one transaction. */
    suspend fun decideAtomically(
        id: UUID,
        decide: (McpClientActionApproval, McpClientSuspension?) -> McpClientActionDecision,
    ): McpClientActionApproval?

    suspend fun listReviews(state: BreakGlassReviewState?, limit: Int): List<BreakGlassReview>
    suspend fun closeReview(id: UUID, close: (BreakGlassReview) -> BreakGlassReview): BreakGlassReview?
}

/** The admin view's reads: per-client counts and one party's connections. Never a party list. */
interface McpOperatorReadModel {
    suspend fun clientAggregates(): List<McpClientAggregate>
    suspend fun connectionsForParty(partyId: UUID): List<McpOperatorConnectionView>
}
