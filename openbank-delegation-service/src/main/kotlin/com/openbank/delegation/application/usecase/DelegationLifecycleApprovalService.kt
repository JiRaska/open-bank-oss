// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.DecideDelegationLifecycleCommand
import com.openbank.delegation.application.port.`in`.DelegationLifecycleApprovalQuery
import com.openbank.delegation.application.port.`in`.DelegationLifecycleApprovalUseCase
import com.openbank.delegation.application.port.`in`.ProposeDelegationLifecycleCommand
import com.openbank.delegation.application.port.out.DelegationLifecycleApprovalRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.LifecycleApprovalCreateOutcome
import com.openbank.delegation.application.port.out.LifecycleApprovalDecision
import com.openbank.delegation.domain.event.DelegationReinstated
import com.openbank.delegation.domain.event.DelegationRevoked
import com.openbank.delegation.domain.event.DelegationSuspended
import com.openbank.delegation.domain.event.EventMoney
import com.openbank.delegation.domain.event.McpClientGrantReinstated
import com.openbank.delegation.domain.event.McpClientGrantRevoked
import com.openbank.delegation.domain.event.McpClientGrantSuspended
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationLifecycleAction
import com.openbank.delegation.domain.model.DelegationLifecycleApproval
import com.openbank.delegation.domain.model.DelegationLifecycleOperation
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.ProposalState
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Clock
import java.util.UUID

class DelegationLifecycleApprovalNotFound(id: UUID) :
    RuntimeException("Delegation lifecycle approval not found: $id")

class DelegationLifecycleApprovalConflict(message: String) : RuntimeException(message)

/**
 * Durable maker-checker workflow for bank-side delegation lifecycle actions.
 *
 * Proposal and decision evidence are durable and
 * idempotent. Execution verifies the proposal's observed lifecycle revision while the grant is
 * locked, then hands a transition plus its event to the repository's single transaction.
 */
