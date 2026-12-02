// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.account.Iban
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** ADR-0400 D1 — payee restriction, ordered from narrowest to widest. */
enum class MandatePayeePolicy(val breadth: Int) {
    /** Only [McpSpendingMandate.listedPayeeIbans]. */
    LISTED_PAYEES(0),

    /** The party's ACTIVE trusted payees (ADR-0312 store), read at decision time. */
    KNOWN_PAYEES(1),
    ANY_PAYEE(2),
}

/** ADR-0400 D3 — the closed refusal vocabulary. Never carries amounts, totals or payees. */
enum class MandateRefusal {
    PER_PAYMENT_LIMIT,
    PERIOD_LIMIT,
    CURRENCY_NOT_ALLOWED,
    PAYEE_NOT_ALLOWED,
    MANDATE_EXPIRED,
    MANDATE_REQUIRED,
}

class MandateRefusedException(val refusal: MandateRefusal) :
    RuntimeException("proposal refused by the customer's spending mandate: $refusal")

/** A widening was submitted without a consumed SCA challenge bound to it (ADR-0400 D4). */
class MandateWideningRequiresScaException : RuntimeException("widening a spending mandate requires SCA")

/**
 * ADR-0400 D1 — the customer's spending room for ONE propose-capable MCP_CLIENT grant (one account,
 * one client, one connection). Every limit is optional, but a period total needs a period.
 */
