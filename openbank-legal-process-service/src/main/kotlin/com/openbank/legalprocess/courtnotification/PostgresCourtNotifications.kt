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
import org.eclipse.microprofile.config.inject.ConfigProperty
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
    /** No court is known yet: legal must find it by hand; re-matched when a notice is attested. */
    UNMATCHED,

    /** Courts were found later for this placeholder; the per-court obligations carry the duty. */
    REMATCHED,

    /** No live notice: an officer must draft one. */
    OPEN,

    /** A draft or an approved notice exists and has not left yet. */
    DRAFTED,

    /** Sent; ISDS delivery is not yet ACCEPTED or FICTION. */
    SENT,

    /**
     * Sending failed, ISDS reported the notice undeliverable, or delivery has been pending longer than
     * `legal.court-notification.redraft-after-days`: a new notice may be drafted.
     */
    UNDELIVERED,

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
    val receiptId: UUID?,
    val dueDate: LocalDate,
    val status: CourtNotificationStatus,
    val overdue: Boolean,
    val escalatedAt: OffsetDateTime?,
    val replyId: UUID?,
)

/** Measured obligation SLA: open counts, unmatched duties and the age of the oldest overdue one. */
internal data class CourtNotificationSla(
    val open: Long,
    val overdue: Long,
    val oldestOverdueSeconds: Double,
    val unmatched: Long,
)

