// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.openbank.legalprocess.isds.query
import com.openbank.legalprocess.isdsIntakeDigest
import com.openbank.legalprocess.reply.sha256Hex
import java.sql.Connection
import java.util.UUID

private const val RECEIPT_REFERENCE =
    "^(isds-receipt|inbound)/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/message[.]zfo$"
private val RECEIPT_KEY = Regex(RECEIPT_REFERENCE)

internal fun caseReceiptEvidenceReference(receiptId: UUID): String = "isds-receipt/$receiptId/message.zfo"

internal fun caseEvidenceReceiptId(reference: String): UUID? =
    RECEIPT_KEY.matchEntire(reference)?.groupValues?.get(2)?.let(UUID::fromString)

/** All historical revisions must link the receipt to exactly one case. The argument is an internal SQL column. */
internal fun uniqueReceiptCaseSql(receiptId: String): String = """
    (SELECT min(link.case_id::text)::uuid FROM legal_instrument_revision link
     WHERE link.evidence_reference ~ '$RECEIPT_REFERENCE'
       AND split_part(link.evidence_reference, '/', 2) = ($receiptId)::text
     HAVING count(DISTINCT link.case_id) = 1)
""".trimIndent()

internal class RestrictedReceiptRequiresRestrictedCase : RuntimeException()

/**
 * Any historical instrument revision can expose its intake evidence on the timeline.
 * A subsequent receipt restriction therefore protects the whole case.
 * The outer query must alias legal_case as c.
 */
internal const val EFFECTIVE_CASE_RESTRICTED = """
    (c.restricted OR EXISTS (
        SELECT 1 FROM legal_instrument_revision l
        JOIN legal_receipt_classification cl ON cl.receipt_id = (
            CASE WHEN l.evidence_reference ~ '$RECEIPT_REFERENCE'
            THEN split_part(l.evidence_reference, '/', 2)::uuid END
        )
        WHERE l.case_id = c.case_id AND cl.restricted
    ))
"""

internal fun Connection.resolveCaseReceiptEvidence(
    receiptId: UUID,
    actor: LegalCaseActor,
    restrictedCase: Boolean,
    snapshot: LegalInstrumentSnapshot,
): LegalInstrumentSnapshot {
    // Receipt classification takes FOR UPDATE on the same row. Read classification in a new
    // statement after this lock, so it sees a concurrent classification that committed while waiting.
    val visibleReceipt = query(
        """
        SELECT i.receipt_id FROM legal_delivery_inbox i JOIN legal_isds_evidence e USING (evidence_id)
        WHERE i.receipt_id = ? AND i.route_country = 'CZ' AND i.source_namespace = ANY (?)
        FOR SHARE OF i
        """,
        receiptId,
        createArrayOf("text", actor.mailboxNamespaces.toTypedArray()),
    ) { next() }
    val restricted = visibleReceipt &&
        query(
            "SELECT EXISTS (SELECT 1 FROM legal_receipt_classification WHERE receipt_id = ? AND restricted)",
            receiptId,
        ) {
            check(next())
            getBoolean(1)
        }
    if (!visibleReceipt || (restricted && !actor.restrictedClearance)) throw LegalCaseMissing()
    if (restricted && !restrictedCase) throw RestrictedReceiptRequiresRestrictedCase()
    val digest = query(
        """
        SELECT i.content_sha256, e.signed_message, e.signed_delivery_info
        FROM legal_delivery_inbox i JOIN legal_isds_evidence e USING (evidence_id)
        WHERE receipt_id = ?
        """,
        receiptId,
    ) {
        check(next()) { "ISDS intake evidence disappeared while locked" }
        val message = getBytes("signed_message")
        val delivery = getBytes("signed_delivery_info")
        check(isdsIntakeDigest(message, delivery) == getString("content_sha256")) {
            "ISDS intake evidence failed its hash check"
        }
        sha256Hex(message)
    }
    require(snapshot.evidenceDigest.isEmpty() || snapshot.evidenceDigest == digest) {
        "Evidence digest does not match the stored receipt"
    }
    return snapshot.copy(evidenceDigest = digest).validated()
}
