// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.review

import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.libs.xml.SecureXml
import org.w3c.dom.Element
import org.xml.sax.SAXException

internal enum class ExtractionStatus { DRAFT, MANUAL_REVIEW }

internal data class EnvelopeDraft(
    val status: ExtractionStatus,
    val subject: String? = null,
    val senderReference: String? = null,
    val attachmentCount: Int? = null,
)

/**
 * Reads envelope metadata from a stored CMS original. Only content whose signature VERIFIED is
 * parsed: an unverified original yields MANUAL_REVIEW with no metadata, so nothing taken from a
 * possibly forged message can be presented or routed as genuine.
 */
internal object IsdsEnvelopeExtraction {
    private const val TYPES = "http://isds.czechpoint.cz/v20"
    private val namespaces = setOf(
        "http://isds.czechpoint.cz/v20/message",
        "http://isds.czebox.cz/v20/message",
    )
    private const val SUBJECT_LIMIT = 256
    private const val REFERENCE_LIMIT = 128
    private val SENDER_BOX = Regex("[a-z0-9]{7}")

    fun read(original: ByteArray, deliveryId: String, verifier: IsdsSignatureVerifier): EnvelopeDraft {
        val fallback = EnvelopeDraft(ExtractionStatus.MANUAL_REVIEW)
        val content = verifier.verify(original).content ?: return fallback
        return try {
            parseEnvelope(content, deliveryId) ?: fallback
        } catch (_: SAXException) {
            fallback
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }

    /**
     * The sender data-box id (dbIDSender) of a VERIFIED original, or null. This is the only
     * source of a reply's recipient: a box id never comes from free text unless a supervisor
     * overrides it (audited).
     */
    fun senderBox(original: ByteArray, deliveryId: String, verifier: IsdsSignatureVerifier): String? {
        val content = verifier.verify(original).content ?: return null
        return try {
            val root = SecureXml.parse(content).documentElement
            if (root.namespaceURI !in namespaces || root.localName != "MessageDownloadResponse") return null
            val envelope = root.child("dmReturnedMessage")?.child("dmDm") ?: return null
            if (envelope.child("dmID")?.textContent?.trim() != deliveryId) return null
            envelope.child("dbIDSender")?.textContent?.trim()?.takeIf { SENDER_BOX.matches(it) }
        } catch (_: SAXException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** dmID of already-VERIFIED message content (dmReturnedMessage/dmDm/dmID), or null. */
    fun messageId(content: ByteArray): String? = try {
        val root = SecureXml.parse(content).documentElement
        if (root.namespaceURI !in namespaces) {
            null
        } else {
            root.child("dmReturnedMessage")?.child("dmDm")?.child("dmID")?.textContent?.trim()
        }
    } catch (_: SAXException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parseEnvelope(bytes: ByteArray, deliveryId: String): EnvelopeDraft? {
        val document = SecureXml.parse(bytes)
        val root = document.documentElement
        if (root.namespaceURI !in namespaces || root.localName != "MessageDownloadResponse") return null
        val returned = root.child("dmReturnedMessage") ?: return null
        val envelope = returned.child("dmDm") ?: return null
        if (envelope.child("dmID")?.textContent?.trim() != deliveryId) return null
        return EnvelopeDraft(
            ExtractionStatus.DRAFT,
            envelope.child("dmAnnotation")?.textContent?.trim()?.take(SUBJECT_LIMIT),
            envelope.child("dmSenderRefNumber")?.textContent?.trim()?.take(REFERENCE_LIMIT),
            envelope.child("dmFiles")?.children("dmFile")?.size ?: 0,
        )
    }

    private fun Element.child(name: String): Element? = children(name).singleOrNull()

    private fun Element.children(name: String): List<Element> = (0 until childNodes.length)
        .mapNotNull { childNodes.item(it) as? Element }
        .filter { (it.namespaceURI in namespaces || it.namespaceURI == TYPES) && it.localName == name }
}
