// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.application.port.out.RevisionIrCopyPort
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.infrastructure.persistence.entity.ProductRevisionIrEntity
import com.openbank.lending.infrastructure.persistence.entity.ProductShadowInputEntity
import com.openbank.lending.infrastructure.persistence.mapper.productIrPin
import com.openbank.lending.infrastructure.persistence.mapper.toStateColumn
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.PersistenceException
import org.hibernate.LockMode
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The shadow queue over `lending_product_shadow_input` (V40). [enqueue] joins the transaction it is called
 * in; [claim] takes due rows with `SKIP LOCKED`, so two pods never compare one decision twice, and offers a
 * claim older than the lease again.
 */
@ApplicationScoped
class ProductShadowQueueRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    RepaymentShadowQueuePort {

    private val lease: Duration = Duration.ofMinutes(LEASE_MINUTES)
    private val backoff: Duration = Duration.ofMinutes(BACKOFF_MINUTES)

    override fun enqueue(input: RepaymentShadowInput): Uni<Boolean> = sf.withTransaction { s ->
        if (input.repaymentId != null) {
            insert(s, input)
        } else {
            // Only a refusal has an id that can come twice; a repayment gets the insert and nothing else.
            s.find(ProductShadowInputEntity::class.java, input.id).flatMap { existing ->
                if (existing != null) Uni.createFrom().item(false) else insert(s, input)
            }
        }
    }

    private fun insert(s: Mutiny.Session, input: RepaymentShadowInput): Uni<Boolean> =
        s.persist(input.toEntity(clock.instant())).flatMap { s.flush() }.replaceWith(true)

