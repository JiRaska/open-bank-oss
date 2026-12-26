// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.application.port.out.AisAccess
import com.openbank.psd2.application.port.out.AisAccessLedger
import com.openbank.psd2.application.port.out.AisPage
import com.openbank.psd2.application.port.out.AisPageOwner
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.domain.model.BookingStatus
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.ZoneOffset
import java.util.UUID

/**
 * [AisAccessLedger] on PostgreSQL. All times are the DATABASE clock, so replicas with skewed clocks
 * still share one 24-hour window.
 */
@ApplicationScoped
class PgAisAccessLedger(private val pool: PgPool) : AisAccessLedger {

    override suspend fun tryRecord(access: AisAccess, limit: Int): UUID? {
        val id = Ids.newId()
        val row = Tuple.tuple()
            .addUUID(id)
            .addUUID(access.consentId)
            .addString(access.tppId)
            .addString(access.resource)
            .addBoolean(access.psuPresent)
        val inserted = pool.withTransaction { connection ->
            // The lock and the count are two statements on purpose: under READ COMMITTED the second one
            // takes its snapshot after the lock is held, so it sees every access recorded before it.
            connection.preparedQuery(LOCK).execute(Tuple.of("${access.consentId}|${access.resource}"))
                .chain { _ -> connection.preparedQuery(RECORD).execute(row.addInteger(limit)) }
                .map { it.rowCount() }
        }.awaitSuspending()
        return id.takeIf { inserted == 1 }
    }

    override suspend fun release(accessId: UUID) {
        pool.preparedQuery("DELETE FROM ais_access WHERE id = $1").execute(Tuple.of(accessId)).awaitSuspending()
    }

    override suspend fun openPage(page: AisPage): UUID {
        val cursor = Ids.randomId()
        pool.query(PURGE_PAGES).execute().awaitSuspending()
        insert(cursor, page)
        return cursor
    }

    override suspend fun restorePage(cursor: UUID, page: AisPage) = insert(cursor, page)

    private suspend fun insert(cursor: UUID, page: AisPage) {
        val window = page.window
        pool.preparedQuery(INSERT_PAGE).execute(
            Tuple.tuple()
                .addUUID(cursor)
                .addUUID(page.owner.consentId)
                .addString(page.owner.tppId)
                .addUUID(page.owner.accountId)
                .addLocalDate(window.dateFrom)
                .addLocalDate(window.dateTo)
                .addString(window.bookingStatus.name)
                .addInteger(window.limit)
                .addInteger(window.offset)
                .addOffsetDateTime(window.notAfter?.atOffset(ZoneOffset.UTC))
                .addOffsetDateTime(page.expiresAt),
        ).awaitSuspending()
    }

    override suspend fun claimPage(cursor: UUID, owner: AisPageOwner): AisPage? =
        pool.preparedQuery(CLAIM_PAGE).execute(Tuple.of(cursor, owner.consentId, owner.tppId, owner.accountId))
            .awaitSuspending()
            .firstOrNull()
            ?.let { row ->
                AisPage(
                    owner = owner,
                    window = TransactionWindow(
                        dateFrom = row.getLocalDate("date_from"),
                        dateTo = row.getLocalDate("date_to"),
                        bookingStatus = BookingStatus.valueOf(row.getString("booking_status")),
                        limit = row.getInteger("page_size"),
                        offset = row.getInteger("next_offset"),
                        notAfter = row.getOffsetDateTime("not_after")?.toInstant(),
                    ),
                    expiresAt = row.getOffsetDateTime("expires_at"),
                )
            }

    private companion object {
        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        const val RECORD = """
            INSERT INTO ais_access (id, consent_id, tpp_id, resource, psu_present, accessed_at)
            SELECT $1::uuid, $2::uuid, $3::varchar, $4::varchar, $5::boolean, clock_timestamp()
            WHERE (
                SELECT count(*) FROM ais_access
                WHERE consent_id = $2::uuid AND resource = $4::varchar AND psu_present = $5::boolean
                  AND accessed_at > clock_timestamp() - INTERVAL '24 hours'
            ) < $6::integer
        """

        // Runs whenever a list continues, for every consent and in small batches, so a consent that is
        // never used again keeps no cursor. SKIP LOCKED: a parallel purge is no reason to wait.
        const val PURGE_PAGES = """
            DELETE FROM ais_transaction_page WHERE cursor IN (
                SELECT cursor FROM ais_transaction_page WHERE expires_at < now()
                ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
            )
        """

        const val INSERT_PAGE = """
            INSERT INTO ais_transaction_page (cursor, consent_id, tpp_id, account_id, date_from, date_to,
                                              booking_status, page_size, next_offset, not_after, expires_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10,
                    COALESCE($11::timestamptz, now() + INTERVAL '15 minutes'))
        """

        // One DELETE is the whole claim: a concurrent second one waits for the row and then finds it gone.
        const val CLAIM_PAGE = """
            DELETE FROM ais_transaction_page
            WHERE cursor = $1 AND consent_id = $2 AND tpp_id = $3 AND account_id = $4 AND expires_at > now()
            RETURNING date_from, date_to, booking_status, page_size, next_offset, not_after, expires_at
        """
    }
}
