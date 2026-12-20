// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.error.DomainException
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
import com.openbank.transaction.application.port.out.RecordOnlyPolicy
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import io.vertx.pgclient.PgException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.PersistenceException
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * ADR-0392 — record a COMPLETED transaction for a journal a producer (interest, billing) already
 * posted to the ledger.
 *
 * **It never posts.** The only ledger dependency is [LedgerJournalPort], a read port; no payment
 * workflow is started and no journal POST is made (asserted in RecordOnlyTransactionServiceTest).
 *
 * Idempotent on the COMPOSITE (producer, transactionId), the producer being derived from the
 * authenticated machine identity: the row takes the journal's id and claims the global idempotency
 * key `record-only:<producer>:<transactionId>` (V22 registry, unique across booking-date
 * partitions). No id format is required of producers. An identical replay from the same producer
 * returns the existing row; the same id from another producer is a 409 `producer_conflict` and is
 * never overwritten (V26 `record_only_transaction_ids` makes the id unique across producers, so
 * a concurrent cross-producer race also loses); the same producer with different facts is 409. A journal that is missing or not
 * yet POSTED is retryable (503), and so is a producer whose configuration is missing; a journal that
 * contradicts the request is terminal (422).
 */
@ApplicationScoped
class RecordOnlyTransactionService(
    private val transactionRepository: TransactionRepository,
    private val ledgerJournals: LedgerJournalPort,
    private val eventPublisher: TransactionEventPublisher,
    private val metrics: RecordOnlyMetricsPort,
    private val clock: Clock,
    private val policy: RecordOnlyPolicy,
) : RecordOnlyTransactionUseCase {

    companion object {
        const val IDEMPOTENCY_PREFIX = "record-only:"

        /** Union of every producer's allowed types: what the request schema can carry at all. */
        val RECORDABLE_TYPES: Set<TransactionType> = RecordOnlyProducer.entries.flatMap { it.allowedTypes }.toSet()

        fun keyOf(command: RecordOnlyTransactionCommand): String =
            "$IDEMPOTENCY_PREFIX${command.producer.label}:${command.transactionId}"
    }

    override suspend fun record(command: RecordOnlyTransactionCommand): RecordOnlyResult {
        validate(command)
        val key = keyOf(command)

        // Replay first: an identical replay must not depend on the ledger being reachable.
        transactionRepository.findByIdempotencyKey(key)?.let {
            return RecordOnlyResult(verifyReplay(it, command), false)
        }
        // Another producer, or a row this service posted itself, already owns this id: never shadow it.
        transactionRepository.findById(command.transactionId)?.let { return resolveExistingOwner(it, command) }

        // Our fault, so retryable. After the lookups above: a replay does not depend on the configuration.
        if (!policy.isConfigured(command.producer)) {
            reject(command, RecordOnlyFailureReason.PRODUCER_NOT_CONFIGURED, "producer accounts are not configured")
        }
        // Each producer may record only its own kind of posting: interest cannot book a fee, billing
        // cannot book a transfer. After the ownership checks (a cross-producer replay is a
        // producer_conflict whatever its type), before the ledger is read.
        // A synthetic-only producer is bound further, to configured (account, type) pairs on the matching side.
        val bound = policy.mayRecord(command.producer, command.accountId, command.type, command.side)
        if (command.type !in command.producer.allowedTypes || !bound) {
            reject(
                command,
                RecordOnlyFailureReason.TYPE_NOT_ALLOWED,
                "${command.producer} may not record ${command.type} on this account",
            )
        }
        val journal = readJournal(command)
        val originMissing = verifyJournal(journal, command)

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
            synthetic = journal.synthetic,
            // Same derivation as TransactionService.initiate: a billing fee reversal is a reversal row.
            isReversal = command.type == TransactionType.REVERSAL,
        )
        val saved = try {
            transactionRepository.save(transaction, eventPublisher.recordOnlyCompletedMessage(transaction))
        } catch (e: PersistenceException) {
            return recoverConcurrentRace(e, key, command)
        } catch (e: PgException) {
            return recoverConcurrentRace(e, key, command)
        }
        // Counted only once the row is durably saved: a failed or raced save (answered as a replay
        // by recoverConcurrentRace) is not an accepted origin-less record.
        if (originMissing) metrics.failure(command.producer, RecordOnlyFailureReason.JOURNAL_ORIGIN_MISSING)
        return RecordOnlyResult(saved, true)
    }

    private fun validate(command: RecordOnlyTransactionCommand) {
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

    /** Returns true when the journal is accepted without an origin (counted by the caller after save). */
    private fun verifyJournal(journal: LedgerJournalView, command: RecordOnlyTransactionCommand): Boolean {
        when (journal.status) {
            "POSTED" -> Unit
            "PENDING" -> reject(command, RecordOnlyFailureReason.JOURNAL_NOT_POSTED, "journal is not posted yet")
            else -> reject(command, RecordOnlyFailureReason.LEDGER_MISMATCH, "journal status is ${journal.status}")
        }
        if (journal.id != command.journalId) {
            reject(command, RecordOnlyFailureReason.LEDGER_MISMATCH, "journal id differs")
        }
        if (journal.transactionId != command.transactionId) {
            reject(command, RecordOnlyFailureReason.LEDGER_MISMATCH, "journal transactionId differs")
        }
        val pocketLine = journal.lines.any { line ->
            line.subAccountId == command.accountId &&
                line.side == command.side.name &&
                line.currencyCode == command.currencyCode &&
                line.amount.compareTo(command.amount) == 0
        }
        if (!pocketLine) {
            reject(command, RecordOnlyFailureReason.LEDGER_MISMATCH, "journal has no matching customer-pocket line")
        }
        // Last: only a journal that otherwise matches can be counted as journal_origin_missing.
        return verifyOrigin(journal, command)
    }

    /**
     * ADR-0392: the journal must have been posted by THIS producer. A present origin naming anyone
     * else is refused always. A missing origin is refused only once origin is required; until then
     * it is accepted and (after a successful save) counted, so the rollout is visible on
     * `journal_origin_missing`. Returns true for that accepted-without-origin case.
     *
     * A [RecordOnlyProducer.syntheticOnly] producer gets no such grace: its journal must name it and
     * be marked synthetic by the ledger, so it can never record a real posting.
     */
    private fun verifyOrigin(journal: LedgerJournalView, command: RecordOnlyTransactionCommand): Boolean {
        val submitter = journal.originSubmitter
        val syntheticOnly = command.producer.syntheticOnly
        if (syntheticOnly && !journal.synthetic) {
            reject(command, RecordOnlyFailureReason.LEDGER_MISMATCH, "journal is not marked synthetic")
        }
        return when {
            submitter == command.producer.ledgerSubmitter() -> false
            submitter != null ->
                reject(command, RecordOnlyFailureReason.JOURNAL_NOT_OWNED, "journal was posted by $submitter")
            syntheticOnly || policy.requireJournalOrigin() ->
                reject(command, RecordOnlyFailureReason.JOURNAL_NOT_OWNED, "journal carries no origin")
            else -> true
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
            reject(command, RecordOnlyFailureReason.FACT_MISMATCH, "transactionId is recorded with different facts")
        }
        return existing
    }

    private fun pocketOf(t: Transaction): Pair<java.util.UUID?, PocketSide> =
        if (t.targetAccountId != null) t.targetAccountId to PocketSide.CREDIT else t.sourceAccountId to PocketSide.DEBIT

    /**
     * Someone already holds this transactionId. The SAME producer holding it is a replay whose
     * commit raced our key lookup (the key read missed it, the id read a moment later saw it):
     * answered as a replay, never as a refusal. Measured in RecordOnlyTransactionIT with four
     * concurrent identical calls: two were refused 409 before this branch existed.
     */
    private fun resolveExistingOwner(owner: Transaction, command: RecordOnlyTransactionCommand): RecordOnlyResult =
        when (owner.recordOnlyProducer) {
            command.producer -> RecordOnlyResult(verifyReplay(owner, command), false)
            null -> reject(
                command,
                RecordOnlyFailureReason.FACT_MISMATCH,
                "transactionId is already used by another transaction",
            )
            else -> reject(
                command,
                RecordOnlyFailureReason.PRODUCER_CONFLICT,
                "transactionId is recorded by another producer",
            )
        }

    /**
     * Lost a concurrent insert, to either unique claim. Which one fires is NOT a signal of who won:
     * both are BEFORE INSERT triggers and Postgres fires them in name order, so the V26 id claim
     * (`claim_record_only_transaction_id`) trips before the V22 key claim even for an identical
     * same-producer retry. So for both, look for the winner under OUR composite key first: found
     * means a same-producer replay (idempotent, or fact_mismatch on different facts). Only when no
     * row carries our key does the id belong to someone else (producer_conflict / fact_mismatch).
     * Anything else propagates untouched.
     */
    private suspend fun recoverConcurrentRace(
        e: RuntimeException,
        key: String,
        command: RecordOnlyTransactionCommand,
    ): RecordOnlyResult {
        if (!TransactionIdempotencyConflict.isConflict(e) && !RecordOnlyIdClaimConflict.isConflict(e)) throw e
        transactionRepository.findByIdempotencyKey(key)?.let {
            return RecordOnlyResult(verifyReplay(it, command), false)
        }
        transactionRepository.findById(command.transactionId)?.let { return resolveExistingOwner(it, command) }
        throw e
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

// Fraud velocity and AML treat initiated events as customer-initiated movements. Publish
// only the completed event for record-only postings such as interest and fees.
private fun TransactionEventPublisher.recordOnlyCompletedMessage(transaction: Transaction) = OutboxMessage(
    aggregateId = transaction.id,
    eventType = "openbank.transactions.transaction.completed",
    payload = completedPayload(transaction),
    synthetic = transaction.synthetic,
)

private const val REFERENCE_SUFFIX = 16

private const val RETRY_AFTER_SECONDS = 30L
private val RETRY_AFTER: Duration = Duration.ofSeconds(RETRY_AFTER_SECONDS)

/**
 * One typed refusal (ADR-0326): libs-runtime's DomainExceptionMapper renders it from [reason]'s
 * category (503 + Retry-After / 409 / 422), so this service declares no mapper of its own.
 */
class RecordOnlyRejectedException(val reason: RecordOnlyFailureReason, message: String, cause: Throwable? = null) :
    DomainException(
        category = reason.category,
        errorCode = reason.refusalCode(),
        clientMessage = reason.title,
        retryAfter = RETRY_AFTER.takeIf { reason.retryable },
        internalDetail = message,
        cause = cause,
    )
