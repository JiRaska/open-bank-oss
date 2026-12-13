// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.PRAGUE
import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.isds.update
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.IsdsEnvelopeExtraction
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** Who is acting, and what they hold beyond their mailbox grant. */
internal data class ReplyActor(
    val operator: InboxOperator,
    val supervisor: Boolean,
    val restrictedClearance: Boolean,
) {
    val subject: String get() = operator.subject
    val machine: Boolean get() = ReplyRules.isMachineSubject(operator.subject)
}

internal data class RecipientOverride(val databoxId: String, val reason: String)

internal data class ReplyAttachmentView(
    val position: Int,
    val fileName: String,
    val mimeType: String,
    val size: Int,
    val sha256: String,
)

internal data class ReplyView(
    val replyId: UUID,
    val receiptId: UUID,
    val version: Int,
    val status: ReplyStatus,
    val legalBasis: LegalBasis,
    val disclosedFields: List<DisclosureField>,
    val restricted: Boolean,
    val recipientBox: String,
    val recipientSource: RecipientSource,
    val annotation: String,
    val toHands: String?,
    val recipientRefNumber: String?,
    val senderRefNumber: String?,
    val contentSha256: String,
    val dueDate: LocalDate,
    val dueSource: DueDateSource,
    val makerSubject: String,
    val approverSubject: String?,
    val createdAt: OffsetDateTime,
    val approvedAt: OffsetDateTime?,
    val isdsMessageId: String?,
    val sentAt: OffsetDateTime?,
    val deliveryBasis: String?,
    val deliveryTime: OffsetDateTime?,
    val acceptanceTime: OffsetDateTime?,
    val sendFailedAt: OffsetDateTime?,
    val attachments: List<ReplyAttachmentView>,
)

internal class ReplyMissing : RuntimeException()

/**
 * Reply drafts and approval. Every method is one short JDBC transaction; every read and write is
 * audited in that same transaction. A restricted reply is indistinguishable from a missing one to
 * an actor without restricted clearance (404, no audit row naming them as a reader).
 */
