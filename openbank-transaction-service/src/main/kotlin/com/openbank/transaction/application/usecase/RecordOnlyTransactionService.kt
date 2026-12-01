// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyResult
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionUseCase
import com.openbank.transaction.application.port.out.LedgerJournalPort
import com.openbank.transaction.application.port.out.LedgerJournalUnavailableException
import com.openbank.transaction.application.port.out.LedgerJournalView
import com.openbank.transaction.application.port.out.RecordOnlyMetricsPort
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import io.vertx.pgclient.PgException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.PersistenceException
import java.time.Clock
import java.time.Instant

/**
 * ADR-0392 — record a COMPLETED transaction for a journal a producer (interest, billing) already
 * posted to the ledger.
 *
 * **It never posts.** The only ledger dependency is [LedgerJournalPort], a read port; no payment
 * workflow is started and no journal POST is made (asserted in RecordOnlyTransactionServiceTest).
 *
 * Idempotent on the producer-minted `transactionId`: the row takes that id and claims the global
 * idempotency key `record-only:<transactionId>` (V22 registry, so it is unique across booking-date
 * partitions). An identical replay from the same producer returns the existing row; any other
 * producer, or the same producer with different facts, is a 409. A journal that is missing or not
 * yet POSTED is retryable (503); a journal that contradicts the request is terminal (422).
 */
