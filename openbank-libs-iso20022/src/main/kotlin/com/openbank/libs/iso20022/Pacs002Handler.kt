// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

internal class Pacs002Handler(private val expectedName: String?) : PacsHandler("TxInfAndSts") {
    private var originalName: String? = null
    private var originalId: String? = null
    private var endToEndId: String? = null
    private var uetr: String? = null
    private var reason: String? = null
    private lateinit var status: String

    override fun closeField(name: String) {
        when (name) {
            "OrgnlMsgNmId" -> originalName = raw()
            "OrgnlMsgId" -> originalId = value()
            "OrgnlEndToEndId" -> endToEndId = value()
            "OrgnlUETR" -> uetr = value()
            "TxSts" -> status = value()
            "Cd" -> reason = value()
        }
    }

    fun result(fail: (String) -> Nothing): ReceivedStatusReport {
        if (expectedName != null && originalName != expectedName) fail("unexpected original message type")
        checkCount(fail)
        return ReceivedStatusReport(
            originalEndToEndId = endToEndId,
            status = PaymentStatus.entries.firstOrNull { it.name == status } ?: fail("unknown TxSts: $status"),
            reasonCode = reason,
            originalMessageId = originalId,
            originalUetr = uetr,
        )
    }
}
