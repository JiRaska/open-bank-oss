// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import java.time.Duration
import java.time.Instant
import java.util.UUID

/*
 * ADR-0384 D4 operator controls over the customer MCP channel, governed by direction (ADR-0047
 * point 6): tightening is single-actor break-glass with a post-hoc review by someone else;
 * loosening (lifting a suspension) and the bulk revoke are four-eyes before effect.
 */

/** Closed operator reason set. No free text reaches an event, a metric or a log. */
enum class McpOperatorReasonCode {
    SUSPECTED_ABUSE,
    CLIENT_COMPROMISED,
    CUSTOMER_REQUEST,
    REGULATORY_ORDER,
    CLIENT_OFFBOARDED,
    INCIDENT_RESOLVED,
    FALSE_POSITIVE,
}

enum class McpClientSuspensionState { ACTIVE, SUSPENDED }

data class McpClientSuspension(
    val clientId: String,
    val state: McpClientSuspensionState,
    val revision: Long,
    val changedBy: String,
    val reasonCode: McpOperatorReasonCode,
    val changedAt: Instant,
) {
    val suspended: Boolean get() = state == McpClientSuspensionState.SUSPENDED
}

enum class BreakGlassReviewState { OPEN, CONFIRMED, DISPUTED }

/** What a reviewer may record: the two closing states, never OPEN. */
enum class BreakGlassReviewOutcome(val state: BreakGlassReviewState) {
    CONFIRMED(BreakGlassReviewState.CONFIRMED),
    DISPUTED(BreakGlassReviewState.DISPUTED),
}

/** Not an approval: nothing waits on it. It is the independent check that a stop was justified. */
data class BreakGlassReview(
    val id: UUID,
    val clientId: String,
    val suspensionRevision: Long,
    val openedBy: String,
    val openedAt: Instant,
    val dueAt: Instant,
    val state: BreakGlassReviewState = BreakGlassReviewState.OPEN,
    val closedBy: String? = null,
    val closedAt: Instant? = null,
) {
    fun isOverdue(now: Instant): Boolean = state == BreakGlassReviewState.OPEN && !now.isBefore(dueAt)

    /** A different operator closes it. The suspending actor never reviews their own stop. */
    fun close(by: String, outcome: BreakGlassReviewState, at: Instant): BreakGlassReview {
        require(outcome != BreakGlassReviewState.OPEN) { "a review closes as CONFIRMED or DISPUTED" }
        if (state != BreakGlassReviewState.OPEN) throw McpOperatorConflict("review $id is already $state")
        if (by == openedBy) throw McpOperatorSelfReviewException(by)
        return copy(state = outcome, closedBy = by, closedAt = at)
    }

    companion object {
        val DUE_AFTER: Duration = Duration.ofHours(24)
    }
}

enum class McpClientActionOperation {
    UNSUSPEND,
    BULK_REVOKE,
    ;

    /** The action name segment used in audit operations, e.g. `delegation.mcpClientUnsuspend`. */
    fun auditVerb(): String = when (this) {
        UNSUSPEND -> "Unsuspend"
        BULK_REVOKE -> "BulkRevoke"
    }
}

/** The advisory-lock key every client-gating write takes (suspend, bulk revoke, connect activation). */
object McpClientLock {
    fun key(clientId: String): String = "mcp-client:$clientId"
}

data class McpClientAction(
    val clientId: String,
    val operation: McpClientActionOperation,
    val reasonCode: McpOperatorReasonCode,
)

/**
 * Durable four-eyes evidence for one per-client action. Wraps the shared [Proposal] state machine,
 * as [DelegationLifecycleApproval] does, so there is one maker-checker rule in the service. Only
 * PROPOSED, REJECTED and EXECUTED are persisted: EXECUTED is written in the same transaction as the
 * effect, so there is no APPROVED state that claims a decision without it.
 */
data class McpClientActionApproval(
    val id: UUID,
    val action: McpClientAction,
    val requestKey: String,
    val proposedBy: String,
    val proposedAt: Instant,
    /** Suspension revision the maker saw; an UNSUSPEND executes only against that revision. */
    val expectedSuspensionRevision: Long?,
    val state: ProposalState = ProposalState.PROPOSED,
    val decidedBy: String? = null,
    val decidedAt: Instant? = null,
    val decisionReason: String? = null,
    val executedAt: Instant? = null,
) {
    init {
        require(requestKey.isNotBlank() && requestKey.length <= MAX_TEXT) { "X-Request-ID is required (max $MAX_TEXT)" }
        require(proposedBy.isNotBlank() && proposedBy.length <= MAX_TEXT) { "proposer identity is required" }
        require(state in PERSISTED_STATES) { "state $state is not persisted" }
        require(decisionReason == null || decisionReason.length <= MAX_REASON) { "decision reason too long" }
    }

    fun toProposal(): Proposal<McpClientAction> = Proposal(
        id = id.toString(),
        action = action,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        state = state,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        executedAt = executedAt,
    )

    fun withProposal(p: Proposal<McpClientAction>): McpClientActionApproval = copy(
        state = p.state,
        decidedBy = p.decidedBy,
        decidedAt = p.decidedAt,
        decisionReason = p.decisionReason,
        executedAt = p.executedAt,
    )

    companion object {
        const val MAX_TEXT = 200
        const val MAX_REASON = 500
        val PERSISTED_STATES = setOf(ProposalState.PROPOSED, ProposalState.REJECTED, ProposalState.EXECUTED)
    }
}

/** Mapped to 409 by libs-runtime's DomainExceptionMapper (ADR-0326); no service-local mapper. */
class McpOperatorConflict(message: String) : Conflict(message)

class McpOperatorNotFound(message: String) : NotFound(message)

/** The suspending operator tried to review their own break-glass stop: 403. */
class McpOperatorSelfReviewException(actor: String) :
    AccessDenied(
        clientMessage = "the suspending operator cannot review their own break-glass suspension",
        internalDetail = "operator '$actor' attempted to review their own suspension",
    )
