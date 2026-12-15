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
        uni(CoroutineScope(Dispatchers.Unconfined)) { read(producer, lock = false)?.head }
    }.awaitSuspending()

    override suspend fun advance(commitment: AdminElevationCommitment) {
        // Called from AuditRepository.save's transaction. The row lock and compare-and-swap make
        // competing partitions/replicas unable to skip a link, fork a hash or roll the head back.
        val current = read(LEGAL_PRODUCER, lock = true)
        if (current?.head == AdminElevationWatermark(commitment.seq, commitment.hash)) {
            require(current.eventId == commitment.eventId) {
                "Admin elevation commitment is not an exact redelivery or the next chain link"
            }
            return
        }
        require(
            commitment.seq == (current?.head?.seq ?: 0) + 1 &&
                commitment.previousHash == (current?.head?.hash ?: GENESIS_HASH),
        ) {
            "Admin elevation commitment is not an exact redelivery or the next chain link"
        }
        val sql = if (current == null) {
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
    }

    private suspend fun read(producer: String, lock: Boolean): StoredAdminElevationWatermark? {
        require(producer == LEGAL_PRODUCER)
        val suffix = if (lock) " FOR UPDATE" else ""
        val rows = Panache.getSession().flatMap {
            it.createNativeQuery(
                "SELECT seq, hash, event_id FROM audit_producer_watermark WHERE producer = :producer$suffix",
                Array<Any>::class.java,
            ).setParameter("producer", producer).resultList
        }.awaitSuspending()
        val row = rows.singleOrNull() ?: return null
        return StoredAdminElevationWatermark(
            AdminElevationWatermark((row[0] as Number).toLong(), row[1] as String),
            row[2] as UUID,
        )
    }

    private data class StoredAdminElevationWatermark(val head: AdminElevationWatermark, val eventId: UUID)
}
