// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID

/** One leg of the caller-supplied ledger posting, as far as Balance must understand it. */
data class PostingLeg(val side: String, val amount: BigDecimal, val currency: String, val subAccountId: UUID?)

/**
 * The ledger posting a legal debit permit will be bound to. Balance never trusts it: the structure
 * is validated here (400 on failure) and its digest is stored, so a replay of the transactionId
 * with any other posting is refused.
 */
class LegalPosting private constructor(val transactionId: UUID, val legs: List<PostingLeg>, val canonical: String) {
    val sha256: String = sha256(canonical)

    /** Σ debit − Σ credit over the legs on [accountId]. */
    fun netDebitOn(accountId: UUID): BigDecimal = legs.filter { it.subAccountId == accountId }
        .fold(BigDecimal.ZERO) { acc, l -> if (l.side == DEBIT) acc + l.amount else acc - l.amount }

    /** The customer sub-accounts this posting credits, other than [accountId]. */
    fun creditedOtherThan(accountId: UUID): List<PostingLeg> =
        legs.filter { it.subAccountId != null && it.subAccountId != accountId && it.side == CREDIT }

    companion object {
        private const val DEBIT = "DEBIT"
        private const val CREDIT = "CREDIT"

        /** @throws IllegalArgumentException when the posting does not debit exactly [amount] from the pocket. */
        fun parse(
            posting: Map<String, Any?>,
            accountId: UUID,
            currency: String,
            amount: BigDecimal,
            transactionId: UUID,
        ): LegalPosting {
            val tx = runCatching { UUID.fromString(posting["transactionId"] as String) }.getOrNull()
            require(tx == transactionId) { "posting.transactionId must equal transactionId" }
            require(posting["idempotencyKey"] == transactionId.toString()) {
                "posting.idempotencyKey must equal transactionId"
            }
            val rawLines = requireNotNull(posting["lines"] as? List<*>) { "posting.lines is required" }
            val legs = rawLines.mapIndexed { i, raw ->
                val line = requireNotNull(raw as? Map<*, *>) { "posting.lines[$i] must be an object" }
                val side = line["side"] as? String
                require(side == DEBIT || side == CREDIT) { "posting.lines[$i].side must be DEBIT or CREDIT" }
                val value = decimal(line["amount"], "posting.lines[$i].amount")
                val base = decimal(line["baseAmount"], "posting.lines[$i].baseAmount")
                val lineCurrency =
                    requireNotNull(line["currencyCode"] as? String) { "posting.lines[$i].currencyCode is required" }
                val sub = (line["subAccountId"] as? String)?.let {
                    requireNotNull(
                        runCatching {
                            UUID.fromString(it)
                        }.getOrNull(),
                    ) { "posting.lines[$i].subAccountId must be a UUID" }
                }
                if (sub != null) {
                    // Balance reasons in pocket currency only; a converted customer leg is out of scope.
                    require(
                        lineCurrency == currency && line["baseCurrencyCode"] == currency && value.compareTo(base) == 0,
                    ) {
                        "posting.lines[$i] on a customer account must be in $currency with amount == baseAmount"
                    }
                }
                PostingLeg(side!!, value, lineCurrency, sub)
            }
            val parsed = LegalPosting(transactionId, legs, canonical(posting))
            require(parsed.netDebitOn(accountId).compareTo(amount) == 0) {
                "posting must debit exactly amount from accountId"
            }
            require(legs.none { it.subAccountId != null && it.subAccountId != accountId && it.side == DEBIT }) {
                "posting must not debit any other customer account"
            }
            return parsed
        }

        private fun decimal(value: Any?, field: String): BigDecimal = when (value) {
            is BigDecimal -> value
            is Number -> BigDecimal(value.toString())
            is String -> value.toBigDecimalOrNull()
            else -> null
        }?.takeIf { it.signum() > 0 }.let { requireNotNull(it) { "$field must be a positive number" } }

        /** Order-independent rendering: map keys sorted, numbers scale-free. */
        private fun canonical(value: Any?): String = when (value) {
            null -> "null"
            is Map<*, *> -> value.entries.sortedBy { it.key.toString() }
                .joinToString(",", "{", "}") { "${string(it.key.toString())}:${canonical(it.value)}" }
            is List<*> -> value.joinToString(",", "[", "]") { canonical(it) }
            is BigDecimal -> value.stripTrailingZeros().toPlainString()
            is Number -> BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
            is String -> string(value)
            else -> value.toString()
        }

        /** JSON string escaping (RFC 8259), identical for keys and values: no two inputs collide. */
        private fun string(value: String): String = buildString {
            append('"')
            value.forEach { c ->
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
            append('"')
        }

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
