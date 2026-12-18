// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.billing.application.port.out.BillingAssessmentRepository
import com.openbank.billing.application.port.out.BillingPocketPostingReceipt
import com.openbank.billing.domain.AnnualFeeSummary
import com.openbank.billing.domain.AssessedFee
import com.openbank.billing.domain.BillingAssessment
import com.openbank.billing.domain.FeeLedgerProtocol
import com.openbank.billing.domain.PostingStatus
import com.openbank.billing.infrastructure.client.BillingJournalFactory
import com.openbank.billing.infrastructure.client.RecordOnlyTransactionRequest
import com.openbank.billing.infrastructure.outbox.AnnualFeeSummaryOutboxPayloads
import com.openbank.billing.infrastructure.outbox.AssessedFeeOutboxPayloads
import com.openbank.billing.infrastructure.outbox.BillingRecordOnlyOutbox
import com.openbank.billing.infrastructure.persistence.entity.AssessedFeeEntity
import com.openbank.billing.infrastructure.persistence.entity.BillingCycleAssessmentEntity
import com.openbank.billing.infrastructure.persistence.entity.BillingOutboxEntity
import com.openbank.billing.infrastructure.shadow.ProductShadowWiring
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.product.WaiveReason
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.pgclient.PgException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import jakarta.persistence.PersistenceException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hibernate.reactive.mutiny.Mutiny
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Reactive persistence for [BillingAssessment] (ADR-0143 phase 2c). The critical invariant this
 * class owns: [persistWithPostingIntent] writes the assessment, every [AssessedFee] row, and the
 * outbox row for every chargeable fee **inside one `sf.withTransaction` block** — assessment and
 * the intent-to-post commit atomically, so a crash between them is impossible (either both are
 * durable or neither is), matching ADR-0143 step 2 exactly.
 *
 * [TooManyFunctions] suppressed: one Panache repo implementing the full billing-assessment
 * lifecycle (assess/post/reverse) plus the ADR-0248 annual-summary outbox append; splitting it
 * would separate operations that share the same `sf.withTransaction` atomicity invariant.
 */
