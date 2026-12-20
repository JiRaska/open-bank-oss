// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.openbank.account.application.port.out.ProductShadowQueuePort
import com.openbank.account.application.port.out.QueuedShadowInput
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.application.port.out.ShadowLegacySourcePort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.account.infrastructure.persistence.entity.AccountEntity
import com.openbank.account.infrastructure.persistence.entity.ProductRevisionIrEntity
import com.openbank.account.infrastructure.persistence.entity.ProductShadowInputEntity
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.PersistenceException
import org.hibernate.LockMode
import org.hibernate.reactive.mutiny.Mutiny
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The opening shadow queue over `account_product_shadow_input` (V43). [intake] enqueues committed,
 * pinned accounts idempotently (`ON CONFLICT DO NOTHING` on the account); [claim] locks due rows with
 * `SKIP LOCKED`, so two pods never compare one opening twice, and a claim older than the lease is
 * offered again. Nothing here runs inside an opening transaction.
 */
@ApplicationScoped
class ProductShadowQueueRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    ProductShadowQueuePort {

    private val lease: Duration = Duration.ofMinutes(LEASE_MINUTES)
    private val backoff: Duration = Duration.ofMinutes(BACKOFF_MINUTES)
    private val truncationLogged = AtomicBoolean(false)
    private val log = Logger.getLogger(ProductShadowQueueRepositoryImpl::class.java)

