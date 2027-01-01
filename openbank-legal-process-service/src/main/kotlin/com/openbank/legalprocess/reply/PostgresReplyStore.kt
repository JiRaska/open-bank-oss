// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.StaffPerson
import com.openbank.legalprocess.courtnotification.PostgresCourtNotifications
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.PRAGUE
import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.isds.update
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.IsdsEnvelopeExtraction
import com.openbank.legalprocess.review.receiptVisibilitySql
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
    /** Recorded on triage so this person keeps sight of a receipt they restrict (ADR-0406 D7). */
    val triagerSub: String? = null,
    val restrictedCaseId: UUID? = operator.restrictedCaseId,
    /** The verified token `sub`; without one nobody drafts, triages or approves. */
    val personSub: String? = null,
) {
    val subject: String get() = operator.subject
    val person: StaffPerson get() = StaffPerson(operator.subject, personSub)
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
 * A draft made to discharge a statutory obligation rather than to answer the receipt: its
 * deadline comes from the obligation (not counted from the receipt), the recipient is always the
 * verified sender (no override), and [link] runs in the draft's own transaction.
 */
internal class StatutoryDraft(val dueDate: LocalDate, val link: (Connection, UUID) -> Unit)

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
    fun create(
        receiptId: UUID,
        actor: ReplyActor,
        input: ReplyDraftInput,
        override: RecipientOverride?,
        statutory: StatutoryDraft? = null,
    ): ReplyView = transaction { db -> create(db, receiptId, actor, input, override, statutory) }

    /** [create] inside a caller's transaction, so an obligation can lock its row first. */
    internal fun create(
        db: Connection,
        receiptId: UUID,
        actor: ReplyActor,
        input: ReplyDraftInput,
        override: RecipientOverride?,
        statutory: StatutoryDraft?,
    ): ReplyView {
        // Every entry point validates here, not only the HTTP path (attachment, field and scope limits).
        validate(input, override, statutory)
        val receipt = receipt(db, receiptId, actor)
        val restricted = restricted(db, receiptId, actor, input)
        val pinned = IsdsEnvelopeExtraction.senderBox(receipt.signed, receipt.deliveryId, verifier)
        val (recipient, source) = ReplyRules.recipient(pinned, override?.databoxId, override?.reason, actor.supervisor)
        val due = due(input, receipt.start, statutory)
        val replyId = Ids.randomId()
        insert(
            db,
            NewReply(replyId, receiptId, input, restricted, recipient to source, override?.reason, due, actor.person),
        )
        audit(db, replyId, actor.subject, "CREATE", 0)
        if (source == RecipientSource.SUPERVISOR_OVERRIDE) audit(db, replyId, actor.subject, "RECIPIENT_OVERRIDE", 0)
        statutory?.link?.invoke(db, replyId)
        return view(db, replyId)
    }

    private class ReceiptSource(val deliveryId: String, val signed: ByteArray, val start: LocalDate)

    private class NewReply(
        val replyId: UUID,
        val receiptId: UUID,
        val input: ReplyDraftInput,
        val restricted: Boolean,
        val recipient: Pair<String, RecipientSource>,
        val overrideReason: String?,
        val due: ReplyDueDate,
        val maker: StaffPerson,
    )

    private fun validate(input: ReplyDraftInput, override: RecipientOverride?, statutory: StatutoryDraft?) {
        ReplyRules.validateDraft(input)
        val statutoryMisuse = statutory != null && (override != null || input.dueDate != null)
        if (statutoryMisuse) throw ReplyRefused(ReplyRefusal.FIELD_INVALID)
    }

    private fun receipt(db: Connection, receiptId: UUID, actor: ReplyActor): ReceiptSource =
        db.query(RECEIPT, mailboxes(db, actor), receiptId) {
            if (!next()) throw ReplyMissing()
            ReceiptSource(getString("delivery_id"), getBytes("signed_message"), startDate())
        }

    /** Triage decides the class; a restricted draft needs clearance. */
    private fun restricted(db: Connection, receiptId: UUID, actor: ReplyActor, input: ReplyDraftInput): Boolean {
        val triage = classification(db, receiptId, lock = "FOR SHARE")
        // Before any other refusal: without clearance a restricted receipt does not exist.
        if (triage?.restricted == true && !actor.restrictedClearance) throw ReplyMissing()
        val restricted = ReplyRules.classified(
            triage,
            input.legalBasis,
            input.restricted,
            actor.person,
            classifiers(db, receiptId),
        )
        if (restricted && !actor.restrictedClearance) throw ReplyRefused(ReplyRefusal.RESTRICTED_CLEARANCE)
        return restricted
    }

    private fun due(input: ReplyDraftInput, start: LocalDate, statutory: StatutoryDraft?): ReplyDueDate =
        if (statutory != null) {
            ReplyDueDate(statutory.dueDate, DueDateSource.STATUTORY)
        } else {
            settings.dueDates.due(input.dueDate, start).also {
                ReplyRules.dueDate(it.date, start, ReplyDueDates.MAX_DAYS)
            }
        }

    @Suppress("MagicNumber")
    private fun insert(db: Connection, r: NewReply) {
        val input = r.input
        val digest = ReplyRules.contentDigest(
            r.recipient.first,
            input.legalBasis,
            input.disclosedFields,
            input.annotation,
            input.toHands,
            input.recipientRefNumber,
            input.senderRefNumber,
            r.due.date,
            input.attachments.map { it.fileName to it.sha256 },
        )
        db.prepareStatement(INSERT).use { sql ->
            sql.setObject(1, r.replyId)
            sql.setObject(2, r.receiptId)
            sql.setString(3, input.legalBasis.name)
            sql.setArray(4, db.createArrayOf("text", input.disclosedFields.map { it.name }.sorted().toTypedArray()))
            sql.setBoolean(5, r.restricted)
            sql.setString(6, r.recipient.first)
            sql.setString(7, r.recipient.second.name)
            sql.setString(8, r.overrideReason?.trim())
            sql.setString(9, input.annotation)
            sql.setString(10, input.toHands)
            sql.setString(11, input.recipientRefNumber)
            sql.setString(12, input.senderRefNumber)
            sql.setString(13, senderIdent(r.replyId))
            sql.setString(14, digest)
            sql.setObject(15, r.due.date)
            sql.setString(16, r.due.source.name)
            sql.setString(17, r.maker.username)
            sql.setString(18, r.maker.sub)
            check(sql.executeUpdate() == 1)
        }
        input.attachments.forEachIndexed { position, file ->
            db.update(
                "INSERT INTO legal_reply_attachment (reply_id, position, file_name, mime_type, disclosed_size, " +
                    "content, content_sha256) VALUES (?, ?, ?, ?, ?, ?, ?)",
                r.replyId,
                position.toShort(),
                file.fileName,
                file.mimeType,
                file.content.size,
                file.content,
                file.sha256,
            )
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
                "WHERE r.receipt_id = ? AND i.source_namespace = ANY(?) AND $VISIBLE " +
                "ORDER BY r.created_at DESC LIMIT 100",
            receiptId,
            mailboxes(db, actor),
            actor.restrictedCaseId,
            actor.restrictedClearance,
            actor.restrictedCaseId,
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
                "AND $VISIBLE AND ${PostgresCourtNotifications.ACTIONABLE_REPLY} " +
                "ORDER BY r.due_date, r.reply_id LIMIT 51 OFFSET ?",
            mailboxes(db, actor),
            actor.restrictedCaseId,
            actor.restrictedClearance,
            actor.restrictedCaseId,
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
            val maker = maker(db, replyId)
            ReplyRules.approver(maker, actor.person, actor.machine)
            // The receipt lock comes first: the triagers compared here are those of the triage relied on.
            val triage = classification(db, reply.receiptId, lock = "FOR SHARE")
            // Four eyes across triage too: no one who ever triaged this receipt makes or approves.
            val classifiers = classifiers(db, reply.receiptId)
            ReplyRules.triagedByIdentifiedPerson(classifiers)
            if (classifiers.any(maker::matches)) throw ReplyRefused(ReplyRefusal.CLASSIFIER_IS_MAKER)
            if (classifiers.any(actor.person::matches)) throw ReplyRefused(ReplyRefusal.CLASSIFIER_IS_CHECKER)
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
            if (triage == null) throw ReplyRefused(ReplyRefusal.UNCLASSIFIED)
            if (reply.legalBasis !in triage.allowedBases || (triage.restricted && !storedRestricted)) {
                throw ReplyRefused(ReplyRefusal.RECLASSIFIED)
            }
            check(recomputedDigest(reply) == reply.contentSha256) { "Stored reply digest does not match its content" }
            val next = Math.addExact(expectedVersion, 1)
            val updated = db.update(
                "UPDATE legal_reply SET status = 'APPROVED', version = ?, approver_subject = ?, " +
                    "approver_sub = ?, approved_at = clock_timestamp() " +
                    "WHERE reply_id = ? AND version = ? AND status = 'DRAFT'",
                next,
                actor.subject,
                actor.personSub,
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
        if (!isMaker(maker(db, replyId), actor.person) && !actor.supervisor) throw ReplyRefused(ReplyRefusal.NOT_MAKER)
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
    fun requeue(replyId: UUID, actor: ReplyActor, expectedVersion: Int, reason: String): ReplyView = transaction { db ->
        // Authorize visibility before touching the related obligation, then lock it before the reply.
        visible(db, replyId, actor, lock = false)
        if (actor.machine) throw ReplyRefused(ReplyRefusal.MACHINE_PRINCIPAL)
        if (!actor.supervisor) throw ReplyRefused(ReplyRefusal.NOT_MAKER)
        val trimmed = reason.trim()
        if (trimmed.isEmpty() || trimmed.length > REQUEUE_REASON_LIMIT) {
            throw ReplyRefused(ReplyRefusal.REQUEUE_REASON_MISSING)
        }
        PostgresCourtNotifications.lockCurrentReply(db, replyId)
        val reply = visible(db, replyId, actor, lock = true)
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
            classification(db, reply.receiptId, lock = "FOR SHARE") ?: throw ReplyRefused(ReplyRefusal.UNCLASSIFIED)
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
        if (actor.machine || !actor.person.identified) throw ReplyRefused(ReplyRefusal.MACHINE_PRINCIPAL)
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
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by, " +
                "triager_sub, classified_by_sub) VALUES (?, ?, ?, ?, ?, ?, ?)",
            receiptId,
            restricted,
            db.createArrayOf("text", bases.map { it.name }.sorted().toTypedArray()),
            reason.trim(),
            actor.subject,
            actor.triagerSub,
            actor.personSub,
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

    /**
     * Everyone who ever triaged the receipt, newest first. `triager_sub` (V12) holds the same verified
     * `sub` for direct intake holders, so it names the person of a triage older than V19.
     */
    private fun classifiers(db: Connection, receiptId: UUID): List<StaffPerson> = db.query(
        "SELECT classified_by, coalesce(classified_by_sub, triager_sub) FROM legal_receipt_classification " +
            "WHERE receipt_id = ? ORDER BY id DESC",
        receiptId,
    ) { buildList { while (next()) add(StaffPerson(getString(1), getString(2))) } }

    private fun maker(db: Connection, replyId: UUID): StaffPerson =
        db.query("SELECT maker_subject, maker_sub FROM legal_reply WHERE reply_id = ?", replyId) {
            check(next())
            StaffPerson(getString(1), getString(2))
        }

    /** Being the maker GRANTS a withdrawal, so the `sub` decides; the username only where none was recorded. */
    private fun isMaker(maker: StaffPerson, actor: StaffPerson): Boolean =
        if (maker.identified) maker.sub == actor.sub else maker.username == actor.username

    private fun visible(db: Connection, replyId: UUID, actor: ReplyActor, lock: Boolean): ReplyView {
        val sql = "SELECT 1 FROM legal_reply r JOIN legal_delivery_inbox i USING (receipt_id) " +
            "WHERE r.reply_id = ? AND i.source_namespace = ANY(?) AND $VISIBLE" + if (lock) " FOR UPDATE OF r" else ""
        db.query(
            sql,
            replyId,
            mailboxes(db, actor),
            actor.restrictedCaseId,
            actor.restrictedClearance,
            actor.restrictedCaseId,
        ) {
            if (!next()) throw ReplyMissing()
        }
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
    internal fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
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

        // A statutory notice also discloses an account event not bound to the approved case.
        private val VISIBLE = receiptVisibilitySql(
            "r.receipt_id",
            "? OR NOT $EFFECTIVE_RESTRICTED",
            "NOT EXISTS (SELECT 1 FROM legal_court_notification_reply n WHERE n.reply_id = r.reply_id)",
        )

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
                sender_ref_number, sender_ident, content_sha256, due_date, due_source, maker_subject, maker_sub)
            VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
