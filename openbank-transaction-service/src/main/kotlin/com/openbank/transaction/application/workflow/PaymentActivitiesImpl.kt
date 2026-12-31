// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.BalanceCoverPort
import com.openbank.transaction.application.port.out.InsufficientPaymentCover
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.application.usecase.PaymentJournalFactory
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.infrastructure.client.BookedJournalRequest
import com.openbank.transaction.infrastructure.client.BranchPaymentRequest
import com.openbank.transaction.infrastructure.client.JournalBookingInput
import com.openbank.transaction.infrastructure.client.LedgerCallGuard
import com.openbank.transaction.infrastructure.client.PostJournalRequest
import com.openbank.transaction.infrastructure.client.ReverseJournalRequest
import com.openbank.transaction.infrastructure.persistence.repository.PaymentBookingProjection
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jboss.logging.Logger
import java.time.Clock
import java.util.UUID

/**
 * Temporal activity implementations for the ADR-0120 P1 payment workflow.
 *
 * Each activity delegates to the SAME ports `PaymentSagaOrchestrator` uses, with identical arguments,
 * so the Temporal path is behaviour-equivalent to the legacy saga. The activity loads the
 * [Transaction] by id (the workflow only carries the id, keeping the Temporal payload small and
 * serialisable) and reproduces the orchestrator's port calls verbatim. Compensation activities swallow
 * exceptions with a log, mirroring the orchestrator's quiet best-effort compensation.
 *
 * `open` so [PaymentActivitiesImplTest] can override [runOnVertxContext] to run synchronously.
 */
