// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/** Immutable rail input. Preparing this value neither opens a challenge nor sends a payment. */
internal data class BankPaymentDraft<out D : BankPaymentDraft.Destination>(
    val debtorAccountId: String,
    val destination: D,
    val amount: String,
    val currency: String,
    val reference: String?,
) {
    val decimalAmount = BigDecimal(amount)

    sealed interface Destination {
        val account: String
        val name: String?

        data class Domestic(override val account: String, override val name: String? = null) : Destination {
            fun bban(): Pair<String, String>? = CustomerEdgeResource.parseCreditorAccount(account)
                ?: CustomerEdgeResource.czechIbanToBban(account)
        }

        data class Sepa(override val account: String, override val name: String, val bic: String? = null) : Destination
    }

    /** Existing initiation contract. The authenticated handler still owns rail execution and SCA. */
    fun initiationBody(mapper: ObjectMapper): String = mapper.writeValueAsString(
        buildMap {
            put("debtorAccountId", debtorAccountId)
            put("amount", amount)
            put("currency", currency)
            when (val target = destination) {
                is Destination.Domestic -> put("creditorAccountNumber", target.account)
                is Destination.Sepa -> {
                    put("creditorIban", target.account)
                    target.bic?.let { put("creditorBic", it) }
                }
            }
            destination.name?.let { put("creditorName", it) }
            reference?.let { put("reference", it) }
        },
    )

    companion object {
        /** The ordinary app and approved proposals reach this same SEPA preparation. */
        fun prepareSepa(
            mapper: ObjectMapper,
            body: String,
            debtorAccountId: String,
        ): BankPaymentDraft<Destination.Sepa>? = runCatching {
            val app = mapper.readTree(body) as? ObjectNode ?: return null
            fun text(field: String) = app.get(field)?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText()
            val amount = app.get("amount")?.let { if (it.isTextual) it.asText() else it.toString() } ?: return null
            val account = text("creditorIban") ?: return null
            val name = text("creditorName") ?: return null
            BankPaymentDraft(
                debtorAccountId,
                Destination.Sepa(account, name, text("creditorBic")),
                amount,
                text("currency") ?: "EUR",
                text("reference"),
            )
        }.getOrNull()
    }
}
