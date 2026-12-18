// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.infrastructure.persistence

import com.openbank.audit.application.AdminElevationCommitment
import com.openbank.audit.application.AdminElevationWatermark
import com.openbank.audit.application.AdminElevationWatermarkStore
import com.openbank.audit.application.GENESIS_HASH
import com.openbank.audit.application.LEGAL_PRODUCER
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.util.UUID

@ApplicationScoped
class PanacheAdminElevationWatermarkStore : AdminElevationWatermarkStore {
    override suspend fun head(producer: String): AdminElevationWatermark? = Panache.withSession {
        uni(CoroutineScope(Dispatchers.Unconfined)) { read(producer, lock = false) }
    }.awaitSuspending()

    override suspend fun advance(commitment: AdminElevationCommitment) {
        // Called from AuditRepository.save's transaction. The row lock and compare-and-swap make
        // competing partitions/replicas unable to skip a link, fork a hash or roll the head back.
        val head = read(LEGAL_PRODUCER, lock = true)
        if (head != null && commitment.seq <= head.seq) {
            // At-least-once delivery can replay any accepted link, not only the newest one. Only the
            // link recorded at that position is a no-op; a different one is a fork and must fail.
            require(accepted(commitment.seq) == commitment) { REFUSED }
            return
        }
        require(
            commitment.seq == (head?.seq ?: 0) + 1 && commitment.previousHash == (head?.hash ?: GENESIS_HASH),
        ) { REFUSED }
        val sql = if (head == null) {
            "INSERT INTO audit_producer_watermark (producer, seq, hash, event_id) " +
                "VALUES (:producer, :seq, :hash, :eventId)"
        } else {
            "UPDATE audit_producer_watermark " +
                "SET seq = :seq, hash = :hash, event_id = :eventId, updated_at = now() WHERE producer = :producer"
        }
        val changed = Panache.getSession().flatMap { session ->
            session.createNativeQuery<Any>(sql)
                .setParameter("producer", LEGAL_PRODUCER)
                .setParameter("seq", commitment.seq)
                .setParameter("hash", commitment.hash)
                .setParameter("eventId", commitment.eventId)
                .executeUpdate()
        }.awaitSuspending()
        check(changed == 1) { "Admin elevation watermark did not change exactly one row" }
        val recorded = Panache.getSession().flatMap { session ->
            session.createNativeQuery<Any>(
                "INSERT INTO audit_producer_commitment (producer, seq, previous_hash, hash, event_id) " +
                    "VALUES (:producer, :seq, :previousHash, :hash, :eventId)",
            )
                .setParameter("producer", LEGAL_PRODUCER)
                .setParameter("seq", commitment.seq)
                .setParameter("previousHash", commitment.previousHash)
                .setParameter("hash", commitment.hash)
                .setParameter("eventId", commitment.eventId)
                .executeUpdate()
        }.awaitSuspending()
        check(recorded == 1) { "Admin elevation commitment was not recorded" }
    }

    private suspend fun accepted(seq: Long): AdminElevationCommitment? {
        val rows = Panache.getSession().flatMap {
            it.createNativeQuery(
                "SELECT event_id, previous_hash, hash FROM audit_producer_commitment " +
                    "WHERE producer = :producer AND seq = :seq",
                Array<Any>::class.java,
            ).setParameter("producer", LEGAL_PRODUCER).setParameter("seq", seq).resultList
        }.awaitSuspending()
        val row = rows.singleOrNull() ?: return null
        return AdminElevationCommitment(row[0] as UUID, seq, row[1] as String, row[2] as String)
    }

    private suspend fun read(producer: String, lock: Boolean): AdminElevationWatermark? {
        require(producer == LEGAL_PRODUCER)
        val suffix = if (lock) " FOR UPDATE" else ""
        val rows = Panache.getSession().flatMap {
            it.createNativeQuery(
                "SELECT seq, hash FROM audit_producer_watermark WHERE producer = :producer$suffix",
                Array<Any>::class.java,
            ).setParameter("producer", producer).resultList
        }.awaitSuspending()
        val row = rows.singleOrNull() ?: return null
        return AdminElevationWatermark((row[0] as Number).toLong(), row[1] as String)
    }

    private companion object {
        const val REFUSED = "Admin elevation commitment is not an exact redelivery or the next chain link"
    }
}