@ApplicationScoped
open class PaymentActivitiesImpl(
    private val transactionRepository: TransactionRepository,
    private val ledgerCallGuard: LedgerCallGuard,
    private val balanceCoverPort: BalanceCoverPort,
    private val eventPublisher: TransactionEventPublisher,
    private val clock: Clock,
    private val bookingProjection: PaymentBookingProjection,
) : PaymentActivities {

    private val log = Logger.getLogger(PaymentActivitiesImpl::class.java)

    private val systemActor = UUID.fromString("00000000-0000-0000-0000-000000000001")

    private companion object {
        // Safety net: if releasing a hold ever fails, balance-service expires it after this TTL so a
        // reservation can never leak indefinitely. placeHold and postJournal each retry for 10
        // minutes, and a replay returns the original expires_at, so cover must outlive both windows.
        // 25 minutes leaves a margin past that 20-minute booking span. It does not cover a payment that
        // stays open longer because the ledger cannot be asked; no posting is attempted after the span.
        const val HOLD_TTL_SECONDS = 1500L

        const val TRANSACTION_COMPLETED_EVENT = "openbank.transactions.transaction.completed"
        const val TRANSACTION_FAILED_EVENT = "openbank.transactions.transaction.failed"
    }

    override fun placeHold(transactionId: UUID): UUID = runOnVertxContext {
        val transaction = loadTransaction(transactionId)
        val coverAccount = transaction.sourceAccountId
        if (coverAccount == null) {
            // Incoming credit: no source pocket to reserve. Return the sentinel so the workflow knows
            // there is nothing to release on compensation.
            log.infof("Transaction %s has no source account; skipping cover hold", transactionId)
            return@runOnVertxContext PaymentActivities.SENTINEL_HOLD
        }
        val cover = transaction.baseAmount
        val branch = transaction.sourceBookingContext?.mode == "BRANCH"
        try {
            balanceCoverPort.placeHold(
                accountId = coverAccount,
                amount = cover.amount,
                currency = cover.currency.code,
                reason = "payment ${transaction.id}",
                referenceId = transaction.id.toString(),
                ttlSeconds = if (branch) null else HOLD_TTL_SECONDS,
                synthetic = transaction.synthetic,
            )
        } catch (ex: InsufficientPaymentCover) {
            if (!branch) throw ex
            throw ApplicationFailure.newNonRetryableFailure(
                "Insufficient funds for payment cover",
                InsufficientPaymentCover::class.java.simpleName,
            )
        }
    }

    override fun postJournal(transactionId: UUID): UUID = runOnVertxContext {
        val transaction = loadTransaction(transactionId)
        ledgerCallGuard.postingOrRefusal(transaction) {
            if (listOfNotNull(transaction.sourceBookingContext, transaction.targetBookingContext).any {
                    it.mode == "BRANCH"
                }
            ) {
                postBranchPayment(transaction)
            } else {
                val journal = buildJournalRequest(transaction)
                val booking = bookingProjection.resolve(transaction)
                if (booking == null) {
                    ledgerCallGuard.post(transaction, journal)
                } else {
                    val attribution = JournalBookingInput(
                        contextVersionId = booking.contextVersionId,
                        legalEntityId = booking.legalEntityId,
                        operatingMode = booking.operatingMode.name,
                        establishmentId = booking.establishmentId,
                    )
                    ledgerCallGuard.post(transaction, BookedJournalRequest(journal, attribution, transaction.synthetic))
                }
            }
        }
    }

    override fun ledgerJournalState(transactionId: UUID): LedgerJournalState = runOnVertxContext {
        ledgerCallGuard.journalsOf(transactionId).awaitSuspending().stateOf(transactionId)
    }

    private suspend fun postBranchPayment(transaction: Transaction): UUID {
        val source = transaction.sourceBookingContext
        val target = transaction.targetBookingContext
        val bank = checkNotNull(source ?: target).bankId
        check(transaction.sourceAccountId == null || source?.mode == "BRANCH") { "Unknown source branch" }
        check(transaction.targetAccountId == null || target?.mode == "BRANCH") { "Unknown target branch" }
        check(source == null || target == null || source.bankId == target.bankId) { "Different legal banks" }
        check(transaction.amount.currency == transaction.baseAmount.currency) { "Unverified branch FX route" }
        val request = BranchPaymentRequest(
            idempotencyKey = "payment:${transaction.id}",
            transactionId = transaction.id,
            bankId = bank,
            sourceAccountId = transaction.sourceAccountId,
            targetAccountId = transaction.targetAccountId,
            sourceBookId = source?.establishmentId,
            targetBookId = target?.establishmentId,
            amount = transaction.amount.amount,
            currency = transaction.amount.currency.code,
            entryDate = transaction.bookingDate,
            valueDate = transaction.valueDate,
            createdBy = systemActor,
        )
        val receipt = ledgerCallGuard.postBranchPayment(request, transaction.synthetic).awaitSuspending()
        check(receipt.transactionId == transaction.id && receipt.bankId == bank) {
            "Branch payment receipt has a different scope"
        }
        val expected = if (source != null &&
            target != null &&
            source.establishmentId != target.establishmentId
        ) {
            2
        } else {
            1
        }
        val journalIds = receipt.journalIds.map { checkNotNull(it) { "Branch receipt contains a missing journal" } }
        check(journalIds.size == expected && journalIds.distinct().size == expected) {
            "Incomplete branch payment receipt"
        }
        return journalIds.first()
    }

    // Best-effort compensation: balance-service TTL-expires the hold and the ledger reversal is
    // idempotent, so any failure here is logged and swallowed (mirrors PaymentSagaOrchestrator's quiet
    // compensation). The broad catch is deliberate — every failure mode degrades to the same recovery.
    @Suppress("TooGenericExceptionCaught")
    override fun releaseHold(holdId: UUID): Unit = runOnVertxContext {
        if (holdId == PaymentActivities.SENTINEL_HOLD) return@runOnVertxContext
        try {
            balanceCoverPort.releaseHold(holdId)
        } catch (ex: Exception) {
            log.warnf(ex, "Failed to release hold %s; relying on balance-service TTL", holdId)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun reverseJournal(journalId: UUID): Unit = runOnVertxContext {
        try {
            ledgerCallGuard.reverseJournal(
                journalId,
                ReverseJournalRequest(reason = "compensation: payment workflow", reversedBy = systemActor),
            ).awaitSuspending()
        } catch (ex: Exception) {
            log.errorf(ex, "Failed to reverse journal %s during workflow compensation", journalId)
        }
    }

    override fun markCompleted(transactionId: UUID): Unit = runOnVertxContext {
        val transaction = loadTransaction(transactionId)
        // At-least-once replay: Temporal may re-run this activity after the commit but before the
        // completion was recorded on the workflow. A row already COMPLETED is the intended end
        // state, so return without a second update (which would also fail the version check) and
        // without a duplicate outbox row.
        if (transaction.status == TransactionStatus.COMPLETED) {
            log.debugf("Transaction %s already COMPLETED; markCompleted replay is a no-op", transactionId)
            return@runOnVertxContext
        }
        val completed = transaction.complete(clock)
        transactionRepository.update(
            transaction = completed,
            outboxMessage = OutboxMessage(
                aggregateId = completed.id,
                eventType = TRANSACTION_COMPLETED_EVENT,
                payload = eventPublisher.completedPayload(completed),
                synthetic = completed.synthetic,
            ),
        )
    }

    override fun markFailed(transactionId: UUID, reason: String): Unit = runOnVertxContext {
        val transaction = loadTransaction(transactionId)
        if (transaction.status == TransactionStatus.FAILED) {
            log.debugf("Transaction %s already FAILED; markFailed replay is a no-op", transactionId)
            return@runOnVertxContext
        }
        // A COMPLETED row cannot be failed (Transaction.fail rejects it). That combination means the
        // workflow compensated after the terminal write already landed — log rather than throw, so a
        // retry storm cannot be created out of a state that is already final.
        if (transaction.status == TransactionStatus.COMPLETED) {
            log.warnf("Transaction %s is COMPLETED; refusing to mark it FAILED (%s)", transactionId, reason)
            return@runOnVertxContext
        }
        val failed = transaction.fail(reason, clock)
        transactionRepository.update(
            transaction = failed,
            outboxMessage = OutboxMessage(
                aggregateId = failed.id,
                eventType = TRANSACTION_FAILED_EVENT,
                payload = eventPublisher.failedPayload(failed, reason),
                synthetic = failed.synthetic,
            ),
        )
    }

    private suspend fun loadTransaction(transactionId: UUID): Transaction =
        transactionRepository.findById(transactionId)
            ?: error("Transaction $transactionId not found for payment workflow")

    private fun buildJournalRequest(transaction: Transaction) = PostJournalRequest(
        idempotencyKey = "workflow-${transaction.id}-ledger",
        transactionId = transaction.id,
        entryDate = transaction.bookingDate.toString(),
        valueDate = transaction.valueDate.toString(),
        description = transaction.description,
        lines = PaymentJournalFactory.buildLines(transaction),
        createdBy = systemActor,
    )

    /**
     * Run a reactive (Hibernate Reactive / Mutiny) suspend [block] on a Vert.x duplicated context.
     *
     * Temporal activity methods run on a Temporal worker thread with **no** current Vert.x context, so a
     * naive `runBlocking { panache.withSession { ... } }` fails with `IllegalStateException: No current
     * Vertx context found` and the reactive Panache session cannot open.
     * [VertxContextSupport.subscribeAndAwait] establishes a fresh duplicated context, subscribes the
     * resulting Uni on it and blocks the worker thread until it completes — the activity-thread
     * equivalent of a request thread's ambient context. Mirrors `SettlementActivitiesImpl`.
     * `protected open` so tests can override it to run synchronously.
     */
    protected open fun <T> runOnVertxContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}
