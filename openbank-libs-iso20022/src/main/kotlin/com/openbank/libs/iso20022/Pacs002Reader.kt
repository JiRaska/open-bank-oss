// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import javax.xml.stream.XMLStreamException

/** The status a rail needs from an inbound `pacs.002`: the verdict and (on reject) why. */
data class ReceivedStatusReport(
    val originalEndToEndId: String?,
    val status: PaymentStatus,
    val reasonCode: String?,
    val originalMessageId: String? = null,
    val originalUetr: String? = null,
)

/** Thrown when a `pacs.002` cannot be parsed into a [ReceivedStatusReport]. */
class Pacs002ParseException(message: String) : RuntimeException(message)

/**
 * Reads the verdict out of an inbound `pacs.002.001.10` status report (ADR-0104 D3/D4).
 *
 * The payment rail submits a `pacs.008` to the scheme gateway and gets back a `pacs.002`; this
 * reader turns that response into the [PaymentStatus] (`ACSC` settled / `RJCT` rejected / …) and
 * the optional `ExternalStatusReason1Code` so the rail can advance or reject the payment. Mirrors
 * [Pacs008Reader]: namespace-aware and XXE-hardened (it parses content from the wire). Safe to share across threads.
 */
class Pacs002Reader {
    private val validated by lazy { ValidatedXml(Pacs002Builder.SCHEMA_RESOURCE, NS) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs002ParseException] on invalid input. */
    fun validateAndRead(xml: String): ReceivedStatusReport = readDocument(validated.parse(xml, ::fail))

    /** Also require the exact original message type when correlating a scheme response. */
    fun validateAndRead(xml: String, expectedOriginalMessageName: String): ReceivedStatusReport {
        val root = validated.parse(xml, ::fail)
        if (root.firstByLocal("OrgnlMsgNmId")?.textContent != expectedOriginalMessageName) {
            fail("unexpected original message type")
        }
        return readDocument(root)
    }

    fun read(xml: String): ReceivedStatusReport {
        val root = try {
            StaxMessage.parse(xml, NS)
        } catch (failure: XMLStreamException) {
            fail("malformed XML: ${failure.message}")
        }
        return readDocument(root)
    }

    private fun readDocument(root: StaxMessage.Field): ReceivedStatusReport {
        val txSts = root.singleTransaction("TxInfAndSts", ::fail)
        val statusCode = (txSts.firstByLocal("TxSts") ?: fail("missing TxSts")).textContent.trim()
        val status = runCatching { PaymentStatus.valueOf(statusCode) }
            .getOrElse { fail("unknown TxSts: $statusCode") }

        return ReceivedStatusReport(
            originalEndToEndId = txSts.firstByLocal("OrgnlEndToEndId")?.textContent?.trim(),
            status = status,
            reasonCode = txSts.firstByLocal("StsRsnInf")?.firstByLocal("Cd")?.textContent?.trim(),
            originalMessageId = txSts.firstByLocal("OrgnlMsgId")?.textContent?.trim(),
            originalUetr = txSts.firstByLocal("OrgnlUETR")?.textContent?.trim(),
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs002ParseException("pacs.002 $detail")

    private companion object {
        const val NS = Pacs002Builder.NAMESPACE
    }
}