@ApplicationScoped
@Suppress("TooManyFunctions")
class BillingAssessmentRepositoryImpl(
    private val sf: Mutiny.SessionFactory,
    private val clock: Clock,
    meters: MeterRegistry,
    private val objectMapper: ObjectMapper,
    @ConfigProperty(name = "openbank.billing.record-only-enabled", defaultValue = "false")
    private val typedChargesEnabled: Boolean,
) : BillingAssessmentRepository {

    override suspend fun findExisting(cycleId: String, accountId: String, currency: String): BillingAssessment? {
        val assessment = sf.withSession { s ->
            s.createQuery(
                "FROM BillingCycleAssessmentEntity WHERE cycleId = :c AND accountId = :a AND currency = :cur",
                BillingCycleAssessmentEntity::class.java,
            ).setParameter("c", cycleId).setParameter("a", accountId).setParameter("cur", currency)
                .setMaxResults(1).singleResultOrNull
        }.awaitSuspending() ?: return null

        val fees = sf.withSession { s ->
            s.createQuery(
                "FROM AssessedFeeEntity WHERE assessmentId = :id ORDER BY feeId",
                AssessedFeeEntity::class.java,
            ).setParameter("id", assessment.id).resultList
        }.awaitSuspending()

        return assessment.toDomain(fees)
    }

    override suspend fun persistWithPostingIntent(assessment: BillingAssessment): BillingAssessment {
        val now = Instant.now(clock)
        val assessmentEntity = BillingCycleAssessmentEntity().apply {
            cycleId = assessment.cycleId
            accountId = assessment.accountId
            currency = assessment.currency
            skipped = assessment.skipped
            skipReason = assessment.skipReason
            createdAt = now
            updatedAt = now
        }

        val chargeableIdempotencyKeys = assessment.journalCommands().map { it.idempotencyKey }.toSet()

        val feeEntities = assessment.assessedFees.map { fee ->
            val chargeable = fee.idempotencyKey in chargeableIdempotencyKeys
            AssessedFeeEntity().apply {
                assessmentId = assessmentEntity.id
                cycleId = fee.cycleId
                accountId = fee.accountId
                feeId = fee.feeId
                feeName = fee.name
                currency = fee.currency
                chargedAmount = fee.chargedAmount
                waived = fee.waived
                waiveReason = fee.reason.name
                idempotencyKey = fee.idempotencyKey
                postingStatus = if (chargeable) PostingStatus.PENDING else PostingStatus.NOT_APPLICABLE
                productRevisionId = fee.productRevisionId?.let(UUID::fromString)
                accountingClass = fee.accountingClass
                createdAt = now
                updatedAt = now
            }
        }

        val outboxEntities = postIntentRows(feeEntities, now)

        // Individual chained s.persist() calls, not persistAll(vararg) — avoids a spread
        // operator over a to-typed-array (detekt SpreadOperator) and mirrors this repo's own
        // multi-entity-one-transaction convention (see ComplaintRepositoryImpl.save:
        // s.persist(entity).flatMap { s.persist(outbox.toEntity()) }).
        val shadowEntities = shadowRows(assessment, assessmentEntity.id, now)
        val allEntities: List<Any> = listOf(assessmentEntity) + feeEntities + outboxEntities + shadowEntities
        try {
            sf.withTransaction { s, _ ->
                allEntities.fold(Uni.createFrom().voidItem() as Uni<*>) { acc, entity ->
                    acc.chain { _ -> s.persist(entity) }
                }
            }.awaitSuspending()
        } catch (e: PersistenceException) {
            return recoverConcurrentReplay(e, assessment)
        } catch (e: PgException) {
            return recoverConcurrentReplay(e, assessment)
        }

        if (shadowEntities.isNotEmpty()) shadow.inputQueued()
        return assessmentEntity.toDomain(feeEntities)
    }

    /** One `billing.fee.post-intent.v1` outbox row per fee that will post (ADR-0143 step 2). */
    private fun postIntentRows(feeEntities: List<AssessedFeeEntity>, now: Instant) =
        feeEntities.filter { it.postingStatus == PostingStatus.PENDING }.map { fee ->
            BillingOutboxEntity().apply {
                eventId = Ids.newId()
                synthetic = false
                aggregateId = fee.id
                eventType = "billing.fee.post-intent.v1"
                payload = AssessedFeeOutboxPayloads.postIntent(fee, typedChargesEnabled)
                status = OutboxStatus.PENDING.name
                attemptCount = 0
                createdAt = now
                updatedAt = now
            }
        }

    /**
     * ADR-0352 phase 3: the legacy decision and its frozen inputs, queued for the product-IR shadow in the
     * assessment's own transaction, so a committed assessment is never missing its comparison and a
     * rolled-back one never leaves an orphan. Nothing on the posting path reads the row. The caller counts
     * it only after the commit, never on the replay path, so the "queued, none processed" alert sees the
     * inputs that really exist.
     */
    /**
     * Building the shadow row is a pure mapping that can still fail on a malformed input (a revision id that
     * is not a UUID, an unserialisable amount). That is a shadow-only fault and must never reach the money
     * path: the assessment commits without its shadow row, and the miss is counted as `INPUT_UNKNOWN`, so
     * a shadow that compares nothing still reads as not-comparable rather than as quiet.
     */
    private fun shadowRows(assessment: BillingAssessment, assessmentId: UUID, now: Instant): List<Any> {
        val input = assessment.shadowInput ?: return emptyList()
        return runCatching { ProductShadowRows.entity(assessmentId, input, now) }.fold(
            onSuccess = { listOf(it) },
            onFailure = {
                log.warnf(
                    "product shadow input not recorded for assessment %s: %s",
                    assessmentId,
                    it.javaClass.simpleName,
                )
                shadow.notComparable(ShadowNotComparable.INPUT_UNKNOWN)
                emptyList()
            },
        )
    }

    private val shadow = ProductShadowRecorder(meters, ProductShadowWiring.CONSUMER)
    private val log = org.jboss.logging.Logger.getLogger(BillingAssessmentRepositoryImpl::class.java)

    /**
     * TOCTOU recovery (fix-review finding): [BillingCycleService.assessAndPost] calls
     * [findExisting] then [persistWithPostingIntent] as two separate operations, so two
     * concurrent calls for the same `(cycleId, accountId, currency)` can both observe "no
     * existing assessment" and both attempt this insert. The DB's
     * `uq_billing_cycle_assessment` unique constraint lets exactly one of them win; the loser
     * recovers into the same idempotent-replay contract as a sequential re-run (mirrors
     * `AccountService.recoverConcurrentReplay` for `account_idempotency`) instead of surfacing an
     * unhandled 500. A conflict on any OTHER constraint is a real bug and must not be swallowed.
     */
    private suspend fun recoverConcurrentReplay(e: RuntimeException, assessment: BillingAssessment): BillingAssessment {
        val isAssessmentConflict = generateSequence<Throwable>(e) { it.cause.takeIf { c -> c !== it } }
            .any { it.message?.contains("uq_billing_cycle_assessment", ignoreCase = true) == true }
        if (!isAssessmentConflict) throw e
        return findExisting(assessment.cycleId, assessment.accountId, assessment.currency) ?: throw e
    }

    override suspend fun markPosted(idempotencyKey: String, journalId: UUID) {
        val now = Instant.now(clock)
        sf.withTransaction { s, _ ->
            s.createMutationQuery(
                "UPDATE AssessedFeeEntity SET postingStatus = :st, journalId = :j, postedAt = :p, updatedAt = :u " +
                    "WHERE idempotencyKey = :k AND ledgerProtocol = :protocol",
            ).setParameter("st", PostingStatus.POSTED)
                .setParameter("j", journalId)
                .setParameter("p", now)
                .setParameter("u", now)
                .setParameter("k", idempotencyKey)
                .setParameter("protocol", FeeLedgerProtocol.LEGACY)
                .executeUpdate()
                .invoke { updated -> check(updated == 1) { "Legacy receipt cannot replace a typed charge" } }
        }.awaitSuspending()
    }

    override suspend fun savePocketPostingReceipt(receipt: BillingPocketPostingReceipt) {
        val now = clock.instant()
        sf.withTransaction { session, _ ->
            session.createQuery(
                "FROM AssessedFeeEntity WHERE idempotencyKey = :key",
                AssessedFeeEntity::class.java,
            ).setParameter("key", receipt.feeIdempotencyKey)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .singleResult
                .chain { fee ->
                    val recorded = if (receipt.reversal) fee.reversalJournalId else fee.journalId
                    if (receipt.reversal || recorded != null) {
                        check(fee.ledgerProtocol == FeeLedgerProtocol.TYPED) { "Fee receipt protocol is legacy" }
                        check(fee.ledgerSynthetic == receipt.synthetic) { "Fee receipt synthetic provenance differs" }
                    }
                    if (recorded == receipt.journalId) return@chain Uni.createFrom().voidItem()
                    check(recorded == null) { "a different journal receipt is already stored for this fee" }
                    if (receipt.reversal) {
                        fee.reversalJournalId = receipt.journalId
                        fee.reversedAt = now
                        fee.postingStatus = PostingStatus.REVERSED
                    } else {
                        fee.journalId = receipt.journalId
                        fee.ledgerProtocol = FeeLedgerProtocol.TYPED
                        fee.ledgerSynthetic = receipt.synthetic
                        fee.postedAt = now
                        fee.postingStatus = PostingStatus.POSTED
                    }
                    fee.updatedAt = now
                    session.persist(pocketPostingCommand(fee, receipt, now))
                }
        }.awaitSuspending()
    }

    private fun pocketPostingCommand(
        fee: AssessedFeeEntity,
        receipt: BillingPocketPostingReceipt,
        now: Instant,
    ): BillingOutboxEntity {
        val request = RecordOnlyTransactionRequest(
            transactionId = receipt.ledgerTransactionId,
            journalId = receipt.journalId,
            accountId = BillingJournalFactory.customerPocketId(fee.accountId),
            amount = fee.chargedAmount,
            currencyCode = fee.currency,
            description = if (receipt.reversal) "Reversal of ${fee.feeName}" else fee.feeName,
            side = if (receipt.reversal) "CREDIT" else "DEBIT",
            type = if (receipt.reversal) "REVERSAL" else "FEE",
        )
        return BillingOutboxEntity().apply {
            eventId = Ids.newId()
            synthetic = receipt.synthetic
            aggregateId = fee.id
            eventType = BillingRecordOnlyOutbox.EVENT_TYPE
            payload = objectMapper.writeValueAsString(request)
            status = OutboxStatus.PENDING.name
            attemptCount = 0
            createdAt = now
            updatedAt = now
        }
    }

    override suspend fun markFailed(idempotencyKey: String) {
        val now = Instant.now(clock)
        sf.withTransaction { s, _ ->
            s.createMutationQuery(
                "UPDATE AssessedFeeEntity SET postingStatus = :st, updatedAt = :u WHERE idempotencyKey = :k",
            ).setParameter("st", PostingStatus.FAILED)
                .setParameter("u", now)
                .setParameter("k", idempotencyKey)
                .executeUpdate()
        }.awaitSuspending()
    }

    override suspend fun findFeeByIdempotencyKey(idempotencyKey: String): AssessedFee? = sf.withSession { s ->
        s.createQuery(
            "FROM AssessedFeeEntity WHERE idempotencyKey = :k",
            AssessedFeeEntity::class.java,
        ).setParameter("k", idempotencyKey).setMaxResults(1).singleResultOrNull
    }.awaitSuspending()?.toDomain()

    /**
     * Atomically (ADR-0143 phase 2e, mirrors [persistWithPostingIntent]'s charge-leg atomicity):
     * flip the fee POSTED -> REVERSAL_PENDING and append its compensating-journal outbox row in
     * the SAME transaction. Guards fail cleanly rather than throwing a generic DB error:
     *  - no fee with this key -> null (caller reports "never assessed").
     *  - not POSTED (e.g. still PENDING, FAILED, or NOT_APPLICABLE) -> throws
     *    [IllegalStateException] (caller reports "nothing to reverse" — a fee that was never
     *    posted has no ledger entry to compensate).
     *  - already REVERSAL_PENDING/REVERSED -> returns the fee UNCHANGED, no new outbox row (the
     *    idempotent-replay contract for reversal, same shape as the charge leg's replay).
     */
    override suspend fun persistReversalIntent(idempotencyKey: String, reason: String): AssessedFee? {
        val now = Instant.now(clock)
        val updated: AssessedFeeEntity? = sf.withTransaction<AssessedFeeEntity?> { s, _ ->
            s.createQuery(
                "FROM AssessedFeeEntity WHERE idempotencyKey = :k",
                AssessedFeeEntity::class.java,
            ).setParameter("k", idempotencyKey).setMaxResults(1).singleResultOrNull.chain { fee ->
                if (fee == null) {
                    return@chain Uni.createFrom().nullItem()
                }
                if (fee.postingStatus == PostingStatus.REVERSAL_PENDING ||
                    fee.postingStatus == PostingStatus.REVERSED
                ) {
                    return@chain Uni.createFrom().item(fee)
                }
                if (fee.postingStatus != PostingStatus.POSTED) {
                    return@chain Uni.createFrom().failure<AssessedFeeEntity>(
                        IllegalStateException(
                            "fee idempotencyKey=$idempotencyKey is ${fee.postingStatus}, not POSTED — nothing to reverse",
                        ),
                    )
                }
                fee.postingStatus = PostingStatus.REVERSAL_PENDING
                fee.reversalReason = reason
                fee.updatedAt = now
                val outboxEntity = BillingOutboxEntity().apply {
                    eventId = Ids.newId()
                    synthetic = fee.ledgerSynthetic
                    aggregateId = fee.id
                    eventType = "billing.fee.reversal-intent.v1"
                    payload = AssessedFeeOutboxPayloads.reversalIntent(fee, reason)
                    status = OutboxStatus.PENDING.name
                    attemptCount = 0
                    createdAt = now
                    updatedAt = now
                }
                s.persist(outboxEntity).replaceWith(fee)
            }
        }.awaitSuspending()
        return updated?.toDomain()
    }

    override suspend fun markReversed(idempotencyKey: String, reversalJournalId: UUID) {
        val now = Instant.now(clock)
        sf.withTransaction { s, _ ->
            s.createMutationQuery(
                "UPDATE AssessedFeeEntity SET postingStatus = :st, reversalJournalId = :j, reversedAt = :p, " +
                    "updatedAt = :u WHERE idempotencyKey = :k AND ledgerProtocol = :protocol",
            ).setParameter("st", PostingStatus.REVERSED)
                .setParameter("j", reversalJournalId)
                .setParameter("p", now)
                .setParameter("u", now)
                .setParameter("k", idempotencyKey)
                .setParameter("protocol", FeeLedgerProtocol.LEGACY)
                .executeUpdate()
                .invoke { updated -> check(updated == 1) { "Legacy receipt cannot replace a typed reversal" } }
        }.awaitSuspending()
    }

    override suspend fun markReversalFailed(idempotencyKey: String) {
        val now = Instant.now(clock)
        sf.withTransaction { s, _ ->
            s.createMutationQuery(
                "UPDATE AssessedFeeEntity SET postingStatus = :st, updatedAt = :u WHERE idempotencyKey = :k",
            ).setParameter("st", PostingStatus.FAILED)
                .setParameter("u", now)
                .setParameter("k", idempotencyKey)
                .executeUpdate()
        }.awaitSuspending()
    }

    /**
     * ADR-0248 annual fee-summary read. `postingStatus = :st` (POSTED only) is the whole filter —
     * see [BillingAssessmentRepository.postedFeesForAccount]'s KDoc for why PENDING/FAILED/
     * REVERSAL_PENDING/REVERSED/NOT_APPLICABLE rows must not count.
     */
    override suspend fun postedFeesForAccount(accountId: String, from: Instant, to: Instant): List<AssessedFee> =
        sf.withSession { s ->
            s.createQuery(
                "FROM AssessedFeeEntity WHERE accountId = :a AND postingStatus = :st " +
                    "AND postedAt >= :from AND postedAt < :to ORDER BY feeId",
                AssessedFeeEntity::class.java,
            ).setParameter("a", accountId)
                .setParameter("st", PostingStatus.POSTED)
                .setParameter("from", from)
                .setParameter("to", to)
                .resultList
        }.awaitSuspending().map { it.toDomain() }

    /**
     * ADR-0248 annual fee-summary trigger. The durable issuance key is separate from the outbox
     * lifecycle: `billing_outbox` rows can be marked SENT and eventually purged, while this compact
     * `(account_id, calendar_year)` reservation remains. PostgreSQL's unique constraint is the
     * concurrency arbiter; inserting the key and its outbox row in this same transaction means
     * neither can commit without the other.
     */
    override suspend fun appendAnnualFeeSummaryEvent(summary: AnnualFeeSummary, occurredAt: Instant): Boolean {
        val aggregateId = aggregateIdFor(summary.accountId, summary.year)
        val now = Instant.now(clock)
        val payload = AnnualFeeSummaryOutboxPayloads.toJson(summary, occurredAt)
        val eventId = Ids.newId()
        val entity = BillingOutboxEntity().apply {
            this.eventId = eventId
            synthetic = false
            this.aggregateId = aggregateId
            eventType = ANNUAL_FEE_SUMMARY_EVENT_TYPE
            this.payload = payload
            status = OutboxStatus.PENDING.name
            attemptCount = 0
            createdAt = now
            updatedAt = now
        }
        return sf.withTransaction { s, _ ->
            s.createNativeQuery<Int>(
                """
                INSERT INTO billing_annual_fee_summary_issuance
                    (account_id, calendar_year, source_event_id, reserved_at)
                VALUES (:accountId, :calendarYear, :eventId, :reservedAt)
                ON CONFLICT (account_id, calendar_year) DO NOTHING
                """.trimIndent(),
            )
                .setParameter("accountId", summary.accountId)
                .setParameter("calendarYear", summary.year)
                .setParameter("eventId", eventId)
                .setParameter("reservedAt", now)
                .executeUpdate()
                .chain { inserted ->
                    if (inserted == 0) {
                        Uni.createFrom().item(false)
                    } else {
                        s.persist(entity).replaceWith(true)
                    }
                }
        }.awaitSuspending()
    }

    companion object {
        /** Mirrors `LedgerOutboxEventPublisher.ANNUAL_FEE_SUMMARY_EVENT_TYPE` (ADR-0248). */
        const val ANNUAL_FEE_SUMMARY_EVENT_TYPE = "billing.annual-fee-summary.ready"

        /** Deterministic on (accountId, year) so [appendAnnualFeeSummaryEvent] is naturally idempotent. */
        private fun aggregateIdFor(accountId: String, year: Int): UUID =
            UUID.nameUUIDFromBytes("annual-fee-summary:$accountId:$year".toByteArray(StandardCharsets.UTF_8))
    }
}

private fun BillingCycleAssessmentEntity.toDomain(fees: List<AssessedFeeEntity>): BillingAssessment = BillingAssessment(
    cycleId = cycleId,
    accountId = accountId,
    currency = currency,
    skipped = skipped,
    skipReason = skipReason,
    assessedFees = fees.map { it.toDomain() },
)

private fun AssessedFeeEntity.toDomain(): AssessedFee = AssessedFee(
    cycleId = cycleId,
    accountId = accountId,
    feeId = feeId,
    name = feeName,
    currency = currency,
    chargedAmount = chargedAmount,
    waived = waived,
    reason = WaiveReason.valueOf(waiveReason),
    postingStatus = postingStatus,
    journalId = journalId,
    reversalJournalId = reversalJournalId,
    reversalReason = reversalReason,
    postedAt = postedAt,
    productRevisionId = productRevisionId?.toString(),
    accountingClass = accountingClass,
)