@ApplicationScoped
class DelegationLifecycleApprovalService(
    private val approvals: DelegationLifecycleApprovalRepository,
    private val delegations: DelegationRepository,
    private val clock: Clock,
) : DelegationLifecycleApprovalUseCase,
    DelegationLifecycleApprovalQuery {

    @Inject
    constructor(
        approvals: DelegationLifecycleApprovalRepository,
        delegations: DelegationRepository,
    ) : this(approvals, delegations, Clock.systemUTC())

    /** ADR-0384 D2: an MCP_CLIENT grant's lifecycle is published on its own topic, never the shared one. */
    @Inject
    lateinit var jktRefs: McpJktRefHasher

    override suspend fun propose(command: ProposeDelegationLifecycleCommand): DelegationLifecycleApproval {
        val actor = command.proposedBy.trim()
        require(command.makerPerson.isNotBlank()) { "Verified proposer required" }
        val requestKey = command.requestKey.trim()
        val reason = command.reason.trim()
        val action = DelegationLifecycleAction(command.delegationId, command.operation, reason)
        approvals.findByRequestKey(requestKey)?.let { existing ->
            requireSameProposal(existing, action, actor, requestKey, command.makerPerson)
            return existing
        }
        val grant = delegations.findById(command.delegationId)
            ?: throw DelegationNotFoundException(command.delegationId)
        requireActionCanStart(action, grant)

        val candidate = DelegationLifecycleApproval(
            id = Ids.newId(),
            action = action,
            requestKey = requestKey,
            proposedBy = actor,
            makerPerson = command.makerPerson,
            proposedAt = clock.instant(),
            expectedLifecycleRevision = grant.lifecycleRevision,
        )
        return when (val outcome = approvals.create(candidate)) {
            is LifecycleApprovalCreateOutcome.Created -> outcome.approval

            is LifecycleApprovalCreateOutcome.Replayed -> {
                val existing = outcome.approval
                requireSameProposal(existing, action, actor, requestKey, command.makerPerson)
                existing
            }
        }
    }

    override suspend fun decide(command: DecideDelegationLifecycleCommand): DelegationLifecycleApproval {
        val checker = command.decidedBy.trim()
        val reason = command.reason.trim()
        require(checker.isNotBlank()) { "Checker identity is required" }
        require(checker.length <= DelegationLifecycleApproval.MAX_ACTOR_LENGTH) { "Checker identity is too long" }
        require(reason.isNotBlank()) { "Decision reason is required" }
        require(reason.length <= DelegationLifecycleAction.MAX_REASON_LENGTH) {
            "Decision reason must be at most ${DelegationLifecycleAction.MAX_REASON_LENGTH} characters"
        }
        val at = clock.instant()

        return approvals.decideAtomically(command.approvalId) { approval, lockedGrant ->
            checkIndependence(command, approval)
            checkReview(command, approval)
            if (approval.state != ProposalState.PROPOSED) {
                if (isIdempotentReplay(approval, command.approve, checker, reason)) {
                    LifecycleApprovalDecision.Replayed(approval)
                } else {
                    throw DelegationLifecycleApprovalConflict(
                        "Lifecycle approval ${approval.id} is ${approval.state} and cannot be decided again",
                    )
                }
            } else {
                if (command.approve) {
                    val grant = requireNotNull(lockedGrant) {
                        "Lifecycle approval ${approval.id} references a missing delegation"
                    }
                    val expectedRevision = approval.expectedLifecycleRevision
                        ?: throw DelegationLifecycleApprovalConflict(
                            "Lifecycle approval ${approval.id} predates revision-safe execution and cannot be approved",
                        )
                    if (grant.lifecycleRevision != expectedRevision) {
                        throw DelegationLifecycleApprovalConflict(
                            "Lifecycle approval ${approval.id} is stale; delegation revision changed from $expectedRevision",
                        )
                    }
                    requireActionCanStart(approval.action, grant)
                    val executedAt = clock.instant()
                    val transitioned = transition(approval.action, grant, executedAt)
                    val executed = approval.copy(checkerPerson = command.checkerPerson).withProposal(
                        approval.toProposal().approve(checker, at, reason).markExecuted(executedAt),
                    )
                    LifecycleApprovalDecision.Executed(
                        executed,
                        transitioned,
                        lifecycleEvent(approval.action, transitioned, executedAt),
                    )
                } else {
                    val rejected = approval.copy(checkerPerson = command.checkerPerson)
                        .withProposal(approval.toProposal().reject(checker, at, reason))
                    LifecycleApprovalDecision.Rejected(rejected)
                }
            }
        } ?: throw DelegationLifecycleApprovalNotFound(command.approvalId)
    }

    override suspend fun get(id: UUID): DelegationLifecycleApproval =
        approvals.findApproval(id) ?: throw DelegationLifecycleApprovalNotFound(id)

    override suspend fun list(state: ProposalState?, limit: Int): List<DelegationLifecycleApproval> =
        approvals.list(requirePersistedState(state), limit.coerceIn(1, MAX_PAGE_SIZE))

    private fun requireSameProposal(
        existing: DelegationLifecycleApproval,
        action: DelegationLifecycleAction,
        proposedBy: String,
        requestKey: String,
        makerPerson: String,
    ) {
        if (existing.action != action || existing.proposedBy != proposedBy || existing.makerPerson != makerPerson) {
            throw DelegationLifecycleApprovalConflict(
                "X-Request-ID '$requestKey' already belongs to another lifecycle proposal",
            )
        }
    }

    private fun requirePersistedState(state: ProposalState?): ProposalState? {
        require(state == null || state in PERSISTED_STATES) {
            "Lifecycle approval state $state is not queryable"
        }
        return state
    }

    private fun isIdempotentReplay(
        approval: DelegationLifecycleApproval,
        approve: Boolean,
        checker: String,
        reason: String,
    ): Boolean {
        val expected = if (approve) ProposalState.EXECUTED else ProposalState.REJECTED
        return approval.state == expected && approval.decidedBy == checker && approval.decisionReason == reason
    }

    private fun requireActionCanStart(action: DelegationLifecycleAction, grant: DelegationGrant) {
        val allowed = when (action.operation) {
            DelegationLifecycleOperation.SUSPEND -> grant.status == DelegationStatus.ACTIVE

            DelegationLifecycleOperation.REINSTATE -> grant.status == DelegationStatus.SUSPENDED

            DelegationLifecycleOperation.REVOKE -> grant.status in setOf(
                DelegationStatus.OFFERED,
                DelegationStatus.ACTIVE,
                DelegationStatus.SUSPENDED,
            )
        }
        if (!allowed) {
            throw DelegationLifecycleApprovalConflict(
                "${action.operation} cannot be proposed for delegation ${grant.id} in state ${grant.status}",
            )
        }
    }

    private fun transition(
        action: DelegationLifecycleAction,
        grant: DelegationGrant,
        at: java.time.Instant,
    ): DelegationGrant = when (action.operation) {
        DelegationLifecycleOperation.SUSPEND -> grant.suspend(action.reason, at.atOffset(java.time.ZoneOffset.UTC))

        DelegationLifecycleOperation.REINSTATE -> grant.reinstate(at.atOffset(java.time.ZoneOffset.UTC))

        DelegationLifecycleOperation.REVOKE -> grant.revoke(
            grant.grantorPartyId,
            action.reason,
            at.atOffset(java.time.ZoneOffset.UTC),
        )
    }

    private fun lifecycleEvent(
        action: DelegationLifecycleAction,
        grant: DelegationGrant,
        at: java.time.Instant,
    ): DomainEvent = if (grant.granteeType == DelegationGranteeType.MCP_CLIENT) {
        mcpLifecycleEvent(jktRefs, action, grant, at)
    } else {
        when (action.operation) {
            DelegationLifecycleOperation.SUSPEND -> DelegationSuspended(
                aggregateId = grant.id, lifecycleRevision = grant.lifecycleRevision,
                grantorPartyId = grant.grantorPartyId, granteePartyId = grant.granteePartyId,
                granteeType = grant.granteeType, granteeClientId = grant.granteeClientId,
                resourceType = grant.resourceType, resourceId = grant.resourceId,
                capabilities = grant.capabilities, reason = action.reason, occurredAt = at,
            )

            DelegationLifecycleOperation.REINSTATE -> DelegationReinstated(
                aggregateId = grant.id, lifecycleRevision = grant.lifecycleRevision,
                grantorPartyId = grant.grantorPartyId, granteePartyId = grant.granteePartyId,
                granteeType = grant.granteeType, granteeClientId = grant.granteeClientId,
                resourceType = grant.resourceType, resourceId = grant.resourceId,
                capabilities = grant.capabilities, validFrom = grant.validFrom,
                validTo = grant.validTo,
                perTransactionLimit = EventMoney.from(
                    grant.perTransactionLimit,
                ),
                occurredAt = at,
            )

            DelegationLifecycleOperation.REVOKE -> DelegationRevoked(
                aggregateId = grant.id, lifecycleRevision = grant.lifecycleRevision,
                grantorPartyId = grant.grantorPartyId, granteePartyId = grant.granteePartyId,
                granteeType = grant.granteeType, granteeClientId = grant.granteeClientId,
                resourceType = grant.resourceType, resourceId = grant.resourceId,
                capabilities = grant.capabilities, reason = action.reason, occurredAt = at,
            )
        }
    }

    private companion object {
        const val MAX_PAGE_SIZE = 200
        val PERSISTED_STATES = setOf(ProposalState.PROPOSED, ProposalState.REJECTED, ProposalState.EXECUTED)
    }
}

