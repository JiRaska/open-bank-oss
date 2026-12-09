// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.ResolveMcpClientGrantUseCase
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.MandateCheckedApproval
import com.openbank.delegation.application.port.out.McpClientSuspensionQuery
import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.PaymentProposalFunnel
import com.openbank.delegation.application.port.out.PaymentProposalFunnel.Stage
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.port.out.ProposalCreateOutcome
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalLimits
import com.openbank.delegation.application.port.out.ResourceOwnershipClient
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.OwnAccountTransferProposalPayload
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalClientSuspendedException
import com.openbank.delegation.domain.model.PaymentProposalInstruction
import com.openbank.delegation.domain.model.PaymentProposalLimitException
import com.openbank.delegation.domain.model.PaymentProposalNotFoundException
import com.openbank.delegation.domain.model.PaymentProposalNotPermittedException
import com.openbank.delegation.domain.model.PaymentProposalStateException
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalActor
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

data class CreatePaymentProposalCommand(
    val partyId: UUID,
    /**
     * The connected client's `azp`, as mcp-service read it from the customer token IT verified.
     * TRUSTED here, not re-verified: mcp-service calls with its own service-account token and
     * passes this in the body (threat model, "Spoofing a grant"). Never from the model.
     */
    val mcpClientId: String,
    /** The verified DPoP thumbprint, or null for the separately authenticated hosted create route. */
    val keyThumbprint: String?,
    val payload: PaymentProposalInstruction,
    val connectionId: UUID? = null,
)

data class CreatedPaymentProposal(val proposal: PaymentProposal, val deduplicated: Boolean)

/**
 * ADR-0383 D6, the proposal store. The ONLY writer of `delegation_payment_proposals`.
 *
 * Who may call what is decided twice, independently: OPA (`delegation_rest_ext.rego`, the
 * `delegation.proposal.*` family) and the resource, which checks the caller's verified client id
 * before reaching this class. This class adds the third half that neither can: the proposal is
 * created only under an ACTIVE MCP_CLIENT grant found server-side from (party, client, key), whose
 * capabilities include propose-payment and whose resource is the debtor account.
 *
 * Nothing in this class moves money or can be made to. "Approve" records that the customer's own
 * SCA-consuming session approved it; the payment itself is initiated by customer-edge through the
 * ordinary payment path, after that SCA.
 */
