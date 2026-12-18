// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class ElevationConflictException(message: String) : RuntimeException(message)

internal data class AdminElevationAnchorInspection(val brokenAt: Long?, val localSeq: Long, val externalSeq: Long?)

/**
 * Server-side elevation records (ADR-0406 D3) and their hash-chained, append-only log (D4). Every
 * lifecycle change and every request made under an elevation appends one log row in the same
 * transaction; a row's `record_hash` covers its fields and the previous row's hash, so a deleted or
 * rewritten row breaks the chain ([verifyChain]).
 */
@Suppress("TooManyFunctions", "MagicNumber", "NestedBlockDepth")
@ApplicationScoped
internal class PostgresAdminElevationStore(
    private val dataSource: DataSource,
    private val externalAnchor: AdminElevationAnchorReader,
) {
    /** Replaced only by tests that need to move time past an expiry. */
    internal var clock: Clock = Clock.systemUTC()

    fun request(subject: String, request: ElevationRequest, requireApproval: Boolean, ttl: Duration): AdminElevation =
        transaction { db ->
            // ADR-0406 D7: a restricted scope is never self-granted, whatever the caller passed.
            check(!request.restricted || requireApproval) { "a restricted elevation always requires approval" }
            if (open(db, subject) != null) throw ElevationConflictException("an elevation is already open")
            val now = Instant.now(clock)
            val id = Ids.newId()
            val granted = if (requireApproval) null else now
            db.prepareStatement(
                """
                INSERT INTO legal_admin_elevation
                  (elevation_id, subject, roles, access, reason, ticket_ref, status, requested_at, granted_at, expires_at, restricted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, id)
                it.setString(2, subject)
                it.setArray(3, db.createArrayOf("text", request.roles.toTypedArray()))
                it.setString(4, request.access.name)
                it.setString(5, request.reason)
                it.setString(6, request.ticketRef)
                it.setString(
                    7,
                    if (requireApproval) ElevationStatus.PENDING_APPROVAL.name else ElevationStatus.ACTIVE.name,
                )
                it.setTimestamp(8, Timestamp.from(now))
                it.setTimestamp(9, granted?.let(Timestamp::from))
                it.setTimestamp(10, granted?.plus(ttl)?.let(Timestamp::from))
                it.setBoolean(11, request.restricted)
                it.executeUpdate()
            }
            val created = byId(db, id)!!
            append(db, created, "REQUESTED", subject)
            if (!requireApproval) append(db, created, "GRANTED", subject)
            created
        }

    /** Approval with a fixed [ttl] and no restricted acknowledgement, so a restricted row is refused. */
    fun approve(id: UUID, approver: String, ttl: Duration): AdminElevation =
        approve(id, approver, acknowledgedRestricted = false) { ttl }

    /**
     * The HTTP path. A restricted row is approvable in every environment (ADR-0406 D7), an ordinary
     * one only where approval is required.
     */
    fun approve(
        id: UUID,
        approver: String,
        settings: AdminElevationSettings,
        acknowledgedRestricted: Boolean,
    ): AdminElevation = approve(id, approver, acknowledgedRestricted) { restricted ->
        settings.ttlFor(restricted).takeIf { settings.approvalRequired(restricted) }
    }

    /**
     * Approves a pending elevation. [ttlFor] answers the TTL for the row's scope, null when that scope
     * is not approvable here. [acknowledgedRestricted] must equal the row's own flag, so nobody
     * approves tipping-off access without having been told that this is what it is.
     */
    private fun approve(
        id: UUID,
        approver: String,
        acknowledgedRestricted: Boolean,
        ttlFor: (Boolean) -> Duration?,
    ): AdminElevation = transaction { db ->
        val pending = byId(db, id, forUpdate = true) ?: throw NoSuchElementException()
        val grantTtl = ttlFor(pending.restricted) ?: throw NoSuchElementException()
        if (pending.status != ElevationStatus.PENDING_APPROVAL) {
            throw ElevationConflictException("elevation is not pending")
        }
        if (pending.subject == approver) {
            throw ElevationConflictException("the requester cannot approve their own elevation")
        }
        if (pending.restricted != acknowledgedRestricted) {
            throw ElevationConflictException("the approval must acknowledge whether the request is restricted")
        }
        val now = Instant.now(clock)
        db.prepareStatement(
            "UPDATE legal_admin_elevation SET status = 'ACTIVE', approved_by = ?, granted_at = ?, expires_at = ? WHERE elevation_id = ?",
        ).use {
            it.setString(1, approver)
            it.setTimestamp(2, Timestamp.from(now))
            it.setTimestamp(3, Timestamp.from(now.plus(grantTtl)))
            it.setObject(4, id)
            it.executeUpdate()
        }
        val active = byId(db, id)!!
        append(db, active, "APPROVED", approver)
        append(db, active, "GRANTED", approver)
        active
    }

    /**
     * A second ADMIN refuses a pending elevation (ADR-0406 D1, slice 2). Maker is never checker:
     * the requester cannot reject (or approve) their own; they withdraw it with [end] instead.
     */
    fun reject(id: UUID, rejector: String, settings: AdminElevationSettings): AdminElevation = transaction { db ->
        val pending = byId(db, id, forUpdate = true) ?: throw NoSuchElementException()
        if (!settings.approvalRequired(pending.restricted)) throw NoSuchElementException()
        if (pending.status != ElevationStatus.PENDING_APPROVAL) {
            throw ElevationConflictException("elevation is not pending")
        }
        if (pending.subject == rejector) {
            throw ElevationConflictException("the requester cannot decide their own elevation")
        }
        close(db, pending, rejector)
    }

    /**
     * Every elevation awaiting a second admin, oldest first (the approver inbox). Restricted
     * ones always need that person; ordinary ones only where [ordinaryApproval] is on.
     */
    fun pending(ordinaryApproval: Boolean): List<AdminElevation> = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT * FROM legal_admin_elevation WHERE status = 'PENDING_APPROVAL' " +
                "AND (restricted OR ?) ORDER BY requested_at, elevation_id LIMIT ?",
        ).use {
            it.setBoolean(1, ordinaryApproval)
            it.setInt(2, MAX_PENDING)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) row(rs) else null }.toList() }
        }
    }

    /**
     * Admission of a request another service (account, balance) is serving under [id] for
     * [callerSubject]. Same linearised check-and-audit as an in-process use ([recordUse]); the
     * path is prefixed with the calling service so the chain says where the use happened. Null
     * means refused: unknown id, another admin's id, ended or expired.
     */
    fun recordRemoteUse(
        id: UUID,
        callerSubject: String,
        service: String,
        method: String,
        path: String,
    ): AdminElevation? {
        val elevation = dataSource.connection.use { db -> byId(db, id) } ?: return null
        if (elevation.subject != callerSubject) return null
        return if (recordUse(elevation, callerSubject, method, "$service:$path")) elevation else null
    }

    /** The subject's open (pending or active) elevation; an ACTIVE one past expiry is closed first. */
    fun current(subject: String): AdminElevation? = transaction { db -> open(db, subject) }

    fun end(subject: String): AdminElevation? = transaction { db ->
        val open = open(db, subject) ?: return@transaction null
        close(db, open, subject)
    }

    /** The live elevation for [subject], or null. Read-only: the augmentor calls this per request. */
    fun live(subject: String): AdminElevation? = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT * FROM legal_admin_elevation WHERE subject = ? AND status = 'ACTIVE' AND expires_at > ?",
        ).use {
            it.setString(1, subject)
            it.setTimestamp(2, Timestamp.from(Instant.now(clock)))
            it.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
        }
    }

    /**
     * The final admission point for a request carrying an elevation from the security augmentor.
     * Locking the row, checking its live state and subject binding, and appending the audit row in
     * one transaction linearizes admission against [end] and expiry. `false` means the request
     * must be refused before its resource handler runs; audit/database errors still throw.
     * A successful post-audit expiry check is the authorization point: an end or expiry ordered
     * after it does not retract a request already admitted to its handler.
     */
    fun recordUse(
        elevation: AdminElevation,
        callerSubject: String,
        method: String,
        path: String,
        caseId: UUID? = null,
    ): Boolean = transaction { db ->
        val current = byId(db, elevation.id, forUpdate = true) ?: return@transaction false
        if (current != elevation || current.subject != callerSubject) return@transaction false
        if (!current.liveAt(Instant.now(clock))) {
            if (current.status == ElevationStatus.ACTIVE) {
                // This is an attempted use discovered expired at admission: retain the audit row,
                // then close the grant and refuse the request before its handler runs.
                append(db, current, "REQUEST", callerSubject, method, path.take(MAX_PATH), caseId)
                close(db, current, "system:expiry")
            }
            return@transaction false
        }
        append(db, current, "REQUEST", callerSubject, method, path.take(MAX_PATH), caseId)
        // append() may wait for the chain-wide advisory lock. Recheck after it so such a wait
        // cannot admit a grant that expired meanwhile; the request attempt remains audited.
        if (!current.liveAt(Instant.now(clock))) {
            close(db, current, "system:expiry")
            return@transaction false
        }
        true
    }

    /**
     * Recomputes every hash under the writer lock, then requires the exact head to be durably
     * present in audit-service. The local V13 head only serialises writers: privileged tampering
     * can rewrite it, so it is never independent evidence. An absent or different external
     * watermark is not intact (including a pre-migration truncated chain).
     */
    fun verifyChain(): Long? = inspectAnchor().brokenAt

    fun inspectAnchor(): AdminElevationAnchorInspection {
        // Never hold a JDBC connection across the audit-service request. If an append commits
        // between the local snapshot and the remote read, confirm the snapshot is still current
        // and retry rather than reporting that legitimate race as tampering.
        repeat(VERIFY_RACE_RETRIES) {
            val snapshot = transaction { db ->
                lockChain(db)
                val head = chainHead(db)
                head to localBreak(db, head)
            }
            val head = snapshot.first
            snapshot.second?.let {
                return AdminElevationAnchorInspection(it, head.first, null)
            }
            val external = externalAnchor.head()
            val stillCurrent = transaction { db ->
                lockChain(db)
                chainHead(db) == head
            }
            if (!stillCurrent) return@repeat
            val brokenAt = when {
                head.first == 0L && external == null -> null
                external == null || external.seq != head.first || external.hash != head.second -> head.first
                else -> null
            }
            return AdminElevationAnchorInspection(brokenAt, head.first, external?.seq)
        }
        val currentHead = transaction { db -> chainHead(db).first }
        return AdminElevationAnchorInspection(currentHead, currentHead, null)
    }

    private fun localBreak(db: Connection, head: Pair<Long, String>): Long? = db.createStatement().use { st ->

        st.executeQuery("SELECT * FROM legal_admin_elevation_log ORDER BY seq").use { rs ->
            var prev = GENESIS
            var lastSeq: Long? = null
            while (rs.next()) {
                val seq = rs.getLong("seq")
                val expected = hash(
                    prev,
                    listOf(
                        rs.getString("elevation_id"), rs.getString("event"), rs.getString("actor_subject"),
                        rs.getString("http_method").orEmpty(), rs.getString("path").orEmpty(),
                        (rs.getArray("roles").array as Array<*>).joinToString(","), rs.getString("access"),
                        rs.getString("reason"), rs.getString("ticket_ref"),
                        rs.getTimestamp("expires_at")?.toInstant()?.toString().orEmpty(),
                        rs.getTimestamp("recorded_at").toInstant().toString(),
                    ) + restrictedFields(rs.getBoolean("restricted"), rs.getObject("case_id", UUID::class.java)),
                )
                if (rs.getString("prev_hash") != prev ||
                    rs.getString("record_hash") != expected
                ) {
                    return@use seq
                }
                prev = expected
                lastSeq = seq
            }
            val actualSeq = lastSeq ?: 0L
            if (actualSeq != head.first) return@use actualSeq
            if (prev != head.second) lastSeq else null
        }
    }

    private fun open(db: Connection, subject: String): AdminElevation? {
        val row = db.prepareStatement(
            "SELECT * FROM legal_admin_elevation WHERE subject = ? AND status IN ('PENDING_APPROVAL', 'ACTIVE') FOR UPDATE",
        ).use {
            it.setString(1, subject)
            it.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
        } ?: return null
        if (row.status == ElevationStatus.ACTIVE && !row.liveAt(Instant.now(clock))) {
            close(db, row, "system:expiry")
            return null
        }
        return row
    }

    private fun close(db: Connection, elevation: AdminElevation, actor: String): AdminElevation {
        db.prepareStatement(
            "UPDATE legal_admin_elevation SET status = 'ENDED', ended_at = ? WHERE elevation_id = ?",
        ).use {
            it.setTimestamp(1, Timestamp.from(Instant.now(clock)))
            it.setObject(2, elevation.id)
            it.executeUpdate()
        }
        val ended = byId(db, elevation.id)!!
        append(db, ended, "ENDED", actor)
        return ended
    }

    private fun byId(db: Connection, id: UUID, forUpdate: Boolean = false): AdminElevation? = db.prepareStatement(
        "SELECT * FROM legal_admin_elevation WHERE elevation_id = ?" + if (forUpdate) " FOR UPDATE" else "",
    ).use {
        it.setObject(1, id)
        it.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
    }

    private fun append(
        db: Connection,
        e: AdminElevation,
        event: String,
        actor: String,
        method: String? = null,
        path: String? = null,
        caseId: UUID? = null,
    ) {
        // Only a restricted elevation's REQUEST rows carry a case id (ADR-0406 D7): the id, never content.
        val auditedCase = caseId?.takeIf { e.restricted && event == "REQUEST" }
        // Serialise appenders and verifiers so neither can observe a partially advanced chain.
        lockChain(db)
        // seq comes from the locked head, not an identity: a rolled-back append must leave no gap,
        // because audit-service accepts only head + 1.
        val (lastSeq, prev) = chainHead(db)
        val seq = Math.addExact(lastSeq, 1L)
        // Microsecond precision so the hashed instant equals what Postgres stores and returns.
        val recordedAt = Instant.now(clock).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val expires = e.expiresAt?.truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val recordHash = hash(
            prev,
            listOf(
                e.id.toString(), event, actor, method.orEmpty(), path.orEmpty(),
                e.roles.joinToString(
                    ",",
                ),
                e.access.name,
                e.reason, e.ticketRef, expires?.toString().orEmpty(), recordedAt.toString(),
            ) + restrictedFields(e.restricted, auditedCase),
        )
        db.prepareStatement(
            """
            INSERT INTO legal_admin_elevation_log
              (seq, elevation_id, event, actor_subject, http_method, path, roles, access, reason, ticket_ref, expires_at, recorded_at, prev_hash, record_hash, restricted, case_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use {
            it.setLong(1, seq)
            it.setObject(2, e.id)
            it.setString(3, event)
            it.setString(4, actor)
            it.setString(5, method)
            it.setString(6, path)
            it.setArray(7, db.createArrayOf("text", e.roles.toTypedArray()))
            it.setString(8, e.access.name)
            it.setString(9, e.reason)
            it.setString(10, e.ticketRef)
            it.setTimestamp(11, expires?.let(Timestamp::from))
            it.setTimestamp(12, Timestamp.from(recordedAt))
            it.setString(13, prev)
            it.setString(14, recordHash)
            it.setBoolean(15, e.restricted)
            it.setObject(16, auditedCase)
            check(it.executeUpdate() == 1) { "admin elevation audit row was not written" }
        }
        db.prepareStatement(
            "UPDATE legal_admin_elevation_chain_head SET last_seq = ?, last_hash = ? WHERE singleton = TRUE",
        ).use {
            it.setLong(1, seq)
            it.setString(2, recordHash)
            check(it.executeUpdate() == 1) { "admin elevation audit chain head is missing" }
        }
        enqueueExternalAnchor(db, e, event, actor, recordedAt, seq, prev, recordHash)
    }

    private fun enqueueExternalAnchor(
        db: Connection,
        elevation: AdminElevation,
        event: String,
        actor: String,
        recordedAt: Instant,
        seq: Long,
        previousHash: String,
        recordHash: String,
    ) {
        val eventId = Ids.newId()
        val payload = CanonicalJson.write(
            mapOf(
                "eventId" to eventId.toString(),
                "schemaVersion" to 1,
                "eventType" to EVENT_TYPE,
                "aggregateType" to "LEGAL_ADMIN_ELEVATION",
                "aggregateId" to elevation.id.toString(),
                "actorId" to actor,
                "actorType" to if (actor.startsWith("system:")) "SYSTEM" else "HUMAN",
                "sourceService" to PRODUCER,
                "occurredAt" to recordedAt.toString(),
                "producer" to PRODUCER,
                "seq" to seq,
                "prevHash" to previousHash,
                "hash" to recordHash,
                "operation" to event,
            ),
        )
        db.prepareStatement(
            """
            INSERT INTO legal_admin_elevation_anchor_outbox (event_id, seq, hash, payload)
            VALUES (?, ?, ?, ?)
            """.trimIndent(),
        ).use {
            it.setObject(1, eventId)
            it.setLong(2, seq)
            it.setString(3, recordHash)
            it.setString(4, payload)
            it.executeUpdate()
        }
    }

    private fun lockChain(db: Connection) {
        db.createStatement().use {
            it.execute("SELECT pg_advisory_xact_lock(hashtext('legal_admin_elevation_log'))")
        }
    }

    private fun chainHead(db: Connection): Pair<Long, String> = db.createStatement().use { st ->
        st.executeQuery(
            "SELECT last_seq, last_hash FROM legal_admin_elevation_chain_head WHERE singleton = TRUE",
        ).use { rs ->
            check(rs.next()) { "admin elevation audit chain head is missing" }
            rs.getLong(1) to rs.getString(2)
        }
    }

    private fun row(rs: ResultSet) = AdminElevation(
        id = rs.getObject("elevation_id", UUID::class.java),
        subject = rs.getString("subject"),
        roles = (rs.getArray("roles").array as Array<*>).map { it.toString() },
        access = ElevationAccess.valueOf(rs.getString("access")),
        reason = rs.getString("reason"),
        ticketRef = rs.getString("ticket_ref"),
        status = ElevationStatus.valueOf(rs.getString("status")),
        requestedAt = rs.getTimestamp("requested_at").toInstant(),
        approvedBy = rs.getString("approved_by"),
        grantedAt = rs.getTimestamp("granted_at")?.toInstant(),
        expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
        restricted = rs.getBoolean("restricted"),
    )

    @Suppress("TooGenericExceptionCaught")
    private fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
        db.autoCommit = false
        try {
            run(db).also { db.commit() }
        } catch (e: Throwable) {
            db.rollback()
            throw e
        }
    }

    private companion object {
        const val MAX_PATH = 512
        const val MAX_PENDING = 200
        const val PRODUCER = "legal-process-service"
        const val EVENT_TYPE = "ADMIN_ELEVATION_AUDIT_COMMITTED"
        const val VERIFY_RACE_RETRIES = 8
        val GENESIS = "0".repeat(64)

        /**
         * Hashed only when restricted, so every pre-V15 (non-restricted) row keeps its exact hash and
         * the existing chain and external watermark still verify.
         */
        fun restrictedFields(restricted: Boolean, caseId: UUID?): List<String> =
            if (restricted) listOf("restricted", caseId?.toString().orEmpty()) else emptyList()

        fun hash(prev: String, fields: List<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(prev.toByteArray(Charsets.UTF_8))
            // Length-prefixed fields: no separator can make two different rows hash alike.
            fields.forEach { f ->
                val bytes = f.toByteArray(Charsets.UTF_8)
                digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
