// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/**
 * The customer's view of what one MCP connection did (#16650): which registered tool, under which
 * capability, how it ended, when. Nothing else is stored — no arguments, results, account ids, IPs
 * or key thumbprints (data minimisation, ADR-0118). 90-day retention
 * ([com.openbank.delegation.infrastructure.McpConnectionActivityRetentionJob]); an erased party's
 * rows are deleted by [eraseParty].
 *
 * Ownership is enforced IN the SQL, never after it: a write lands only on a connection of the named
 * (party, client), and a read returns nothing unless the connection belongs to the header party.
 */
@ApplicationScoped
class McpConnectionActivityStore(private val pool: Pool) {

    enum class Outcome { ALLOWED, DENIED, FAILED, PROPOSED }

    /** One call as mcp-service reports it. [connectionId] or [grantId] locates the connection. */
    data class Record(
        val partyId: UUID,
        val clientId: String,
        val connectionId: UUID?,
        val grantId: UUID?,
        val tool: String,
        val capability: String,
        val outcome: Outcome,
        val occurredAt: Instant,
    )

    data class Entry(val occurredAt: Instant, val tool: String, val capability: String, val outcome: Outcome)

    data class Page(val entries: List<Entry>, val nextCursor: String?)

    /**
     * Keyset position: the last entry of the previous page. The cursor is UNSIGNED and is not a
     * guard: a caller may forge any position, and that is harmless because [page] re-scopes every
     * query by the owning party and the connection in SQL. Decoding only has to keep a forged value
     * inside what Postgres accepts, so a hostile cursor is a 400, never a 500.
     */
    data class Cursor(val occurredAt: Instant, val id: Long) {
        fun encode(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("v1:${micros(occurredAt)}:$id".toByteArray(StandardCharsets.US_ASCII))

        companion object {
            /** Throws [IllegalArgumentException] (a 400) for anything this class did not produce. */
            fun decode(raw: String): Cursor {
                require(raw.length <= MAX_CURSOR) { "cursor is malformed" }
                val text = runCatching {
                    String(Base64.getUrlDecoder().decode(raw), StandardCharsets.US_ASCII)
                }.getOrNull()
                val parts = text?.split(':')
                require(parts != null && parts.size == CURSOR_PARTS && parts[0] == "v1") { "cursor is malformed" }
                val at = parts[1].toLongOrNull()
                val id = parts[2].toLongOrNull()
                require(at != null && id != null && id > 0) { "cursor is malformed" }
                require(at in MIN_MICROS..MAX_MICROS) { "cursor is malformed" }
                return Cursor(Instant.EPOCH.plus(at, ChronoUnit.MICROS), id)
            }

            private fun micros(at: Instant) = ChronoUnit.MICROS.between(Instant.EPOCH, at)
            private const val MAX_CURSOR = 64
            private const val CURSOR_PARTS = 3

            /** 1970-01-01 .. 9999-12-31, inside Postgres' timestamptz range. */
            private const val MIN_MICROS = 0L
            private const val MAX_MICROS = 253_402_300_799_999_999L
        }
    }

    /**
     * Returns how many records matched a connection of their (party, client); the rest are dropped.
     * [batchKey] is the caller's Idempotency-Key: a replayed batch stores nothing (0) — the claim and
     * the rows commit together, so a failed attempt leaves the key free for a retry.
     */
    suspend fun record(batchKey: UUID, records: List<Record>): Int {
        val batch = records.map {
            Tuple.tuple()
                .addUUID(it.partyId)
                .addString(it.clientId)
                .addUUID(it.connectionId)
                .addUUID(it.grantId)
                .addString(it.tool)
                .addString(it.capability)
                .addString(it.outcome.name)
                .addOffsetDateTime(OffsetDateTime.ofInstant(it.occurredAt, ZoneOffset.UTC))
        }
        var stored = 0
        val parties = records.map { it.partyId }.distinct().sorted().toTypedArray()
        pool.withTransaction { connection ->
            // Party-scoped lock, taken in a fixed order, BEFORE any insert: an erasure running in
            // parallel either finishes first (and its tombstone refuses these rows) or waits for this
            // commit (and then deletes them). Without it, READ COMMITTED lets an in-flight insert
            // survive the erasure's DELETE.
            connection.preparedQuery(LOCK_PARTIES).execute(Tuple.tuple().addArrayOfUUID(parties)).flatMap {
                connection.preparedQuery(CLAIM_BATCH).execute(Tuple.of(batchKey))
            }.flatMap { claim ->
                if (claim.rowCount() == 0 || batch.isEmpty()) {
                    io.smallrye.mutiny.Uni.createFrom().voidItem()
                } else {
                    connection.preparedQuery(RECORD).executeBatch(batch).map { rows ->
                        var current: io.vertx.mutiny.sqlclient.RowSet<io.vertx.mutiny.sqlclient.Row>? = rows
                        while (current != null) {
                            stored += current.firstOrNull()?.getInteger("stored") ?: 0
                            current = current.next()
                        }
                    }.replaceWithVoid()
                }
            }.flatMap { beforeCommit() }
        }.awaitSuspending()
        return stored
    }

