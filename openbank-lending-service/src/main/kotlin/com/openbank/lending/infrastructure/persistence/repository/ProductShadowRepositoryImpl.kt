// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.ErasedFacts
import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.application.port.out.RevisionIrCopyPort
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.application.usecase.ProductShadowService
import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.exactMinorUnits
import com.openbank.lending.infrastructure.persistence.entity.ProductRevisionIrEntity
import com.openbank.lending.infrastructure.persistence.entity.ProductShadowInputEntity
import com.openbank.lending.infrastructure.persistence.mapper.productIrPin
import com.openbank.lending.infrastructure.persistence.mapper.toStateColumn
import com.openbank.libs.domain.identifiers.Ids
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The shadow queue over `lending_product_shadow_input` (V44). [enqueue] joins the transaction it is called
 * in; [claim] takes due rows with `SKIP LOCKED`, so two pods never compare one decision twice, and offers a
 * claim older than the lease again, counted as an attempt. Every later write is fenced by the claim token.
 */
@ApplicationScoped
class ProductShadowQueueRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    RepaymentShadowQueuePort {

    private val lease: Duration = Duration.ofMinutes(LEASE_MINUTES)

    override fun enqueue(input: RepaymentShadowInput): Uni<Boolean> = sf.withTransaction { s ->
        if (input.repaymentId != null) {
            insert(s, input)
        } else {
            // Only a refusal has an id that can come twice, also twice at once.
            insertRefusal(s, input.toEntity(clock.instant()))
        }
    }

    private fun insertRefusal(s: Mutiny.Session, e: ProductShadowInputEntity): Uni<Boolean> =
        s.createNativeQuery<Int>(INSERT_REFUSAL)
            .setParameter("id", e.id)
            .setParameter("loan", e.loanId)
            .setParameter("source", e.source.name)
            .setParameter("state", e.irState)
            .setParameter("product", e.irProductCode)
            .setParameter("revision", e.irRevisionId)
            .setParameter("number", e.irRevisionNumber)
            .setParameter("version", e.irVersion)
            .setParameter("hash", e.irRevisionHash)
            .setParameter("day", e.businessDate)
            .setParameter("currency", e.currency)
            .setParameter("amount", e.amount)
            .setParameter("fees", e.dueFees)
            .setParameter("penalty", e.duePenalty)
            .setParameter("interest", e.dueInterest)
            .setParameter("principal", e.duePrincipal)
            .setParameter("status", e.status)
            .setParameter("now", e.createdAt)
            .executeUpdate()
            .map { it == 1 }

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
                        if (row.status == STATUS_CLAIMED) row.attempts += 1
                        val token = Ids.randomId()
                        row.status = STATUS_CLAIMED
                        row.claimedAt = now
                        row.claimToken = token
                        QueuedRepaymentShadow(row.id, runCatching { row.toDomain() }.getOrNull(), row.attempts, token)
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun touch(item: QueuedRepaymentShadow) = fenced(item) { row -> row.claimedAt = clock.instant() }

    override suspend fun complete(item: QueuedRepaymentShadow, completion: RepaymentShadowCompletion): Boolean =
        fenced(item) { row ->
            row.status = STATUS_DONE
            row.outcome = completion.outcome
            row.ruleId = completion.ruleId
            row.divergedComponents = completion.divergedComponents.takeIf { it.isNotEmpty() }?.joinToString(",")
            row.completedAt = clock.instant()
            row.claimToken = null
            if (completion.eraseAmounts) row.eraseAmounts()
        }

    override suspend fun retryLater(item: QueuedRepaymentShadow, outcome: String) = fenced(item) { row ->
        row.status = STATUS_PENDING
        row.attempts += 1
        row.outcome = outcome
        row.claimedAt = null
        row.claimToken = null
        row.nextAttemptAt = clock.instant().plus(retryDelay(row.attempts))
    }

