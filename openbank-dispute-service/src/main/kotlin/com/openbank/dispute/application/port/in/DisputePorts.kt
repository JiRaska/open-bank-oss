// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.port.`in`

import com.openbank.dispute.domain.model.*
import io.smallrye.mutiny.Uni
import java.util.UUID

interface OpenDisputeUseCase {
    fun open(request: OpenDisputeRequest): Uni<Dispute>
}

interface UpdateDisputeUseCase {
    fun update(id: UUID, request: UpdateDisputeRequest): Uni<Dispute>
    fun addEvidence(disputeId: UUID, evidence: DisputeEvidence): Uni<DisputeEvidence>
    fun withdraw(id: UUID, actor: String): Uni<Dispute>
    fun escalate(id: UUID, actor: String): Uni<Dispute>

    /**
     * Record the remediation outcome of a dispute investigation (ADR-0117 hardening §3) and, if
     * [ResolveDisputeRequest.outcome] is [RemediationOutcome.UPHELD] or [RemediationOutcome.PARTIAL],
     * emit a `dispute.remediation_requested` outbox event describing the compensating action a
     * downstream consumer (e.g. a future billing/ledger reversal flow) may act on. This service
     * does not itself post to the ledger.
     *
     * For an unauthorised payment the event waits for [RefundUseCase.approve]. [decidedBy] is the
     * authenticated caller; [ResolveDisputeRequest.resolvedBy] comes from the body and proves nothing.
     */
    fun resolve(id: UUID, request: ResolveDisputeRequest, decidedBy: String): Uni<Dispute>
}

/** Refund of an unauthorised payment (Directive 2015/2366 Art. 73, #15759). */
interface RefundUseCase {
    /**
     * The second person confirms the refund as it was at [revision], which asks transaction-service
     * to book it.
     */
    fun approve(id: UUID, revision: Int, approvedBy: String): Uni<Dispute?>

    /**
     * Puts the claimed amount and currency right on the same dispute, so the deadline still runs from
     * the first report. For a decided claim this is a new decision by [decidedBy] and needs a new approval.
     */
    fun correctClaim(id: UUID, request: CorrectClaimRequest, decidedBy: String): Uni<Dispute?>

    /** A refund that could not be booked was paid outside. Counts only once somebody else confirms it. */
    fun recordManualPayment(id: UUID, reference: String, recordedBy: String): Uni<Dispute?>

    fun confirmManualPayment(id: UUID, revision: Int, confirmedBy: String): Uni<Dispute?>

    /** Safe to repeat: only a refund that is still requested takes an outcome. */
    fun recordOutcome(outcome: RefundOutcome): Uni<Dispute?>
}

interface GetDisputeUseCase {
    fun getDispute(id: UUID): Uni<Dispute?>
    fun getByReference(reference: String): Uni<Dispute?>
    fun listByAccount(accountId: UUID): Uni<List<Dispute>>
    fun listByStatus(status: DisputeStatus): Uni<List<Dispute>>
    fun getTimeline(disputeId: UUID): Uni<List<DisputeTimelineEvent>>
    fun getEvidence(disputeId: UUID): Uni<List<DisputeEvidence>>

    /** Walk and verify a dispute's evidence hash chain (ADR-0117 hardening §2). */
    fun verifyEvidenceChain(disputeId: UUID): Uni<EvidenceChainVerification>
}
