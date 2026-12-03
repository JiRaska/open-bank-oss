// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import java.time.Instant
import java.util.Base64

/** ISDS operations used to send a reply and follow its delivery. */
interface IsdsOutbound {
    /** Sends exactly the given CreateMessage request; returns the dmID ISDS assigned. */
    fun createMessage(request: ByteArray): String

    /**
     * The dmID of a message WE sent in [from, to) whose dmSenderIdent equals [senderIdent], or
     * null. This is how an attempt whose outcome was lost (crash, timeout after ISDS accepted) is
     * resolved without sending twice. Null ONLY when the whole window was scanned; a truncated or
     * ambiguous scan throws [IsdsCallException] (PROTOCOL), so the caller can never read it as absence.
     */
    fun sentMessageBySenderIdent(from: Instant, to: Instant, senderIdent: String): String?

    /** Signed original of a sent message (ZFO), the bank's evidence of what left. */
    fun signedSentMessage(messageId: String): ByteArray

    /** Signed delivery info (dodejka / doručenka) of a sent message. */
    fun deliveryInfo(messageId: String): ByteArray
}

/** One file of an outbound message. */
class IsdsOutboundFile(val fileName: String, val mimeType: String, val content: ByteArray)

/** Envelope fields of an outbound ISDS message. Values are validated by the caller. */
@Suppress("LongParameterList")
class IsdsOutboundMessage(
    val recipientBox: String,
    val annotation: String,
    val toHands: String?,
    val recipientRefNumber: String?,
    val senderRefNumber: String?,
    /** Our idempotency key, written to dmSenderIdent and used to find a lost send. */
    val senderIdent: String,
    val files: List<IsdsOutboundFile>,
)

/**
 * Builds the CreateMessage SOAP request. Deterministic for a given message: the exact bytes are
 * stored as evidence BEFORE sending, so "what we sent" is a stored object, not a reconstruction.
 * Element order follows tMessageEnvelopeSub in the ISDS v20 schema.
 */
object IsdsCreateMessage {
    private const val SOAP = "http://schemas.xmlsoap.org/soap/envelope/"
    private const val ISDS = "http://isds.czechpoint.cz/v20"

    fun request(message: IsdsOutboundMessage): ByteArray {
        val envelope = buildString {
            append("<v:dbIDRecipient>").append(escape(message.recipientBox)).append("</v:dbIDRecipient>")
            message.toHands?.let { append("<v:dmToHands>").append(escape(it)).append("</v:dmToHands>") }
            append("<v:dmAnnotation>").append(escape(message.annotation)).append("</v:dmAnnotation>")
            message.recipientRefNumber?.let {
                append("<v:dmRecipientRefNumber>").append(escape(it)).append("</v:dmRecipientRefNumber>")
            }
            message.senderRefNumber?.let {
                append("<v:dmSenderRefNumber>").append(escape(it)).append("</v:dmSenderRefNumber>")
            }
            append("<v:dmSenderIdent>").append(escape(message.senderIdent)).append("</v:dmSenderIdent>")
            append("<v:dmPersonalDelivery>false</v:dmPersonalDelivery>")
            append("<v:dmAllowSubstDelivery>true</v:dmAllowSubstDelivery>")
        }
        val files = message.files.mapIndexed { index, file ->
            val meta = if (index == 0) "main" else "enclosure"
            "<v:dmFile dmMimeType=\"${escape(file.mimeType)}\" dmFileMetaType=\"$meta\" " +
                "dmFileDescr=\"${escape(file.fileName)}\"><v:dmEncodedContent>" +
                Base64.getEncoder().encodeToString(file.content) + "</v:dmEncodedContent></v:dmFile>"
        }.joinToString("")
        return (
            "<s:Envelope xmlns:s=\"$SOAP\" xmlns:v=\"$ISDS\"><s:Body><v:CreateMessage>" +
                "<v:dmEnvelope>$envelope</v:dmEnvelope><v:dmFiles>$files</v:dmFiles>" +
                "</v:CreateMessage></s:Body></s:Envelope>"
            ).toByteArray(Charsets.UTF_8)
    }

    internal fun escape(value: String): String = buildString(value.length) {
        value.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }
}