/** Tunables that are engineering defaults awaiting counsel (service CLAUDE.md). */
internal data class CourtNotificationPolicy(val redraftAfterDays: Int, val noticeMaxAgeDays: Int)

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
    private val policy: CourtNotificationPolicy,
) {
    @jakarta.inject.Inject
    constructor(
        dataSource: DataSource,
        verifier: IsdsSignatureVerifier,
        replies: PostgresReplyStore,
        clock: Clock,
        @ConfigProperty(name = "legal.court-notification.redraft-after-days", defaultValue = "30") redraftAfterDays:
        Int,
        @ConfigProperty(name = "legal.court-notification.notice-max-age-days", defaultValue = "1095") maxAgeDays: Int,
    ) : this(dataSource, verifier, replies, clock, CourtNotificationPolicy(redraftAfterDays, maxAgeDays))

    /**
     * Records an event and one obligation per court. Idempotent on the producer's event id AND on
     * (request, kind, other account): a redelivered or republished event creates nothing new.
     *
     * The courts are the senders of court notices that legal intake attested for this debtor,
     * whose signature verified and that are younger than `notice-max-age-days`; one obligation per
     * distinct sender data box (the latest such notice pins it). No court found ⇒ one durable
     * UNMATCHED placeholder. A synthetic (ADR-0252) event is recorded with no obligation at all.
     */
    fun record(trigger: CourtNotificationTrigger, synthetic: Boolean): RecordedTrigger = transaction { db ->
        if (known(db, trigger)) return@transaction RecordedTrigger(duplicate = true, courts = 0)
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
        if (!synthetic) {
            courts.ifEmpty { listOf(null) }.forEach { obligation(db, trigger.eventId, it, trigger.dueDate) }
        }
        RecordedTrigger(duplicate = false, courts = courts.size)
    }

    fun open(actor: ReplyActor, offset: Int): List<CourtNotificationView> = transaction { db ->
        val rows = db.query(
            "$SELECT_VIEW WHERE $VISIBLE AND $UNDISCHARGED ORDER BY n.due_date, n.notification_id OFFSET ? LIMIT ?",
            today(),
            policy.redraftAfterDays,
            mailboxes(db, actor),
            actor.restrictedCaseId,
            actor.restrictedClearance,
            offset,
            PAGE_SIZE + 1,
        ) { buildList { while (next()) add(view()) } }
        audit(db, null, actor.subject, "LIST", rows.size)
        rows
    }

    /**
     * Open "courts unknown" duties. They carry no court notice, so no mailbox scopes them, and
     * their existence reveals that a debtor holds a protected account: restricted by default.
     * Only callers the resource admits (supervisor or counsel, action
     * `legal.court-notification.unmatched.read`) reach this, and without `legal:restricted` they
     * see none.
     */
    fun unmatched(actor: ReplyActor, offset: Int): List<CourtNotificationView> = transaction { db ->
        val rows = if (actor.restrictedCaseId != null || !actor.restrictedClearance) {
            emptyList()
        } else {
            db.query(
                "$SELECT_VIEW WHERE n.receipt_id IS NULL AND $UNDISCHARGED " +
                    "ORDER BY n.due_date, n.notification_id OFFSET ? LIMIT ?",
                today(),
                policy.redraftAfterDays,
                offset,
                PAGE_SIZE + 1,
            ) { buildList { while (next()) add(view()) } }
        }
        audit(db, null, actor.subject, "LIST", rows.size)
        rows
    }

    fun detail(notificationId: UUID, actor: ReplyActor): CourtNotificationView = transaction { db ->
        val view = visible(db, notificationId, actor)
        audit(db, notificationId, actor.subject, "READ", 1)
        view
    }

    /**
     * Drafts the notice for one obligation through the ordinary reply path: the recipient is the
     * verified sender of the court notice (no override), the deadline is the obligation's, the
     * basis must be a court basis the notice's triage allows, and the maker can never approve it.
     * At most one live notice per obligation; an UNDELIVERED one may be replaced.
     */
    fun draft(notificationId: UUID, actor: ReplyActor, input: ReplyDraftInput): ReplyView = transaction { db ->
        db.query(
            "SELECT n.notification_id FROM legal_court_notification n " +
                "JOIN legal_delivery_inbox i ON i.receipt_id = n.receipt_id " +
                "WHERE n.notification_id = ? AND $VISIBLE FOR UPDATE OF n",
            notificationId,
            mailboxes(db, actor),
            actor.restrictedCaseId,
            actor.restrictedClearance,
        ) { if (!next()) throw ReplyMissing() }
        // Read the latest reply in a new statement after acquiring the obligation lock.
        val obligation = visible(db, notificationId, actor)
        val receiptId = obligation.receiptId ?: throw ReplyRefused(ReplyRefusal.RECIPIENT_UNPINNED)
        if (input.legalBasis !in COURT_BASES) throw ReplyRefused(ReplyRefusal.BASIS_NOT_ALLOWED)
        if (obligation.status !in DRAFTABLE) throw ReplyRefused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED)
        val link = StatutoryDraft(obligation.dueDate) { c, replyId ->
            c.update(
                "INSERT INTO legal_court_notification_reply (reply_id, notification_id) VALUES (?, ?)",
                replyId,
                notificationId,
            )
        }
        val reply = replies.create(db, receiptId, actor, input, null, link)
        audit(db, notificationId, actor.subject, "DRAFT", 1)
        reply
    }

    /** Escalates, once, every undischarged obligation past its due date. Returns how many. */
    fun escalateOverdue(): Int = transaction { db ->
        val escalated = db.query(
            "UPDATE legal_court_notification n SET escalated_at = clock_timestamp() " +
                "WHERE n.escalated_at IS NULL AND n.due_date < ? AND $UNDISCHARGED RETURNING n.notification_id",
            today(),
        ) { buildList { while (next()) add(getObject(1, UUID::class.java)) } }
        escalated.forEach { audit(db, it, SWEEP_SUBJECT, "ESCALATE", 1) }
        escalated.size
    }

    /**
     * Re-matches every UNMATCHED placeholder: when a court notice for its debtor has since been
     * attested, per-court obligations are created (same due date) and the placeholder is resolved.
     * Returns how many placeholders were resolved.
     */
    fun rematch(): Int = transaction { db ->
        val open = db.query(
            "SELECT n.notification_id, n.event_id, n.due_date, t.party_id FROM legal_court_notification n " +
                "JOIN legal_court_notification_trigger t ON t.event_id = n.event_id " +
                "WHERE n.receipt_id IS NULL AND n.resolved_at IS NULL FOR UPDATE OF n",
        ) {
            buildList {
                while (next()) {
                    add(Placeholder(uuid(1), uuid(2), getObject(3, LocalDate::class.java), uuid(4)))
                }
            }
        }
        open.count { placeholder ->
            val courts = courts(db, placeholder.partyId)
            if (courts.isNotEmpty()) {
                courts.forEach { obligation(db, placeholder.eventId, it, placeholder.dueDate) }
                db.update(
                    "UPDATE legal_court_notification SET resolved_at = clock_timestamp() WHERE notification_id = ?",
                    placeholder.notificationId,
                )
                audit(db, placeholder.notificationId, SWEEP_SUBJECT, "REMATCH", courts.size)
            }
            courts.isNotEmpty()
        }
    }

    fun measure(): CourtNotificationSla = transaction { db ->
        db.query(
            """
            SELECT count(*),
                   count(*) FILTER (WHERE n.due_date < ?),
                   COALESCE(extract(epoch FROM clock_timestamp() -
                     ((min(n.due_date) FILTER (WHERE n.due_date < ?) + 1)::timestamp AT TIME ZONE 'Europe/Prague')), 0),
                   count(*) FILTER (WHERE n.receipt_id IS NULL)
            FROM legal_court_notification n WHERE $UNDISCHARGED
            """.trimIndent(),
            today(),
            today(),
        ) {
            check(next())
            CourtNotificationSla(getLong(1), getLong(2), getDouble(3), getLong(4))
        }
    }

    private class Placeholder(val notificationId: UUID, val eventId: UUID, val dueDate: LocalDate, val partyId: UUID)

    private fun known(db: Connection, trigger: CourtNotificationTrigger): Boolean = db.query(
        "SELECT 1 FROM legal_court_notification_trigger WHERE event_id = ? OR " +
            "(request_id = ? AND kind = ? AND other_account_id IS NOT DISTINCT FROM ?)",
        trigger.eventId,
        trigger.requestId,
        trigger.kind.name,
        trigger.otherAccountId,
    ) { next() }

    private fun obligation(db: Connection, eventId: UUID, receiptId: UUID?, due: LocalDate) {
        db.update(
            "INSERT INTO legal_court_notification (notification_id, event_id, receipt_id, due_date) " +
                "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
            Ids.randomId(),
            eventId,
            receiptId,
            due,
        )
    }

    private fun courts(db: Connection, partyId: UUID): List<UUID> {
        val candidates = db.query(COURT_CANDIDATES, partyId, policy.noticeMaxAgeDays) {
            buildList { while (next()) add(Triple(uuid(1), getString(2), getBytes(3))) }
        }
        // Newest first: the latest verified notice from each court pins that court's box.
        return candidates
            .mapNotNull { (receiptId, deliveryId, signed) ->
                IsdsEnvelopeExtraction.senderBox(signed, deliveryId, verifier)?.let { it to receiptId }
            }
            .distinctBy { it.first }
            .map { it.second }
    }

    private fun visible(db: Connection, notificationId: UUID, actor: ReplyActor): CourtNotificationView = db.query(
        "$SELECT_VIEW WHERE n.notification_id = ? AND $VISIBLE",
        today(),
        policy.redraftAfterDays,
        notificationId,
        mailboxes(db, actor),
        actor.restrictedCaseId,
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

        /** Serializes requeue with drafting a replacement. A superseded notice stays failed. */
        fun lockCurrentReply(db: Connection, replyId: UUID) {
            val notificationId = db.query(
                "SELECT n.notification_id FROM legal_court_notification n " +
                    "JOIN legal_court_notification_reply l USING (notification_id) " +
                    "WHERE l.reply_id = ? FOR UPDATE OF n",
                replyId,
            ) { if (next()) uuid(1) else null } ?: return
            val latestReply = db.query(
                "$LATEST_REPLY WHERE l.notification_id = ? $LATEST_REPLY_ORDER",
                notificationId,
            ) {
                check(next())
                uuid(1)
            }
            if (latestReply != replyId) throw ReplyRefused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED)
        }

        /** The outer reply must have alias r. Match the ordering of LATEST_REPLY_ORDER. */
        const val ACTIONABLE_REPLY = """
            (r.status <> 'SEND_FAILED' OR NOT EXISTS (
                SELECT 1 FROM legal_court_notification_reply current_notice
                JOIN legal_court_notification_reply replacement USING (notification_id)
                JOIN legal_reply newer ON newer.reply_id = replacement.reply_id
                WHERE current_notice.reply_id = r.reply_id
                  AND (replacement.linked_at, newer.created_at, newer.reply_id) >
                      (current_notice.linked_at, r.created_at, r.reply_id)
            ))
        """

        private val DRAFTABLE = setOf(CourtNotificationStatus.OPEN, CourtNotificationStatus.UNDELIVERED)

        /**
         * Still a duty: not a resolved placeholder, and no notice SENT and delivered (accepted or
         * by fiction).
         */
        private const val UNDISCHARGED = """(n.resolved_at IS NULL AND NOT EXISTS (
            SELECT 1 FROM legal_court_notification_reply l
            JOIN legal_reply r ON r.reply_id = l.reply_id
            WHERE l.notification_id = n.notification_id AND r.status = 'SENT'
              AND r.delivery_basis IN ('ACCEPTED', 'FICTION')))"""

        /**
         * Per-court obligations only (an UNMATCHED placeholder never falls through: it has no
         * mailbox to scope it, see [unmatched]). A receipt identifies the court notice, but cannot
         * establish that the account trigger belongs to a case. Exclude every single-case grant.
         */
        private const val VISIBLE = "n.receipt_id IS NOT NULL AND i.source_namespace = ANY(?) AND " +
            "?::uuid IS NULL AND " +
            "(? OR NOT EXISTS (SELECT 1 FROM legal_receipt_classification c " +
            "WHERE c.receipt_id = n.receipt_id AND c.restricted))"

        /**
         * Parameters: today (Prague), redraft-after-days. The latest linked reply decides the
         * status; a WITHDRAWN latest reply leaves the obligation OPEN for a new draft.
         */
        private const val LATEST_REPLY = """
            SELECT r.reply_id, r.status, r.delivery_basis, r.sent_at
            FROM legal_court_notification_reply l JOIN legal_reply r ON r.reply_id = l.reply_id
        """
        private const val LATEST_REPLY_ORDER = "ORDER BY l.linked_at DESC, r.created_at DESC, r.reply_id DESC LIMIT 1"

        private const val SELECT_VIEW = """
            SELECT n.notification_id, n.receipt_id, n.due_date, n.escalated_at, n.resolved_at,
                   t.kind, t.request_id, t.account_id, t.other_account_id,
                   lr.reply_id, lr.status AS reply_status, lr.delivery_basis,
                   (n.due_date < ?) AS past_due,
                   (lr.sent_at < clock_timestamp() - make_interval(days => ?)) AS delivery_stale
            FROM legal_court_notification n
            JOIN legal_court_notification_trigger t ON t.event_id = n.event_id
            LEFT JOIN legal_delivery_inbox i ON i.receipt_id = n.receipt_id
            LEFT JOIN LATERAL (
                $LATEST_REPLY WHERE l.notification_id = n.notification_id $LATEST_REPLY_ORDER
            ) lr ON true
        """

        /**
         * Court notices attested (latest attestation) for this debtor whose message signature
         * verified, recorded within the age limit (parameter 2, days).
         */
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
              AND i.recorded_at >= clock_timestamp() - make_interval(days => ?)
            ORDER BY i.recorded_at DESC, i.receipt_id
        """
    }
}

private fun ResultSet.uuid(column: Int): UUID = getObject(column, UUID::class.java)

private fun ResultSet.status(): CourtNotificationStatus {
    val replyStatus = getString("reply_status")
    val delivery = getString("delivery_basis")
    return when {
        getObject("receipt_id") == null ->
            if (getObject("resolved_at") ==
                null
            ) {
                CourtNotificationStatus.UNMATCHED
            } else {
                CourtNotificationStatus.REMATCHED
            }
        replyStatus == null || replyStatus == "WITHDRAWN" -> CourtNotificationStatus.OPEN
        replyStatus == "SEND_FAILED" -> CourtNotificationStatus.UNDELIVERED
        replyStatus == "SENT" && delivery in setOf("ACCEPTED", "FICTION") -> CourtNotificationStatus.DELIVERED
        replyStatus == "SENT" && (delivery == "UNDELIVERABLE" || getBoolean("delivery_stale")) ->
            CourtNotificationStatus.UNDELIVERED
        replyStatus == "SENT" -> CourtNotificationStatus.SENT
        else -> CourtNotificationStatus.DRAFTED
    }
}

private fun ResultSet.view(): CourtNotificationView {
    val status = status()
    return CourtNotificationView(
        notificationId = getObject("notification_id", UUID::class.java),
        kind = CourtNotificationKind.valueOf(getString("kind")),
        requestId = getObject("request_id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        otherAccountId = getObject("other_account_id", UUID::class.java),
        receiptId = getObject("receipt_id", UUID::class.java),
        dueDate = getObject("due_date", LocalDate::class.java),
        status = status,
        overdue =
        getBoolean("past_due") &&
            status !in setOf(CourtNotificationStatus.DELIVERED, CourtNotificationStatus.REMATCHED),
        escalatedAt = getObject("escalated_at", OffsetDateTime::class.java),
        replyId = getObject("reply_id", UUID::class.java),
    )
}
