// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.usecase

import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.application.port.out.DisputeChange
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.domain.model.CorrectClaimRequest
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
import java.math.BigDecimal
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

    override fun approve(id: UUID, revision: Int, approvedBy: String): Uni<Dispute?> = disputes.change(id) { dispute ->
        val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund to approve" }
        check(refund.status == RefundStatus.AWAITING_APPROVAL) {
            "The refund of dispute $id is ${refund.status}, not waiting for approval"
        }
        check(dispute.status == DisputeStatus.RESOLVED_CUSTOMER && dispute.remediationOutcome in PAYABLE) {
            "Dispute $id is not decided in the customer's favour"
        }
        checkNotNull(refund.decidedBy) { "The refund of dispute $id has no recorded decision" }
        refund.requireReview(revision, approvedBy)
        val approved = dispute.with(
            refund.copy(
                status = RefundStatus.REQUESTED,
                approvedBy = approvedBy,
                attempt = refund.attempt + 1,
                changedBy = emptySet(),
            ),
        )
        change(approved, "REFUND_APPROVED", "Refund approved: ${approved.reviewedFacts()}", approvedBy)
            .copy(outbox = listOf(remediationRequestedOutboxMessage(approved, clock)))
    }

    override fun correctClaim(id: UUID, request: CorrectClaimRequest, decidedBy: String): Uni<Dispute?> {
        requireUsable(request)
        return disputes.change(id) { dispute ->
            val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund to correct" }
            check(refund.status in CORRECTABLE) {
                "The refund of dispute $id is ${refund.status} and cannot be corrected"
            }
            val facts = "from ${dispute.amount} ${dispute.currency} to ${request.amount} ${request.currency}"
            val claim = dispute.copy(amount = request.amount, currency = request.currency)
            val corrected = if (refund.status == RefundStatus.UNDECIDED) {
                require(request.remediationAmount == null) {
                    "A partial refund is decided when the dispute is resolved"
                }
                claim.with(refund.changed(decidedBy))
            } else {
                claim.decidedAgain(refund, request.remediationAmount, decidedBy)
            }
            change(corrected, "CLAIM_CORRECTED", "Claim corrected $facts", decidedBy)
        }
    }

    private fun requireUsable(request: CorrectClaimRequest) {
        val whole = request.amount
        require(whole.signum() > 0 && whole.scale() <= MAX_SCALE && whole.precision() <= MAX_DIGITS) {
            "amount must be positive, with at most $MAX_SCALE decimal places"
        }
        require(CURRENCY.matches(request.currency)) { "currency must be a three-letter code" }
        val part = request.remediationAmount ?: return
        require(part.signum() > 0 && part < whole && part.scale() <= MAX_SCALE) {
            "remediationAmount must be more than zero and less than amount"
        }
    }

    private fun Dispute.decidedAgain(refund: DisputeRefund, part: BigDecimal?, decidedBy: String): Dispute = copy(
        remediationOutcome = if (part == null) RemediationOutcome.UPHELD else RemediationOutcome.PARTIAL,
        remediationAmount = part ?: amount,
    ).with(refund.accepted(decidedBy))

    override fun recordManualPayment(id: UUID, reference: String, recordedBy: String): Uni<Dispute?> {
        require(reference.isNotBlank() && reference.length <= MAX_REFERENCE) {
            "A payment reference of at most $MAX_REFERENCE characters is required"
        }
        return disputes.change(id) { dispute ->
            val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund" }
            // transaction-service keeps the payment claimed in these states, so no other dispute about
            // the same payment can be refunded meanwhile. In any other state it might be.
            check(refund.status in MANUAL) {
                "The refund of dispute $id is ${refund.status}, not due for a manual payment"
            }
            // Recording it again replaces a mistaken reference before anybody confirmed it.
            val recorded = dispute.with(
                refund.copy(
                    status = RefundStatus.MANUAL_UNCONFIRMED,
                    manualReference = reference,
                    manualRecordedBy = recordedBy,
                ).changed(recordedBy),
            )
            change(recorded, "REFUND_MANUAL_RECORDED", "Manual refund recorded, reference $reference", recordedBy)
        }
    }

    override fun confirmManualPayment(id: UUID, revision: Int, confirmedBy: String): Uni<Dispute?> =
        disputes.change(id) { dispute ->
            val refund = checkNotNull(dispute.refund) { "Dispute $id has no refund" }
            check(refund.status == RefundStatus.MANUAL_UNCONFIRMED) {
                "The refund of dispute $id is ${refund.status}, there is no manual payment to confirm"
            }
            refund.requireReview(revision, confirmedBy)
            val paid = dispute.with(
                refund.copy(
                    status = RefundStatus.PAID_MANUALLY,
                    manualConfirmedBy = confirmedBy,
                    changedBy = emptySet(),
                ),
            )
            val facts = "Manual refund confirmed, reference ${refund.manualReference}: ${paid.reviewedFacts()}"
            change(paid, "REFUND_PAID_MANUALLY", facts, confirmedBy)
                .copy(outbox = listOf(refundPaidManuallyOutboxMessage(paid, clock)))
        }

    override fun recordOutcome(outcome: RefundOutcome): Uni<Dispute?> = disputes.change(outcome.disputeId) { dispute ->
        val refund = dispute.refund
        if (refund == null || refund.status != RefundStatus.REQUESTED || refund.attempt != outcome.attempt) {
            log.infof("Refund outcome %d of dispute %s ignored in %s", outcome.attempt, dispute.id, refund?.status)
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

    private fun Dispute.reviewedFacts(): String =
        "$remediationAmount $currency to account $accountId, revision ${refund?.revision}"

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
        val CORRECTABLE = setOf(RefundStatus.UNDECIDED, RefundStatus.AWAITING_APPROVAL, RefundStatus.REFUSED)
        val MANUAL = setOf(RefundStatus.MANUAL_DUE, RefundStatus.MANUAL_UNCONFIRMED)
        val CURRENCY = Regex("[A-Z]{3}")

        /** `disputes.amount` is NUMERIC(20,4); fewer digits leave room for its scale. */
        const val MAX_SCALE = 4
        const val MAX_DIGITS = 16
        const val BOOKING_SERVICE = "transaction-service"
        const val MAX_REFERENCE = 140

        /** `dispute_timeline.actor`; the full identity is on the dispute itself. */
        const val MAX_ACTOR = 64
    }
}
