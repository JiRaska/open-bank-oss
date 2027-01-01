// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.math.BigDecimal
import javax.xml.stream.XMLStreamException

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
 * The scheme simulator validates the message against the XSD ([Iso20022Validator]) first, then
 * uses this reader to pull the references/amount/parties needed to build the `pacs.002` status
 * and the `camt.054` notification. Namespace-aware and XXE-hardened (no DTD, no external
 * entities) — this parses content that arrives over the wire, so the parser must be locked down.
 * Stateless and thread-safe.
 */
class Pacs008Reader {
    private val validated by lazy { ValidatedXml(Pacs008Builder.SCHEMA_RESOURCE, NS) }

    /** Check XSD and [read] invariants in one pass. Throws [Pacs008ParseException] on invalid input. */
    fun validateAndRead(xml: String): ReceivedCreditTransfer = readDocument(validated.parse(xml, ::fail))

    fun read(xml: String): ReceivedCreditTransfer {
        // Untrusted wire input: parsed only through the fleet-wide hardened factory (SecureXml).
        val root = parseDocument(xml)
        return readDocument(root)
    }

    private fun readDocument(root: StaxMessage.Field): ReceivedCreditTransfer {
        val tx = root.singleTransaction("CdtTrfTxInf", ::fail)
        val amountEl = tx.firstByLocal("IntrBkSttlmAmt") ?: missing("IntrBkSttlmAmt")
        // Scoped to this transaction's own PmtTpInf by direct-child steps, never a descendant
        // search: a SvcLvl/LclInstrm/Cd anywhere else in the document must not be read as the type.
        val pmtTpInf = tx.child("PmtTpInf")

        return ReceivedCreditTransfer(
            messageId = root.requireText("MsgId"),
            endToEndId = tx.requireText("EndToEndId"),
            transactionId = tx.firstByLocal("TxId")?.trimmedText(),
            amount = positiveAmount(amountEl.trimmedText(), "IntrBkSttlmAmt", ::fail),
            currency = amountEl.currency.ifBlank {
                throw Pacs008ParseException("pacs.008 IntrBkSttlmAmt missing Ccy attribute")
            },
            creditorName = tx.requireChild("Cdtr").requireText("Nm"),
            creditorIban = tx.requireChild("CdtrAcct").requireText("IBAN"),
            creditorAgentBic = tx.requireChild("CdtrAgt").requireText("BICFI"),
            debtorIban = tx.requireChild("DbtrAcct").requireText("IBAN"),
            serviceLevelCodes = pmtTpInf?.children("SvcLvl")
                ?.mapNotNull { it.child("Cd")?.trimmedText() }
                .orEmpty(),
            localInstrumentCode = pmtTpInf?.child("LclInstrm")?.child("Cd")?.trimmedText(),
        )
    }

    private fun parseDocument(xml: String) = try {
        StaxMessage.parse(xml, NS)
    } catch (e: XMLStreamException) {
        throw Pacs008ParseException("pacs.008 is not well-formed XML: ${e.message}", e)
    }

    private fun fail(detail: String): Nothing = throw Pacs008ParseException("pacs.008 $detail")

    private fun missing(local: String): Nothing =
        throw Pacs008ParseException("pacs.008 missing required element: $local")

    private fun StaxMessage.Field.trimmedText(): String = textContent.trim()

    private fun StaxMessage.Field.requireText(local: String): String =
        (firstByLocal(local) ?: missing(local)).trimmedText()

    private fun StaxMessage.Field.requireChild(local: String): StaxMessage.Field = firstByLocal(local) ?: missing(local)

    private companion object {
        const val NS = Pacs008Builder.NAMESPACE
    }
}