    /** Null when the connection is unknown OR not the party's: the caller answers 404 to both. */
    suspend fun page(partyId: UUID, connectionId: UUID, limit: Int, cursor: Cursor?): Page? {
        val owned = pool.preparedQuery(OWNED).execute(Tuple.of(partyId, connectionId)).awaitSuspending().rowCount() == 1
        if (!owned) return null
        val args = Tuple.tuple()
            .addUUID(partyId)
            .addUUID(connectionId)
            .addOffsetDateTime(cursor?.let { OffsetDateTime.ofInstant(it.occurredAt, ZoneOffset.UTC) })
            .addLong(cursor?.id)
            .addInteger(limit + 1)
        val rows = pool.preparedQuery(PAGE).execute(args).awaitSuspending().toList()
        val visible = rows.take(limit)
        val next = if (rows.size > limit) {
            visible.last().let { Cursor(it.getOffsetDateTime("occurred_at").toInstant(), it.getLong("id")) }.encode()
        } else {
            null
        }
        return Page(
            visible.map {
                Entry(
                    it.getOffsetDateTime("occurred_at").toInstant(),
                    it.getString("tool"),
                    it.getString("capability"),
                    Outcome.valueOf(it.getString("outcome")),
                )
            },
            next,
        )
    }

    /**
     * TEST SEAM ONLY: when set, [record] parks after its rows are written and before its
     * transaction commits, until the stage completes. This is how the erasure-race IT holds the
     * PRODUCTION ingest transaction open; null (always, outside that test) costs nothing.
     */
    @Volatile
    internal var commitGate: java.util.concurrent.CompletionStage<Void>? = null

    private fun beforeCommit(): io.smallrye.mutiny.Uni<Void> =
        commitGate?.let { io.smallrye.mutiny.Uni.createFrom().completionStage(it) }
            ?: io.smallrye.mutiny.Uni.createFrom().voidItem()

    /** Deletes up to [limit] rows past retention (and spent batch keys); returns how many activity rows. */
    suspend fun purgeExpired(limit: Int): Int {
        pool.preparedQuery(PURGE_BATCH_KEYS).execute(Tuple.of(limit)).awaitSuspending()
        return pool.preparedQuery(PURGE).execute(Tuple.of(limit)).awaitSuspending().rowCount()
    }

    /**
     * GDPR Art. 17: every activity row of the party's connections and the last-use stamp, plus a
     * tombstone that makes [record] refuse the party from now on — a grant left ACTIVE must not
     * re-create the history that was just erased. Idempotent.
     */
    suspend fun eraseParty(partyId: UUID): Int = pool.withTransaction { connection ->
        connection.preparedQuery(LOCK_PARTIES).execute(Tuple.tuple().addArrayOfUUID(arrayOf(partyId))).flatMap {
            connection.preparedQuery(TOMBSTONE).execute(Tuple.of(partyId))
        }.flatMap {
            connection.preparedQuery(ERASE).execute(Tuple.of(partyId))
        }.flatMap { deleted ->
            connection.preparedQuery(FORGET_LAST_USE).execute(Tuple.of(partyId)).map { deleted.rowCount() }
        }
    }.awaitSuspending()

