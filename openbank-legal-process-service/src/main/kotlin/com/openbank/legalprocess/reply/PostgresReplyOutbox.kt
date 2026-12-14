// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.isds.DeliveryAssessment
import com.openbank.legalprocess.isds.IsdsDeliveryInfo
import com.openbank.legalprocess.isds.IsdsOutboundFile
import com.openbank.legalprocess.isds.IsdsOutboundMessage
import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.isds.update
import com.openbank.legalprocess.worm.EvidenceBackend
import com.openbank.legalprocess.worm.EvidenceKind
import com.openbank.legalprocess.worm.StoredEvidence
import com.openbank.libs.domain.identifiers.Ids
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** A claimed outbox row: the holder owns it until its lease expires. */
internal data class ReplyClaim(val replyId: UUID, val holder: UUID, val attempt: Int)

/** Everything needed to send one reply, loaded in a short read after the claim. */
internal data class ReplyPayload(
    val replyId: UUID,
    val message: IsdsOutboundMessage,
    /** First STARTED attempt, or null when nothing was ever sent towards ISDS. */
    val firstStartedAt: Instant?,
    /** Last STARTED attempt; with [firstStartedAt] it bounds when ISDS could have accepted a copy. */
    val lastStartedAt: Instant?,
    val receiptId: UUID,
)

internal enum class SentOutcome { RECORDED, ALREADY_RECORDED, DUPLICATE }

internal data class SentReply(val replyId: UUID, val isdsMessageId: String, val sentAt: Instant, val receiptId: UUID)

/**
 * Outbox and post-send state. Each method borrows a connection for one short statement or
 * transaction: nothing here is held across an ISDS HTTP call.
 */
@Suppress("TooManyFunctions")
internal class PostgresReplyOutbox(private val source: DataSource, private val sourceNamespace: String) {
    /**
     * Claims the next due PENDING row of this mailbox. The claim also pushes `next_attempt_at`
     * past lease + reconciliation grace, so a holder that dies mid-call is retried only after
     * ISDS has had time to list what it may have accepted.
     */
    fun claim(leaseTtl: Duration, retryAfter: Duration): ReplyClaim? {
        val holder = Ids.randomId()
        return source.connection.use { db ->
            db.query(
                """
                UPDATE legal_reply_outbox o
                SET lease_holder = ?, lease_expires_at = clock_timestamp() + ?::interval,
                    attempts = o.attempts + 1, next_attempt_at = clock_timestamp() + ?::interval
                WHERE o.reply_id = (
                    SELECT o2.reply_id FROM legal_reply_outbox o2
                    JOIN legal_reply r USING (reply_id)
                    JOIN legal_delivery_inbox i USING (receipt_id)
                    WHERE o2.state = 'PENDING' AND o2.next_attempt_at <= clock_timestamp()
                      AND (o2.lease_expires_at IS NULL OR o2.lease_expires_at < clock_timestamp())
                      AND i.source_namespace = ?
                    ORDER BY o2.next_attempt_at, o2.reply_id
                    LIMIT 1 FOR UPDATE OF o2 SKIP LOCKED)
                RETURNING o.reply_id, o.attempts
                """.trimIndent(),
                holder,
                interval(leaseTtl),
                interval(retryAfter),
                sourceNamespace,
            ) { if (next()) ReplyClaim(getObject(1, UUID::class.java), holder, getInt(2)) else null }
        }
    }

    fun payload(replyId: UUID): ReplyPayload = source.connection.use { db ->
        val reply = PostgresReplyStore.view(db, replyId)
        check(reply.status == ReplyStatus.APPROVED || reply.status == ReplyStatus.SENT)
        val files = db.query(
            "SELECT file_name, mime_type, content, content_sha256 FROM legal_reply_attachment WHERE reply_id = ? " +
                "ORDER BY position",
            replyId,
        ) {
            buildList {
                while (next()) {
                    val bytes = getBytes(3)
                    check(sha256Hex(bytes) == getString(4)) { "Reply attachment failed its hash check" }
                    add(IsdsOutboundFile(getString(1), getString(2), bytes))
                }
            }
        }
        val started = db.query(
            "SELECT min(recorded_at), max(recorded_at) FROM legal_reply_send_attempt WHERE reply_id = ? AND event = 'STARTED'",
            replyId,
        ) {
            next()
            getObject(1, OffsetDateTime::class.java)?.toInstant() to
                getObject(2, OffsetDateTime::class.java)?.toInstant()
        }
        ReplyPayload(
            replyId,
            IsdsOutboundMessage(
                reply.recipientBox,
                reply.annotation,
                reply.toHands,
                reply.recipientRefNumber,
                reply.senderRefNumber,
                PostgresReplyStore.senderIdent(replyId),
                files,
            ),
            started.first,
            started.second,
            reply.receiptId,
        )
    }

