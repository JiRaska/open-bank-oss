// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.Attributes
import java.time.OffsetDateTime

internal class Pacs004Handler : PacsHandler("TxInf") {
    private lateinit var messageId: String
    private lateinit var created: String
    private lateinit var method: String
    private lateinit var amount: String
    private lateinit var currency: String
    private var returnId: String? = null
    private var endToEndId: String? = null
    private var transactionId: String? = null
    private var reason: String? = null
    private var additionalInfo: String? = null

    override fun openField(name: String, attributes: Attributes) {
        if (name == "RtrdIntrBkSttlmAmt") currency = attributes.getValue("", "Ccy").orEmpty().trim()
    }

    override fun closeField(name: String) {
        when (name) {
            "MsgId" -> messageId = value()
            "CreDtTm" -> created = value()
            "SttlmMtd" -> method = value()
            "RtrId" -> returnId = value()
            "OrgnlEndToEndId" -> endToEndId = value()
            "OrgnlTxId" -> transactionId = value()
            "RtrdIntrBkSttlmAmt" -> amount = value()
            "Cd" -> reason = value()
            "AddtlInf" -> if (additionalInfo == null) additionalInfo = value()
        }
    }

    fun result(fail: (String) -> Nothing): PaymentReturn {
        checkCount(fail)
        val time = runCatching { OffsetDateTime.parse(created) }.getOrElse { fail("invalid CreDtTm: $created") }
        val settlement = SettlementMethod.entries.firstOrNull { it.name == method } ?: fail("unknown SttlmMtd: $method")
        return PaymentReturn(
            messageId = messageId,
            creationDateTime = time,
            settlementMethod = settlement,
            returnId = returnId,
            originalEndToEndId = endToEndId,
            originalTransactionId = transactionId,
            returnedAmount = positiveAmount(amount, "RtrdIntrBkSttlmAmt", fail),
            currency = currency.ifEmpty { fail("missing Ccy attribute") },
            returnReasonCode = reason,
            additionalInfo = additionalInfo,
        )
    }
}
