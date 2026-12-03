// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

internal data class IsdsPollRun(
    val mailbox: String,
    val runKind: String,
    val windowFrom: OffsetDateTime,
    val windowThrough: OffsetDateTime,
    val startedAt: OffsetDateTime,
    val discoveredAt: OffsetDateTime?,
    val status: String,
    val failureKind: String?,
    val discoveredCount: Int,
    val importedCount: Int,
    val pendingCount: Long?,
)

internal data class DueDeliveryCheck(val receiptId: UUID, val deliveryId: String)

/**
 * Poll state. Every method borrows a connection for one short statement or transaction and
 * returns it: nothing here is held across an ISDS HTTP call. Mutual exclusion between pods is a
 * row lease ([tryLease]) with an expiry, not a session advisory lock.
 */
@ApplicationScoped
@Suppress("TooManyFunctions")
internal class PostgresIsdsPoll(private val source: DataSource) {
    /** Claims the mailbox lease, or null when another live holder owns it. */
    fun tryLease(mailbox: String, ttl: Duration): UUID? {
        val holder = Ids.randomId()
        val acquired = source.connection.use { db ->
            db.query(
                """
                INSERT INTO legal_isds_poll_lease (mailbox, holder, expires_at)
                VALUES (?, ?, clock_timestamp() + ?::interval)
                ON CONFLICT (mailbox) DO UPDATE SET holder = EXCLUDED.holder, expires_at = EXCLUDED.expires_at
                WHERE legal_isds_poll_lease.expires_at < clock_timestamp()
                RETURNING holder
                """.trimIndent(),
                mailbox,
                holder,
                "${ttl.toSeconds()} seconds",
            ) { next() }
        }
        if (!acquired) return null
        // Any RUNNING run belonged to a holder whose lease expired.
        source.connection.use { db ->
            db.update(
                "UPDATE legal_isds_poll_run SET status = 'INTERRUPTED', finished_at = clock_timestamp()" +
                    " WHERE mailbox = ? AND status = 'RUNNING'",
                mailbox,
            )
        }
        return holder
    }

    /** Extends the lease; false when it was lost (expired and taken over). */
    fun renewLease(mailbox: String, holder: UUID, ttl: Duration): Boolean = source.connection.use { db ->
        db.update(
            "UPDATE legal_isds_poll_lease SET expires_at = clock_timestamp() + ?::interval" +
                " WHERE mailbox = ? AND holder = ?",
            "${ttl.toSeconds()} seconds",
            mailbox,
            holder,
        ) == 1
    }

    fun releaseLease(mailbox: String, holder: UUID) {
        source.connection.use { db ->
            db.update("DELETE FROM legal_isds_poll_lease WHERE mailbox = ? AND holder = ?", mailbox, holder)
        }
    }

    fun cursor(mailbox: String): Instant? = source.connection.use { db ->
        db.query(
            "SELECT max(window_through) FROM legal_isds_poll_run" +
                " WHERE mailbox = ? AND run_kind = 'POLL' AND discovered_at IS NOT NULL",
            mailbox,
        ) {
            check(next())
            getObject(1, OffsetDateTime::class.java)?.toInstant()
        }
    }

    fun start(mailbox: String, kind: String, from: Instant, through: Instant): UUID {
        val run = Ids.newId()
        source.connection.use { db ->
            db.update(
                "INSERT INTO legal_isds_poll_run (id, mailbox, run_kind, window_from, window_through, status)" +
                    " VALUES (?, ?, ?, ?, ?, 'RUNNING')",
                run,
                mailbox,
                kind,
                from.atOffset(ZoneOffset.UTC),
                through.atOffset(ZoneOffset.UTC),
            )
        }
        return run
    }

    /** Narrows a run's window when discovery had to shrink it to make progress. */
    fun narrow(run: UUID, through: Instant) {
        source.connection.use { db ->
            db.update(
                "UPDATE legal_isds_poll_run SET window_through = ? WHERE id = ?",
                through.atOffset(ZoneOffset.UTC),
                run,
            )
        }
    }

