// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.Attributes

/**
 * Only for events validated against the pinned pacs.008.001.08 schema. The schema fixes the
 * structure and required fields. Only names, account IDs, BICs and codes need disambiguation.
 * Keep one scratch buffer for split character events and never publish a partial transfer.
 */
internal class Pacs008Handler : PacsHandler("CdtTrfTxInf") {
    private lateinit var messageId: String
    private lateinit var endToEndId: String
    private var transactionId: String? = null
    private lateinit var amount: String
    private lateinit var currency: String
    private lateinit var creditorName: String
    private lateinit var creditorIban: String
    private lateinit var creditorAgentBic: String
    private lateinit var debtorIban: String
    private val serviceLevels = mutableListOf<String>()
    private var instrument: String? = null

    override fun openField(name: String, attributes: Attributes) {
        when (name) {
            "IntrBkSttlmAmt" -> currency = attributes.getValue("", "Ccy").orEmpty()
            "Cdtr", "DbtrAcct", "CdtrAcct", "CdtrAgt", "SvcLvl", "LclInstrm" -> section = name
        }
    }

    override fun closeField(name: String) {
        when (name) {
            "MsgId" -> messageId = value()
            "EndToEndId" -> endToEndId = value()
            "TxId" -> transactionId = value()
            "IntrBkSttlmAmt" -> amount = value()
            "Nm" -> if (section == "Cdtr") creditorName = value()
            "IBAN" -> when (section) {
                "DbtrAcct" -> debtorIban = value()
                "CdtrAcct" -> creditorIban = value()
            }
            "BICFI" -> if (section == "CdtrAgt") creditorAgentBic = value()
            "Cd" -> paymentCode()
        }
    }

    private fun paymentCode() {
        when (section) {
            "SvcLvl" -> serviceLevels.add(value())
            "LclInstrm" -> instrument = value()
        }
    }

    fun result(fail: (String) -> Nothing): ReceivedCreditTransfer {
        checkCount(fail)
        return ReceivedCreditTransfer(
            messageId = messageId,
            endToEndId = endToEndId,
            transactionId = transactionId,
            amount = positiveAmount(amount, "IntrBkSttlmAmt", fail),
            currency = currency.ifBlank { fail("IntrBkSttlmAmt missing Ccy attribute") },
            creditorName = creditorName,
            creditorIban = creditorIban,
            creditorAgentBic = creditorAgentBic,
            debtorIban = debtorIban,
            serviceLevelCodes = serviceLevels,
            localInstrumentCode = instrument,
        )
    }
}
