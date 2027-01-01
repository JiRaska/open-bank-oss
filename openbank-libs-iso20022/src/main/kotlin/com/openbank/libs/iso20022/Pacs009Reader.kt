// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.math.BigDecimal
import javax.xml.stream.XMLStreamException

/** The fields of an inbound `pacs.009` that the scheme simulator needs to decide and answer. */
data class ReceivedInstitutionCreditTransfer(
    val messageId: String,
    val endToEndId: String,
    val transactionId: String?,
    val uetr: String?,
    val amount: BigDecimal,
    val currency: String,
    val instructingAgentBic: String,
    val instructedAgentBic: String,
    val creditorBic: String,
    val settlementMethod: String,
    val clearingSystem: String?,
)

/** Thrown when a `pacs.009` cannot be parsed into a [ReceivedInstitutionCreditTransfer]. */
class Pacs009ParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Reads the key fields out of an inbound `pacs.009.001.08` (ADR-0104 D2). Mirrors
 * [Pacs008Reader]: namespace-aware, parsed through hardened XML factories (wire
 * input), and every malformed document surfaces as the typed [Pacs009ParseException].
 */
class Pacs009Reader {
    private val validated by lazy { ValidatedXml(Pacs009Builder.SCHEMA_RESOURCE) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs009ParseException] on invalid input. */
    fun validateAndRead(xml: String): ReceivedInstitutionCreditTransfer {
        val transfer = Pacs009Handler()
        validated.parse(xml, transfer, ::fail)
        return transfer.result(::fail)
    }

    fun read(xml: String): ReceivedInstitutionCreditTransfer {
        val root = parseDocument(xml)
        return readDocument(root)
    }

    private fun readDocument(root: StaxMessage.Field): ReceivedInstitutionCreditTransfer {
        val sttlmInf = root.requireChild("SttlmInf")
        val tx = root.singleTransaction("CdtTrfTxInf", ::fail)
        val amountEl = tx.requireChild("IntrBkSttlmAmt")
        val clrSys = sttlmInf.firstByLocal("ClrSys")
        return ReceivedInstitutionCreditTransfer(
            messageId = root.requireText("MsgId"),
            endToEndId = tx.requireText("EndToEndId"),
            transactionId = tx.firstByLocal("TxId")?.textContent?.trim(),
            uetr = tx.firstByLocal("UETR")?.textContent?.trim(),
            amount = positiveAmount(amountEl.textContent.trim(), "IntrBkSttlmAmt", ::fail),
            currency = amountEl.currency.ifBlank { fail("IntrBkSttlmAmt missing Ccy attribute") },
            instructingAgentBic = tx.requireChild("InstgAgt").requireText("BICFI"),
            instructedAgentBic = tx.requireChild("InstdAgt").requireText("BICFI"),
            creditorBic = tx.requireChild("Cdtr").requireText("BICFI"),
            settlementMethod = sttlmInf.requireText("SttlmMtd"),
            clearingSystem = clrSys?.let { (it.firstByLocal("Cd") ?: it.firstByLocal("Prtry"))?.textContent?.trim() },
        )
    }

    private fun parseDocument(xml: String) = try {
        StaxMessage.parse(xml, NS)
    } catch (e: XMLStreamException) {
        throw Pacs009ParseException("pacs.009 is not well-formed XML: ${e.message}", e)
    }

    private fun fail(detail: String): Nothing = throw Pacs009ParseException("pacs.009 $detail")

    private fun missing(local: String): Nothing = fail("missing required element: $local")

    private fun StaxMessage.Field.requireChild(local: String): StaxMessage.Field = firstByLocal(local) ?: missing(local)

    private fun StaxMessage.Field.requireText(local: String): String = requireChild(local).textContent.trim()

    private companion object {
        const val NS = Pacs009Builder.NAMESPACE
    }
}
