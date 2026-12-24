// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import com.openbank.psd2.application.port.out.AisAccess
import com.openbank.psd2.application.port.out.AisAccessLedger
import com.openbank.psd2.application.port.out.AisPage
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.domain.model.BookingStatus
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * [AisAccessLedger] on PostgreSQL. All times are the DATABASE clock, so replicas with skewed clocks
 * still share one 24-hour window.
 */
@ApplicationScoped
class PgAisAccessLedger(private val pool: PgPool) : AisAccessLedger {

    override suspend fun tryRecord(access: AisAccess, limit: Int): UUID? {
        val id = UUID.randomUUID()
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
        val cursor = UUID.randomUUID()
        val window = page.window
        pool.preparedQuery(PURGE_PAGES).execute(Tuple.of(page.consentId)).awaitSuspending()
        pool.preparedQuery(OPEN_PAGE).execute(
            Tuple.tuple()
                .addUUID(cursor)
                .addUUID(page.consentId)
                .addUUID(page.accountId)
                .addLocalDate(window.dateFrom)
                .addLocalDate(window.dateTo)
                .addString(window.bookingStatus.name)
                .addInteger(window.limit)
                .addInteger(window.offset),
        ).awaitSuspending()
        return cursor
    }

    override suspend fun findPage(cursor: UUID, consentId: UUID, accountId: UUID): TransactionWindow? =
        pool.preparedQuery(FIND_PAGE).execute(Tuple.of(cursor, consentId, accountId)).awaitSuspending()
            .firstOrNull()
            ?.let { row ->
                TransactionWindow(
                    dateFrom = row.getLocalDate("date_from"),
                    dateTo = row.getLocalDate("date_to"),
                    bookingStatus = BookingStatus.valueOf(row.getString("booking_status")),
                    limit = row.getInteger("page_size"),
                    offset = row.getInteger("next_offset"),
                )
            }

    private companion object {
        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        const val RECORD = """
            INSERT INTO ais_access (id, consent_id, tpp_id, resource, psu_present, accessed_at)
            SELECT $1::uuid, $2::uuid, $3::varchar, $4::varchar, $5::boolean, clock_timestamp()
            WHERE $5::boolean OR (
                SELECT count(*) FROM ais_access
                WHERE consent_id = $2::uuid AND resource = $4::varchar AND NOT psu_present
                  AND accessed_at > clock_timestamp() - INTERVAL '24 hours'
            ) < $6::integer
        """

        const val PURGE_PAGES = "DELETE FROM ais_transaction_page WHERE consent_id = $1 AND expires_at < now()"

        const val OPEN_PAGE = """
            INSERT INTO ais_transaction_page (cursor, consent_id, account_id, date_from, date_to,
                                              booking_status, page_size, next_offset, expires_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, now() + INTERVAL '15 minutes')
        """

        const val FIND_PAGE = """
            SELECT date_from, date_to, booking_status, page_size, next_offset FROM ais_transaction_page
            WHERE cursor = $1 AND consent_id = $2 AND account_id = $3 AND expires_at >= now()
        """
    }
}
