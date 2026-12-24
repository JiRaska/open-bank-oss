// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.AccountBookingPort
import com.openbank.transaction.application.port.out.DisputeRefundRepository
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.application.workflow.BranchPaymentDispatch
import com.openbank.transaction.domain.event.DisputeRefundOutcomeEvent
import com.openbank.transaction.domain.model.DisputeRefund
import com.openbank.transaction.domain.model.DisputeRefundPolicy
import com.openbank.transaction.domain.model.DisputeRefundRefusal
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.DisputeRefundStatus
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionBookingErrorCode
import com.openbank.transaction.domain.model.TransactionStatus
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** A transfer between two accounts of one customer: the money never left them, so it is not refunded unasked. */
private suspend fun AccountBookingPort.isOwnAccountTransfer(original: Transaction): Boolean {
    val source = original.sourceAccountId ?: return false
    val target = original.targetAccountId ?: return false
    return ownerOf(source, original.synthetic) == ownerOf(target, original.synthetic)
}

/**
 * Refunds an unauthorised payment exactly once (Directive 2015/2366 Art. 73, #15759).
 *
 * The event is stored first ([receive]) and booked afterwards ([bookReceived]), so an unavailable
 * account-service, Temporal or ledger delays a refund and never loses it. Each step is one database
 * transaction guarded by the row's status, so a crash between any two of them resumes where it stopped:
 *
 *  - after [receive], before the acknowledgement: the redelivery finds the stored row;
 *  - after the refund transaction was committed, before its workflow started: [finishBooked] starts it;
 *  - after the ledger posted, before the outcome was recorded: [finishBooked] reads the transaction.
 *
 * The refund's transaction id is random. There is one per dispute because the row is locked and may
 * leave RECEIVED only once; repeating a later step cannot post twice because the ledger key and the
 * workflow id both derive from that stored id. This is an ordinary posting of this service, not a record-only one
 * (ADR-0392): no other service has booked anything.
 */
