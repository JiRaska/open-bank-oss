// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.SAXException
import java.math.BigDecimal

/** The fields of an inbound `pacs.008` that the scheme simulator needs to decide and to notify. */
data class ReceivedCreditTransfer(
    val messageId: String,
    val endToEndId: String,
    val transactionId: String?,
    val amount: BigDecimal,
    val currency: String,
    val creditorName: String,
    val creditorIban: String,
    val creditorAgentBic: String,
    val debtorIban: String,
    /**
     * Every `PmtTpInf/SvcLvl/Cd` of the transaction, in document order. `SvcLvl` is 0..n in
     * `PaymentTypeInformation28`, so a message may carry `SEPA` after another code; read the whole
     * list (or [isSepa]), never just the first. Empty when the message carries none.
     */
    val serviceLevelCodes: List<String> = emptyList(),
    /** `PmtTpInf/LclInstrm/Cd`, or `null` when the message carries none. */
    val localInstrumentCode: String? = null,
) {
    /** The pre-#13663 constructor, retained for binary compatibility (libs ABI rule). */
    @Suppress("LongParameterList")
    constructor(
        messageId: String,
        endToEndId: String,
        transactionId: String?,
        amount: BigDecimal,
        currency: String,
        creditorName: String,
        creditorIban: String,
        creditorAgentBic: String,
        debtorIban: String,
    ) : this(
        messageId, endToEndId, transactionId, amount, currency, creditorName, creditorIban,
        creditorAgentBic, debtorIban, emptyList(), null,
    )

    /**
     * The pre-#13663 `copy`, retained for binary compatibility; keeps the payment type.
     * Defaults also retain its old JVM `copy$default` descriptor for already-compiled Kotlin callers.
     */
    @Suppress("LongParameterList")
    fun copy(
        messageId: String = this.messageId,
        endToEndId: String = this.endToEndId,
        transactionId: String? = this.transactionId,
        amount: BigDecimal = this.amount,
        currency: String = this.currency,
        creditorName: String = this.creditorName,
        creditorIban: String = this.creditorIban,
        creditorAgentBic: String = this.creditorAgentBic,
        debtorIban: String = this.debtorIban,
    ): ReceivedCreditTransfer = ReceivedCreditTransfer(
        messageId, endToEndId, transactionId, amount, currency, creditorName, creditorIban,
        creditorAgentBic, debtorIban, serviceLevelCodes, localInstrumentCode,
    )

    /** True when any `SvcLvl/Cd` is `SEPA`. */
    val isSepa: Boolean get() = SEPA in serviceLevelCodes

    /**
     * True only for an SCT Inst as the EPC rulebook defines it: a `SEPA` service level AND
     * `LclInstrm/Cd=INST`. `INST` without `SEPA` is some other scheme's instrument, not SCT Inst.
     */
    val isInstant: Boolean get() = isSepa && localInstrumentCode == INST

    private companion object {
        const val SEPA = "SEPA"
        const val INST = "INST"
    }
}

/** Thrown when a `pacs.008` cannot be parsed into a [ReceivedCreditTransfer] (missing/malformed field). */
class Pacs008ParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Reads the key fields out of an inbound `pacs.008.001.08` XML document (ADR-0104 D2).
 *
 * [validateAndRead] maps hardened, schema-validated SAX events. [read] maps SAX events without XSD.
 * Both paths check transaction count and amount. Instances can be shared across threads.
 */
class Pacs008Reader {
    private val validated by lazy { ValidatedXml(Pacs008Builder.SCHEMA_RESOURCE) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs008ParseException] on invalid input. */
    fun validateAndRead(xml: String): ReceivedCreditTransfer {
        val transfer = Pacs008Handler()
        validated.parse(xml, transfer, ::fail)
        return transfer.result(::fail)
    }

    fun read(xml: String): ReceivedCreditTransfer {
        val fields = Pacs008Fields()
        try {
            StandaloneXml.parse(xml.toByteArray(Charsets.UTF_8), fields)
        } catch (e: SAXException) {
            throw Pacs008ParseException("pacs.008 is not well-formed XML: ${e.message}", e)
        }
        fields.checkTransaction(::fail)
        val amount = fields.amount.value ?: missing("IntrBkSttlmAmt")
        return ReceivedCreditTransfer(
            messageId = fields.messageId.value ?: missing("MsgId"),
            endToEndId = fields.endToEnd.value ?: missing("EndToEndId"),
            transactionId = fields.transactionId.value,
            amount = positiveAmount(amount, "IntrBkSttlmAmt", ::fail),
            currency = fields.currency.ifBlank { fail("IntrBkSttlmAmt missing Ccy attribute") },
            creditorName = fields.nameText.value ?: missing(if (fields.creditor.found) "Nm" else "Cdtr"),
            creditorIban = fields.iban.value ?: missing(if (fields.account.found) "IBAN" else "CdtrAcct"),
            creditorAgentBic = fields.bic.value ?: missing(if (fields.agent.found) "BICFI" else "CdtrAgt"),
            debtorIban = fields.debtorIban.value ?: missing(if (fields.debtor.found) "IBAN" else "DbtrAcct"),
            serviceLevelCodes = fields.levels,
            localInstrumentCode = fields.instrumentCode.value,
        )
    }

    private fun fail(detail: String): Nothing = throw Pacs008ParseException("pacs.008 $detail")

    private fun missing(local: String): Nothing = fail("missing required element: $local")
}

private class Pacs008Fields : TransferFields(Pacs008Builder.NAMESPACE) {
    val creditor = Section()
    val account = Section()
    val agent = Section()
    val debtor = Section()
    val paymentType = Section()
    val instrument = Section()
    val nameText = Leaf()
    val iban = Leaf()
    val bic = Leaf()
    val debtorIban = Leaf()
    val instrumentCode = Leaf()

    private val service = Section()
    private val code = Leaf()
    val levels = mutableListOf<String>()

    override fun finished(field: Section) {
        if (field === service) {
            code.value?.let { levels.add(it) }
            code.value = null
            code.level = 0
            service.level = 0
        }
    }

    override fun transactionField(name: String) {
        when (name) {
            "Cdtr" -> creditor.open()
            "CdtrAcct" -> account.open()
            "CdtrAgt" -> agent.open()
            "DbtrAcct" -> debtor.open()
            "Nm" -> if (creditor.active) nameText.open()
            "IBAN" -> {
                if (account.active) iban.open()
                if (debtor.active) debtorIban.open()
            }
            "BICFI" -> if (agent.active) bic.open()
            else -> paymentField(name)
        }
    }

    private fun paymentField(name: String) {
        when (name) {
            "PmtTpInf" -> if (tx.direct()) paymentType.open()
            "LclInstrm" -> if (paymentType.direct()) instrument.open()
            "SvcLvl" -> service.childOf(paymentType)
            "Cd" -> {
                if (instrument.direct()) instrumentCode.open()
                code.childOf(service)
            }
        }
    }
}