    override suspend fun claim(limit: Int): List<QueuedRepaymentShadow> {
        val now = clock.instant()
        return sf.withTransaction { s ->
            s.createQuery(
                "FROM ProductShadowInputEntity WHERE (status = :pending AND nextAttemptAt <= :now) " +
                    "OR (status = :claimed AND claimedAt < :stale) ORDER BY createdAt",
                ProductShadowInputEntity::class.java,
            ).setParameter("pending", STATUS_PENDING)
                .setParameter("claimed", STATUS_CLAIMED)
                .setParameter("now", now)
                .setParameter("stale", now.minus(lease))
                .setMaxResults(limit)
                .setLockMode(LockMode.UPGRADE_SKIPLOCKED)
                .resultList
                .map { rows ->
                    rows.map { row ->
                        row.status = STATUS_CLAIMED
                        row.claimedAt = now
                        QueuedRepaymentShadow(row.id, runCatching { row.toDomain() }.getOrNull(), row.attempts)
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun complete(id: UUID, completion: RepaymentShadowCompletion) = update(id) { row ->
        row.status = STATUS_DONE
        row.outcome = completion.outcome
        row.ruleId = completion.ruleId
        row.divergedComponents = completion.divergedComponents.takeIf { it.isNotEmpty() }?.joinToString(",")
        row.completedAt = clock.instant()
        if (completion.eraseAmounts) row.eraseAmounts()
    }

    override suspend fun retryLater(id: UUID, outcome: String) = update(id) { row ->
        row.status = STATUS_PENDING
        row.attempts += 1
        row.outcome = outcome
        row.claimedAt = null
        row.nextAttemptAt = clock.instant().plus(backoff.multipliedBy(row.attempts.toLong()))
    }

    override suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int): Int {
        val now = clock.instant()
        return sf.withTransaction { s ->
            s.createNativeQuery<Int>(ERASE_EXPIRED)
                .setParameter("cutoff", now.minus(maxAge))
                .setParameter("stale", now.minus(lease))
                .setParameter("now", now)
                .setParameter("limit", limit)
                .executeUpdate()
        }.awaitSuspending()
    }

    private suspend fun update(id: UUID, change: (ProductShadowInputEntity) -> Unit) {
        sf.withTransaction { s ->
            s.find(ProductShadowInputEntity::class.java, id).map { row -> row?.let(change) }
        }.awaitSuspending()
    }

    companion object {
        private const val LEASE_MINUTES = 15L
        private const val BACKOFF_MINUTES = 10L
        const val STATUS_PENDING = "PENDING"
        const val STATUS_CLAIMED = "CLAIMED"
        const val STATUS_DONE = "DONE"
        const val OUTCOME_FACTS_EXPIRED = "FACTS_EXPIRED"

        // SKIP LOCKED, so the purge never waits for a comparator that holds the same rows. `amount` is
        // written and erased with every other amount, so it stands for all of them.
        private val ERASE_EXPIRED = """
            UPDATE lending_product_shadow_input SET
                amount = NULL, due_fees = NULL, due_penalty = NULL, due_interest = NULL, due_principal = NULL,
                paid_fees = NULL, paid_penalty = NULL, paid_interest = NULL, paid_principal = NULL,
                outcome = CASE WHEN status = 'DONE' THEN outcome ELSE '$OUTCOME_FACTS_EXPIRED' END,
                completed_at = COALESCE(completed_at, :now),
                claimed_at = NULL,
                status = 'DONE'
            WHERE id IN (
                SELECT id FROM lending_product_shadow_input
                WHERE created_at < :cutoff AND amount IS NOT NULL
                  AND NOT (status = 'CLAIMED' AND claimed_at >= :stale)
                ORDER BY created_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
        """.trimIndent()
    }
}

private fun RepaymentShadowInput.toEntity(now: Instant) = ProductShadowInputEntity().also {
    it.id = id
    it.loanId = loanId
    it.repaymentId = repaymentId
    it.source = source
    val identity = pin?.identity
    it.irState = pin.toStateColumn()
    it.irProductCode = identity?.productCode
    it.irRevisionId = identity?.revisionId
    it.irRevisionNumber = identity?.revisionNumber
    it.irVersion = identity?.irVersion
    it.irRevisionHash = identity?.revisionHash
    it.businessDate = businessDate
    it.currency = currency
    it.legacyRefused = decision is LegacyRepaymentDecision.ExceedsDue
    it.amount = amount
    it.dueFees = due.fees
    it.duePenalty = due.penalty
    it.dueInterest = due.interest
    it.duePrincipal = due.principal
    val paid = (decision as? LegacyRepaymentDecision.Split)?.paid
    it.paidFees = paid?.fees
    it.paidPenalty = paid?.penalty
    it.paidInterest = paid?.interest
    it.paidPrincipal = paid?.principal
    it.status = ProductShadowQueueRepositoryImpl.STATUS_PENDING
    it.nextAttemptAt = now
    it.createdAt = now
}

private fun ProductShadowInputEntity.toDomain(): RepaymentShadowInput {
    // The column has a fixed scale; the interpreter posts amounts as given, so they go back to minor units.
    val scale = CurrencyCode.of(currency).defaultFractionDigits
    fun units(value: BigDecimal?) =
        checkNotNull(value) { "amount erased or missing" }.setScale(scale, RoundingMode.UNNECESSARY)
    return RepaymentShadowInput(
        id = id,
        loanId = loanId,
        repaymentId = repaymentId,
        source = source,
        pin = productIrPin(irState, irProductCode, irRevisionId, irRevisionNumber, irVersion, irRevisionHash),
        businessDate = businessDate,
        currency = currency,
        amount = units(amount),
        due = ComponentAmounts(units(dueFees), units(duePenalty), units(dueInterest), units(duePrincipal)),
        decision = if (legacyRefused) {
            LegacyRepaymentDecision.ExceedsDue
        } else {
            LegacyRepaymentDecision.Split(
                ComponentAmounts(units(paidFees), units(paidPenalty), units(paidInterest), units(paidPrincipal)),
            )
        },
    )
}

private fun ProductShadowInputEntity.eraseAmounts() {
    amount = null
    dueFees = null
    duePenalty = null
    dueInterest = null
    duePrincipal = null
    paidFees = null
    paidPenalty = null
    paidInterest = null
    paidPrincipal = null
}

/** Lending's immutable IR copies (`lending_product_revision_ir`, V40). Insert-if-absent, never updated. */
@ApplicationScoped
class RevisionIrCopyRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    RevisionIrCopyPort {

    override suspend fun find(revisionId: UUID): SignedRevisionIr? = sf.withSession { s ->
        s.find(ProductRevisionIrEntity::class.java, revisionId)
    }.awaitSuspending()?.toDomain()

    override suspend fun store(copy: SignedRevisionIr): SignedRevisionIr {
        find(copy.identity.revisionId)?.let { return it }
        try {
            sf.withTransaction { s -> s.persist(copy.toEntity(clock.instant())) }.awaitSuspending()
        } catch (e: PersistenceException) {
            // Another comparator stored the same immutable revision first; the caller compares.
            return find(copy.identity.revisionId) ?: throw e
        }
        return copy
    }

    override suspend fun firstDualRevisionNumber(productCode: String): Long? = sf.withSession { s ->
        s.createQuery(
            "SELECT e.revisionNumber FROM ProductRevisionIrEntity e " +
                "WHERE e.productCode = :p AND e.mlDsaSignature IS NOT NULL ORDER BY e.revisionNumber",
            Long::class.javaObjectType,
        ).setParameter("p", productCode).setMaxResults(1).singleResultOrNull
    }.awaitSuspending()
}

private fun SignedRevisionIr.toEntity(now: Instant) = ProductRevisionIrEntity().also {
    it.revisionId = identity.revisionId
    it.productCode = identity.productCode
    it.revisionNumber = identity.revisionNumber
    it.irVersion = identity.irVersion
    it.revisionHash = identity.revisionHash
    it.irJson = irJson
    it.keyId = signature.keyId
    it.algorithm = signature.algorithm
    it.signature = signature.signature
    it.mlDsaKeyId = mlDsa?.keyId
    it.mlDsaSignature = mlDsa?.signature
    it.fetchedAt = now
}

private fun ProductRevisionIrEntity.toDomain(): SignedRevisionIr {
    val mlDsaKey = mlDsaKeyId
    val mlDsaValue = mlDsaSignature
    return SignedRevisionIr(
        identity = RevisionIdentity(productCode, revisionId, revisionNumber, irVersion, revisionHash),
        irJson = irJson,
        signature = IrSignature(keyId, algorithm, signature),
        mlDsa = if (mlDsaKey != null && mlDsaValue != null) MlDsaIrSignature(mlDsaKey, mlDsaValue) else null,
    )
}