    /** Enqueues unseen IDs and marks the window discovered; one statement, so atomic. */
    fun recordDiscovery(mailbox: String, run: UUID, ids: Set<String>): Int = source.connection.use { db ->
        val enqueued = db.query(
            """
            WITH observed AS (
                INSERT INTO legal_isds_pending (mailbox, delivery_id)
                SELECT ?, d.id FROM unnest(?::text[]) AS d(id)
                WHERE NOT EXISTS (
                    SELECT 1 FROM legal_delivery_inbox i JOIN legal_isds_evidence e USING (evidence_id)
                    WHERE i.source_namespace = ? AND i.delivery_id = d.id
                )
                ON CONFLICT DO NOTHING
                RETURNING delivery_id
            ), marked AS (
                UPDATE legal_isds_poll_run SET discovered_at = clock_timestamp(), discovered_count = ?
                WHERE id = ? RETURNING id
            )
            SELECT (SELECT count(*) FROM observed), (SELECT count(*) FROM marked)
            """.trimIndent(),
            mailbox,
            db.createArrayOf("text", ids.toTypedArray()),
            "isds:$mailbox",
            ids.size,
            run,
        ) {
            check(next() && getInt(2) == 1)
            getInt(1)
        }
        enqueued
    }

    fun pending(mailbox: String, limit: Int): List<String> = source.connection.use { db ->
        db.query(
            """
            SELECT delivery_id FROM legal_isds_pending
            WHERE mailbox = ? AND (attempted_at IS NULL OR attempted_at <= clock_timestamp() - interval '5 minutes')
            ORDER BY attempted_at NULLS FIRST, first_seen, delivery_id LIMIT ?
            """.trimIndent(),
            mailbox,
            limit,
        ) { buildList { while (next()) add(getString(1)) } }
    }

    fun alreadyStored(mailbox: String, id: String): Boolean = source.connection.use { db ->
        db.query(
            """
            SELECT EXISTS (
                SELECT 1 FROM legal_delivery_inbox i JOIN legal_isds_evidence e USING (evidence_id)
                WHERE i.source_namespace = ? AND i.delivery_id = ?
            )
            """.trimIndent(),
            "isds:$mailbox",
            id,
        ) { next() && getBoolean(1) }
    }

    fun attempted(mailbox: String, id: String) {
        source.connection.use { db ->
            db.update(
                "UPDATE legal_isds_pending SET attempted_at = clock_timestamp() WHERE mailbox = ? AND delivery_id = ?",
                mailbox,
                id,
            )
        }
    }

    fun complete(mailbox: String, id: String, run: UUID, imported: Boolean) {
        source.connection.use { db ->
            db.update(
                """
                WITH completed AS (
                    DELETE FROM legal_isds_pending WHERE mailbox = ? AND delivery_id = ? RETURNING delivery_id
                )
                UPDATE legal_isds_poll_run SET imported_count = imported_count + (SELECT count(*) FROM completed)
                WHERE id = ? AND ?
                """.trimIndent(),
                mailbox,
                id,
                run,
                imported,
            )
        }
    }

    fun finish(mailbox: String, run: UUID, status: String? = null, failure: IsdsFailureKind? = null): String =
        source.connection.use { db ->
            db.query(
                """
                UPDATE legal_isds_poll_run SET finished_at = clock_timestamp(), pending_count = backlog.size,
                    failure_kind = ?,
                    status = coalesce(?, CASE WHEN backlog.size = 0 THEN 'COMPLETE' ELSE 'INCOMPLETE' END)
                FROM (SELECT count(*) AS size FROM legal_isds_pending WHERE mailbox = ?) AS backlog
                WHERE id = ? RETURNING status
                """.trimIndent(),
                failure?.name,
                status,
                mailbox,
                run,
            ) {
                check(next())
                getString(1)
            }
        }

    /** Seconds since the oldest pending delivery was first seen; 0 when nothing is pending. */
    fun oldestPendingAgeSeconds(mailbox: String): Double = source.connection.use { db ->
        db.query(
            "SELECT coalesce(extract(epoch FROM clock_timestamp() - min(first_seen)), 0)" +
                " FROM legal_isds_pending WHERE mailbox = ?",
            mailbox,
        ) {
            check(next())
            getDouble(1)
        }
    }

