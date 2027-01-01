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
 * [openSince] is the age of a record that is not final.
 *
 * A consent lives for less than a year, so an access or approval request past the period never belongs to a
 * live one.
 */
enum class RetainedRecord(val table: String, val since: String, val finished: String, val openSince: String = since) {
    /**
     * `touched_at` is the last step of a final order: every step first claims the order and sets it. An open
     * order is claimed again and again without getting further, so only `created_at` tells how old it is.
     */
    PAYMENT_ORDER("payment_initiation", "touched_at", "state IN ('SUBMITTED', 'REJECTED')", "created_at"),
    ACCOUNT_ACCESS("ais_access", "accessed_at", "TRUE"),
    APPROVAL_REQUEST("consent_authorisation", "created_at", "TRUE"),
}

/**
 * The period is measured on the DATABASE clock, like every other time in these tables. With `now()`, because
 * PostgreSQL never searches an index with a volatile expression such as `clock_timestamp()`; every statement
 * here is its own transaction, so both give the same time.
 */
@ApplicationScoped
class PgRetention(private val pool: PgPool) {

    /** Records that [delete] would remove. */
    suspend fun due(record: RetainedRecord, years: Int): Long = count(dueQuery(record), years)

    /** Records past the period that stay, because they are not in a final state. They need an operator. */
    suspend fun unfinished(record: RetainedRecord, years: Int): Long = count(unfinishedQuery(record), years)

    /** Deletes at most [limit] records, oldest first. Rows another pod is deleting are left to it. */
    suspend fun delete(record: RetainedRecord, years: Int, limit: Int): Int =
        pool.preparedQuery(deleteQuery(record)).execute(Tuple.of(years, limit)).awaitSuspending().rowCount()

    private suspend fun count(sql: String, years: Int): Long =
        pool.preparedQuery(sql).execute(Tuple.of(years)).awaitSuspending().first().getLong("n")

    /** The statements, where a test can ask the database for their plans. */
    companion object {
        fun dueQuery(record: RetainedRecord): String =
            "SELECT count(*) AS n FROM ${record.table} WHERE ${past(record.since)} AND ${record.finished}"

        fun unfinishedQuery(record: RetainedRecord): String =
            "SELECT count(*) AS n FROM ${record.table} WHERE ${past(record.openSince)} AND NOT (${record.finished})"

        fun deleteQuery(record: RetainedRecord): String =
            """
            DELETE FROM ${record.table} WHERE id = ANY(ARRAY(
                SELECT id FROM ${record.table} WHERE ${past(record.since)} AND ${record.finished}
                ORDER BY ${record.since} LIMIT $2 FOR UPDATE SKIP LOCKED
            ))
            """

        private fun past(column: String) = "$column < now() - make_interval(years => $1)"
    }
}
