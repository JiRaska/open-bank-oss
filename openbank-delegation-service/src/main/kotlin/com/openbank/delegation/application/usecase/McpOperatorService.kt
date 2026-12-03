// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.McpClientActionCreateOutcome
import com.openbank.delegation.application.port.out.McpClientActionDecision
import com.openbank.delegation.application.port.out.McpClientAggregate
import com.openbank.delegation.application.port.out.McpOperatorAudit
import com.openbank.delegation.application.port.out.McpOperatorConnectionView
import com.openbank.delegation.application.port.out.McpOperatorReadModel
import com.openbank.delegation.application.port.out.McpOperatorStore
import com.openbank.delegation.application.port.out.SuspendOutcome
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.BreakGlassReview
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.McpClientAction
import com.openbank.delegation.domain.model.McpClientActionApproval
import com.openbank.delegation.domain.model.McpClientActionOperation
import com.openbank.delegation.domain.model.McpOperatorConflict
import com.openbank.delegation.domain.model.McpOperatorNotFound
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.ProposalState
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Clock
import java.util.UUID

/**
 * ADR-0384 D4 operator controls. Tightening is single-actor and immediate (ADR-0047 point 6);
 * loosening and the bulk revoke are four-eyes before effect, on the shared `Proposal`
 * state machine the lifecycle approvals already use — maker != checker is checked here AND by
 * a database CHECK on the approval row, so neither layer alone carries segregation of duties.
 */
@ApplicationScoped
class McpOperatorService(
    private val store: McpOperatorStore,
    private val reads: McpOperatorReadModel,
    private val clock: Clock,
) {
    @Inject
    constructor(store: McpOperatorStore, reads: McpOperatorReadModel) : this(store, reads, Clock.systemUTC())

    suspend fun clients(): List<McpClientAggregate> = reads.clientAggregates()

    suspend fun connections(partyId: UUID): List<McpOperatorConnectionView> = reads.connectionsForParty(partyId)

    /** Single actor, effective immediately: it only reduces access. */
    suspend fun revokeConnection(connectionId: UUID, actor: String, reason: McpOperatorReasonCode): Int {
        requireActor(actor)
        val audit = McpOperatorAudit("delegation.operatorRevoke", actor, reason.name, clock.instant())
        return store.revokeConnection(connectionId, McpRevocationReason.OPERATOR, audit)
            ?: throw McpOperatorNotFound("MCP connection $connectionId not found")
    }

    /** Break-glass stop: single actor, immediate, opens a 24h review owed by someone else. */
    suspend fun suspendClient(clientId: String, actor: String, reason: McpOperatorReasonCode): SuspendOutcome {
        requireClientId(clientId)
        requireActor(actor)
        return store.suspend(clientId, actor, reason, clock.instant())
    }

    suspend fun propose(
        clientId: String,
        operation: McpClientActionOperation,
        reason: McpOperatorReasonCode,
        actor: String,
        requestKey: String,
    ): McpClientActionApproval {
        requireClientId(clientId)
        requireActor(actor)
        val action = McpClientAction(clientId, operation, reason)
        store.findApprovalByRequestKey(actor, requestKey.trim())?.let { return requireSameProposal(it, action, actor) }
        val suspension = store.findSuspension(clientId)
        if (operation == McpClientActionOperation.UNSUSPEND && suspension?.suspended != true) {
            throw McpOperatorConflict("client $clientId is not suspended")
        }
        val candidate = McpClientActionApproval(
            id = Ids.newId(),
            action = action,
            requestKey = requestKey.trim(),
            proposedBy = actor,
            proposedAt = clock.instant(),
            expectedSuspensionRevision = suspension?.revision,
        )
        return when (val outcome = store.createApproval(candidate)) {
            is McpClientActionCreateOutcome.Created -> outcome.approval
            is McpClientActionCreateOutcome.Replayed -> requireSameProposal(outcome.approval, action, actor)
        }
    }

    @Suppress("ThrowsCount") // self-approval, already decided, stale suspension and not found are four distinct answers
    suspend fun decide(id: UUID, checker: String, approve: Boolean, reason: String): McpClientActionApproval {
        requireActor(checker)
        val decisionReason = reason.trim()
        require(decisionReason.isNotBlank() && decisionReason.length <= McpClientActionApproval.MAX_REASON) {
            "decision reason is required (max ${McpClientActionApproval.MAX_REASON})"
        }
        val at = clock.instant()
        return store.decideAtomically(id) { approval, suspension ->
            if (checker == approval.proposedBy) throw SelfApprovalNotAllowedException(approval.proposedBy)
            if (approval.state != ProposalState.PROPOSED) {
                val expected = if (approve) ProposalState.EXECUTED else ProposalState.REJECTED
                if (approval.state == expected &&
                    approval.decidedBy == checker &&
                    approval.decisionReason == decisionReason
                ) {
                    McpClientActionDecision.Replayed(approval)
                } else {
                    throw McpOperatorConflict(
                        "approval ${approval.id} is ${approval.state} and cannot be decided again",
                    )
                }
            } else if (!approve) {
                McpClientActionDecision.Rejected(
                    approval.withProposal(approval.toProposal().reject(checker, at, decisionReason)),
                )
            } else {
                val executed = approval.withProposal(
                    approval.toProposal().approve(checker, at, decisionReason).markExecuted(at),
                )
                when (approval.action.operation) {
                    McpClientActionOperation.UNSUSPEND -> {
                        if (suspension?.suspended != true ||
                            suspension.revision != approval.expectedSuspensionRevision
                        ) {
                            throw McpOperatorConflict(
                                "suspension of ${approval.action.clientId} changed since the proposal",
                            )
                        }
                        McpClientActionDecision.ExecuteUnsuspend(executed)
                    }

                    McpClientActionOperation.BULK_REVOKE -> McpClientActionDecision.ExecuteBulkRevoke(executed)
                }
            }
        } ?: throw McpOperatorNotFound("MCP client action approval $id not found")
    }

    suspend fun approvals(state: ProposalState?, limit: Int): List<McpClientActionApproval> {
        require(state == null || state in McpClientActionApproval.PERSISTED_STATES) { "state $state is not queryable" }
        return store.listApprovals(state, limit.coerceIn(1, MAX_PAGE))
    }

    suspend fun reviews(state: BreakGlassReviewState?, limit: Int): List<BreakGlassReview> =
        store.listReviews(state, limit.coerceIn(1, MAX_PAGE))

    suspend fun closeReview(id: UUID, actor: String, outcome: BreakGlassReviewState): BreakGlassReview {
        requireActor(actor)
        val at = clock.instant()
        return store.closeReview(id) { it.close(actor, outcome, at) }
            ?: throw McpOperatorNotFound("break-glass review $id not found")
    }
}

private fun requireSameProposal(
    existing: McpClientActionApproval,
    action: McpClientAction,
    actor: String,
): McpClientActionApproval {
    if (existing.action != action || existing.proposedBy != actor) {
        throw McpOperatorConflict("X-Request-ID already belongs to another proposal")
    }
    return existing
}

private fun requireActor(actor: String) {
    require(actor.isNotBlank() && actor.length <= McpClientActionApproval.MAX_TEXT) {
        "operator identity is required"
    }
}

private fun requireClientId(clientId: String) {
    require(
        clientId.isNotBlank() &&
            clientId.length <= DelegationGrant.CLIENT_ID_MAX_LENGTH &&
            CLIENT_ID.matches(clientId),
    ) {
        "invalid client id"
    }
}

private const val MAX_PAGE = 200
private val CLIENT_ID = Regex("^[A-Za-z0-9._:-]+$")