@ApplicationScoped
class PaymentProposalService(
    private val proposals: PaymentProposalRepository,
    private val grants: DelegationRepository,
    private val mcpGrants: ResolveMcpClientGrantUseCase,
    private val ownership: ResourceOwnershipClient,
    private val funnel: PaymentProposalFunnel,
    private val clock: Clock,
    private val ttl: Duration,
    private val limits: ProposalLimits,
) {
    @Inject
    constructor(
        proposals: PaymentProposalRepository,
        grants: DelegationRepository,
        mcpGrants: ResolveMcpClientGrantUseCase,
        ownership: ResourceOwnershipClient,
        funnel: PaymentProposalFunnel,
        @ConfigProperty(name = "openbank.delegation.payment-proposals.ttl", defaultValue = "PT24H") ttl: Duration,
        @ConfigProperty(name = "openbank.delegation.payment-proposals.max-open-per-party", defaultValue = "10")
        maxOpen: Int,
        @ConfigProperty(
            name = "openbank.delegation.payment-proposals.max-created-per-party-per-day",
            defaultValue = "20",
        )
        maxPerDay: Int,
    ) : this(
        proposals,
        grants,
        mcpGrants,
        ownership,
        funnel,
        Clock.systemUTC(),
        ttl,
        ProposalLimits(maxOpen, maxPerDay),
    )

    /**
     * ADR-0384 D4 kill switch for money movement: while a proposal's MCP client is suspended, nothing
     * approves or retries an approval. Recording an execution already initiated remains allowed.
     * Refused with no state change, so lifting the suspension restores the prior behavior.
     * Field-injected so the constructors (and every test
     * that builds this class by hand) are unchanged; an unset field fails loudly, never "not suspended".
     */
    @Inject
    lateinit var suspensions: McpClientSuspensionQuery

    /** Approval-time observation. Field injection preserves the existing hand-built test constructor. */
    @Inject
    lateinit var fraudAssessments: ProposalFraudAssessmentPort

    /**
     * ADR-0400 D6 rollout switch. Field-injected so the constructor stays under detekt's
     * LongParameterList threshold (the fleet's documented pattern for one extra dependency).
     */
    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.required", defaultValue = "false")
    var mandateRequired: Boolean = false

    private val effectiveLimits: ProposalLimits get() = limits.copy(mandateRequired = mandateRequired)

    init {
        require(!ttl.isNegative && !ttl.isZero && ttl <= MAX_TTL) { "proposal ttl must be within (0, $MAX_TTL]" }
    }

    suspend fun create(command: CreatePaymentProposalCommand): CreatedPaymentProposal {
        val now = OffsetDateTime.now(clock)
        val grant = proposeGrantFor(command, now)
        val id = Ids.newId()
        val candidate = PaymentProposal(
            id = id,
            partyId = command.partyId,
            grantId = grant.id,
            mcpClientId = command.mcpClientId,
            payload = command.payload,
            payloadSha256 = PaymentProposal.canonicalSha256(id, command.partyId, command.payload),
            status = PaymentProposalStatus.PENDING,
            createdAt = now,
            expiresAt = now.plus(ttl),
        )
        return when (val outcome = proposals.create(candidate, effectiveLimits, now)) {
            is ProposalCreateOutcome.Created -> CreatedPaymentProposal(outcome.proposal, deduplicated = false)
            is ProposalCreateOutcome.Deduplicated -> CreatedPaymentProposal(outcome.proposal, deduplicated = true)
            is ProposalCreateOutcome.LimitReached -> throw PaymentProposalLimitException(outcome.reason)
        }
    }

    /** A party sees only its own proposals; another party's id is indistinguishable from none. */
    suspend fun get(id: UUID, partyId: UUID): PaymentProposal = proposals.findById(id)
        ?.takeIf { it.partyId == partyId }
        ?.let { reconcileGrant(it, OffsetDateTime.now(clock)) }
        ?: throw PaymentProposalNotFoundException()

    suspend fun listPending(partyId: UUID): List<PaymentProposal> {
        val now = OffsetDateTime.now(clock)
        return proposals.findByParty(partyId, LIST_LIMIT)
            .filter { it.isOpen(now) }
            .map { reconcileGrant(it, now) }
            .filter { it.isOpen(now) }
    }

    /**
     * A proposal is only as alive as the grant it was made under. If that grant is no longer
     * ACTIVE (revoked, suspended, expired, renounced) a PENDING proposal is REJECTED — persisted,
     * with its event — before anyone can read it as approvable. The revoke/suspend path also
     * rejects pending proposals in its own transaction ([PaymentProposalRepository.rejectPendingForGrants]);
     * this is the read-side half for grants that lapsed without a write (validTo passing).
     */
    private suspend fun reconcileGrant(proposal: PaymentProposal, now: OffsetDateTime): PaymentProposal {
        if (proposal.effectiveStatus(now) != PaymentProposalStatus.PENDING) return proposal
        val live = grants.findById(proposal.grantId)?.isActiveOn(now) == true
        if (live) return proposal
        return proposals.transition(proposal.id, ProposalActor.System) { current ->
            if (current.effectiveStatus(now) == PaymentProposalStatus.PENDING) current.reject(now) else current
        } ?: proposal
    }

    /**
     * Answers also with the mandate revision the approval was checked against inside its own
     * transaction (ADR-0400 D7). A retry answers with the revision stored by that first approval,
     * so a retried payment is stamped with the same evidence.
     */
    suspend fun approve(id: UUID, partyId: UUID, payloadSha256: String): MandateCheckedApproval {
        val current = get(id, partyId)
        // Before both branches: a first approval and an APPROVED retry are each a step towards money
        // moving, and neither may be taken for a suspended client.
        suspensions.requireNotSuspended(current)
        val now = OffsetDateTime.now(clock)
        // APPROVED-but-unexecuted is the retry of a payment that failed after approval: no write.
        if (current.status == PaymentProposalStatus.APPROVED) {
            // A retry is only as alive as the grant: a revoked or suspended grant ends it.
            if (grants.findById(current.grantId)?.isActiveOn(now) != true) {
                throw PaymentProposalStateException("proposal $id can no longer be retried: its grant is not active")
            }
            // Authoritative check under the client lock suspend takes (no write on this branch).
            proposals.requireClientActive(id)
            val retried = current.confirmRetry(payloadSha256, now)
            val stored = proposals.checkedMandate(id)
            return MandateCheckedApproval(retried, stored?.checkedMandateId, stored?.checkedMandateRevision)
        }
        // Do not disclose a payee or spend a downstream call for an approval already known invalid.
        current.requireApprovable(payloadSha256, now)
        val evidence = fraudAssessments.assess(current, now)
        // The repository checks suspension under the client lock, then the mandate under the grant lock.
        return (
            proposals.approveWithinMandate(id, ProposalActor.Customer(partyId), mandateRequired) {
                it.approve(payloadSha256, now).copy(fraudEvidence = evidence)
            } ?: throw PaymentProposalNotFoundException()
            ).also { funnel.record(Stage.APPROVED, it.proposal) }
    }

    suspend fun reject(id: UUID, partyId: UUID): PaymentProposal {
        get(id, partyId)
        val now = OffsetDateTime.now(clock)
        return mutate(id, ProposalActor.Customer(partyId)) { it.reject(now) }.also { funnel.record(Stage.REJECTED, it) }
    }

    suspend fun recordExecution(id: UUID, partyId: UUID, payloadSha256: String, paymentId: UUID?): PaymentProposal {
        // Deliberately NOT gated on the kill switch: this records what already happened to a payment
        // the customer initiated after an approval. Refusing it would hide an executed payment; the
        // gate that stops money moving is approve(), including its retry branch, which customer-edge
        // calls before it initiates the payment.
        get(id, partyId)
        val now = OffsetDateTime.now(clock)
        return mutate(id, ProposalActor.System) {
            if (paymentId != null) {
                it.recordExecuted(payloadSha256, paymentId, now)
            } else {
                it.recordExecutionFailed(payloadSha256, now)
            }
        }
    }

    private suspend fun mutate(
        id: UUID,
        actor: ProposalActor,
        transition: (PaymentProposal) -> PaymentProposal,
    ): PaymentProposal = proposals.transition(id, actor, transition) ?: throw PaymentProposalNotFoundException()

    /** A cached V2 receipt still requires live consent for this exact connection and account. */
    suspend fun requireLiveCreateGrant(command: CreatePaymentProposalCommand) {
        proposeGrantFor(command, OffsetDateTime.now(clock))
    }

    private suspend fun proposeGrantFor(command: CreatePaymentProposalCommand, now: OffsetDateTime): DelegationGrant {
        val connection = command.connectionId
        val thumbprint = command.keyThumbprint
        val candidates = when {
            connection == null && thumbprint != null -> grants.findByGrantorId(command.partyId)

            connection != null && thumbprint == null ->
                mcpGrants.resolveHostedConnection(command.partyId, command.mcpClientId, connection)

            connection != null && thumbprint != null ->
                mcpGrants.resolveForConnection(command.partyId, command.mcpClientId, thumbprint, connection)

            else -> emptyList()
        }
        val eligible = candidates.filter { it.coversProposal(command, now) }
        val grant = (if (connection == null) eligible.firstOrNull() else eligible.singleOrNull())
            ?: throw PaymentProposalNotPermittedException(NO_PROPOSE_GRANT)
        if (connection != null &&
            ownership.verifyOwnership(command.partyId, grant.resourceType, grant.resourceId) != OwnershipVerdict.OWNED
        ) {
            throw PaymentProposalNotPermittedException(NO_PROPOSE_GRANT)
        }
        requireOwnedProposalDestination(command, ownership)
        return grant
    }

    private companion object {
        const val LIST_LIMIT = 50
        const val NO_PROPOSE_GRANT = "no active MCP_CLIENT grant permits proposing a payment from this account"
        val MAX_TTL: Duration = Duration.ofHours(24)
    }
}