@ApplicationScoped
@Suppress("LongParameterList")
class DisputeRefundService(
    private val refunds: DisputeRefundRepository,
    private val transactions: TransactionRepository,
    private val accountBookings: AccountBookingPort,
    private val events: TransactionEventPublisher,
    private val dispatch: BranchPaymentDispatch,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(DisputeRefundService::class.java)

    suspend fun receive(request: DisputeRefundRequest): DisputeRefund {
        val stored = refunds.receive(
            request = request,
            decide = { original, alreadyRefunded -> DisputeRefundPolicy.refusal(request, original, alreadyRefunded) },
            refused = { reason ->
                outcome(DisputeRefund(request, DisputeRefundStatus.REFUSED, reason), mapper, clock)
            },
        )
        if (request.attempt < stored.request.attempt) {
            log.infof("Attempt %d of dispute %s was already replaced", request.attempt, request.disputeId)
            return stored
        }
        // Also a new attempt while the previous one was not refused: it may be paid at this moment.
        check(stored.request.sameFactsAs(request)) {
            "Dispute ${request.disputeId} already asked for a different refund"
        }
        return stored
    }

    /**
     * A person paid a [DisputeRefundStatus.MANUAL_DUE] refund outside. The claim on the payment was
     * held all along, so a late or lost notice never opens a window for a second refund.
     */
    suspend fun recordManualPayment(disputeId: UUID) {
        if (!refunds.recordManualPayment(disputeId)) {
            log.infof("Manual refund of dispute %s was already recorded or was never due", disputeId)
        }
    }

    /** Books every stored request. One that cannot be booked now stays RECEIVED and does not hold up the rest. */
    suspend fun bookReceived() = forEachOpen(DisputeRefundStatus.RECEIVED, ::book)

    /**
     * Hands every stored request to staff instead of booking it. Nothing is left waiting, so turning
     * automatic refunds on later never pays a refund that a person has already paid.
     */
    suspend fun handOverReceived() = forEachOpen(DisputeRefundStatus.RECEIVED) {
        // Staff must see why they decide, so the switch does not hide a transfer the customer made to themself.
        val own = accountBookings.isOwnAccountTransfer(originalOf(it))
        handOver(it, if (own) DisputeRefundRefusal.OWN_ACCOUNT_TRANSFER else DisputeRefundRefusal.AUTOMATIC_REFUND_OFF)
    }

    /** Starts the workflow of a committed refund, or records how it ended. */
    suspend fun finishBooked() = forEachOpen(DisputeRefundStatus.BOOKING, ::finish)

    @Suppress("TooGenericExceptionCaught")
    private suspend fun forEachOpen(status: DisputeRefundStatus, step: suspend (DisputeRefund) -> Unit) {
        for (refund in refunds.findOpen(status, BATCH_SIZE)) {
            try {
                step(refund)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log.warnf(error, "Refund for dispute %s stays %s and is retried", refund.request.disputeId, status)
            }
        }
    }

    private suspend fun book(refund: DisputeRefund) {
        val request = refund.request
        val original = originalOf(refund)
        if (accountBookings.isOwnAccountTransfer(original)) {
            handOver(refund, DisputeRefundRefusal.OWN_ACCOUNT_TRANSFER)
            return
        }
        try {
            accountBookings.requireTargetCreditable(request.accountId, original.synthetic)
        } catch (refused: RuleViolation) {
            if (refused.errorCode != TransactionBookingErrorCode.TARGET_ACCOUNT_NOT_CREDITABLE) throw refused
            handOver(refund, DisputeRefundRefusal.ACCOUNT_NOT_CREDITABLE)
            return
        }
        val transaction = refundTransaction(request, original, Instant.now(clock))
        val booked = refunds.book(
            request.disputeId,
            transaction,
            OutboxMessage(
                aggregateId = transaction.id,
                eventType = INITIATED_EVENT,
                payload = events.initiatedPayload(transaction),
                synthetic = transaction.synthetic,
            ),
        )
        if (booked) dispatch.start(transaction.id)
    }

    private suspend fun originalOf(refund: DisputeRefund): Transaction =
        checkNotNull(transactions.findById(refund.request.originalTransactionId)) {
            "Payment ${refund.request.originalTransactionId} disappeared after its refund was accepted"
        }

    private suspend fun finish(refund: DisputeRefund) {
        val id = checkNotNull(refund.refundTransactionId)
        when (checkNotNull(transactions.findById(id)) { "Refund transaction $id is missing" }.status) {
            TransactionStatus.COMPLETED ->
                refunds.post(
                    refund.request.disputeId,
                    outcome(refund.copy(status = DisputeRefundStatus.POSTED), mapper, clock),
                )
            TransactionStatus.FAILED -> handOver(refund, DisputeRefundRefusal.PAYMENT_FAILED)
            // The workflow id is derived from the transaction, so starting it again is a no-op.
            else -> dispatch.start(id)
        }
    }

    private suspend fun handOver(refund: DisputeRefund, reason: DisputeRefundRefusal) {
        val due = refund.copy(status = DisputeRefundStatus.MANUAL_DUE, refusal = reason)
        val event = outcome(due, mapper, clock)
        refunds.handOver(refund.request.disputeId, from = refund.status, reason = reason, event = event)
    }

    private companion object {
        const val BATCH_SIZE = 100
        const val INITIATED_EVENT = "openbank.transactions.transaction.initiated"
    }
}

private fun outcome(refund: DisputeRefund, mapper: ObjectMapper, clock: Clock): OutboxMessage = OutboxMessage(
    aggregateId = refund.request.disputeId,
    eventType = DisputeRefundOutcomeEvent.EVENT_TYPE,
    payload = mapper.writeValueAsString(
        DisputeRefundOutcomeEvent(
            disputeId = refund.request.disputeId,
            refundAttempt = refund.request.attempt,
            outcome = refund.status,
            reason = refund.refusal,
            originalTransactionId = refund.request.originalTransactionId,
            refundTransactionId = refund.refundTransactionId,
            accountId = refund.request.accountId,
            amount = refund.request.amount,
            currencyCode = refund.request.currencyCode,
            occurredAt = Instant.now(clock),
        ),
    ),
)
