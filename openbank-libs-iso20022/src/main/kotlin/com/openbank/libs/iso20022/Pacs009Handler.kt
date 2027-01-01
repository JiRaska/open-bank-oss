// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.Attributes

internal class Pacs009Handler : PacsHandler("CdtTrfTxInf") {
    private lateinit var messageId: String
    private lateinit var method: String
    private var clearing: String? = null
    private lateinit var endToEndId: String
    private var transactionId: String? = null
    private var uetr: String? = null
    private lateinit var amount: String
    private lateinit var currency: String
    private lateinit var instructing: String
    private lateinit var instructed: String
    private lateinit var creditor: String

    override fun openField(name: String, attributes: Attributes) {
        when (name) {
            "IntrBkSttlmAmt" -> currency = attributes.getValue("", "Ccy").orEmpty()
            "InstgAgt", "InstdAgt", "Cdtr" -> section = name
        }
    }

    override fun closeField(name: String) {
        when (name) {
            "MsgId" -> messageId = value()
            "SttlmMtd" -> method = value()
            "Cd", "Prtry" -> clearing = value()
            "EndToEndId" -> endToEndId = value()
            "TxId" -> transactionId = value()
            "UETR" -> uetr = value()
            "IntrBkSttlmAmt" -> amount = value()
            "BICFI" -> when (section) {
                "InstgAgt" -> instructing = value()
                "InstdAgt" -> instructed = value()
                "Cdtr" -> creditor = value()
            }
        }
    }

    fun result(fail: (String) -> Nothing): ReceivedInstitutionCreditTransfer {
        checkCount(fail)
        return ReceivedInstitutionCreditTransfer(
            messageId = messageId,
            endToEndId = endToEndId,
            transactionId = transactionId,
            uetr = uetr,
            amount = positiveAmount(amount, "IntrBkSttlmAmt", fail),
            currency = currency.ifBlank { fail("IntrBkSttlmAmt missing Ccy attribute") },
            instructingAgentBic = instructing,
            instructedAgentBic = instructed,
            creditorBic = creditor,
            settlementMethod = method,
            clearingSystem = clearing,
        )
    }
}
