// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.persistence.repository

import com.openbank.billing.application.port.out.ErasedFacts
import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.port.out.QueuedShadowInput
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.port.out.StoredRevisionIr
import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.billing.domain.ProductShadowInput
import com.openbank.billing.domain.ShadowLegacyFee
import com.openbank.billing.domain.ShadowRevisionIdentity
import com.openbank.billing.infrastructure.persistence.entity.ProductRevisionIrEntity
import com.openbank.billing.infrastructure.persistence.entity.ProductShadowInputEntity
import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.productrevision.IrSignature
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.PersistenceException
import org.hibernate.LockMode
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Row mapping for the shadow queue; shared with [BillingAssessmentRepositoryImpl], which writes the row. */
internal object ProductShadowRows {
    fun entity(assessmentId: UUID, input: ProductShadowInput, now: Instant) = ProductShadowInputEntity().apply {
        this.assessmentId = assessmentId
        cycleId = input.cycleId
        accountId = input.accountId
        currency = input.currency
        productRevisionId = UUID.fromString(input.productRevisionId)
        balance = input.balance
        monthlyTurnover = input.monthlyTurnover
        aggregatePocketBalance = input.aggregatePocketBalance
        segment = input.segment
        evaluatedAt = input.evaluatedAt
        evaluationZone = input.evaluationZone
        openedAt = input.openedAt
        scheduledCadence = input.scheduledCadence
        scheduledTrigger = input.scheduledTrigger
        expectedRevisionIdentity = ShadowIdentityRows.encode(input.expectedRevision)
        legacyFees = CanonicalJson.write(
            input.legacyFees.map {
                mapOf("feeId" to it.feeId, "chargedAmount" to it.chargedAmount.toPlainString(), "waived" to it.waived)
            },
        )
        status = STATUS_PENDING
        attempts = 0
        nextAttemptAt = now
        createdAt = now
    }

    fun domain(e: ProductShadowInputEntity) = ProductShadowInput(
        cycleId = e.cycleId,
        accountId = e.accountId,
        currency = e.currency,
        productRevisionId = e.productRevisionId.toString(),
        balance = e.balance,
        monthlyTurnover = e.monthlyTurnover,
        aggregatePocketBalance = e.aggregatePocketBalance,
        segment = e.segment,
        evaluatedAt = e.evaluatedAt,
        evaluationZone = e.evaluationZone,
        openedAt = e.openedAt,
        scheduledCadence = e.scheduledCadence,
        scheduledTrigger = e.scheduledTrigger,
        expectedRevision = ShadowIdentityRows.decode(e.expectedRevisionIdentity),
        legacyFees = (IrJson.parse(e.legacyFees) as List<*>).map { item ->
            val fee = item as Map<*, *>
            ShadowLegacyFee(
                feeId = fee["feeId"] as String,
                chargedAmount = BigDecimal(fee["chargedAmount"] as String),
                waived = fee["waived"] as Boolean,
            )
        },
    )

    const val STATUS_PENDING = "PENDING"
    const val STATUS_CLAIMED = "CLAIMED"
    const val STATUS_DONE = "DONE"
}

/**
 * The shadow queue over `billing_product_shadow_input` (V11). [claim] locks due rows with
 * `SKIP LOCKED`, so two billing pods never compare one decision twice; a claim older than [lease]
 * is offered again (its pod died mid-batch). Retries back off linearly by [backoff] per attempt.
 */
@ApplicationScoped
class ProductShadowQueueRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    ProductShadowQueuePort {

    private val lease: Duration = Duration.ofMinutes(LEASE_MINUTES)
    private val backoff: Duration = Duration.ofMinutes(BACKOFF_MINUTES)

