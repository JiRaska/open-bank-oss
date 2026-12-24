// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.usecase

import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.application.port.out.DisputeChange
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeTimelineEvent
import com.openbank.dispute.domain.model.RefundOutcome
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.domain.model.RemediationOutcome
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * Refund of an unauthorised payment: decided by one person, approved by another, booked by
 * transaction-service, and closed by what that service reports (#15759).
 */
@ApplicationScoped
class DisputeRefundService(private val disputes: DisputeRepository, private val clock: Clock) : RefundUseCase {

    // Clock is not a CDI bean here: bank time is Europe/Prague, like DisputeService.
    @Inject
    constructor(disputes: DisputeRepository) : this(disputes, Clock.system(ZoneId.of("Europe/Prague")))

    private val log = Logger.getLogger(DisputeRefundService::class.java)

    override fun approve(id: UUID, approvedBy: String): Uni<Dispute?> = disputes.change(id) { dispute ->
        val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund to approve" }
        check(refund.status == RefundStatus.AWAITING_APPROVAL) {
            "The refund of dispute $id is ${refund.status}, not waiting for approval"
        }
        check(dispute.status == DisputeStatus.RESOLVED_CUSTOMER && dispute.remediationOutcome in PAYABLE) {
            "Dispute $id is not decided in the customer's favour"
        }
        val decidedBy = checkNotNull(refund.decidedBy) { "The refund of dispute $id has no recorded decision" }
        require(decidedBy != approvedBy) { "The refund must be approved by a different person" }
        val approved = dispute.with(refund.copy(status = RefundStatus.REQUESTED, approvedBy = approvedBy))
        change(approved, "REFUND_APPROVED", "Refund approved", approvedBy)
            .copy(outbox = listOf(remediationRequestedOutboxMessage(approved, clock)))
    }

    override fun recordManualPayment(id: UUID, reference: String, recordedBy: String): Uni<Dispute?> {
        require(reference.isNotBlank() && reference.length <= MAX_REFERENCE) {
            "A payment reference of at most $MAX_REFERENCE characters is required"
        }
        return disputes.change(id) { dispute ->
            val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund" }
            // transaction-service keeps the payment claimed in this state, so no other dispute about
            // the same payment can be refunded meanwhile. In any other state it might be.
            check(refund.status == RefundStatus.MANUAL_DUE) {
                "The refund of dispute $id is ${refund.status}, not due for a manual payment"
            }
            val paid = dispute.with(refund.copy(status = RefundStatus.PAID_MANUALLY))
            change(paid, "REFUND_PAID_MANUALLY", "Refund paid manually, reference $reference", recordedBy)
                .copy(outbox = listOf(refundPaidManuallyOutboxMessage(paid, clock)))
        }
    }

    override fun recordOutcome(outcome: RefundOutcome): Uni<Dispute?> = disputes.change(outcome.disputeId) { dispute ->
        val refund = dispute.refund
        if (refund == null || refund.status != RefundStatus.REQUESTED) {
            log.infof("Refund outcome for dispute %s ignored in state %s", dispute.id, refund?.status)
            null
        } else {
            val booked = outcome.status == RefundStatus.POSTED
            change(
                dispute.with(
                    refund.copy(
                        status = outcome.status,
                        refundTransactionId = outcome.refundTransactionId,
                        reason = outcome.reason,
                    ),
                ),
                "REFUND_${outcome.status}",
                if (booked) "Refund booked" else "Refund not booked: ${outcome.reason}",
                BOOKING_SERVICE,
            )
        }
    }

    private fun Dispute.with(refund: DisputeRefund): Dispute =
        copy(refund = refund, updatedAt = OffsetDateTime.now(clock))

    private fun change(dispute: Dispute, type: String, description: String, actor: String) = DisputeChange(
        dispute = dispute,
        timeline = DisputeTimelineEvent(
            disputeId = dispute.id,
            eventType = type,
            description = description,
            actor = actor.take(MAX_ACTOR),
            createdAt = OffsetDateTime.now(clock),
        ),
    )

    private companion object {
        val PAYABLE = setOf(RemediationOutcome.UPHELD, RemediationOutcome.PARTIAL)
        const val BOOKING_SERVICE = "transaction-service"
        const val MAX_REFERENCE = 140

        /** `dispute_timeline.actor`; the full identity is on the dispute itself. */
        const val MAX_ACTOR = 64
    }
}
