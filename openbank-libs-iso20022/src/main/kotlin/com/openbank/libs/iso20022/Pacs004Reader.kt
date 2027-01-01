// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.time.OffsetDateTime
import javax.xml.stream.XMLStreamException

/** Thrown when a `pacs.004` cannot be parsed into a [PaymentReturn]. */
class Pacs004ParseException(message: String) : RuntimeException(message)

/**
 * Reads an inbound `pacs.004.001.09` (FI-to-FI payment return) into a [PaymentReturn].
 *
 * Used by the SEPA payment return handler (ADR-0109) when a scheme gateway or counterparty
 * returns funds for a previously settled `pacs.008`. Namespace-aware and XXE-hardened (it
 * parses content from the wire). Mirrors [Pacs002Reader]. Safe to share across threads.
 */
class Pacs004Reader {
    private val validated by lazy { ValidatedXml(Pacs004Builder.SCHEMA_RESOURCE) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs004ParseException] on invalid input. */
    fun validateAndRead(xml: String): PaymentReturn {
        val transfer = Pacs004Handler()
        validated.parse(xml, transfer, ::fail)
        return transfer.result(::fail)
    }

    fun read(xml: String): PaymentReturn {
        val root = try {
            StaxMessage.parse(xml, NS)
        } catch (failure: XMLStreamException) {
            fail("malformed XML: ${failure.message}")
        }
        return readDocument(root)
    }

    private fun readDocument(root: StaxMessage.Field): PaymentReturn {
        val grpHdr = root.firstByLocal("GrpHdr") ?: fail("missing GrpHdr")
        val txInf = root.singleTransaction("TxInf", ::fail)

        val messageId = (grpHdr.firstByLocal("MsgId") ?: fail("missing MsgId")).textContent.trim()
        val creDtTmText = (grpHdr.firstByLocal("CreDtTm") ?: fail("missing CreDtTm")).textContent.trim()
        val creationDateTime = runCatching { OffsetDateTime.parse(creDtTmText) }
            .getOrElse { fail("invalid CreDtTm: $creDtTmText") }

        val sttlmMtdText = (
            grpHdr.firstByLocal("SttlmInf")?.firstByLocal("SttlmMtd")
                ?: fail("missing SttlmInf/SttlmMtd")
            ).textContent.trim()
        val settlementMethod = runCatching { SettlementMethod.valueOf(sttlmMtdText) }
            .getOrElse { fail("unknown SttlmMtd: $sttlmMtdText") }

        val amtEl = txInf.firstByLocal("RtrdIntrBkSttlmAmt") ?: fail("missing RtrdIntrBkSttlmAmt")
        val returnedAmount = positiveAmount(amtEl.textContent.trim(), "RtrdIntrBkSttlmAmt", ::fail)
        val currency = amtEl.currency.trim().ifEmpty { fail("missing Ccy attribute") }

        val rtrRsnInf = txInf.firstByLocal("RtrRsnInf")
        val returnReasonCode = rtrRsnInf?.firstByLocal("Rsn")?.firstByLocal("Cd")?.textContent?.trim()
        val additionalInfo = rtrRsnInf?.firstByLocal("AddtlInf")?.textContent?.trim()

        return PaymentReturn(
            messageId = messageId,
            creationDateTime = creationDateTime,
            settlementMethod = settlementMethod,
            returnId = txInf.firstByLocal("RtrId")?.textContent?.trim(),
            originalEndToEndId = txInf.firstByLocal("OrgnlEndToEndId")?.textContent?.trim(),
            originalTransactionId = txInf.firstByLocal("OrgnlTxId")?.textContent?.trim(),
            returnedAmount = returnedAmount,
            currency = currency,
            returnReasonCode = returnReasonCode,
            additionalInfo = additionalInfo,
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs004ParseException("pacs.004 $detail")

    private companion object {
        const val NS = Pacs004Builder.NAMESPACE
    }
}
