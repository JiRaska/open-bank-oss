// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.courtnotification

import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.PRAGUE
import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.isds.update
import com.openbank.legalprocess.reply.LegalBasis
import com.openbank.legalprocess.reply.PostgresReplyStore
import com.openbank.legalprocess.reply.ReplyActor
import com.openbank.legalprocess.reply.ReplyDraftInput
import com.openbank.legalprocess.reply.ReplyMissing
import com.openbank.legalprocess.reply.ReplyRefusal
import com.openbank.legalprocess.reply.ReplyRefused
import com.openbank.legalprocess.reply.ReplyView
import com.openbank.legalprocess.reply.StatutoryDraft
import com.openbank.legalprocess.review.IsdsEnvelopeExtraction
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** Where an obligation stands. Derived from its replies on every read, never stored. */
enum class CourtNotificationStatus {
    /** No live draft: an officer must draft the notice. */
    OPEN,

    /** A draft or an approved notice exists and has not left yet. */
    DRAFTED,

    /** Sent; ISDS delivery is not yet ACCEPTED or FICTION. */
    SENT,

    /** Delivered (accepted or by fiction): the obligation is discharged. */
    DELIVERED,
}

/** Outcome of recording one event. */
data class RecordedTrigger(val duplicate: Boolean, val courts: Int)

internal data class CourtNotificationView(
    val notificationId: UUID,
    val kind: CourtNotificationKind,
    val requestId: UUID,
    val accountId: UUID,
    val otherAccountId: UUID?,
    val receiptId: UUID,
    val dueDate: LocalDate,
    val status: CourtNotificationStatus,
    val overdue: Boolean,
    val escalatedAt: OffsetDateTime?,
    val replyId: UUID?,
)

/** Measured obligation SLA: open counts and the age of the oldest overdue one. */
internal data class CourtNotificationSla(val open: Long, val overdue: Long, val oldestOverdueSeconds: Double)

/**
 * Court-notification obligations (o.s.ř. §304c(1), #18099). One short JDBC transaction per
 * method; every staff read and write is audited in that transaction. An obligation whose court
 * notice is restricted is invisible (404) to an actor without restricted clearance, exactly like a
 * reply. The notice itself is drafted, approved and sent by [PostgresReplyStore] and the reply
 * send worker: this class never talks to ISDS and never chooses a recipient.
 */
