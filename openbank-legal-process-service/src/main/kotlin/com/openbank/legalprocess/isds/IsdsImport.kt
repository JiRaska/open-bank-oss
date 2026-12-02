// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.LegalDeliveryOutcome

/** A mailbox is bound by configuration to one authenticated ISDS connection. */
interface IsdsSignedDownloads {
    fun message(messageId: String): ByteArray

    fun deliveryInfo(messageId: String): ByteArray
}

/** Both signed originals with their verification results, computed before any DB work. */
class IsdsSignedEvidence(
    val message: ByteArray,
    val messageCheck: SignatureVerification,
    val delivery: ByteArray,
    val deliveryCheck: SignatureVerification,
    /** Parsed only from a VERIFIED delivery info; null otherwise. */
    val deliveryInfo: IsdsDeliveryInfo?,
)

fun interface IsdsInbox {
    /** Atomically retain both signed originals, their checks and the pending review receipt. */
    fun record(mailboxNamespace: String, messageId: String, evidence: IsdsSignedEvidence): LegalDeliveryOutcome
}

/** Explicit import of an already known ordinary message. Listing and marking are separate operations. */
class IsdsImport(
    private val mailboxNamespace: String,
    private val downloads: IsdsSignedDownloads,
    private val inbox: IsdsInbox,
    private val verifier: IsdsSignatureVerifier,
) {
    init {
        require(Regex("[a-z0-9][a-z0-9._:-]{0,122}").matches(mailboxNamespace)) { "Invalid ISDS mailbox namespace" }
    }

    fun importMessage(messageId: String): LegalDeliveryOutcome {
        require(ISDS_MESSAGE_ID.matches(messageId)) { "Invalid ISDS message ID" }
        // Both HTTP downloads and both verifications finish before the inbox opens a connection.
        val message = downloads.message(messageId)
        val delivery = downloads.deliveryInfo(messageId)
        return inbox.record(mailboxNamespace, messageId, evidence(verifier, messageId, message, delivery))
    }

    companion object {
        fun evidence(
            verifier: IsdsSignatureVerifier,
            messageId: String,
            message: ByteArray,
            delivery: ByteArray,
        ): IsdsSignedEvidence {
            val deliveryCheck = verifier.verify(delivery)
            return IsdsSignedEvidence(
                message = message,
                messageCheck = verifier.verify(message),
                delivery = delivery,
                deliveryCheck = deliveryCheck,
                deliveryInfo = deliveryCheck.content?.let { IsdsDeliveryInfoParser.parse(it, messageId) },
            )
        }
    }
}

internal val ISDS_MESSAGE_ID = Regex("[1-9][0-9]{0,18}")
internal const val MAX_SIGNED_EVIDENCE_BYTES = 25 * 1024 * 1024