@ApplicationScoped
class RecordOnlyTransactionService(
    private val transactionRepository: TransactionRepository,
    private val ledgerJournals: LedgerJournalPort,
    private val eventPublisher: TransactionEventPublisher,
    private val metrics: RecordOnlyMetricsPort,
    private val clock: Clock,
) : RecordOnlyTransactionUseCase {

    companion object {
        const val IDEMPOTENCY_PREFIX = "record-only:"
        private const val TRANSACTION_COMPLETED_EVENT = "openbank.transactions.transaction.completed"
        val RECORDABLE_TYPES = setOf(TransactionType.INTEREST, TransactionType.FEE)
        private val NAME_BASED_UUID_VERSIONS = setOf(3, 5)
    }

    override suspend fun record(command: RecordOnlyTransactionCommand): RecordOnlyResult {
        validate(command)
        val key = IDEMPOTENCY_PREFIX + command.transactionId

        // Replay first: an identical replay must not depend on the ledger being reachable.
        transactionRepository.findByIdempotencyKey(key)?.let { return RecordOnlyResult(verifyReplay(it, command), false) }
        // A row this service posted itself already owns this id: never shadow it.
        transactionRepository.findById(command.transactionId)?.let {
            reject(command, RecordOnlyFailureReason.FACT_CONFLICT, "transactionId is already used by another transaction")
        }

        val journal = readJournal(command)
        verifyJournal(journal, command)

        val currency = CurrencyCode.of(command.currencyCode)
        val amount = Money.of(RoundingPolicy.LEDGER_POSTING.round(command.amount, currency), command.currencyCode)
        val now = Instant.now(clock)
        val transaction = Transaction(
            id = command.transactionId,
            referenceNumber = "REC${command.transactionId.toString().replace("-", "").take(REFERENCE_SUFFIX)}",
            type = command.type,
            sourceAccountId = command.accountId.takeIf { command.side == PocketSide.DEBIT },
            targetAccountId = command.accountId.takeIf { command.side == PocketSide.CREDIT },
            amount = amount,
            fxRate = null,
            baseAmount = amount,
            status = TransactionStatus.COMPLETED,
            description = command.description,
            // ADR-0392 item 4: dated by the journal, not by this call.
            valueDate = journal.valueDate,
            bookingDate = journal.entryDate,
            initiatedAt = now,
            completedAt = now,
            failedAt = null,
            failureReason = null,
            idempotencyKey = key,
            version = 0L,
            recordOnlyProducer = command.producer,
            ledgerJournalId = command.journalId,
        )
        val saved = try {
            transactionRepository.save(
                transaction,
                // `completed`, never `initiated`: fraud velocity and AML consume `initiated` as a
                // customer-initiated movement, which interest and fees are not.
                OutboxMessage(
                    aggregateId = transaction.id,
                    eventType = TRANSACTION_COMPLETED_EVENT,
                    payload = eventPublisher.completedPayload(transaction),
                ),
            )
        } catch (e: PersistenceException) {
            return recoverConcurrentReplay(e, key, command)
        } catch (e: PgException) {
            return recoverConcurrentReplay(e, key, command)
        }
        return RecordOnlyResult(saved, true)
    }

    private fun validate(command: RecordOnlyTransactionCommand) {
        require(command.transactionId.version() in NAME_BASED_UUID_VERSIONS) {
            "transactionId must be the producer's name-based (UUIDv5, or historical v3) journal transaction id"
        }
        require(command.type in RECORDABLE_TYPES) { "type must be one of $RECORDABLE_TYPES" }
        require(command.description.isNotBlank()) { "description is required" }
        require(command.amount.signum() > 0) { "amount must be positive" }
        CurrencyCode.of(command.currencyCode)
    }

    private suspend fun readJournal(command: RecordOnlyTransactionCommand): LedgerJournalView {
        val journal = try {
            ledgerJournals.findJournal(command.journalId)
        } catch (e: LedgerJournalUnavailableException) {
            reject(command, RecordOnlyFailureReason.LEDGER_UNAVAILABLE, "ledger journal read failed", e)
        }
        return journal ?: reject(command, RecordOnlyFailureReason.JOURNAL_NOT_FOUND, "journal not found in the ledger")
    }

    private fun verifyJournal(journal: LedgerJournalView, command: RecordOnlyTransactionCommand) {
        when (journal.status) {
            "POSTED" -> Unit
            "PENDING" -> reject(command, RecordOnlyFailureReason.JOURNAL_NOT_POSTED, "journal is not posted yet")
            else -> reject(command, RecordOnlyFailureReason.JOURNAL_MISMATCH, "journal status is ${journal.status}")
        }
        if (journal.transactionId != command.transactionId) {
            reject(command, RecordOnlyFailureReason.JOURNAL_MISMATCH, "journal transactionId differs")
        }
        val pocketLine = journal.lines.any { line ->
            line.subAccountId == command.accountId &&
                line.side == command.side.name &&
                line.currencyCode == command.currencyCode &&
                line.amount.compareTo(command.amount) == 0
        }
        if (!pocketLine) {
            reject(command, RecordOnlyFailureReason.JOURNAL_MISMATCH, "journal has no matching customer-pocket line")
        }
    }

    private fun verifyReplay(existing: Transaction, command: RecordOnlyTransactionCommand): Transaction {
        if (existing.recordOnlyProducer != command.producer) {
            reject(command, RecordOnlyFailureReason.PRODUCER_CONFLICT, "transactionId is recorded by another producer")
        }
        val sameFacts = existing.id == command.transactionId &&
            existing.ledgerJournalId == command.journalId &&
            existing.amount.currency.code == command.currencyCode &&
            existing.amount.amount.compareTo(command.amount) == 0 &&
            existing.type == command.type &&
            pocketOf(existing) == (command.accountId to command.side)
        if (!sameFacts) {
            reject(command, RecordOnlyFailureReason.FACT_CONFLICT, "transactionId is recorded with different facts")
        }
        return existing
    }

    private fun pocketOf(t: Transaction): Pair<java.util.UUID?, PocketSide> =
        if (t.targetAccountId != null) t.targetAccountId to PocketSide.CREDIT else t.sourceAccountId to PocketSide.DEBIT

    private suspend fun recoverConcurrentReplay(
        e: RuntimeException,
        key: String,
        command: RecordOnlyTransactionCommand,
    ): RecordOnlyResult {
        if (!TransactionIdempotencyConflict.isConflict(e)) throw e
        val winner = transactionRepository.findByIdempotencyKey(key) ?: throw e
        return RecordOnlyResult(verifyReplay(winner, command), false)
    }

    private fun reject(
        command: RecordOnlyTransactionCommand,
        reason: RecordOnlyFailureReason,
        message: String,
        cause: Throwable? = null,
    ): Nothing {
        metrics.failure(command.producer, reason)
        throw RecordOnlyRejectedException(reason, message, cause)
    }
}

private const val REFERENCE_SUFFIX = 16

/** One dedicated type for every refusal; the REST mapper picks 503 / 409 / 422 from [reason]. */
class RecordOnlyRejectedException(
    val reason: RecordOnlyFailureReason,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
