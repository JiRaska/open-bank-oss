// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.review

import com.openbank.legalprocess.IntakeRoute
import com.openbank.legalprocess.case.uniqueReceiptCaseSql
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import jakarta.enterprise.context.ApplicationScoped
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource

internal enum class ReviewTeam { ENFORCEMENT_CZ, LEGAL_REVIEW_CZ }

internal enum class EvidenceFile(val column: String, val audit: String) {
    MESSAGE("signed_message", "DOWNLOAD_MESSAGE"),
    DELIVERY("signed_delivery_info", "DOWNLOAD_DELIVERY"),
}

internal data class InboxReceipt(
    val receiptId: UUID,
    val deliveryId: String,
    val recordedAt: OffsetDateTime,
    val revision: Int,
    val team: String?,
    val extractionStatus: String?,
    /** Latest recorded check of the signed message: VERIFIED, UNVERIFIED, or null if never checked. */
    val signatureStatus: String?,
    val signatureReason: String?,
    /** Legal delivery basis derived from verified delivery info only. */
    val deliveryBasis: String?,
    val fictionDate: LocalDate?,
    val legalDeliveryDate: LocalDate?,
)

internal data class InboxDetail(
    val receipt: InboxReceipt,
    val draft: EnvelopeDraft?,
    val canReadEvidence: Boolean,
    val canAssign: Boolean,
)

internal data class InboxOperator(
    val subject: String,
    val mailboxes: List<String>,
    val restricted: RestrictedAccess = RestrictedAccess.NONE,
    val restrictedCaseId: UUID? = null,
)

/**
 * Bind the approved case, the ordinary visibility parameters, then the same case again.
 * A scoped read replaces the ordinary rule even on unclassified evidence, never the mailbox filter.
 * A missing or ambiguous link yields SQL NULL and therefore no visible row.
 */
internal fun receiptVisibilitySql(receiptId: String, ordinary: String, scoped: String = "TRUE"): String =
    "CASE WHEN ?::uuid IS NULL THEN ($ordinary) ELSE ${uniqueReceiptCaseSql(receiptId)} = ? AND ($scoped) END"

/**
 * Which receipts triaged as tipping-off restricted the operator may see: [all], or those triaged by
 * the person with token subject [triagerSub]. Any other restricted receipt is indistinguishable from
 * a missing one: 404, and absent from lists, counts and pages. Decided in [restrictedAccess].
 */
internal data class RestrictedAccess(val all: Boolean, val triagerSub: String?) {
    companion object {
        val NONE = RestrictedAccess(all = false, triagerSub = null)
        val ALL = RestrictedAccess(all = true, triagerSub = null)
    }
}

internal class ReceiptMissing : RuntimeException()
internal class RevisionConflict : RuntimeException()
internal class CourtNoticeNotVerifiable : RuntimeException()

internal data class CourtNoticeEvidenceVerification(val verification: String, val evidenceVersion: String?)

private data class CourtNoticeCandidate(
    val receiptId: UUID?,
    val contentSha256: String?,
    val reviewRevision: Int?,
    val route: String,
    val isIsds: Boolean,
    val signatureCheckId: Long?,
    val signatureStatus: String?,
    val extractionStatus: String?,
    val senderReference: String?,
    val attestationId: Long?,
    val debtorPartyId: UUID?,
)