/** ADR-0384 D2: an MCP_CLIENT grant's bank-side transition, on its own lifecycle topic. */
private fun mcpLifecycleEvent(
    jktRefs: McpJktRefHasher,
    action: DelegationLifecycleAction,
    grant: DelegationGrant,
    at: java.time.Instant,
): DomainEvent {
    val facts = jktRefs.factsOf(grant)
    return when (action.operation) {
        DelegationLifecycleOperation.SUSPEND -> McpClientGrantSuspended(facts, at)
        DelegationLifecycleOperation.REINSTATE -> McpClientGrantReinstated(facts, at)
        DelegationLifecycleOperation.REVOKE -> McpClientGrantRevoked(facts, McpRevocationReason.OPERATOR, at)
    }
}

private fun checkIndependence(command: DecideDelegationLifecycleCommand, approval: DelegationLifecycleApproval) {
    val maker = approval.makerPerson?.takeIf { it.isNotBlank() }
        ?: throw DelegationLifecycleApprovalConflict("Unverified legacy proposal requires a new review")
    val sameAccount = command.decidedBy.trim().equals(approval.proposedBy, ignoreCase = true)
    if (sameAccount || command.checkerPerson.isBlank() || maker.equals(command.checkerPerson, ignoreCase = true)) {
        throw SelfApprovalNotAllowedException(approval.proposedBy)
    }
}

// Bind both a first vote and a replay to the inspected row under the service lock.
private fun checkReview(command: DecideDelegationLifecycleCommand, approval: DelegationLifecycleApproval) {
    val evidence = command.reviewed
    val sameChecker = approval.state == ProposalState.PROPOSED || command.checkerPerson == approval.checkerPerson
    val matches = evidence != null &&
        evidence.proposedBy == approval.proposedBy &&
        evidence.expectedLifecycleRevision == approval.expectedLifecycleRevision
    if (!matches || !sameChecker) {
        throw DelegationLifecycleApprovalConflict("The reviewed lifecycle evidence no longer matches")
    }
}