    fun lastComplete(mailbox: String): Instant? = source.connection.use { db ->
        db.query(
            "SELECT max(finished_at) FROM legal_isds_poll_run" +
                " WHERE mailbox = ? AND run_kind = 'POLL' AND status = 'COMPLETE'",
            mailbox,
        ) {
            check(next())
            getObject(1, OffsetDateTime::class.java)?.toInstant()
        }
    }

    /** Receipts whose delivery info is due for a re-fetch; expires those past ISDS's 90-day retention. */
    fun dueDeliveryChecks(mailbox: String, limit: Int): List<DueDeliveryCheck> = source.connection.use { db ->
        db.update(
            "UPDATE legal_isds_delivery_tracking SET tracking_state = 'EXPIRED', updated_at = clock_timestamp()" +
                " WHERE mailbox = ? AND tracking_state = 'TRACKING' AND first_seen < clock_timestamp() - interval '90 days'",
            mailbox,
        )
        db.query(
            """
            SELECT receipt_id, delivery_id FROM legal_isds_delivery_tracking
            WHERE mailbox = ? AND tracking_state = 'TRACKING' AND next_check_at <= clock_timestamp()
            ORDER BY next_check_at LIMIT ?
            """.trimIndent(),
            mailbox,
            limit,
        ) { buildList { while (next()) add(DueDeliveryCheck(getObject(1, UUID::class.java), getString(2))) } }
    }

    /** Signature check results recorded at import for one delivery: (artifact, verified). */
    fun signatureStatuses(mailbox: String, id: String): List<Pair<String, Boolean>> = source.connection.use { db ->
        db.query(
            """
            SELECT c.artifact, c.status = 'VERIFIED' FROM legal_delivery_inbox i
            JOIN legal_isds_signature_check c USING (evidence_id)
            WHERE i.source_namespace = ? AND i.delivery_id = ?
            """.trimIndent(),
            "isds:$mailbox",
            id,
        ) { buildList { while (next()) add(getString(1) to getBoolean(2)) } }
    }

    fun recent(mailboxes: List<String>): List<IsdsPollRun> = source.connection.use { recent(it, mailboxes) }

    /** Run history on the caller's connection, so a read and its audit row share one transaction. */
    fun recent(db: Connection, mailboxes: List<String>): List<IsdsPollRun> = db.query(
        """
            SELECT mailbox, run_kind, window_from, window_through, started_at, discovered_at, status, failure_kind,
                   discovered_count, imported_count, pending_count
            FROM legal_isds_poll_run WHERE mailbox = ANY(?)
            ORDER BY started_at DESC, id DESC LIMIT 50
        """.trimIndent(),
        db.createArrayOf("text", mailboxes.toTypedArray()),
    ) {
        buildList {
            while (next()) {
                add(
                    IsdsPollRun(
                        getString("mailbox"),
                        getString("run_kind"),
                        getObject("window_from", OffsetDateTime::class.java),
                        getObject("window_through", OffsetDateTime::class.java),
                        getObject("started_at", OffsetDateTime::class.java),
                        getObject("discovered_at", OffsetDateTime::class.java),
                        getString("status"),
                        getString("failure_kind"),
                        getInt("discovered_count"),
                        getInt("imported_count"),
                        getObject("pending_count", Long::class.javaObjectType),
                    ),
                )
            }
        }
    }
}

internal fun Connection.update(query: String, vararg parameters: Any?): Int = prepareStatement(query).use { sql ->
    parameters.forEachIndexed { index, parameter -> sql.setObject(index + 1, parameter) }
    sql.executeUpdate()
}

internal fun <T> Connection.query(query: String, vararg parameters: Any?, read: ResultSet.() -> T): T =
    prepareStatement(query).use { sql ->
        parameters.forEachIndexed { index, parameter -> sql.setObject(index + 1, parameter) }
        sql.executeQuery().use(read)
    }
