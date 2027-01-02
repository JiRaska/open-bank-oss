// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.math.MathContext

/**
 * What transaction-service says it booked for a same-account currency exchange. On an idempotent
 * replay this is the FIRST booking, which the freshly priced plan of the repeated request is not.
 */
internal data class BookedExchange(
    val transactionId: String?,
    val sellCurrency: String,
    val sellAmount: BigDecimal,
    val buyCurrency: String,
    val buyAmount: BigDecimal,
) {
    /** The rate of the booking: the quoted one when it produced these amounts, else their ratio. */
    fun rate(quotedBuyAmount: BigDecimal, quotedRate: BigDecimal): BigDecimal =
        if (buyAmount.compareTo(quotedBuyAmount) ==
            0
        ) {
            quotedRate
        } else {
            buyAmount.divide(sellAmount, MathContext.DECIMAL64)
        }

    companion object {
        /** Null when the reply does not carry both exchange legs. */
        fun parse(objectMapper: ObjectMapper, body: String): BookedExchange? {
            val root = runCatching { EdgeJson.decimalReader(objectMapper).readTree(body) }.getOrNull() ?: return null
            val legs = root.path("exchangeLegs").toList()
            val sell = legs.singleOrNull { it.path("direction").asText() == "DBIT" } ?: return null
            val buy = legs.singleOrNull { it.path("direction").asText() == "CRDT" } ?: return null
            return BookedExchange(
                transactionId = root.path("id").takeIf { it.isTextual }?.asText(),
                sellCurrency = currencyOf(sell) ?: return null,
                sellAmount = amountOf(sell) ?: return null,
                buyCurrency = currencyOf(buy) ?: return null,
                buyAmount = amountOf(buy) ?: return null,
            )
        }

        private fun currencyOf(leg: JsonNode): String? = leg.path("currencyCode").asText().takeIf { it.isNotBlank() }

        private fun amountOf(leg: JsonNode): BigDecimal? =
            leg.path("amount").takeIf { it.isNumber }?.decimalValue()?.takeIf { it.signum() > 0 }
    }
}