    override suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int): ErasedFacts {
        val now = clock.instant()
        return sf.withTransaction { s ->
            s.createNativeQuery(ERASE_EXPIRED, String::class.java)
                .setParameter("cutoff", now.minus(maxAge))
                .setParameter("stale", now.minus(lease))
                .setParameter("now", now)
                .setParameter("limit", limit)
                .resultList
                .map { outcomes -> ErasedFacts(outcomes.size, outcomes.count { it == OUTCOME_FACTS_EXPIRED }) }
        }.awaitSuspending()
    }

    override suspend fun purgeFinished(maxAge: Duration, limit: Int): Int = sf.withTransaction { s ->
        s.createNativeQuery<Int>(PURGE_FINISHED)
            .setParameter("cutoff", clock.instant().minus(maxAge))
            .setParameter("limit", limit)
            .executeUpdate()
    }.awaitSuspending()

    /** Applies [change] under the row lock, only while the row still carries this claim's token. */
    private suspend fun fenced(item: QueuedRepaymentShadow, change: (ProductShadowInputEntity) -> Unit): Boolean =
        sf.withTransaction { s ->
            s.find(ProductShadowInputEntity::class.java, item.id, LockMode.PESSIMISTIC_WRITE).map { row ->
                val held = row != null && row.status == STATUS_CLAIMED && row.claimToken == item.claimToken
                if (held) change(row)
                held
            }
        }.awaitSuspending()

    companion object {
        private const val LEASE_MINUTES = 15L
        private const val FIRST_DELAY_MINUTES = 10L
        private const val MAX_DELAY_MINUTES = 720L
        private const val MAX_DOUBLINGS = 10
        const val STATUS_PENDING = "PENDING"
        const val STATUS_CLAIMED = "CLAIMED"
        const val STATUS_DONE = "DONE"
        const val OUTCOME_FACTS_EXPIRED = ProductShadowService.FACTS_EXPIRED

        /** The wait after the [attempts]-th attempt: 10 minutes, doubling up to 12 hours. */
        fun retryDelay(attempts: Int): Duration {
            val doublings = (attempts - 1).coerceIn(0, MAX_DOUBLINGS)
            return Duration.ofMinutes(minOf(FIRST_DELAY_MINUTES shl doublings, MAX_DELAY_MINUTES))
        }

        // The columns a refusal never has (repayment_id, paid_*) stay null.
        private val INSERT_REFUSAL = """
            INSERT INTO lending_product_shadow_input (
                id, loan_id, source, ir_state, ir_product_code, ir_revision_id, ir_revision_number, ir_version,
                ir_revision_hash, business_date, currency, legacy_refused, amount, due_fees, due_penalty,
                due_interest, due_principal, status, next_attempt_at, created_at
            ) VALUES (
                :id, :loan, :source, :state, :product, :revision, :number, :version,
                :hash, :day, :currency, TRUE, :amount, :fees, :penalty,
                :interest, :principal, :status, :now, :now
            ) ON CONFLICT (id) DO NOTHING
        """.trimIndent()

        private val PURGE_FINISHED = """
            DELETE FROM lending_product_shadow_input WHERE id IN (
                SELECT id FROM lending_product_shadow_input
                WHERE status = 'DONE' AND completed_at < :cutoff
                ORDER BY completed_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
        """.trimIndent()

        // SKIP LOCKED, so the erasure never waits for a comparator that holds the same rows. `amount` is
        // written and erased with every other amount, so it stands for all of them.
        private val ERASE_EXPIRED = """
            UPDATE lending_product_shadow_input SET
                amount = NULL, due_fees = NULL, due_penalty = NULL, due_interest = NULL, due_principal = NULL,
                paid_fees = NULL, paid_penalty = NULL, paid_interest = NULL, paid_principal = NULL,
                outcome = CASE WHEN status = 'DONE' THEN outcome ELSE '$OUTCOME_FACTS_EXPIRED' END,
                completed_at = COALESCE(completed_at, :now),
                claimed_at = NULL,
                claim_token = NULL,
                status = 'DONE'
            WHERE id IN (
                SELECT id FROM lending_product_shadow_input
                WHERE created_at < :cutoff AND amount IS NOT NULL
                  AND NOT (status = 'CLAIMED' AND claimed_at >= :stale)
                ORDER BY created_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            RETURNING outcome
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
    val code = CurrencyCode.of(currency)
    fun units(value: BigDecimal?) = checkNotNull(value) { "amount erased or missing" }.exactMinorUnits(code)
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

/** Lending's immutable IR copies (`lending_product_revision_ir`, V44). Insert-if-absent, never updated. */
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