data class McpSpendingMandate(
    val id: UUID,
    val grantId: UUID,
    val currency: String,
    val maxPerPayment: BigDecimal?,
    val maxPerPeriod: BigDecimal?,
    val period: Duration?,
    val payeePolicy: MandatePayeePolicy,
    val listedPayeeIbans: Set<String>,
    val expiresAt: OffsetDateTime?,
    val revision: Long = 0,
) {
    init {
        require(currency == "CZK" || currency == "EUR") { "mandate currency must be CZK or EUR" }
        maxPerPayment?.let { requireAmount(it, "maxPerPayment") }
        maxPerPeriod?.let { requireAmount(it, "maxPerPeriod") }
        require((maxPerPeriod == null) == (period == null)) { "maxPerPeriod and period are set together" }
        period?.let { require(it >= MIN_PERIOD && it <= MAX_PERIOD) { "period must be within 1..31 days" } }
        require(payeePolicy == MandatePayeePolicy.LISTED_PAYEES || listedPayeeIbans.isEmpty()) {
            "listed payees are only meaningful for LISTED_PAYEES"
        }
        require(payeePolicy != MandatePayeePolicy.LISTED_PAYEES || listedPayeeIbans.isNotEmpty()) {
            "LISTED_PAYEES needs at least one payee"
        }
        require(listedPayeeIbans.size <= MAX_LISTED) { "at most $MAX_LISTED listed payees" }
        require(listedPayeeIbans.all(Iban::hasCanonicalShape)) { "listed payees must be canonical IBANs" }
        require(revision >= 0)
    }

    /**
     * ADR-0400 D2. [committedInPeriod] is the sum the caller counted for this grant inside
     * [period]; [knownPayeeIbans] is read only when the policy needs it. Order is fixed so a
     * refusal is deterministic: expiry, currency, payee, per-payment, period.
     */
    fun evaluate(
        creditorIban: String?,
        amount: BigDecimal,
        amountCurrency: String,
        committedInPeriod: BigDecimal,
        knownPayeeIbans: () -> Set<String>,
        now: OffsetDateTime,
    ): MandateRefusal? = when {
        expiresAt != null && !now.isBefore(expiresAt) -> MandateRefusal.MANDATE_EXPIRED
        amountCurrency != currency -> MandateRefusal.CURRENCY_NOT_ALLOWED
        !payeeAllowed(creditorIban, knownPayeeIbans) -> MandateRefusal.PAYEE_NOT_ALLOWED
        maxPerPayment != null && amount > maxPerPayment -> MandateRefusal.PER_PAYMENT_LIMIT
        maxPerPeriod != null && committedInPeriod.add(amount) > maxPerPeriod -> MandateRefusal.PERIOD_LIMIT
        else -> null
    }

    /** An own-account transfer (null payee) is always to the customer's own account. */
    private fun payeeAllowed(creditorIban: String?, known: () -> Set<String>): Boolean {
        if (creditorIban == null) return true
        val iban = Iban.normalize(creditorIban)
        return when (payeePolicy) {
            MandatePayeePolicy.ANY_PAYEE -> true
            MandatePayeePolicy.LISTED_PAYEES -> iban in listedPayeeIbans
            MandatePayeePolicy.KNOWN_PAYEES -> iban in known()
        }
    }

    fun periodStart(now: OffsetDateTime): OffsetDateTime? = period?.let { now.minus(it) }

    /**
     * ADR-0400 D4 — does changing this mandate into [next] need SCA?
     *
     * FAIL-SAFE by construction: the answer is "no SCA" ONLY when [next] is at least as strict as
     * this on EVERY dimension, each checked by an explicit allow-rule below; anything not proven a
     * narrowing needs SCA. Comparing a limit across windows is deliberately not attempted: the same
     * total over a SHORTER period is more spend per day, and over a longer one is not comparable
     * either, so any period change needs SCA. Null limits and a null expiry mean "unlimited" (+inf):
     * value -> null widens, null -> value narrows. The test pins [NARROWING_DIMENSIONS] to the
     * constructor, so a field added later is refused here until someone writes its rule.
     */
    fun requiresScaToBecome(next: McpSpendingMandate): Boolean = !isPointwiseNarrowedBy(next)

    /** True only when [next] is the same or stricter on every dimension listed in [NARROWING_DIMENSIONS]. */
    fun isPointwiseNarrowedBy(next: McpSpendingMandate): Boolean =
        next.grantId == grantId &&
            next.currency == currency &&
            notAbove(next.maxPerPayment, maxPerPayment) &&
            notAbove(next.maxPerPeriod, maxPerPeriod) &&
            next.period == period &&
            notLater(next.expiresAt, expiresAt) &&
            payeeNotWider(next)

    /** Total order ANY_PAYEE > KNOWN_PAYEES > LISTED_PAYEES; LISTED narrows only to a subset. */
    private fun payeeNotWider(next: McpSpendingMandate): Boolean = when {
        next.payeePolicy.breadth > payeePolicy.breadth -> false
        next.payeePolicy == MandatePayeePolicy.LISTED_PAYEES && payeePolicy == MandatePayeePolicy.LISTED_PAYEES ->
            listedPayeeIbans.containsAll(next.listedPayeeIbans)
        else -> true
    }

    companion object {
        const val MAX_LISTED = 20
        val MIN_PERIOD: Duration = Duration.ofDays(1)
        val MAX_PERIOD: Duration = Duration.ofDays(31)

        private fun requireAmount(value: BigDecimal, field: String) {
            require(value.signum() > 0 && value.scale() <= 2) { "$field must be positive with at most two decimals" }
            require(value <= PaymentProposalPayload.MAX_AMOUNT) { "$field exceeds the proposal ceiling" }
        }

        /**
         * Every constructor property the narrowing rule decides on, or deliberately ignores (id and
         * revision are server bookkeeping). The test fails when the constructor gains a property not
         * named here, so a new dimension cannot silently fall outside the SCA rule.
         */
        val NARROWING_DIMENSIONS: Set<String> = setOf(
            "id", "grantId", "currency", "maxPerPayment", "maxPerPeriod", "period", "payeePolicy",
            "listedPayeeIbans", "expiresAt", "revision",
        )

        /** null is +inf: next <= current. */
        private fun notAbove(next: BigDecimal?, current: BigDecimal?): Boolean = when {
            current == null -> true
            next == null -> false
            else -> next <= current
        }

        private fun notLater(next: OffsetDateTime?, current: OffsetDateTime?): Boolean = when {
            current == null -> true
            next == null -> false
            else -> !next.isAfter(current)
        }
    }
}

/**
 * ADR-0400 D4 — the canonical bytes a widening SCA is dynamically linked to. Fixed field order,
 * domain-separated, grant inside, so a signature over one grant's mandate never matches another's.
 * customer-edge recomputes the same function before it asks the customer to sign.
 */
fun McpSpendingMandate.canonicalSha256(): String {
    val form = buildString {
        append("openbank.mcp-spending-mandate.v1\n")
        append("grantId=").append(grantId).append('\n')
        append("currency=").append(currency).append('\n')
        append("maxPerPayment=").append(maxPerPayment?.setScale(2)?.toPlainString().orEmpty()).append('\n')
        append("maxPerPeriod=").append(maxPerPeriod?.setScale(2)?.toPlainString().orEmpty()).append('\n')
        append("periodSeconds=").append(period?.seconds?.toString().orEmpty()).append('\n')
        append("payeePolicy=").append(payeePolicy.name).append('\n')
        append("payees=").append(listedPayeeIbans.sorted().joinToString(",")).append('\n')
        append("expiresAt=").append(expiresAt?.toInstant()?.toString().orEmpty()).append('\n')
    }
    return proposalSha256(form)
}

const val MANDATE_SCA_REFERENCE_PREFIX = "mcp-mandate:"