@ApplicationScoped
@Suppress("TooManyFunctions")
internal class PostgresReplyStore(
    private val dataSource: DataSource,
    private val verifier: IsdsSignatureVerifier,
    private val settings: ReplySettings,
) {
    @Suppress("LongMethod", "MagicNumber")
    fun create(receiptId: UUID, actor: ReplyActor, input: ReplyDraftInput, override: RecipientOverride?): ReplyView {
        ReplyRules.validateDraft(input)
        return transaction { db ->
            val receipt = db.query(RECEIPT, mailboxes(db, actor), receiptId) {
                if (!next()) throw ReplyMissing()
                Triple(getString("delivery_id"), getBytes("signed_message"), startDate())
            }
            val restricted = ReplyRules.classified(
                classification(db, receiptId, lock = "FOR SHARE"),
                input.legalBasis,
                input.restricted,
                actor.subject,
                classifiers(db, receiptId),
            )
            if (restricted && !actor.restrictedClearance) throw ReplyRefused(ReplyRefusal.RESTRICTED_CLEARANCE)
            val pinned = IsdsEnvelopeExtraction.senderBox(receipt.second, receipt.first, verifier)
            val (recipient, source) =
                ReplyRules.recipient(pinned, override?.databoxId, override?.reason, actor.supervisor)
            val due = settings.dueDates.due(input.dueDate, receipt.third)
            ReplyRules.dueDate(due.date, receipt.third, ReplyDueDates.MAX_DAYS)
            val replyId = Ids.randomId()
            val digest = ReplyRules.contentDigest(
                recipient,
                input.legalBasis,
                input.disclosedFields,
                input.annotation,
                input.toHands,
                input.recipientRefNumber,
                input.senderRefNumber,
                due.date,
                input.attachments.map { it.fileName to it.sha256 },
            )
            db.prepareStatement(INSERT).use { sql ->
                sql.setObject(1, replyId)
                sql.setObject(2, receiptId)
                sql.setString(3, input.legalBasis.name)
                sql.setArray(4, db.createArrayOf("text", input.disclosedFields.map { it.name }.sorted().toTypedArray()))
                sql.setBoolean(5, restricted)
                sql.setString(6, recipient)
                sql.setString(7, source.name)
                sql.setString(8, override?.reason?.trim())
                sql.setString(9, input.annotation)
                sql.setString(10, input.toHands)
                sql.setString(11, input.recipientRefNumber)
                sql.setString(12, input.senderRefNumber)
                sql.setString(13, senderIdent(replyId))
                sql.setString(14, digest)
                sql.setObject(15, due.date)
                sql.setString(16, due.source.name)
                sql.setString(17, actor.subject)
                check(sql.executeUpdate() == 1)
            }
            input.attachments.forEachIndexed { position, file ->
                db.update(
                    "INSERT INTO legal_reply_attachment (reply_id, position, file_name, mime_type, disclosed_size, " +
                        "content, content_sha256) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    replyId,
                    position.toShort(),
                    file.fileName,
                    file.mimeType,
                    file.content.size,
                    file.content,
                    file.sha256,
                )
            }
            audit(db, replyId, actor.subject, "CREATE", 0)
            if (source ==
                RecipientSource.SUPERVISOR_OVERRIDE
            ) {
                audit(db, replyId, actor.subject, "RECIPIENT_OVERRIDE", 0)
            }
            view(db, replyId)
        }
    }

    fun detail(replyId: UUID, actor: ReplyActor): ReplyView = transaction { db ->
        val reply = visible(db, replyId, actor, lock = false)
        audit(db, replyId, actor.subject, "READ", reply.version)
        reply
    }

    fun forReceipt(receiptId: UUID, actor: ReplyActor): List<ReplyView> = transaction { db ->
        val ids = db.query(
            "SELECT r.reply_id FROM legal_reply r JOIN legal_delivery_inbox i USING (receipt_id) " +
                "WHERE r.receipt_id = ? AND i.source_namespace = ANY(?) AND (? OR NOT $EFFECTIVE_RESTRICTED) " +
                "ORDER BY r.created_at DESC LIMIT 100",
            receiptId,
            mailboxes(db, actor),
            actor.restrictedClearance,
        ) { buildList { while (next()) add(getObject(1, UUID::class.java)) } }
        ids.map { id -> view(db, id).also { audit(db, id, actor.subject, "READ", it.version) } }
    }

    /**
     * Open replies (draft, approved, or SEND_FAILED: not yet sent) ordered by due date: the SLA
     * work queue. A SEND_FAILED reply stays here until it is requeued or superseded.
     */
    @Suppress("MagicNumber")
    fun openQueue(actor: ReplyActor, offset: Int): List<ReplyView> = transaction { db ->
        val ids = db.query(
            "SELECT r.reply_id FROM legal_reply r JOIN legal_delivery_inbox i USING (receipt_id) " +
                "WHERE r.status IN ('DRAFT', 'APPROVED', 'SEND_FAILED') AND i.source_namespace = ANY(?) " +
                "AND (? OR NOT $EFFECTIVE_RESTRICTED) " +
                "ORDER BY r.due_date, r.reply_id LIMIT 51 OFFSET ?",
            mailboxes(db, actor),
            actor.restrictedClearance,
            offset,
        ) { buildList { while (next()) add(getObject(1, UUID::class.java)) } }
        db.update(
            "INSERT INTO legal_inbox_access_audit (actor_subject, action, page_offset, result_count) VALUES (?, ?, ?, ?)",
            actor.subject,
            "REPLY_LIST",
            offset,
            minOf(ids.size, 50),
        )
        ids.map { view(db, it) }
    }

    fun attachment(replyId: UUID, position: Int, actor: ReplyActor): Pair<ReplyAttachmentView, ByteArray> =
        transaction { db ->
            val reply = visible(db, replyId, actor, lock = false)
            val meta = reply.attachments.firstOrNull { it.position == position } ?: throw ReplyMissing()
            val bytes = db.query(
                "SELECT content FROM legal_reply_attachment WHERE reply_id = ? AND position = ?",
                replyId,
                position.toShort(),
            ) {
                check(next())
                getBytes(1)
            }
            check(sha256Hex(bytes) == meta.sha256) { "Reply attachment failed its hash check" }
            audit(db, replyId, actor.subject, "READ_ATTACHMENT", reply.version)
            meta to bytes
        }

    /**
     * Four-eyes approval. Everything is re-validated inside the transaction under the row lock:
     * status, the observed version, the digest the approver reviewed, maker ≠ checker, machine
     * identity, restricted clearance, the disclosure scope, and the stored digest itself.
     */
    fun approve(replyId: UUID, actor: ReplyActor, expectedVersion: Int, expectedDigest: String): ReplyView =
        transaction { db ->
            val reply = visible(db, replyId, actor, lock = true)
            ReplyRules.approver(reply.makerSubject, actor.subject, actor.machine)
            // Four eyes across triage too: no one who ever triaged this receipt makes or approves.
            val classifiers = classifiers(db, reply.receiptId)
            if (reply.makerSubject in classifiers) throw ReplyRefused(ReplyRefusal.CLASSIFIER_IS_MAKER)
            if (actor.subject in classifiers) throw ReplyRefused(ReplyRefusal.CLASSIFIER_IS_CHECKER)
            val storedRestricted = db.query("SELECT restricted FROM legal_reply WHERE reply_id = ?", replyId) {
                check(next())
                getBoolean(1)
            }
            if (reply.status != ReplyStatus.DRAFT) throw ReplyRefused(ReplyRefusal.NOT_A_DRAFT)
            if (reply.version != expectedVersion) throw ReplyRefused(ReplyRefusal.VERSION_CONFLICT)
            if (reply.contentSha256 != expectedDigest) throw ReplyRefused(ReplyRefusal.CONTENT_CHANGED)
            ReplyRules.scope(reply.legalBasis, reply.disclosedFields.toSet(), reply.restricted)
            // Triage may have changed since drafting: the basis must still be allowed and the reply
            // at least as restricted as the receipt now is.
            val triage =
                classification(db, reply.receiptId, lock = null) ?: throw ReplyRefused(ReplyRefusal.UNCLASSIFIED)
            if (reply.legalBasis !in triage.allowedBases || (triage.restricted && !storedRestricted)) {
                throw ReplyRefused(ReplyRefusal.RECLASSIFIED)
            }
            check(recomputedDigest(reply) == reply.contentSha256) { "Stored reply digest does not match its content" }
            val next = Math.addExact(expectedVersion, 1)
            val updated = db.update(
                "UPDATE legal_reply SET status = 'APPROVED', version = ?, approver_subject = ?, " +
                    "approved_at = clock_timestamp() WHERE reply_id = ? AND version = ? AND status = 'DRAFT'",
                next,
                actor.subject,
                replyId,
                expectedVersion,
            )
            if (updated != 1) throw ReplyRefused(ReplyRefusal.VERSION_CONFLICT)
            db.update("INSERT INTO legal_reply_outbox (reply_id, state) VALUES (?, 'PENDING')", replyId)
            audit(db, replyId, actor.subject, "APPROVE", next)
            view(db, replyId)
        }

    /** A draft is withdrawn by its maker or a supervisor. An approved reply is already on its way. */
    fun withdraw(replyId: UUID, actor: ReplyActor, expectedVersion: Int): ReplyView = transaction { db ->
        val reply = visible(db, replyId, actor, lock = true)
        if (reply.makerSubject != actor.subject && !actor.supervisor) throw ReplyRefused(ReplyRefusal.NOT_MAKER)
        if (reply.status != ReplyStatus.DRAFT) throw ReplyRefused(ReplyRefusal.NOT_A_DRAFT)
        if (reply.version != expectedVersion) throw ReplyRefused(ReplyRefusal.VERSION_CONFLICT)
        val next = Math.addExact(expectedVersion, 1)
        db.update(
            "UPDATE legal_reply SET status = 'WITHDRAWN', version = ?, withdrawn_by = ?, " +
                "withdrawn_at = clock_timestamp() " +
                "WHERE reply_id = ? AND version = ?",
            next,
            actor.subject,
            replyId,
            expectedVersion,
        )
        audit(db, replyId, actor.subject, "WITHDRAW", next)
        view(db, replyId)
    }

    /**
     * Re-releases a SEND_FAILED reply (#18747): a supervisor, never a machine, with a reason. The
     * approved content is unchanged, so no new four-eyes approval is needed, but triage is
     * re-checked as on approval. The outbox row gets a fresh attempt budget; the sender still
     * reconciles with ISDS (dmSenderIdent) before any resend, so a lost acceptance is recovered.
     */
    fun requeue(replyId: UUID, actor: ReplyActor, expectedVersion: Int, reason: String): ReplyView =
        transaction { db ->
            val reply = visible(db, replyId, actor, lock = true)
            if (actor.machine) throw ReplyRefused(ReplyRefusal.MACHINE_PRINCIPAL)
            if (!actor.supervisor) throw ReplyRefused(ReplyRefusal.NOT_MAKER)
            val trimmed = reason.trim()
            if (trimmed.isEmpty() || trimmed.length > REQUEUE_REASON_LIMIT) {
                throw ReplyRefused(ReplyRefusal.REQUEUE_REASON_MISSING)
            }
            if (reply.status != ReplyStatus.SEND_FAILED) throw ReplyRefused(ReplyRefusal.NOT_SEND_FAILED)
            if (reply.version != expectedVersion) throw ReplyRefused(ReplyRefusal.VERSION_CONFLICT)
            // The view's `restricted` is EFFECTIVE (it already ORs in the receipt's triage), so it
            // can never disagree with a reclassification. Compare against the STORED row, read under
            // the row lock taken by visible(), exactly as approve() does.
            val (storedRestricted, storedBasis) = db.query(
                "SELECT restricted, legal_basis FROM legal_reply WHERE reply_id = ?",
                replyId,
            ) {
                check(next())
                getBoolean(1) to LegalBasis.valueOf(getString(2))
            }
            val triage =
                classification(db, reply.receiptId, lock = null) ?: throw ReplyRefused(ReplyRefusal.UNCLASSIFIED)
            if (storedBasis !in triage.allowedBases || (triage.restricted && !storedRestricted)) {
                throw ReplyRefused(ReplyRefusal.RECLASSIFIED)
            }
            val rearmed = db.update(
                "UPDATE legal_reply_outbox SET state = 'PENDING', attempts = 0, next_attempt_at = clock_timestamp(), " +
                    "lease_holder = NULL, lease_expires_at = NULL WHERE reply_id = ? AND state = 'FAILED'",
                replyId,
            )
            check(rearmed == 1) { "SEND_FAILED reply has no FAILED outbox row" }
            val next = Math.addExact(expectedVersion, 1)
            val updated = db.update(
                "UPDATE legal_reply SET status = 'APPROVED', version = ? " +
                    "WHERE reply_id = ? AND version = ? AND status = 'SEND_FAILED'",
                next,
                replyId,
                expectedVersion,
            )
            if (updated != 1) throw ReplyRefused(ReplyRefusal.VERSION_CONFLICT)
            db.update(
                "INSERT INTO legal_reply_requeue (reply_id, actor_subject, reason, reply_version) VALUES (?, ?, ?, ?)",
                replyId,
                actor.subject,
                trimmed,
                next,
            )
            audit(db, replyId, actor.subject, "REQUEUE", next)
            view(db, replyId)
        }

    private fun recomputedDigest(reply: ReplyView) = ReplyRules.contentDigest(
        reply.recipientBox,
        reply.legalBasis,
        reply.disclosedFields.toSet(),
        reply.annotation,
        reply.toHands,
        reply.recipientRefNumber,
        reply.senderRefNumber,
        reply.dueDate,
        reply.attachments.map { it.fileName to it.sha256 },
    )

    /**
     * Records the triage of a receipt (intake or counsel). Append-only; the database refuses to
     * lower a restricted receipt. Audited on the receipt.
     */
    fun classify(
        receiptId: UUID,
        actor: ReplyActor,
        restricted: Boolean,
        bases: Set<LegalBasis>,
        reason: String,
    ): ReceiptClassification = transaction { db ->
        if (actor.machine) throw ReplyRefused(ReplyRefusal.MACHINE_PRINCIPAL)
        ReplyRules.classification(restricted, bases, reason)
        val current = classification(db, receiptId, lock = "FOR UPDATE")
        // Without clearance a restricted receipt's triage does not exist; nobody may lower it.
        if (current?.restricted == true && !actor.restrictedClearance) throw ReplyMissing()
        if (current?.restricted == true && !restricted) throw ReplyRefused(ReplyRefusal.CLASSIFICATION_INVALID)
        db.query(
            "SELECT 1 FROM legal_delivery_inbox WHERE receipt_id = ? AND route_country = 'CZ' AND source_namespace = ANY(?)",
            receiptId,
            mailboxes(db, actor),
        ) { if (!next()) throw ReplyMissing() }
        db.update(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES (?, ?, ?, ?, ?)",
            receiptId,
            restricted,
            db.createArrayOf("text", bases.map { it.name }.sorted().toTypedArray()),
            reason.trim(),
            actor.subject,
        )
        db.update(
            "INSERT INTO legal_inbox_audit (receipt_id, actor_subject, action, review_revision) VALUES (?, ?, 'CLASSIFY', 0)",
            receiptId,
            actor.subject,
        )
        ReceiptClassification(restricted, bases, actor.subject)
    }

    @Suppress("UNCHECKED_CAST")
    private fun classification(db: Connection, receiptId: UUID, lock: String?): ReceiptClassification? {
        if (lock != null) {
            // Triage takes FOR UPDATE, drafting FOR SHARE: a draft never races a reclassification.
            db.query("SELECT 1 FROM legal_delivery_inbox WHERE receipt_id = ? $lock", receiptId) { next() }
        }
        return db.query(
            "SELECT restricted, allowed_bases, classified_by FROM legal_receipt_classification " +
                "WHERE receipt_id = ? ORDER BY id DESC LIMIT 1",
            receiptId,
        ) {
            if (!next()) {
                null
            } else {
                ReceiptClassification(
                    getBoolean(1),
                    (getArray(2).array as Array<String>).map(LegalBasis::valueOf).toSet(),
                    getString(3),
                )
            }
        }
    }

    private fun classifiers(db: Connection, receiptId: UUID): Set<String> = db.query(
        "SELECT DISTINCT classified_by FROM legal_receipt_classification WHERE receipt_id = ?",
        receiptId,
    ) { buildSet { while (next()) add(getString(1)) } }

    private fun visible(db: Connection, replyId: UUID, actor: ReplyActor, lock: Boolean): ReplyView {
        val sql = "SELECT $EFFECTIVE_RESTRICTED FROM legal_reply r JOIN legal_delivery_inbox i USING (receipt_id) " +
            "WHERE r.reply_id = ? AND i.source_namespace = ANY(?)" + if (lock) " FOR UPDATE OF r" else ""
        val restricted = db.query(sql, replyId, mailboxes(db, actor)) {
            if (!next()) throw ReplyMissing()
            getBoolean(1)
        }
        // Tipping-off: without clearance a restricted reply does not exist.
        if (restricted && !actor.restrictedClearance) throw ReplyMissing()
        return view(db, replyId)
    }

    private fun mailboxes(db: Connection, actor: ReplyActor) =
        db.createArrayOf("text", actor.operator.mailboxes.toTypedArray())

    private fun audit(db: Connection, replyId: UUID, subject: String, action: String, version: Int) {
        db.update(
            "INSERT INTO legal_reply_audit (reply_id, actor_subject, action, reply_version) VALUES (?, ?, ?, ?)",
            replyId,
            subject,
            action,
            version,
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
        /**
         * A reply is restricted if it was drafted restricted OR its receipt has since been triaged
         * restricted (monotonic): a reclassification hides existing drafts at once.
         */
        const val EFFECTIVE_RESTRICTED =
            "(r.restricted OR EXISTS (SELECT 1 FROM legal_receipt_classification c " +
                "WHERE c.receipt_id = r.receipt_id AND c.restricted))"

        /** dmSenderIdent: unique per reply, the key that finds a send whose outcome was lost. */
        fun senderIdent(replyId: UUID): String = "OB-$replyId"

        private const val REQUEUE_REASON_LIMIT = 500

        private const val RECEIPT = """
            SELECT i.delivery_id, i.recorded_at, t.legal_delivery_date, e.signed_message
            FROM legal_delivery_inbox i
            JOIN legal_isds_evidence e USING (evidence_id)
            LEFT JOIN legal_isds_delivery_tracking t USING (receipt_id)
            WHERE i.route_country = 'CZ' AND i.source_namespace = ANY(?) AND i.receipt_id = ?
        """
        private const val INSERT = """
            INSERT INTO legal_reply (reply_id, receipt_id, status, legal_basis, disclosed_fields, restricted,
                recipient_box, recipient_source, override_reason, annotation, to_hands, recipient_ref_number,
                sender_ref_number, sender_ident, content_sha256, due_date, due_source, maker_subject)
            VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """

        internal fun view(db: Connection, replyId: UUID): ReplyView {
            val attachments = db.query(
                "SELECT position, file_name, mime_type, disclosed_size, content_sha256 FROM legal_reply_attachment " +
                    "WHERE reply_id = ? ORDER BY position",
                replyId,
            ) {
                buildList {
                    while (next()) {
                        add(
                            ReplyAttachmentView(
                                getInt(1),
                                getString(2),
                                getString(3),
                                getInt(4),
                                getString(5),
                            ),
                        )
                    }
                }
            }
            return db.query(
                "SELECT r.*, $EFFECTIVE_RESTRICTED AS effective_restricted FROM legal_reply r WHERE reply_id = ?",
                replyId,
            ) {
                if (!next()) throw ReplyMissing()
                reply(attachments)
            }
        }
    }
}

private fun ResultSet.startDate(): LocalDate = getObject("legal_delivery_date", LocalDate::class.java)
    ?: getObject("recorded_at", OffsetDateTime::class.java).atZoneSameInstant(PRAGUE).toLocalDate()

@Suppress("UNCHECKED_CAST")
private fun ResultSet.reply(attachments: List<ReplyAttachmentView>) = ReplyView(
    getObject("reply_id", UUID::class.java),
    getObject("receipt_id", UUID::class.java),
    getInt("version"),
    ReplyStatus.valueOf(getString("status")),
    LegalBasis.valueOf(getString("legal_basis")),
    (getArray("disclosed_fields").array as Array<String>).map(DisclosureField::valueOf),
    getBoolean("effective_restricted"),
    getString("recipient_box"),
    RecipientSource.valueOf(getString("recipient_source")),
    getString("annotation"),
    getString("to_hands"),
    getString("recipient_ref_number"),
    getString("sender_ref_number"),
    getString("content_sha256"),
    getObject("due_date", LocalDate::class.java),
    DueDateSource.valueOf(getString("due_source")),
    getString("maker_subject"),
    getString("approver_subject"),
    getObject("created_at", OffsetDateTime::class.java),
    getObject("approved_at", OffsetDateTime::class.java),
    getString("isds_message_id"),
    getObject("sent_at", OffsetDateTime::class.java),
    getString("delivery_basis"),
    getObject("delivery_time", OffsetDateTime::class.java),
    getObject("acceptance_time", OffsetDateTime::class.java),
    getObject("send_failed_at", OffsetDateTime::class.java),
    attachments,
)
