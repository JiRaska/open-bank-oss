// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.persistence

import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped

/**
 * Records with a retention period. [since] is where the period starts; [finished] limits what may be deleted.
 *
 * A consent lives for less than a year, so an access or approval request past the period never belongs to a
 * live one.
 */
enum class RetainedRecord(val table: String, val since: String, val finished: String) {
    /** `touched_at` is the last step of a final order: every step first claims the order and sets it. */
    PAYMENT_ORDER("payment_initiation", "touched_at", "state IN ('SUBMITTED', 'REJECTED')"),
    ACCOUNT_ACCESS("ais_access", "accessed_at", "TRUE"),
    APPROVAL_REQUEST("consent_authorisation", "created_at", "TRUE"),
}

/** The period is measured on the DATABASE clock, like every other time in these tables. */
@ApplicationScoped
class PgRetention(private val pool: PgPool) {

    /** Records that [delete] would remove. */
    suspend fun due(record: RetainedRecord, years: Int): Long =
        count("SELECT count(*) AS n FROM ${record.table} WHERE ${past(record)} AND ${record.finished}", years)

    /** Records past the period that stay, because they are not in a final state. They need an operator. */
    suspend fun unfinished(record: RetainedRecord, years: Int): Long =
        count("SELECT count(*) AS n FROM ${record.table} WHERE ${past(record)} AND NOT (${record.finished})", years)

    /** Deletes at most [limit] records, oldest first. Rows another pod is deleting are left to it. */
    suspend fun delete(record: RetainedRecord, years: Int, limit: Int): Int = pool.preparedQuery(
        """
        DELETE FROM ${record.table} WHERE id = ANY(ARRAY(
            SELECT id FROM ${record.table} WHERE ${past(record)} AND ${record.finished}
            ORDER BY ${record.since} LIMIT $2 FOR UPDATE SKIP LOCKED
        ))
        """,
    ).execute(Tuple.of(years, limit)).awaitSuspending().rowCount()

    private suspend fun count(sql: String, years: Int): Long =
        pool.preparedQuery(sql).execute(Tuple.of(years)).awaitSuspending().first().getLong("n")

    private fun past(record: RetainedRecord) = "${record.since} < clock_timestamp() - make_interval(years => $1)"
}