    internal companion object {
        /** Same key in [record] and [eraseParty]; `ORDER BY` keeps multi-party batches deadlock-free. */
        const val LOCK_PARTIES = """
            SELECT pg_advisory_xact_lock(hashtext('mcp-activity:' || p::text))
            FROM unnest($1::uuid[]) AS p ORDER BY p
        """

        /**
         * One statement per record. The connection must belong to (party, client) and be activated;
         * a grant id is kept only if that grant is the connection's own. `occurred_at` is clamped to
         * the database clock so a skewed or hostile timestamp cannot sort above real entries, and
         * `last_used_at` is COALESCED: written only when null or older than five minutes.
         */
        const val RECORD = """
            WITH target AS (
                SELECT r.connection_id FROM mcp_connect_requests AS r
                WHERE r.party_id = $1 AND r.client_id = $2 AND r.connection_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM mcp_connection_activity_erased_parties AS e WHERE e.party_id = $1)
                  AND (r.connection_id = $3 OR ($3::uuid IS NULL AND EXISTS (
                        SELECT 1 FROM delegation_grants AS g
                        WHERE g.id = $4 AND g.mcp_connection_id = r.connection_id AND g.grantor_party_id = $1)))
                LIMIT 1
            ), inserted AS (
                INSERT INTO mcp_connection_activity (connection_id, grant_id, tool, capability, outcome, occurred_at)
                SELECT t.connection_id,
                       (SELECT g.id FROM delegation_grants AS g WHERE g.id = $4 AND g.mcp_connection_id = t.connection_id),
                       $5, $6, $7, LEAST($8::timestamptz, statement_timestamp())
                FROM target AS t
                RETURNING connection_id
            ), touched AS (
                UPDATE mcp_connect_requests AS r SET last_used_at = statement_timestamp()
                FROM inserted AS i
                WHERE r.connection_id = i.connection_id
                  AND (r.last_used_at IS NULL OR r.last_used_at < statement_timestamp() - interval '5 minutes')
                RETURNING r.connection_id
            )
            SELECT count(*)::int AS stored FROM inserted
        """
        const val CLAIM_BATCH = """
            INSERT INTO mcp_connection_activity_batches (batch_key) VALUES ($1) ON CONFLICT DO NOTHING
        """
        const val PURGE_BATCH_KEYS = """
            DELETE FROM mcp_connection_activity_batches WHERE batch_key IN (
                SELECT batch_key FROM mcp_connection_activity_batches
                WHERE received_at < statement_timestamp() - interval '1 day' LIMIT $1
            )
        """
        const val OWNED = """
            SELECT 1 FROM mcp_connect_requests WHERE party_id = $1 AND connection_id = $2
        """
        const val PAGE = """
            SELECT a.id, a.tool, a.capability, a.outcome, a.occurred_at
            FROM mcp_connection_activity AS a
            JOIN mcp_connect_requests AS r ON r.connection_id = a.connection_id
            WHERE r.party_id = $1 AND a.connection_id = $2
              AND ($3::timestamptz IS NULL OR (a.occurred_at, a.id) < ($3::timestamptz, $4::bigint))
            ORDER BY a.occurred_at DESC, a.id DESC
            LIMIT $5
        """
        const val PURGE = """
            DELETE FROM mcp_connection_activity WHERE id IN (
                SELECT id FROM mcp_connection_activity
                WHERE occurred_at < statement_timestamp() - interval '90 days'
                ORDER BY occurred_at LIMIT $1
            )
        """
        const val ERASE = """
            DELETE FROM mcp_connection_activity WHERE connection_id IN (
                SELECT connection_id FROM mcp_connect_requests WHERE party_id = $1 AND connection_id IS NOT NULL
            )
        """
        const val TOMBSTONE = """
            INSERT INTO mcp_connection_activity_erased_parties (party_id) VALUES ($1) ON CONFLICT DO NOTHING
        """
        const val FORGET_LAST_USE = """
            UPDATE mcp_connect_requests SET last_used_at = NULL WHERE party_id = $1 AND last_used_at IS NOT NULL
        """
    }
}
