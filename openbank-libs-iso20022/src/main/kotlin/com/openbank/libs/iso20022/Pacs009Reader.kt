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
        val fields = Pacs009Fields()
        try {
            fields.parse(xml.toByteArray(Charsets.UTF_8))
        } catch (e: XMLStreamException) {
            throw Pacs009ParseException("pacs.009 is not well-formed XML: ${e.message}", e)
        }
        if (!fields.settlement.found) missing("SttlmInf")
        fields.checkTransaction(::fail)
        val amount = fields.amount.value ?: missing("IntrBkSttlmAmt")
        return ReceivedInstitutionCreditTransfer(
            messageId = fields.messageId.value ?: missing("MsgId"),
            endToEndId = fields.endToEnd.value ?: missing("EndToEndId"),
            transactionId = fields.transactionId.value,
            uetr = fields.uetr.value,
            amount = positiveAmount(amount, "IntrBkSttlmAmt", ::fail),
            currency = fields.currency.ifBlank { fail("IntrBkSttlmAmt missing Ccy attribute") },
            instructingAgentBic = fields.sender.value ?: missing(if (fields.instructing.found) "BICFI" else "InstgAgt"),
            instructedAgentBic = fields.receiver.value ?: missing(if (fields.instructed.found) "BICFI" else "InstdAgt"),
            creditorBic = fields.bic.value ?: missing(if (fields.creditor.found) "BICFI" else "Cdtr"),
            settlementMethod = fields.method.value ?: missing("SttlmMtd"),
            clearingSystem = fields.code.value ?: fields.proprietary.value,
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs009ParseException("pacs.009 $detail")

    private fun missing(local: String): Nothing = fail("missing required element: $local")
}

private class Pacs009Fields : TransferFields(Pacs009Builder.NAMESPACE) {
    val settlement = Section()
    val system = Section()
    val instructing = Section()
    val instructed = Section()
    val creditor = Section()
    val method = Leaf()
    val code = Leaf()
    val proprietary = Leaf()
    val uetr = Leaf()
    val sender = Leaf()
    val receiver = Leaf()
    val bic = Leaf()

    override fun documentField(name: String) {
        when (name) {
            "SttlmInf" -> settlement.open()
            "SttlmMtd" -> if (settlement.active) method.open()
            "ClrSys" -> if (settlement.active) system.open()
            "Cd" -> if (system.active) code.open()
            "Prtry" -> if (system.active) proprietary.open()
        }
    }

    override fun transactionField(name: String) {
        when (name) {
            "UETR" -> uetr.open()
            "InstgAgt" -> instructing.open()
            "InstdAgt" -> instructed.open()
            "Cdtr" -> creditor.open()
            "BICFI" -> {
                if (instructing.active) sender.open()
                if (instructed.active) receiver.open()
                if (creditor.active) bic.open()
            }
        }
    }
}