private suspend fun requireOwnedProposalDestination(
    command: CreatePaymentProposalCommand,
    ownership: ResourceOwnershipClient,
) {
    val transfer = command.payload as? OwnAccountTransferProposalPayload ?: return
    if (command.connectionId == null ||
        ownership.verifyOwnership(
            command.partyId,
            DelegationResourceType.ACCOUNT,
            transfer.destinationAccountId,
        ) != OwnershipVerdict.OWNED
    ) {
        throw PaymentProposalNotPermittedException("destination is not owned or connection is missing")
    }
}

private fun DelegationGrant.coversProposal(command: CreatePaymentProposalCommand, now: OffsetDateTime): Boolean =
    granteeType == DelegationGranteeType.MCP_CLIENT &&
        grantorPartyId == command.partyId &&
        granteeClientId == command.mcpClientId &&
        granteeKeyThumbprint == command.keyThumbprint &&
        mcpConnectionId == command.connectionId &&
        isActiveOn(now) &&
        hasCapability(DelegationCapability.ACCOUNT_PROPOSE_PAYMENT) &&
        resourceType == DelegationResourceType.ACCOUNT &&
        resourceId == command.payload.debtorAccountId

/** Fast suspension check; the repository also checks under the client lock for both approval paths. */
private suspend fun McpClientSuspensionQuery.requireNotSuspended(proposal: PaymentProposal) {
    if (isSuspended(proposal.mcpClientId)) throw PaymentProposalClientSuspendedException(proposal.id)
}