    override suspend fun claim(limit: Int): List<QueuedShadowInput> {
        val now = clock.instant()
        return sf.withTransaction { s ->
            s.createQuery(
                "FROM ProductShadowInputEntity WHERE (status = :pending AND nextAttemptAt <= :now) " +
                    "OR (status = :claimed AND claimedAt < :stale) ORDER BY createdAt",
                ProductShadowInputEntity::class.java,
            ).setParameter("pending", ProductShadowRows.STATUS_PENDING)
                .setParameter("claimed", ProductShadowRows.STATUS_CLAIMED)
                .setParameter("now", now)
                .setParameter("stale", now.minus(lease))
                .setMaxResults(limit)
                .setLockMode(LockMode.UPGRADE_SKIPLOCKED)
                .resultList
                .map { rows ->
                    rows.map { row ->
                        // An expired claim means its worker died or could not write the row: that is an attempt.
                        if (row.status == ProductShadowRows.STATUS_CLAIMED) row.attempts += 1
                        row.status = ProductShadowRows.STATUS_CLAIMED
                        row.claimedAt = now
                        // An unmappable row is still claimed and handed over, so it completes instead of
                        // aborting this transaction and blocking every row behind it on each run.
                        val input = runCatching { ProductShadowRows.domain(row) }.getOrNull()
                        QueuedShadowInput(row.id, input, row.attempts)
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun touch(item: QueuedShadowInput): Boolean = fenced(item) { row ->
        row.claimedAt = clock.instant()
    }

    /**
     * Data minimisation: the frozen account facts (balance, turnover, pocket balance, segment) exist only
     * so the comparator can re-decide; once it has ([compared]), they are erased and only the outcome
     * remains. A not-comparable outcome (NO_IR, VERIFICATION_DISABLED, ...) keeps them: nothing was
     * re-decided yet, and erasing them would make the input uncomparable for good. The legacy decision
     * itself is already held in `assessed_fee`.
     */
    override suspend fun complete(item: QueuedShadowInput, outcome: String, compared: Boolean): Boolean =
        fenced(item) { row ->
            row.status = ProductShadowRows.STATUS_DONE
            row.outcome = outcome
            row.completedAt = clock.instant()
            if (compared) eraseFacts(row)
        }

    private fun eraseFacts(row: ProductShadowInputEntity) {
        row.balance = null
        row.monthlyTurnover = null
        row.aggregatePocketBalance = null
        row.segment = null
        row.evaluatedAt = null
        row.evaluationZone = null
        row.openedAt = null
        row.scheduledCadence = null
        row.scheduledTrigger = null
    }

    override suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean = fenced(item) { row ->
        row.status = ProductShadowRows.STATUS_PENDING
        row.attempts += 1
        row.outcome = outcome
        row.claimedAt = null
        row.nextAttemptAt = clock.instant().plus(backoff.multipliedBy(row.attempts.toLong()))
    }

    override suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int): ErasedFacts {
        val now = clock.instant()
        return sf.withTransaction { s ->
            s.createNativeQuery(ERASE_EXPIRED_FACTS, String::class.java)
                .setParameter("cutoff", now.minus(maxAge))
                .setParameter("stale", now.minus(lease))
                .setParameter("now", now)
                .setParameter("limit", limit)
                .resultList
                .map { outcomes -> ErasedFacts(outcomes.size, outcomes.count { it == OUTCOME_FACTS_EXPIRED }) }
        }.awaitSuspending()
    }

    /**
     * Applies [change] under a row lock, only while [item]'s claim still holds the row. Every retry and every
     * reclaim raises `attempts`, so a worker whose lease expired no longer matches and writes nothing.
     */
    private suspend fun fenced(item: QueuedShadowInput, change: (ProductShadowInputEntity) -> Unit): Boolean =
        sf.withTransaction { s ->
            s.find(ProductShadowInputEntity::class.java, item.id, LockMode.PESSIMISTIC_WRITE).map { row ->
                val held = row != null &&
                    row.attempts == item.attempts &&
                    row.status == ProductShadowRows.STATUS_CLAIMED
                if (held) change(row!!)
                held
            }
        }.awaitSuspending()

    companion object {
        private const val LEASE_MINUTES = 15L
        private const val BACKOFF_MINUTES = 10L
        const val OUTCOME_FACTS_EXPIRED = ProductShadowService.FACTS_EXPIRED

        // SKIP LOCKED so the purge never waits on, or races, a comparator holding the same rows.
        private val ERASE_EXPIRED_FACTS = """
            UPDATE billing_product_shadow_input SET
                balance = NULL, monthly_turnover = NULL, aggregate_pocket_balance = NULL, segment = NULL,
                evaluated_at = NULL, evaluation_zone = NULL, opened_at = NULL,
                scheduled_cadence = NULL, scheduled_trigger = NULL,
                outcome = CASE WHEN status = 'DONE' THEN outcome ELSE '$OUTCOME_FACTS_EXPIRED' END,
                completed_at = COALESCE(completed_at, :now),
                claimed_at = NULL,
                status = 'DONE'
            WHERE id IN (
                SELECT id FROM billing_product_shadow_input
                WHERE created_at < :cutoff
                  AND NOT (status = 'CLAIMED' AND claimed_at >= :stale)
                  AND (balance IS NOT NULL OR monthly_turnover IS NOT NULL OR aggregate_pocket_balance IS NOT NULL
                       OR segment IS NOT NULL OR evaluated_at IS NOT NULL OR evaluation_zone IS NOT NULL
                       OR opened_at IS NOT NULL OR scheduled_cadence IS NOT NULL OR scheduled_trigger IS NOT NULL)
                ORDER BY created_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            RETURNING outcome
        """.trimIndent()
    }
}

/** Billing's immutable local IR copies (`billing_product_revision_ir`, V11). Insert-if-absent, never updated. */
@ApplicationScoped
class RevisionIrCopyRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    RevisionIrCopyPort {

    override suspend fun find(revisionId: String): StoredRevisionIr? = sf.withSession { s ->
        s.find(ProductRevisionIrEntity::class.java, UUID.fromString(revisionId))
    }.awaitSuspending()?.toDomain()

    override suspend fun store(copy: StoredRevisionIr): StoredRevisionIr {
        val existing = find(copy.revisionId)
        if (existing != null) {
            if (existing.identity == null && copy.identity != null && existing.copy(identity = copy.identity) == copy) {
                // Only metadata may be enriched, after the application verified this complete pin.
                // V13 preserves every original immutable column and permits only NULL -> identity.
                sf.withTransaction { s ->
                    s.createMutationQuery(
                        "UPDATE ProductRevisionIrEntity SET actualRevisionIdentity = :identity " +
                            "WHERE revisionId = :id AND actualRevisionIdentity IS NULL",
                    ).setParameter("identity", ShadowIdentityRows.encode(copy.identity))
                        .setParameter("id", UUID.fromString(copy.revisionId)).executeUpdate()
                }.awaitSuspending()
                return find(copy.revisionId) ?: error("Immutable revision copy disappeared")
            }
            return existing
        }
        val entity = ProductRevisionIrEntity().apply {
            revisionId = UUID.fromString(copy.revisionId)
            hasIr = copy.hasIr
            revisionHash = copy.revisionHash
            actualRevisionIdentity = ShadowIdentityRows.encode(copy.identity)
            irJson = copy.irJson
            keyId = copy.signature?.keyId
            algorithm = copy.signature?.algorithm
            signature = copy.signature?.signature
            fetchedAt = clock.instant()
        }
        try {
            sf.withTransaction { s -> s.persist(entity) }.awaitSuspending()
        } catch (e: PersistenceException) {
            // Another comparator stored the same immutable revision first; its row is the one.
            return find(copy.revisionId) ?: throw e
        }
        return copy
    }

    private fun ProductRevisionIrEntity.toDomain() = StoredRevisionIr(
        revisionId = revisionId.toString(),
        hasIr = hasIr,
        revisionHash = revisionHash,
        irJson = irJson,
        identity = ShadowIdentityRows.decode(actualRevisionIdentity),
        signature = if (keyId != null && algorithm != null && signature != null) {
            IrSignature(keyId!!, algorithm!!, signature!!)
        } else {
            null
        },
    )
}

/** Canonical metadata only; old or malformed rows never gain an invented identity. */
internal object ShadowIdentityRows {
    fun encode(identity: ShadowRevisionIdentity?): String? = identity?.let {
        CanonicalJson.write(
            mapOf(
                "productCode" to it.productCode,
                "revisionId" to it.revisionId,
                "revisionNumber" to it.revisionNumber,
                "irVersion" to it.irVersion,
                "revisionHash" to it.revisionHash,
            ),
        )
    }

    fun decode(json: String?): ShadowRevisionIdentity? = json?.let {
        runCatching {
            val data = IrJson.parse(it) as Map<*, *>
            ShadowRevisionIdentity(
                data["productCode"] as String,
                data["revisionId"] as String,
                (data["revisionNumber"] as BigDecimal).longValueExact(),
                (data["irVersion"] as BigDecimal).intValueExact(),
                data["revisionHash"] as String,
            )
        }.getOrNull()
    }
}