@ApplicationScoped
@Suppress("TooManyFunctions")
internal class PostgresCourtNotifications(
    private val dataSource: DataSource,
    private val verifier: IsdsSignatureVerifier,
    private val replies: PostgresReplyStore,
    private val clock: Clock,
) {
    /**
     * Records an event and one obligation per court. Idempotent on the producer's event id AND on
     * (request, kind): a redelivered or republished event creates nothing new.
     *
     * The courts are the senders of every court notice that legal intake attested for this debtor
     * and whose signature verified; one obligation per distinct sender data box (the latest such
     * notice pins it). A synthetic (ADR-0252) event is recorded with no obligation.
     */
    fun record(trigger: CourtNotificationTrigger, synthetic: Boolean): RecordedTrigger = transaction { db ->
        val known = db.query(
            "SELECT court_count FROM legal_court_notification_trigger WHERE event_id = ? OR (request_id = ? AND kind = ?)",
            trigger.eventId,
            trigger.requestId,
            trigger.kind.name,
        ) { if (next()) getInt(1) else null }
        if (known != null) return@transaction RecordedTrigger(duplicate = true, courts = known)
        val courts = if (synthetic) emptyList() else courts(db, trigger.partyId)
        val inserted = db.update(
            "INSERT INTO legal_court_notification_trigger (event_id, kind, request_id, party_id, account_id, " +
                "other_account_id, due_date, court_count, synthetic) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT DO NOTHING",
            trigger.eventId,
            trigger.kind.name,
            trigger.requestId,
            trigger.partyId,
            trigger.accountId,
            trigger.otherAccountId,
            trigger.dueDate,
            courts.size,
            synthetic,
        )
        if (inserted == 0) return@transaction RecordedTrigger(duplicate = true, courts = 0)
        courts.forEach { receiptId ->
            db.update(
                "INSERT INTO legal_court_notification (notification_id, event_id, receipt_id, due_date) " +
                    "VALUES (?, ?, ?, ?)",
                Ids.randomId(),
                trigger.eventId,
                receiptId,
                trigger.dueDate,
            )
        }
        RecordedTrigger(duplicate = false, courts = courts.size)
    }

    fun open(actor: ReplyActor, offset: Int): List<CourtNotificationView> = transaction { db ->
        val rows = db.query(
            "$SELECT_VIEW WHERE i.source_namespace = ANY(?) AND $CLEARED AND NOT $DISCHARGED " +
                "ORDER BY n.due_date, n.notification_id OFFSET ? LIMIT ?",
            today(),
            mailboxes(db, actor),
            actor.restrictedClearance,
            offset,
            PAGE_SIZE + 1,
        ) { buildList { while (next()) add(view()) } }
        audit(db, null, actor.subject, "LIST", rows.size)
        rows
    }

    fun detail(notificationId: UUID, actor: ReplyActor): CourtNotificationView = transaction { db ->
        val view = visible(db, notificationId, actor, lock = false)
        audit(db, notificationId, actor.subject, "READ", 1)
        view
    }

    /**
     * Drafts the notice for one obligation through the ordinary reply path: the recipient is the
     * verified sender of the court notice (no override), the deadline is the obligation's, the
     * basis must be a court basis the notice's triage allows, and the maker can never approve it.
     * At most one live (draft, approved or sent) notice per obligation.
     */
    fun draft(notificationId: UUID, actor: ReplyActor, input: ReplyDraftInput): ReplyView = transaction { db ->
        val obligation = visible(db, notificationId, actor, lock = true)
        if (input.legalBasis !in COURT_BASES) throw ReplyRefused(ReplyRefusal.BASIS_NOT_ALLOWED)
        if (obligation.status !=
            CourtNotificationStatus.OPEN
        ) {
            throw ReplyRefused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED)
        }
        val reply = replies.create(
            db,
            obligation.receiptId,
            actor,
            input,
            null,
            StatutoryDraft(obligation.dueDate) { c, replyId ->
                c.update(
                    "INSERT INTO legal_court_notification_reply (reply_id, notification_id) VALUES (?, ?)",
                    replyId,
                    notificationId,
                )
            },
        )
        audit(db, notificationId, actor.subject, "DRAFT", 1)
        reply
    }

    /** Escalates, once, every undischarged obligation past its due date. Returns how many. */
    fun escalateOverdue(): Int = transaction { db ->
        val escalated = db.query(
            "UPDATE legal_court_notification n SET escalated_at = clock_timestamp() " +
                "WHERE n.escalated_at IS NULL AND n.due_date < ? AND NOT $DISCHARGED RETURNING n.notification_id",
            today(),
        ) { buildList { while (next()) add(getObject(1, UUID::class.java)) } }
        escalated.forEach { audit(db, it, SWEEP_SUBJECT, "ESCALATE", 1) }
        escalated.size
    }

    fun measure(): CourtNotificationSla = transaction { db ->
        db.query(
            """
            SELECT count(*) FILTER (WHERE true),
                   count(*) FILTER (WHERE n.due_date < ?),
                   COALESCE(extract(epoch FROM clock_timestamp() -
                     ((min(n.due_date) FILTER (WHERE n.due_date < ?) + 1)::timestamp AT TIME ZONE 'Europe/Prague')), 0)
            FROM legal_court_notification n WHERE NOT $DISCHARGED
            """.trimIndent(),
            today(),
            today(),
        ) {
            check(next())
            CourtNotificationSla(getLong(1), getLong(2), getDouble(3))
        }
    }

    private fun courts(db: Connection, partyId: UUID): List<UUID> {
        val candidates = db.query(COURT_CANDIDATES, partyId) {
            buildList { while (next()) add(Triple(getObject(1, UUID::class.java), getString(2), getBytes(3))) }
        }
        // Newest first: the latest verified notice from each court pins that court's box.
        return candidates
            .mapNotNull { (receiptId, deliveryId, signed) ->
                IsdsEnvelopeExtraction.senderBox(signed, deliveryId, verifier)?.let { it to receiptId }
            }
            .distinctBy { it.first }
            .map { it.second }
    }

    private fun visible(db: Connection, notificationId: UUID, actor: ReplyActor, lock: Boolean): CourtNotificationView =
        db.query(
            "$SELECT_VIEW WHERE n.notification_id = ? AND i.source_namespace = ANY(?) AND $CLEARED" +
                if (lock) " FOR UPDATE OF n" else "",
            today(),
            notificationId,
            mailboxes(db, actor),
            actor.restrictedClearance,
        ) { if (next()) view() else throw ReplyMissing() }

    private fun today(): LocalDate = LocalDate.now(clock.withZone(PRAGUE))

    private fun mailboxes(db: Connection, actor: ReplyActor) =
        db.createArrayOf("text", actor.operator.mailboxes.toTypedArray())

    private fun audit(db: Connection, notificationId: UUID?, subject: String, action: String, count: Int) {
        db.update(
            "INSERT INTO legal_court_notification_audit (notification_id, actor_subject, action, result_count) " +
                "VALUES (?, ?, ?, ?)",
            notificationId,
            subject,
            action,
            count,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
        db.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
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

    companion object {
        const val PAGE_SIZE = 50
        const val SWEEP_SUBJECT = "system:court-notification-sweep"

        /** The bases a §304c notice to an enforcing court may cite. */
        val COURT_BASES = setOf(LegalBasis.COURT_EXECUTOR, LegalBasis.COURT_CIVIL_PROCEEDINGS)

        /** A notice SENT and delivered (accepted or by fiction) discharges the obligation. */
        private const val DISCHARGED = """EXISTS (SELECT 1 FROM legal_court_notification_reply l
            JOIN legal_reply r ON r.reply_id = l.reply_id
            WHERE l.notification_id = n.notification_id AND r.status = 'SENT'
              AND r.delivery_basis IN ('ACCEPTED', 'FICTION'))"""

        /**
         * Tipping-off: without clearance (the bound boolean), an obligation whose court notice is
         * triaged restricted does not exist.
         */
        private const val CLEARED = "(? OR NOT EXISTS (SELECT 1 FROM legal_receipt_classification c " +
            "WHERE c.receipt_id = n.receipt_id AND c.restricted))"

        /**
         * Parameter 1 = today (Prague). The latest linked reply decides the status; a WITHDRAWN
         * latest reply leaves the obligation OPEN for a new draft.
         */
        private const val SELECT_VIEW = """
            SELECT n.notification_id, n.receipt_id, n.due_date, n.escalated_at,
                   t.kind, t.request_id, t.account_id, t.other_account_id,
                   lr.reply_id, lr.status AS reply_status, lr.delivery_basis,
                   (n.due_date < ?) AS past_due
            FROM legal_court_notification n
            JOIN legal_court_notification_trigger t ON t.event_id = n.event_id
            JOIN legal_delivery_inbox i ON i.receipt_id = n.receipt_id
            LEFT JOIN LATERAL (
                SELECT r.reply_id, r.status, r.delivery_basis FROM legal_court_notification_reply l
                JOIN legal_reply r ON r.reply_id = l.reply_id
                WHERE l.notification_id = n.notification_id
                ORDER BY l.linked_at DESC, r.created_at DESC LIMIT 1
            ) lr ON true
        """

        /** Court notices attested (latest attestation) for this debtor whose message signature verified. */
        private const val COURT_CANDIDATES = """
            SELECT i.receipt_id, i.delivery_id, e.signed_message
            FROM legal_delivery_inbox i
            JOIN legal_isds_evidence e USING (evidence_id)
            JOIN LATERAL (
                SELECT a.debtor_party_id FROM legal_court_notice_attestation a
                WHERE a.receipt_id = i.receipt_id ORDER BY a.id DESC LIMIT 1
            ) a ON true
            JOIN LATERAL (
                SELECT c.status FROM legal_isds_signature_check c
                WHERE c.evidence_id = i.evidence_id AND c.artifact = 'MESSAGE' ORDER BY c.id DESC LIMIT 1
            ) sc ON true
            WHERE i.route_country = 'CZ' AND a.debtor_party_id = ? AND sc.status = 'VERIFIED'
            ORDER BY i.recorded_at DESC, i.receipt_id
        """
    }
}

private fun ResultSet.view(): CourtNotificationView {
    val replyStatus = getString("reply_status")
    val status = when {
        replyStatus == null || replyStatus == "WITHDRAWN" -> CourtNotificationStatus.OPEN
        replyStatus == "SENT" && getString("delivery_basis") in setOf("ACCEPTED", "FICTION") ->
            CourtNotificationStatus.DELIVERED
        replyStatus == "SENT" -> CourtNotificationStatus.SENT
        else -> CourtNotificationStatus.DRAFTED
    }
    return CourtNotificationView(
        notificationId = getObject("notification_id", UUID::class.java),
        kind = CourtNotificationKind.valueOf(getString("kind")),
        requestId = getObject("request_id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        otherAccountId = getObject("other_account_id", UUID::class.java),
        receiptId = getObject("receipt_id", UUID::class.java),
        dueDate = getObject("due_date", LocalDate::class.java),
        status = status,
        overdue = getBoolean("past_due") && status != CourtNotificationStatus.DELIVERED,
        escalatedAt = getObject("escalated_at", OffsetDateTime::class.java),
        replyId = getObject("reply_id", UUID::class.java),
    )
}
