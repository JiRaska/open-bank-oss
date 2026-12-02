// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import java.sql.Connection
import java.sql.Date
import java.time.ZoneOffset
import java.util.UUID

/**
 * Statements shared by the initial import and the delivery-info refresh. Every call runs inside
 * the caller's (short) transaction; none of them performs network I/O.
 */
object IsdsEvidenceSql {
    /** How often a not-yet-final delivery info is fetched again. */
    internal const val RECHECK_INTERVAL = "6 hours"

    @Suppress("MagicNumber")
    fun recordCheck(
        db: Connection,
        evidenceId: UUID,
        artifact: String,
        deliveryInfoVersion: Int?,
        check: SignatureVerification,
    ) {
        db.prepareStatement(
            """
            INSERT INTO legal_isds_signature_check (evidence_id, artifact, delivery_info_version, status, reason,
                timestamp_status, signing_time, timestamp_time, signer_certificate_sha256, verifier_version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { sql ->
            sql.setObject(1, evidenceId)
            sql.setString(2, artifact)
            sql.setObject(3, deliveryInfoVersion)
            sql.setString(4, check.status.name)
            sql.setString(5, check.reason.name)
            sql.setString(6, check.timestampStatus.name)
            sql.setObject(7, check.signingTime?.atOffset(ZoneOffset.UTC))
            sql.setObject(8, check.timestampTime?.atOffset(ZoneOffset.UTC))
            sql.setString(9, check.signerCertificateSha256)
            sql.setInt(10, IsdsSignatureVerifier.VERSION)
            check(sql.executeUpdate() == 1)
        }
    }

    @Suppress("MagicNumber") // JDBC parameter positions.
    fun startTracking(db: Connection, receiptId: UUID, mailbox: String, deliveryId: String) {
        db.prepareStatement(
            """
            INSERT INTO legal_isds_delivery_tracking
                (receipt_id, mailbox, delivery_id, tracking_state, delivery_basis, next_check_at)
            VALUES (?, ?, ?, 'TRACKING', 'UNVERIFIED', clock_timestamp())
            ON CONFLICT (receipt_id) DO NOTHING
            """.trimIndent(),
        ).use { sql ->
            sql.setObject(1, receiptId)
            sql.setString(2, mailbox)
            sql.setString(3, deliveryId)
            sql.executeUpdate()
        }
    }

    /**
     * Appends a delivery-info version unless identical bytes are already stored, records its
     * signature check, and — only for a VERIFIED version — re-derives the legal delivery basis.
     * An unverified version is retained as evidence but never moves the legal state.
     *
     * @return the new version number, or null when the bytes were already stored.
     */
    @Suppress("MagicNumber", "LongMethod")
    fun appendDeliveryInfo(
        db: Connection,
        receiptId: UUID,
        signed: ByteArray,
        check: SignatureVerification,
        info: IsdsDeliveryInfo?,
    ): Int? {
        // Serialise concurrent appends for one receipt on its tracking row.
        db.prepareStatement("SELECT 1 FROM legal_isds_delivery_tracking WHERE receipt_id = ? FOR UPDATE").use {
            it.setObject(1, receiptId)
            it.executeQuery().close()
        }
        val sha = IsdsSignatureVerifier.sha256(signed)
        val version = db.prepareStatement(
            """
            INSERT INTO legal_isds_delivery_info_version (receipt_id, version, signed_delivery_info, content_sha256,
                signature_status, message_status, delivery_time, acceptance_time)
            SELECT ?, coalesce(max(version), 0) + 1, ?, ?, ?, ?, ?, ?
            FROM legal_isds_delivery_info_version WHERE receipt_id = ?
            ON CONFLICT (receipt_id, content_sha256) DO NOTHING
            RETURNING version
            """.trimIndent(),
        ).use { sql ->
            sql.setObject(1, receiptId)
            sql.setBytes(2, signed)
            sql.setString(3, sha)
            sql.setString(4, check.status.name)
            sql.setObject(5, info?.messageStatus?.toShort())
            sql.setObject(6, info?.deliveryTime?.atOffset(ZoneOffset.UTC))
            sql.setObject(7, info?.acceptanceTime?.atOffset(ZoneOffset.UTC))
            sql.setObject(8, receiptId)
            sql.executeQuery().use { if (it.next()) it.getInt(1) else null }
        }
        if (version != null) {
            val evidenceId = db.prepareStatement("SELECT evidence_id FROM legal_delivery_inbox WHERE receipt_id = ?")
                .use { sql ->
                    sql.setObject(1, receiptId)
                    sql.executeQuery().use { row ->
                        check(row.next())
                        row.getObject(1, UUID::class.java)
                    }
                }
            recordCheck(db, evidenceId, "DELIVERY_INFO", version, check)
        }
        val assessment = if (check.verified && info != null) DeliveryAssessor.assess(info) else null
        if (assessment == null) {
            touch(db, receiptId)
        } else {
            db.prepareStatement(
                """
                UPDATE legal_isds_delivery_tracking SET
                    delivery_basis = ?, tracking_state = ?, message_status = ?, delivery_time = ?,
                    acceptance_time = ?, fiction_date = ?, legal_delivery_date = ?,
                    next_check_at = clock_timestamp() + interval '$RECHECK_INTERVAL', updated_at = clock_timestamp()
                WHERE receipt_id = ? AND tracking_state = 'TRACKING'
                """.trimIndent(),
            ).use { sql ->
                sql.setString(1, assessment.basis.name)
                sql.setString(2, if (assessment.final) "FINAL" else "TRACKING")
                sql.setObject(3, info?.messageStatus?.toShort())
                sql.setObject(4, info?.deliveryTime?.atOffset(ZoneOffset.UTC))
                sql.setObject(5, info?.acceptanceTime?.atOffset(ZoneOffset.UTC))
                sql.setDate(6, assessment.fictionDate?.let(Date::valueOf))
                sql.setDate(7, assessment.legalDeliveryDate?.let(Date::valueOf))
                sql.setObject(8, receiptId)
                sql.executeUpdate()
            }
        }
        return version
    }

    private fun touch(db: Connection, receiptId: UUID) {
        db.prepareStatement(
            "UPDATE legal_isds_delivery_tracking" +
                " SET next_check_at = clock_timestamp() + interval '$RECHECK_INTERVAL'," +
                " updated_at = clock_timestamp()" +
                " WHERE receipt_id = ? AND tracking_state = 'TRACKING'",
        ).use { sql ->
            sql.setObject(1, receiptId)
            sql.executeUpdate()
        }
    }
}