    /**
     * Records that a request is about to leave, under a still-valid lease. False when the lease
     * was lost: the caller must not send.
     */
    fun startAttempt(claim: ReplyClaim, requestSha256: String): Boolean = transaction { db ->
        if (!holdsLease(db, claim)) return@transaction false
        attemptEvent(db, claim, "STARTED", null, null, requestSha256)
        true
    }

    /**
     * Records the dmID ISDS returned (or that reconciliation found). The dmID is the truth even
     * when the lease expired meanwhile, so it is recorded regardless of the holder; a different
     * dmID already on the reply means ISDS holds two copies — reported, never overwritten.
     */
    fun recordSent(claim: ReplyClaim, isdsMessageId: String, recovered: Boolean): SentOutcome = transaction { db ->
        val existing = db.query(
            "SELECT r.isds_message_id FROM legal_reply r JOIN legal_reply_outbox o USING (reply_id) " +
                "WHERE r.reply_id = ? FOR UPDATE OF r, o",
            claim.replyId,
        ) {
            check(next())
            getString(1)
        }
        attemptEvent(db, claim, if (recovered) "RECOVERED" else "ACCEPTED", isdsMessageId, null, null)
        when (existing) {
            isdsMessageId -> SentOutcome.ALREADY_RECORDED
            null -> {
                db.update(
                    "UPDATE legal_reply SET status = 'SENT', version = version + 1, isds_message_id = ?, " +
                        "sent_at = clock_timestamp(), delivery_basis = 'PENDING', " +
                        "next_delivery_check_at = clock_timestamp() WHERE reply_id = ? AND status = 'APPROVED'",
                    isdsMessageId,
                    claim.replyId,
                ).also { check(it == 1) }
                db.update(
                    "UPDATE legal_reply_outbox SET state = 'SENT', lease_holder = NULL, lease_expires_at = NULL, " +
                        "last_failure_kind = NULL WHERE reply_id = ?",
                    claim.replyId,
                )
                db.update(
                    "INSERT INTO legal_reply_audit (reply_id, actor_subject, action, reply_version) " +
                        "SELECT reply_id, ?, 'SENT', version FROM legal_reply WHERE reply_id = ?",
                    SYSTEM_ACTOR,
                    claim.replyId,
                )
                SentOutcome.RECORDED
            }
            else -> SentOutcome.DUPLICATE
        }
    }

    /** Reconciliation found nothing in ISDS for an earlier attempt: it is safe to send again. */
    fun recordNotFound(claim: ReplyClaim) = transaction { db -> attemptEvent(db, claim, "NOT_FOUND", null, null, null) }

    /** A failed attempt. The row stays PENDING for a retry after backoff, or FAILED after [maxAttempts]. */
    fun recordFailure(claim: ReplyClaim, kind: String, backoff: Duration, maxAttempts: Int) = transaction { db ->
        attemptEvent(db, claim, "FAILED", null, kind, null)
        db.update(
            """
            UPDATE legal_reply_outbox SET last_failure_kind = ?, lease_holder = NULL, lease_expires_at = NULL,
                next_attempt_at = clock_timestamp() + ?::interval,
                state = CASE WHEN attempts >= ? THEN 'FAILED' ELSE state END
            WHERE reply_id = ? AND lease_holder = ? AND state = 'PENDING'
            """.trimIndent(),
            kind,
            interval(backoff),
            maxAttempts,
            claim.replyId,
            claim.holder,
        )
    }