    /**
     * One pod per tick: the transaction-scoped advisory lock makes a concurrent intake on another pod a
     * no-op instead of a second scan of the window. The scan itself is an index range on
     * `accounts.opened_at` plus a unique-index anti-join on the queue.
     */
    override suspend fun intake(lookbackDays: Long, limit: Int): Int {
        val now = clock.instant()
        val since = OffsetDateTime.ofInstant(now.minus(Duration.ofDays(lookbackDays)), ZoneOffset.UTC)
        val nowTs = OffsetDateTime.ofInstant(now, ZoneOffset.UTC)
        return sf.withTransaction { s ->
            s.createNativeQuery<Boolean>("SELECT pg_try_advisory_xact_lock(:key)")
                .setParameter("key", INTAKE_LOCK_KEY)
                .singleResult
                .flatMap { locked ->
                    if (locked != true) {
                        Uni.createFrom().item(0)
                    } else {
                        s.createNativeQuery<Int>(
                            "INSERT INTO account_product_shadow_input " +
                                "(id, account_id, status, attempts, next_attempt_at, created_at) " +
                                "SELECT gen_random_uuid(), a.id, 'PENDING', 0, :now, :now FROM accounts a " +
                                "WHERE a.product_revision_id IS NOT NULL AND a.opened_at >= :since AND NOT EXISTS " +
                                "(SELECT 1 FROM account_product_shadow_input q WHERE q.account_id = a.id) " +
                                "ORDER BY a.opened_at LIMIT :lim ON CONFLICT (account_id) DO NOTHING",
                        ).setParameter("now", nowTs)
                            .setParameter("since", since)
                            .setParameter("lim", limit)
                            .executeUpdate()
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun claim(limit: Int): List<QueuedShadowInput> {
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
                        // A stale claim means its claimer died or could not write the row: that counts as an attempt.
                        if (row.status == STATUS_CLAIMED) row.attempts += 1
                        row.status = STATUS_CLAIMED
                        row.claimedAt = now
                        row.claimToken = Ids.randomId()
                        QueuedShadowInput(row.id, row.accountId, row.attempts, row.claimToken!!)
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun touch(item: QueuedShadowInput): Boolean = fenced(item) { row ->
        row.claimedAt = clock.instant()
    }

    override suspend fun complete(item: QueuedShadowInput, completion: ShadowCompletion): Boolean =
        fenced(item) { row ->
            row.status = STATUS_DONE
            row.outcome = completion.outcome
            row.ruleId = completion.ruleId?.let(::boundedRuleId)
            row.completedAt = clock.instant()
            row.claimToken = null
        }

    override suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean = fenced(item) { row ->
        row.status = STATUS_PENDING
        row.attempts += 1
        row.outcome = outcome
        row.claimedAt = null
        row.claimToken = null
        row.nextAttemptAt = clock.instant().plus(backoff.multipliedBy(row.attempts.toLong()))
    }

    override suspend fun purgeDone(retentionDays: Long): Int = sf.withTransaction { s ->
        s.createMutationQuery("DELETE FROM ProductShadowInputEntity WHERE status = :done AND completedAt < :cutoff")
            .setParameter("done", STATUS_DONE)
            .setParameter("cutoff", clock.instant().minus(Duration.ofDays(retentionDays)))
            .executeUpdate()
    }.awaitSuspending()

    private fun boundedRuleId(ruleId: String): String {
        if (ruleId.length <= RULE_ID_MAX) return ruleId
        if (truncationLogged.compareAndSet(false, true)) {
            log.warnf(
                "product shadow: rule id longer than %d characters stored truncated (first: %s…)",
                RULE_ID_MAX,
                ruleId.take(RULE_ID_MAX),
            )
        }
        return ruleId.take(RULE_ID_MAX)
    }

    /**
     * Applies [change] only while the row is still CLAIMED by [item]'s claim token, under a row lock, so a
     * claimer whose lease was taken over can write nothing. Returns whether the row was written.
     */
    private suspend fun fenced(item: QueuedShadowInput, change: (ProductShadowInputEntity) -> Unit): Boolean =
        sf.withTransaction { s ->
            s.find(ProductShadowInputEntity::class.java, item.id, LockMode.PESSIMISTIC_WRITE).map { row ->
                val held = row != null && row.status == STATUS_CLAIMED && row.claimToken == item.claimToken
                if (held) change(row!!)
                held
            }
        }.awaitSuspending()

    companion object {
        /** The claim lease; renewed per item ([touch]), so it bounds one item's processing time. */
        const val LEASE_MINUTES = 15L
        private const val BACKOFF_MINUTES = 10L
        private const val RULE_ID_MAX = 128

        /** Arbitrary, fixed: the advisory-lock key of the account shadow's intake. */
        private const val INTAKE_LOCK_KEY = 0x0A_CC_05_AD_0EL
        const val STATUS_PENDING = "PENDING"
        const val STATUS_CLAIMED = "CLAIMED"
        const val STATUS_DONE = "DONE"
    }
}

/** Reads the committed opening back with its ADR-0341 pin, the same mapping the account repository uses. */
@ApplicationScoped
class ShadowLegacySourceRepositoryImpl(private val sf: Mutiny.SessionFactory) : ShadowLegacySourcePort {

    override suspend fun load(accountId: UUID): ShadowLegacyOpening? {
        val a = sf.withSession { s -> s.find(AccountEntity::class.java, accountId) }.awaitSuspending() ?: return null
        val pin = a.productRevisionPinOrNull() ?: return null
        return ShadowLegacyOpening(accountId = a.id, currency = a.currencyCode, openedAt = a.openedAt, pin = pin)
    }
}

/** Account's immutable local IR copies (`account_product_revision_ir`, V43). Insert-if-absent, never updated. */
@ApplicationScoped
class RevisionIrCopyRepositoryImpl(private val sf: Mutiny.SessionFactory, private val clock: Clock) :
    RevisionIrCopyPort {

    override suspend fun find(revisionId: String): StoredRevisionIr? = sf.withSession { s ->
        s.find(ProductRevisionIrEntity::class.java, UUID.fromString(revisionId))
    }.awaitSuspending()?.toDomain()

    override suspend fun store(copy: StoredRevisionIr): StoredRevisionIr {
        val entity = ProductRevisionIrEntity().apply {
            revisionId = UUID.fromString(copy.revisionId)
            hasIr = copy.hasIr
            revisionHash = copy.revisionHash
            irJson = copy.irJson
            keyId = copy.signature?.keyId
            algorithm = copy.signature?.algorithm
            signature = copy.signature?.signature
            mlDsaKeyId = copy.mlDsa?.keyId
            mlDsaSignature = copy.mlDsa?.signature
            productCode = copy.identity?.productCode
            revisionNumber = copy.identity?.revisionNumber
            irVersion = copy.identity?.irVersion
            contentHash = copy.contentHash
            fetchedAt = clock.instant()
        }
        try {
            sf.withTransaction { s -> s.persist(entity) }.awaitSuspending()
        } catch (e: PersistenceException) {
            // Another comparator stored the same immutable revision first; its row is the one (the caller compares).
            return find(copy.revisionId) ?: throw e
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

    private fun ProductRevisionIrEntity.toDomain() = StoredRevisionIr(
        revisionId = revisionId.toString(),
        hasIr = hasIr,
        revisionHash = revisionHash,
        irJson = irJson,
        signature = if (keyId != null && algorithm != null && signature != null) {
            IrSignature(keyId!!, algorithm!!, signature!!)
        } else {
            null
        },
        identity = runCatching {
            RevisionIdentity(productCode!!, revisionId, revisionNumber!!, irVersion!!, revisionHash!!)
        }.getOrNull(),
        contentHash = contentHash,
        mlDsa = if (mlDsaKeyId != null && mlDsaSignature != null) {
            MlDsaIrSignature(mlDsaKeyId!!, mlDsaSignature!!)
        } else {
            null
        },
    )
}
