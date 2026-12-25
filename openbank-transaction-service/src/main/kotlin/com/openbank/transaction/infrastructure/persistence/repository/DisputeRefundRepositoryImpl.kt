// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.persistence.repository

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.DisputeRefundRepository
import com.openbank.transaction.domain.model.DisputeRefund
import com.openbank.transaction.domain.model.DisputeRefundRefusal
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.DisputeRefundStatus
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.infrastructure.persistence.entity.DisputeRefundEntity
import com.openbank.transaction.infrastructure.persistence.entity.TransactionEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepositoryBase
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import java.time.Clock
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class DisputeRefundRepositoryImpl(private val outbox: TransactionOutboxRepositoryImpl, private val clock: Clock) :
    DisputeRefundRepository,
    PanacheRepositoryBase<DisputeRefundEntity, UUID> {

    override suspend fun receive(
        request: DisputeRefundRequest,
        decide: (original: Transaction?, alreadyRefunded: Boolean) -> DisputeRefundRefusal?,
        answer: (DisputeRefund) -> OutboxMessage,
    ): DisputeRefund = Panache.withTransaction {
        // Taken before anything is read: two disputes about one payment, or a refund and a reversal
        // of it, are decided one after the other.
        lockOriginal(request.originalTransactionId).flatMap { original ->
            findById(request.disputeId, LockModeType.PESSIMISTIC_WRITE).flatMap { stored ->
                when {
                    stored == null || stored.mayBeDecidedAgain(request) ->
                        returned(request.originalTransactionId).flatMap { alreadyRefunded ->
                            store(stored, request, decide(original?.toDomain(), alreadyRefunded), answer)
                        }
                    request.attempt > stored.attempt -> {
                        // The claim a MANUAL_DUE row holds is this dispute's own.
                        val held = stored.status == DisputeRefundStatus.MANUAL_DUE.name
                        answerLater(stored, request, decide(original?.toDomain(), !held), answer)
                    }
                    else -> Uni.createFrom().item(stored.toDomain())
                }
            }
        }
    }.awaitSuspending()

    override suspend fun findOpen(status: DisputeRefundStatus, limit: Int): List<DisputeRefund> = Panache.withSession {
        find("status = ?1 order by receivedAt, disputeId", status.name).range(0, limit - 1).list()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun book(disputeId: UUID, refund: Transaction, event: OutboxMessage): Boolean =
        move(disputeId, DisputeRefundStatus.RECEIVED, event) { row ->
            row.status = DisputeRefundStatus.BOOKING.name
            row.refundTransactionId = refund.id
            Panache.getSession().flatMap { it.persist(refund.toEntity()) }
        }

    override suspend fun handOver(
        disputeId: UUID,
        from: DisputeRefundStatus,
        reason: DisputeRefundRefusal,
        event: OutboxMessage,
    ): Boolean {
        require(from == DisputeRefundStatus.RECEIVED || from == DisputeRefundStatus.BOOKING)
        return move(disputeId, from, event) { row ->
            row.status = DisputeRefundStatus.MANUAL_DUE.name
            row.refusalReason = reason.name
            Uni.createFrom().voidItem()
        }
    }

    override suspend fun post(disputeId: UUID, event: OutboxMessage): Boolean =
        move(disputeId, DisputeRefundStatus.BOOKING, event) { row ->
            row.status = DisputeRefundStatus.POSTED.name
            Uni.createFrom().voidItem()
        }

    override suspend fun recordManualPayment(disputeId: UUID): Boolean =
        move(disputeId, DisputeRefundStatus.MANUAL_DUE, event = null) { row ->
            row.status = DisputeRefundStatus.PAID_MANUALLY.name
            Uni.createFrom().voidItem()
        }

    private suspend fun move(
        disputeId: UUID,
        from: DisputeRefundStatus,
        event: OutboxMessage?,
        change: (DisputeRefundEntity) -> Uni<Void>,
    ): Boolean = Panache.withTransaction {
        findById(disputeId, LockModeType.PESSIMISTIC_WRITE).flatMap { row ->
            if (row == null || row.status != from.name) {
                Uni.createFrom().item(false)
            } else {
                row.updatedAt = Instant.now(clock)
                change(row).flatMap {
                    if (event == null) Uni.createFrom().item(Unit) else outbox.persistMessageUni(event)
                }.replaceWith(true)
            }
        }
    }.awaitSuspending()

    private fun store(
        stored: DisputeRefundEntity?,
        request: DisputeRefundRequest,
        refusal: DisputeRefundRefusal?,
        answer: (DisputeRefund) -> OutboxMessage,
    ): Uni<DisputeRefund> {
        val now = Instant.now(clock)
        val row = (stored ?: request.newRow(now)).apply {
            take(request)
            status = (if (refusal == null) DisputeRefundStatus.RECEIVED else DisputeRefundStatus.REFUSED).name
            refusalReason = refusal?.name
            updatedAt = now
        }
        val announced = persistAndFlush(row).flatMap {
            if (refusal == null) {
                invalidateReaders(request.originalTransactionId)
            } else {
                outbox.persistMessageUni(answer(row.toDomain()))
            }
        }
        return announced.map { row.toDomain() }
    }

    /**
     * Answers a later attempt whose row is not REFUSED, so the dispute never waits for nothing. It
     * books nothing: a person may already have paid the earlier attempt. A MANUAL_DUE row stays
     * MANUAL_DUE and keeps its claim on the payment, also when the new request itself is [refusal].
     */
    private fun answerLater(
        stored: DisputeRefundEntity,
        request: DisputeRefundRequest,
        refusal: DisputeRefundRefusal?,
        answer: (DisputeRefund) -> OutboxMessage,
    ): Uni<DisputeRefund> {
        val reason = if (stored.isAbout(request)) refusal else DisputeRefundRefusal.REQUEST_CHANGED
        if (stored.status == DisputeRefundStatus.MANUAL_DUE.name && stored.isAbout(request)) {
            stored.take(request)
            stored.updatedAt = Instant.now(clock)
        }
        val answered = if (reason == null) {
            stored.toDomain()
        } else {
            DisputeRefund(request, DisputeRefundStatus.REFUSED, reason)
        }
        return outbox.persistMessageUni(answer(answered)).map { stored.toDomain() }
    }
}

/** Only a refused request is decided again and may be booked: any other one is, or may be, on its way to the customer. */
private fun DisputeRefundEntity.mayBeDecidedAgain(request: DisputeRefundRequest): Boolean =
    status == DisputeRefundStatus.REFUSED.name &&
        request.attempt > attempt &&
        isAbout(request)

/** The payment, the account and the deadline belong to the dispute and never change. */
private fun DisputeRefundEntity.isAbout(request: DisputeRefundRequest): Boolean =
    request.originalTransactionId == originalTransactionId &&
        request.accountId == accountId &&
        request.dueDate == dueDate

/** What another attempt may ask for differently. */
private fun DisputeRefundEntity.take(request: DisputeRefundRequest) {
    fullRefund = request.fullRefund
    amount = request.amount
    currencyCode = request.currencyCode
    makerId = request.makerId
    checkerId = request.checkerId
    attempt = request.attempt
}

private fun DisputeRefundRequest.newRow(now: Instant): DisputeRefundEntity {
    val request = this
    return DisputeRefundEntity().apply {
        disputeId = request.disputeId
        originalTransactionId = request.originalTransactionId
        accountId = request.accountId
        dueDate = request.dueDate
        receivedAt = now
    }
}

private fun lockOriginal(id: UUID): Uni<TransactionEntity?> = Panache.getSession().flatMap { session ->
    session.createQuery("from TransactionEntity where id = :id", TransactionEntity::class.java)
        .setParameter("id", id)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .singleResultOrNull
}

private fun returned(originalId: UUID): Uni<Boolean> = Panache.getSession().flatMap { session ->
    session.createNativeQuery(RETURNED_SQL, Boolean::class.javaObjectType)
        .setParameter("original", originalId)
        .singleResult
}

// A reversal that read the payment before this refund was accepted must fail its version check.
private fun invalidateReaders(originalId: UUID): Uni<Unit> = Panache.getSession().flatMap { session ->
    session.createNativeMutationQuery("UPDATE transactions SET version = version + 1 WHERE id = :id")
        .setParameter("id", originalId)
        .executeUpdate()
}.replaceWith(Unit)

private fun DisputeRefundEntity.toDomain() = DisputeRefund(
    request = DisputeRefundRequest(
        disputeId = disputeId,
        originalTransactionId = originalTransactionId,
        accountId = accountId,
        fullRefund = fullRefund,
        amount = amount,
        currencyCode = currencyCode,
        dueDate = dueDate,
        makerId = makerId,
        checkerId = checkerId,
        attempt = attempt,
    ),
    status = DisputeRefundStatus.valueOf(status),
    refusal = refusalReason?.let(DisputeRefundRefusal::valueOf),
    refundTransactionId = refundTransactionId,
)

private const val RETURNED_SQL = """
    SELECT EXISTS (
        SELECT 1 FROM dispute_refunds
        WHERE original_transaction_id = :original AND status <> 'REFUSED'
    ) OR EXISTS (
        SELECT 1 FROM transactions WHERE reversal_of = :original AND status <> 'FAILED'
    )
"""