    /**
     * Replies still APPROVED whose outbox row is parked FAILED: the sender has given up, but the
     * reply has not yet been settled as SEND_FAILED (#18747). Returned as claims so a final
     * reconciliation can record a recovered dmID against them.
     */
    fun parkedApproved(limit: Int): List<ReplyClaim> = source.connection.use { db ->
        db.query(
            "SELECT o.reply_id, o.attempts FROM legal_reply_outbox o JOIN legal_reply r USING (reply_id) " +
                "JOIN legal_delivery_inbox i USING (receipt_id) " +
                "WHERE o.state = 'FAILED' AND r.status = 'APPROVED' AND i.source_namespace = ? " +
                "ORDER BY o.created_at LIMIT ?",
            sourceNamespace,
            limit,
        ) {
            buildList {
                while (next()) add(ReplyClaim(getObject(1, UUID::class.java), Ids.randomId(), maxOf(1, getInt(2))))
            }
        }
    }

    /**
     * Settles a parked reply as SEND_FAILED. Only while the reply is still APPROVED and its outbox
     * row still FAILED (the database guard enforces the same); false when something else moved it.
     */
    fun markSendFailed(replyId: UUID): Boolean = transaction { db ->
        val parked = db.query(
            "SELECT 1 FROM legal_reply r JOIN legal_reply_outbox o USING (reply_id) " +
                "WHERE r.reply_id = ? AND r.status = 'APPROVED' AND o.state = 'FAILED' FOR UPDATE OF r, o",
            replyId,
        ) { next() }
        if (!parked) return@transaction false
        db.update(
            "UPDATE legal_reply SET status = 'SEND_FAILED', version = version + 1, " +
                "send_failed_at = clock_timestamp() WHERE reply_id = ? AND status = 'APPROVED'",
            replyId,
        ).also { check(it == 1) }
        db.update(
            "INSERT INTO legal_reply_audit (reply_id, actor_subject, action, reply_version) " +
                "SELECT reply_id, ?, 'SEND_FAILED', version FROM legal_reply WHERE reply_id = ?",
            SYSTEM_ACTOR,
            replyId,
        )
        true
    }

    fun sentWithoutSignedCopy(limit: Int): List<SentReply> = source.connection.use { db ->
        db.query(
            "SELECT r.reply_id, r.isds_message_id, r.sent_at, r.receipt_id FROM legal_reply r " +
                "JOIN legal_delivery_inbox i USING (receipt_id) " +
                "WHERE r.status = 'SENT' AND r.signed_message_key IS NULL " +
                "AND i.source_namespace = ? ORDER BY r.sent_at LIMIT ?",
            sourceNamespace,
            limit,
        ) { sentReplies() }
    }

    fun deliveryDue(limit: Int): List<SentReply> = source.connection.use { db ->
        db.query(
            "SELECT r.reply_id, r.isds_message_id, r.sent_at, r.receipt_id FROM legal_reply r " +
                "JOIN legal_delivery_inbox i USING (receipt_id) WHERE r.status = 'SENT' AND NOT r.delivery_final " +
                "AND r.next_delivery_check_at <= clock_timestamp() AND i.source_namespace = ? " +
                "ORDER BY r.next_delivery_check_at LIMIT ?",
            sourceNamespace,
            limit,
        ) { sentReplies() }
    }

    fun inboundOriginal(receiptId: UUID): ByteArray = source.connection.use { db ->
        db.query(
            "SELECT e.signed_message FROM legal_delivery_inbox i JOIN legal_isds_evidence e " +
                "USING (evidence_id) WHERE i.receipt_id = ?",
            receiptId,
        ) {
            check(next())
            getBytes(1)
        }
    }

    /** Indexes a WORM object. Idempotent; the same key with another digest is a hard failure. */
    fun indexEvidence(stored: StoredEvidence, kind: EvidenceKind, policy: String, backend: EvidenceBackend) =
        source.connection.use { db ->
            db.update(
                "INSERT INTO legal_worm_object (object_key, kind, content_sha256, size_bytes, retain_until, " +
                    "retention_policy, backend) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (object_key) DO NOTHING",
                stored.key,
                kind.name,
                stored.sha256,
                stored.size,
                stored.retainUntil,
                policy,
                backend.name,
            )
            val digest = db.query("SELECT content_sha256 FROM legal_worm_object WHERE object_key = ?", stored.key) {
                check(next())
                getString(1)
            }
            check(digest == stored.sha256) { "WORM index for ${stored.key} holds a different digest" }
        }

