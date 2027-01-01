// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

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
    private val validated by lazy { ValidatedXml(Pacs002Builder.SCHEMA_RESOURCE) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs002ParseException] on invalid input. */
    fun validateAndRead(xml: String): ReceivedStatusReport = status(xml, null)

    /** Also require the exact original message type when correlating a scheme response. */
    fun validateAndRead(xml: String, expectedOriginalMessageName: String): ReceivedStatusReport =
        status(xml, expectedOriginalMessageName)

    private fun status(xml: String, expectedName: String?): ReceivedStatusReport {
        val report = Pacs002Handler(expectedName)
        validated.parse(xml, report, ::fail)
        return report.result(::fail)
    }

    fun read(xml: String): ReceivedStatusReport {
        val fields = Pacs002Fields()
        try {
            fields.parse(xml.toByteArray(Charsets.UTF_8))
        } catch (e: XMLStreamException) {
            fail("malformed XML: ${e.message}")
        }
        fields.checkTransaction(::fail)
        val statusCode = fields.status.value ?: fail("missing TxSts")
        val status = runCatching { PaymentStatus.valueOf(statusCode) }
            .getOrElse { fail("unknown TxSts: $statusCode") }
        return ReceivedStatusReport(
            originalEndToEndId = fields.endToEnd.value,
            status = status,
            reasonCode = fields.reason.value,
            originalMessageId = fields.messageId.value,
            originalUetr = fields.uetr.value,
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs002ParseException("pacs.002 $detail")
}

private class Pacs002Fields : PacsFields(Pacs002Builder.NAMESPACE, "TxInfAndSts") {
    val status = Leaf()
    val endToEnd = Leaf()
    val reason = Leaf()
    val messageId = Leaf()
    val uetr = Leaf()
    val reasonInfo = Section()

    override fun field(name: String, reader: XMLStreamReader) {
        if (!tx.active) return
        when (name) {
            "TxSts" -> status.open()
            "OrgnlEndToEndId" -> endToEnd.open()
            "StsRsnInf" -> reasonInfo.open()
            "Cd" -> if (reasonInfo.active) reason.open()
            "OrgnlMsgId" -> messageId.open()
            "OrgnlUETR" -> uetr.open()
        }
    }
}
