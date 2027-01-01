// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.Attributes

/** Only the fields consumed by one holding, regardless of optional instrument descriptions. */
internal class BalanceFields {
    var isin: String? = null
    var cfi: String? = null
    var quantity: String? = null
    lateinit var type: HoldingQuantityType
    var amount: String? = null
    var currency: String? = null
    var sign: String? = null
}

/** Defer domain conversions until the complete statement has passed XSD validation. */
internal class Semt002Handler : ValidatedHandler() {
    var page: String? = null
    var last: String? = null
    var statementId: String? = null
    var date: String? = null
    var dateTime: String? = null
    var updateType: String? = null
    var account: String? = null
    val balances = mutableListOf<BalanceFields>()

    override fun start(name: String, attributes: Attributes) {
        when (name) {
            "SfkpgAcct", "UpdTp" -> section = name
            "BalForAcct" -> balances.add(BalanceFields())
            "Amt" -> balances.last().currency = attributes.getValue("", "Ccy")
        }
    }

    override fun end(name: String) {
        when (name) {
            "PgNb" -> page = text()
            "LastPgInd" -> last = text()
            "StmtId" -> statementId = text()
            "Dt" -> date = text()
            "DtTm" -> dateTime = text()
            "Cd", "Prtry" -> if (section == "UpdTp") updateType = text()
            "Id" -> if (section == "SfkpgAcct") account = text()
            else -> balanceField(name)
        }
    }

    private fun balanceField(name: String) {
        when (name) {
            "ISIN" -> balances.last().isin = text()
            "ClssfctnFinInstrm" -> balances.last().cfi = text()
            "Unit", "FaceAmt", "AmtsdVal" -> {
                balances.last().type = QUANTITY_ELEMENTS.first { it.first == name }.second
                balances.last().quantity = text()
            }
            "Amt" -> balances.last().amount = text()
            "Sgn" -> balances.last().sign = text()
        }
    }

    private fun text(): String? = value().takeIf { it.isNotEmpty() }
}

internal val QUANTITY_ELEMENTS = listOf(
    "Unit" to HoldingQuantityType.UNIT,
    "FaceAmt" to HoldingQuantityType.FACE_AMOUNT,
    "AmtsdVal" to HoldingQuantityType.AMORTISED_VALUE,
)