    fun recordSignedCopy(replyId: UUID, stored: StoredEvidence) = source.connection.use { db ->
        db.update(
            "UPDATE legal_reply SET signed_message_key = ?, signed_message_sha256 = ? " +
                "WHERE reply_id = ? AND signed_message_key IS NULL",
            stored.key,
            stored.sha256,
            replyId,
        )
    }

    /**
     * Appends a delivery-info version. Only a VERIFIED version moves the reply's delivery state;
     * an unverified one is kept as evidence and checked again later.
     */
    @Suppress("LongParameterList")
    fun appendDelivery(
        replyId: UUID,
        stored: StoredEvidence,
        verified: Boolean,
        info: IsdsDeliveryInfo?,
        assessment: DeliveryAssessment?,
        recheck: Duration,
    ) = transaction { db ->
        db.update(
            "INSERT INTO legal_reply_delivery_event (reply_id, object_key, content_sha256, signature_status, " +
                "message_status, delivery_time, acceptance_time) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (reply_id, content_sha256) DO NOTHING",
            replyId,
            stored.key,
            stored.sha256,
            if (verified) "VERIFIED" else "UNVERIFIED",
            info?.messageStatus?.toShort(),
            info?.deliveryTime?.atOffset(ZoneOffset.UTC),
            info?.acceptanceTime?.atOffset(ZoneOffset.UTC),
        )
        if (verified && info != null && assessment != null) {
            db.update(
                "UPDATE legal_reply SET delivery_basis = ?, delivery_time = ?, acceptance_time = ?, " +
                    "delivery_final = ?, next_delivery_check_at = clock_timestamp() + ?::interval WHERE reply_id = ?",
                assessment.basis.name.takeIf { it != "UNVERIFIED" } ?: "PENDING",
                info.deliveryTime?.atOffset(ZoneOffset.UTC),
                info.acceptanceTime?.atOffset(ZoneOffset.UTC),
                assessment.final,
                interval(recheck),
                replyId,
            )
        } else {
            db.update(
                "UPDATE legal_reply SET next_delivery_check_at = clock_timestamp() + ?::interval WHERE reply_id = ?",
                interval(recheck),
                replyId,
            )
        }
        db.update(
            "INSERT INTO legal_reply_audit (reply_id, actor_subject, action, reply_version) " +
                "SELECT reply_id, ?, 'DELIVERY', version FROM legal_reply WHERE reply_id = ?",
            SYSTEM_ACTOR,
            replyId,
        )
    }

    private fun holdsLease(db: Connection, claim: ReplyClaim): Boolean = db.query(
        "SELECT 1 FROM legal_reply_outbox WHERE reply_id = ? AND lease_holder = ? AND state = 'PENDING' " +
            "AND lease_expires_at > clock_timestamp() FOR UPDATE",
        claim.replyId,
        claim.holder,
    ) { next() }

    @Suppress("LongParameterList")
    private fun attemptEvent(
        db: Connection,
        claim: ReplyClaim,
        event: String,
        messageId: String?,
        failure: String?,
        requestSha256: String?,
    ) {
        db.update(
            "INSERT INTO legal_reply_send_attempt (reply_id, attempt, holder, event, isds_message_id, failure_kind, " +
                "request_sha256) VALUES (?, ?, ?, ?, ?, ?, ?)",
            claim.replyId,
            claim.attempt,
            claim.holder,
            event,
            messageId,
            failure,
            requestSha256,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> transaction(run: (Connection) -> T): T = source.connection.use { db ->
        db.autoCommit = false
        try {
            run(db).also { db.commit() }
        } catch (failure: Exception) {
            try {
                db.rollback()
            } catch (rollbackFailure: SQLException) {
                failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
    }

    private fun java.sql.ResultSet.sentReplies(): List<SentReply> = buildList {
        while (next()) {
            add(
                SentReply(
                    getObject(1, UUID::class.java),
                    getString(2),
                    getObject(3, OffsetDateTime::class.java).toInstant(),
                    getObject(4, UUID::class.java),
                ),
            )
        }
    }

    companion object {
        const val SYSTEM_ACTOR = "system:legal-reply-sender"

        private fun interval(duration: Duration) = "${duration.toSeconds()} seconds"
    }
}