@ApplicationScoped
@Suppress("TooManyFunctions")
internal class PostgresInboxReview(private val dataSource: DataSource, private val verifier: IsdsSignatureVerifier) {
    /** Lists a page and records the read in the same transaction. */
    fun list(operator: InboxOperator, offset: Int): List<InboxReceipt> = transaction { db ->
        val rows = db.prepareStatement("$SELECT ORDER BY i.recorded_at DESC, i.receipt_id DESC LIMIT 51 OFFSET ?")
            .use { sql ->
                sql.setInt(sql.bindVisibility(db, operator), offset)
                sql.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.receipt()) } }
            }
        accessAudit(db, operator, "LIST", offset, minOf(rows.size, PAGE))
        rows
    }

    /** A read with no single receipt (the run history): the read and its audit row commit together. */
    fun <T> auditedRead(operator: InboxOperator, action: String, read: (Connection) -> List<T>): List<T> =
        transaction { db -> read(db).also { accessAudit(db, operator, action, null, it.size) } }

    /**
     * Legal intake attests that this signed, extracted court notice names the internal debtor.
     * Attestations are append-only: a correction supersedes the latest one without erasing it.
     */
    @Suppress("MagicNumber") // JDBC parameter positions.
    fun attestCourtNotice(id: UUID, operator: InboxOperator, debtorPartyId: UUID, expectedRevision: Int) {
        transaction { db ->
            val (receipt, senderReference) = find(db, id, operator, lock = true) { row ->
                row.receipt() to row.getString("sender_reference")
            }
            if (receipt.revision != expectedRevision) throw RevisionConflict()
            if (receipt.extractionStatus != ExtractionStatus.DRAFT.name ||
                receipt.signatureStatus != "VERIFIED" ||
                senderReference.isNullOrBlank()
            ) {
                throw CourtNoticeNotVerifiable()
            }
            if (latestAttestation(db, id) != debtorPartyId) {
                db.prepareStatement(INSERT_ATTESTATION).use { sql ->
                    sql.setObject(1, id)
                    sql.setObject(2, debtorPartyId)
                    sql.setString(3, operator.subject)
                    check(sql.executeUpdate() == 1)
                }
            }
            audit(db, id, operator, "ATTEST_COURT_NOTICE", receipt.revision)
        }
    }

    /** A source message id alone is not unique across mailboxes, so ambiguity is always UNVERIFIED. */
    fun courtNoticeVerification(
        sourceMessageId: String,
        courtReference: String,
        debtorPartyId: UUID,
        actorSubject: String,
    ): CourtNoticeEvidenceVerification = transaction { db ->
        val candidates = db.prepareStatement(COURT_NOTICE_CANDIDATES).use { sql ->
            sql.setString(1, sourceMessageId)
            sql.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            CourtNoticeCandidate(
                                receiptId = rows.getObject("receipt_id", UUID::class.java),
                                contentSha256 = rows.getString("content_sha256"),
                                reviewRevision = rows.getObject("review_revision", Int::class.javaObjectType),
                                route = rows.getString("route_country"),
                                isIsds = rows.getBoolean("is_isds"),
                                signatureCheckId = rows.getObject("signature_check_id", Long::class.javaObjectType),
                                signatureStatus = rows.getString("signature_status"),
                                extractionStatus = rows.getString("extraction_status"),
                                senderReference = rows.getString("sender_reference"),
                                attestationId = rows.getObject("attestation_id", Long::class.javaObjectType),
                                debtorPartyId = rows.getObject("debtor_party_id", UUID::class.java),
                            ),
                        )
                    }
                }
            }
        }
        val candidate = candidates.singleOrNull()
        val verified = candidate != null &&
            candidate.route == IntakeRoute.CZ.name &&
            candidate.isIsds &&
            candidate.signatureStatus == "VERIFIED" &&
            candidate.extractionStatus == ExtractionStatus.DRAFT.name &&
            candidate.senderReference == courtReference &&
            candidate.debtorPartyId == debtorPartyId
        accessAudit(db, InboxOperator(actorSubject, emptyList()), "COURT_NOTICE_VERIFY", null, candidates.size)
        val evidenceVersion = candidate
            ?.takeIf { verified }
            ?.evidenceVersion(sourceMessageId, courtReference, debtorPartyId)
        CourtNoticeEvidenceVerification(
            verification = if (verified && evidenceVersion != null) "VERIFIED" else "UNVERIFIED",
            evidenceVersion = evidenceVersion,
        )
    }

    private fun latestAttestation(db: Connection, id: UUID): UUID? =
        db.prepareStatement(LATEST_ATTESTATION).use { sql ->
            sql.setObject(1, id)
            sql.executeQuery().use { row -> if (row.next()) row.getObject(1, UUID::class.java) else null }
        }

    @Suppress("MagicNumber")
    private fun accessAudit(db: Connection, operator: InboxOperator, action: String, offset: Int?, count: Int) {
        db.prepareStatement(
            "INSERT INTO legal_inbox_access_audit (actor_subject, action, page_offset, result_count) VALUES (?, ?, ?, ?)",
        ).use { sql ->
            sql.setString(1, operator.subject)
            sql.setString(2, action)
            sql.setObject(3, offset)
            sql.setInt(4, count)
            check(sql.executeUpdate() == 1)
        }
    }

    fun detail(id: UUID, operator: InboxOperator, canRead: Boolean, canAssign: Boolean): InboxDetail =
        transaction { db ->
            find(db, id, operator) { row ->
                val receipt = row.receipt()
                val draft = if (canRead && receipt.extractionStatus != null) {
                    EnvelopeDraft(
                        ExtractionStatus.valueOf(receipt.extractionStatus),
                        row.getString("subject"),
                        row.getString("sender_reference"),
                        row.getObject("attachment_count", Int::class.javaObjectType),
                    )
                } else {
                    null
                }
                audit(db, id, operator, if (draft != null) "READ_DRAFT" else "READ_RECEIPT", receipt.revision)
                InboxDetail(receipt, draft, canRead, canAssign)
            }
        }

    fun original(id: UUID, operator: InboxOperator, file: EvidenceFile): ByteArray = transaction { db ->
        val receipt = find(db, id, operator, map = ResultSet::receipt)
        val bytes = evidence(db, id, file)
        audit(db, id, operator, file.audit, receipt.revision)
        bytes
    }

    @Suppress("MagicNumber") // JDBC parameter positions.
    fun extract(id: UUID, operator: InboxOperator) {
        transaction { db ->
            val receipt = find(db, id, operator, lock = true, map = ResultSet::receipt)
            // Extraction from this immutable original and parser version is deterministic.
            // A DRAFT came from a verified original and is final. MANUAL_REVIEW may stem from a
            // transient cause (trust anchors not yet mounted, an older verifier), so re-run it.
            if (receipt.extractionStatus == ExtractionStatus.DRAFT.name) return@transaction
            val draft = IsdsEnvelopeExtraction.read(
                evidence(db, id, EvidenceFile.MESSAGE),
                receipt.deliveryId,
                verifier,
            )
            db.prepareStatement(EXTRACT).use { sql ->
                sql.setObject(1, id)
                sql.setString(2, draft.status.name)
                sql.setString(3, draft.subject)
                sql.setString(4, draft.senderReference)
                sql.setObject(5, draft.attachmentCount)
                check(sql.executeUpdate() == 1)
            }
            audit(db, id, operator, "EXTRACT", receipt.revision)
        }
    }

    @Suppress("MagicNumber") // JDBC parameter positions.
    fun assign(id: UUID, operator: InboxOperator, team: ReviewTeam, expected: Int) {
        transaction { db ->
            val receipt = find(db, id, operator, lock = true, map = ResultSet::receipt)
            if (receipt.revision != expected) throw RevisionConflict()
            if (receipt.team == team.name) return@transaction
            val revision = Math.addExact(expected, 1)
            db.prepareStatement(ASSIGN).use { sql ->
                sql.setObject(1, id)
                sql.setString(2, team.name)
                sql.setInt(3, revision)
                check(sql.executeUpdate() == 1)
            }
            audit(db, id, operator, "ASSIGN", revision, receipt.team, team.name)
        }
    }

    private fun <T> find(
        db: Connection,
        id: UUID,
        operator: InboxOperator,
        lock: Boolean = false,
        map: (ResultSet) -> T,
    ): T {
        if (lock) {
            // Read review state in a fresh READ COMMITTED statement after acquiring the receipt lock.
            findRow(db, id, operator, "$SELECT AND i.receipt_id = ? FOR UPDATE OF i") { Unit }
        }
        return findRow(db, id, operator, "$SELECT AND i.receipt_id = ?", map)
    }

    private fun <T> findRow(
        db: Connection,
        id: UUID,
        operator: InboxOperator,
        query: String,
        map: (ResultSet) -> T,
    ): T = db.prepareStatement(query).use { sql ->
        sql.setObject(sql.bindVisibility(db, operator), id)
        sql.executeQuery().use { row ->
            if (!row.next()) throw ReceiptMissing()
            map(row)
        }
    }

    /** Binds the placeholders of [SELECT] and returns the index of the next one. */
    @Suppress("MagicNumber") // JDBC parameter positions.
    private fun PreparedStatement.bindVisibility(db: Connection, operator: InboxOperator): Int {
        setArray(1, db.createArrayOf("text", operator.mailboxes.toTypedArray()))
        setObject(2, operator.restrictedCaseId)
        setBoolean(3, operator.restricted.all)
        setString(4, operator.restricted.triagerSub)
        setObject(5, operator.restrictedCaseId)
        return 6
    }

    private fun evidence(db: Connection, id: UUID, file: EvidenceFile): ByteArray = db.prepareStatement(
        "SELECT e.${file.column} FROM legal_delivery_inbox i JOIN legal_isds_evidence e USING (evidence_id) " +
            "WHERE i.receipt_id = ?",
    ).use { sql ->
        sql.setObject(1, id)
        sql.executeQuery().use { row ->
            check(row.next())
            row.getBytes(1)
        }
    }

    @Suppress("LongParameterList", "MagicNumber")
    private fun audit(
        db: Connection,
        id: UUID,
        operator: InboxOperator,
        action: String,
        revision: Int,
        previousTeam: String? = null,
        nextTeam: String? = null,
    ) {
        db.prepareStatement(AUDIT).use { sql ->
            sql.setObject(1, id)
            sql.setString(2, operator.subject)
            sql.setString(3, action)
            sql.setInt(4, revision)
            sql.setString(5, previousTeam)
            sql.setString(6, nextTeam)
            check(sql.executeUpdate() == 1)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
        db.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        db.autoCommit = false
        try {
            val result = run(db)
            db.commit()
            result
        } catch (failure: Exception) {
            try {
                db.rollback()
            } catch (rollbackFailure: SQLException) {
                failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
    }

    private companion object {
        const val PAGE = 50
        const val INBOX_VISIBILITY = """
            ?
            OR NOT EXISTS (
                SELECT 1 FROM legal_receipt_classification c WHERE c.receipt_id = i.receipt_id AND c.restricted
            )
            OR EXISTS (
                SELECT 1 FROM legal_receipt_classification c
                WHERE c.receipt_id = i.receipt_id AND c.restricted AND c.triager_sub = ?
            )
        """
        val SELECT = """
            SELECT i.receipt_id, i.delivery_id, i.recorded_at, COALESCE(r.revision, 0) AS revision,
                   r.team, r.extraction_status, r.subject, r.sender_reference, r.attachment_count,
                   sc.status AS signature_status, sc.reason AS signature_reason,
                   t.delivery_basis, t.fiction_date, t.legal_delivery_date
            FROM legal_delivery_inbox i
            JOIN legal_isds_evidence e USING (evidence_id)
            LEFT JOIN legal_inbox_review r USING (receipt_id)
            LEFT JOIN legal_isds_delivery_tracking t USING (receipt_id)
            LEFT JOIN LATERAL (
                SELECT c.status, c.reason FROM legal_isds_signature_check c
                WHERE c.evidence_id = i.evidence_id AND c.artifact = 'MESSAGE' ORDER BY c.id DESC LIMIT 1
            ) sc ON true
            WHERE i.route_country = 'CZ' AND i.source_namespace = ANY(?)
              AND ${receiptVisibilitySql("i.receipt_id", INBOX_VISIBILITY)}
        """
        const val COURT_NOTICE_CANDIDATES = """
            SELECT i.receipt_id, i.content_sha256, r.revision AS review_revision,
                   i.route_country, (e.evidence_id IS NOT NULL) AS is_isds,
                   sc.id AS signature_check_id, sc.status AS signature_status,
                   r.extraction_status, r.sender_reference,
                   a.id AS attestation_id, a.debtor_party_id
            FROM legal_delivery_inbox i
            LEFT JOIN legal_isds_evidence e USING (evidence_id)
            LEFT JOIN legal_inbox_review r USING (receipt_id)
            LEFT JOIN LATERAL (
                SELECT c.id, c.status FROM legal_isds_signature_check c
                WHERE c.evidence_id = i.evidence_id AND c.artifact = 'MESSAGE'
                ORDER BY c.id DESC LIMIT 1
            ) sc ON true
            LEFT JOIN LATERAL (
                SELECT v.id, v.debtor_party_id FROM legal_court_notice_attestation v
                WHERE v.receipt_id = i.receipt_id ORDER BY v.id DESC LIMIT 1
            ) a ON true
            WHERE i.delivery_id = ?
        """
        const val LATEST_ATTESTATION = """
            SELECT debtor_party_id FROM legal_court_notice_attestation
            WHERE receipt_id = ? ORDER BY id DESC LIMIT 1
        """
        const val INSERT_ATTESTATION = """
            INSERT INTO legal_court_notice_attestation (receipt_id, debtor_party_id, actor_subject)
            VALUES (?, ?, ?)
        """
        const val EXTRACT = """
            INSERT INTO legal_inbox_review (receipt_id, extraction_status, subject, sender_reference, attachment_count)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (receipt_id) DO UPDATE SET extraction_status = EXCLUDED.extraction_status,
                subject = EXCLUDED.subject, sender_reference = EXCLUDED.sender_reference,
                attachment_count = EXCLUDED.attachment_count
        """
        const val ASSIGN = """
            INSERT INTO legal_inbox_review (receipt_id, team, revision) VALUES (?, ?, ?)
            ON CONFLICT (receipt_id) DO UPDATE SET team = EXCLUDED.team, revision = EXCLUDED.revision
        """
        const val AUDIT = """
            INSERT INTO legal_inbox_audit (receipt_id, actor_subject, action, review_revision, previous_team, next_team)
            VALUES (?, ?, ?, ?, ?, ?)
        """
    }
}

private fun CourtNoticeCandidate.evidenceVersion(
    sourceMessageId: String,
    courtReference: String,
    requestedDebtorPartyId: UUID,
): String? {
    val snapshot = listOf(
        receiptId?.toString() ?: return null,
        contentSha256 ?: return null,
        reviewRevision?.toString() ?: return null,
        route,
        isIsds.toString(),
        extractionStatus ?: return null,
        senderReference ?: return null,
        signatureCheckId?.toString() ?: return null,
        signatureStatus ?: return null,
        attestationId?.toString() ?: return null,
        debtorPartyId?.toString() ?: return null,
        sourceMessageId,
        courtReference,
        requestedDebtorPartyId.toString(),
    )
    val digest = MessageDigest.getInstance("SHA-256")
    snapshot.forEach { field ->
        val bytes = field.toByteArray(StandardCharsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return "v1:${HexFormat.of().formatHex(digest.digest())}"
}

private fun ResultSet.receipt() = InboxReceipt(
    getObject("receipt_id", UUID::class.java),
    getString("delivery_id"),
    getObject("recorded_at", OffsetDateTime::class.java),
    getInt("revision"),
    getString("team"),
    getString("extraction_status"),
    getString("signature_status"),
    getString("signature_reason"),
    getString("delivery_basis"),
    getObject("fiction_date", LocalDate::class.java),
    getObject("legal_delivery_date", LocalDate::class.java),
)
