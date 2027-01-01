// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.time.OffsetDateTime
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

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
        val fields = Pacs004Fields()
        try {
            fields.parse(xml.toByteArray(Charsets.UTF_8))
        } catch (e: XMLStreamException) {
            fail("malformed XML: ${e.message}")
        }
        if (!fields.header.found) fail("missing GrpHdr")
        fields.checkTransaction(::fail)
        val messageId = fields.messageId.value ?: fail("missing MsgId")
        val creDtTmText = fields.created.value ?: fail("missing CreDtTm")
        val creationDateTime = runCatching { OffsetDateTime.parse(creDtTmText) }
            .getOrElse { fail("invalid CreDtTm: $creDtTmText") }
        val sttlmMtdText = fields.method.value ?: fail("missing SttlmInf/SttlmMtd")
        val settlementMethod = runCatching { SettlementMethod.valueOf(sttlmMtdText) }
            .getOrElse { fail("unknown SttlmMtd: $sttlmMtdText") }
        val amount = fields.amount.value ?: fail("missing RtrdIntrBkSttlmAmt")
        return PaymentReturn(
            messageId = messageId,
            creationDateTime = creationDateTime,
            settlementMethod = settlementMethod,
            returnId = fields.returnId.value,
            originalEndToEndId = fields.endToEnd.value,
            originalTransactionId = fields.original.value,
            returnedAmount = positiveAmount(amount, "RtrdIntrBkSttlmAmt", ::fail),
            currency = fields.currency.ifEmpty { fail("missing Ccy attribute") },
            returnReasonCode = fields.reason.value,
            additionalInfo = fields.info.value,
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs004ParseException("pacs.004 $detail")
}

private class Pacs004Fields : PacsFields(Pacs004Builder.NAMESPACE, "TxInf") {
    val messageId = Leaf()
    val created = Leaf()
    val method = Leaf()
    val amount = Leaf()
    val reason = Leaf()
    val info = Leaf()
    val returnId = Leaf()
    val endToEnd = Leaf()
    val original = Leaf()
    val settlement = Section()
    val reasonInfo = Section()
    val reasonChoice = Section()
    var currency = ""

    override fun field(name: String, reader: XMLStreamReader) {
        when (name) {
            "MsgId" -> if (header.active) messageId.open()
            "CreDtTm" -> if (header.active) created.open()
            "SttlmInf" -> if (header.active) settlement.open()
            "SttlmMtd" -> if (settlement.active) method.open()
            else -> if (tx.active) transactionField(name, reader)
        }
    }

    private fun transactionField(name: String, reader: XMLStreamReader) {
        when (name) {
            "RtrdIntrBkSttlmAmt" -> if (!amount.found) {
                currency = reader.getAttributeValue("", "Ccy").orEmpty().trim()
                amount.open()
            }
            "RtrRsnInf" -> reasonInfo.open()
            "Rsn" -> if (reasonInfo.active) reasonChoice.open()
            "Cd" -> if (reasonChoice.active) reason.open()
            "AddtlInf" -> if (reasonInfo.active) info.open()
            "RtrId" -> returnId.open()
            "OrgnlEndToEndId" -> endToEnd.open()
            "OrgnlTxId" -> original.open()
        }
    }
}
