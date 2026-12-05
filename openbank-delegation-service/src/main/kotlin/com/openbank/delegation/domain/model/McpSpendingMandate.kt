// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.account.Iban
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.error.Violation
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID

/**
 * ADR-0400 D1 — which payees a mandate allows. These are SETS, not an order: KNOWN is dynamic and
 * may contain payees a LISTED set does not, and the reverse. See [McpSpendingMandate.isPointwiseNarrowedBy].
 */
enum class MandatePayeePolicy {
    /** Only [McpSpendingMandate.listedPayeeIbans]. */
    LISTED_PAYEES,

    /** The party's ACTIVE trusted payees (ADR-0312 store), read at decision time. */
    KNOWN_PAYEES,
    ANY_PAYEE,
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

/**
 * ADR-0400 error codes, rendered by libs-runtime's single DomainExceptionMapper (ADR-0326): no
 * service-local mapper. The mandate refusal reason travels as the code of a single violation on
 * field `mandate`, from the closed [MandateRefusal] vocabulary.
 */
enum class McpMandateErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    PROPOSAL_MANDATE_REFUSED(ErrorCategory.RULE_VIOLATION, "Refused by the customer's spending mandate"),
    MANDATE_CHECK_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "Spending mandate check unavailable"),
    MANDATE_WIDENING_REQUIRES_SCA(
        ErrorCategory.FORBIDDEN,
        "This mandate change requires strong customer authentication",
    ),
    MANDATE_CHANGED(ErrorCategory.CONFLICT, "The spending mandate changed concurrently"),
    MCP_MANDATE_GRANT_NOT_FOUND(ErrorCategory.NOT_FOUND, "MCP grant not found"),
    ;

    override val code: String get() = name
}

/** ADR-0400 D3 — 422 with a closed reason code and no limit, headroom, total or payee. */
class MandateRefusedException(val refusal: MandateRefusal) :
    RuleViolation(
        clientMessage = "The customer's spending mandate does not allow this payment",
        errorCode = McpMandateErrorCode.PROPOSAL_MANDATE_REFUSED,
        violations = listOf(Violation(MANDATE_FIELD, "refused by the spending mandate", refusal.name)),
    )

const val MANDATE_FIELD = "mandate"

/**
 * ADR-0400 D2: a fact the mandate decision needs (today: the party's trusted payees) could not be
 * read. Nothing is admitted or written; the caller gets a stable, retryable error — never a refusal
 * reason that would read as a decision, and never an admission.
 */
class MandateCheckUnavailableException(cause: Throwable) :
    Unavailable(
        clientMessage = "The spending mandate could not be checked; nothing was created or approved",
        errorCode = McpMandateErrorCode.MANDATE_CHECK_UNAVAILABLE,
        internalDetail = "spending mandate could not be evaluated",
        cause = cause,
    )

/** A widening was submitted without a consumed SCA challenge bound to it (ADR-0400 D4). */
class MandateWideningRequiresScaException :
    AccessDenied(
        clientMessage = "This change to the spending mandate requires strong customer authentication",
        errorCode = McpMandateErrorCode.MANDATE_WIDENING_REQUIRES_SCA,
    )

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
     * ADR-0400 D2. [committedInPeriod] is the sum of this grant's APPROVED and EXECUTED proposals
     * decided inside the rolling [period] ending now — ONE definition, used by the binding check at
     * approval and by the advisory precheck at create; [knownPayeeIbans] is read only when the
     * policy needs it. Order is fixed so a
     * refusal is deterministic: expiry, currency, payee, per-payment, period.
     */
    fun evaluate(
        creditorIban: String?,
        amount: BigDecimal,
        amountCurrency: String,
        committedInPeriod: BigDecimal,
        knownPayeeIbans: () -> Set<String>,
        now: OffsetDateTime,
        grantValidTo: OffsetDateTime? = null,
    ): MandateRefusal? = when {
        // ADR-0400 D5: the mandate never outlives its grant, whatever its own expiry says.
        effectiveExpiry(grantValidTo)?.let { !now.isBefore(it) } == true -> MandateRefusal.MANDATE_EXPIRED

        amountCurrency != currency -> MandateRefusal.CURRENCY_NOT_ALLOWED

        !payeeAllowed(creditorIban, knownPayeeIbans) -> MandateRefusal.PAYEE_NOT_ALLOWED

        maxPerPayment != null && amount > maxPerPayment -> MandateRefusal.PER_PAYMENT_LIMIT

        maxPerPeriod != null && committedInPeriod.add(amount) > maxPerPeriod -> MandateRefusal.PERIOD_LIMIT

        else -> null
    }

    /** An own-account transfer (null payee) is always to the customer's own account. */
    private fun payeeAllowed(creditorIban: String?, known: () -> Set<String>): Boolean {
        if (creditorIban == null) return true
        val iban = normalizeMandateIban(creditorIban)
        return when (payeePolicy) {
            MandatePayeePolicy.ANY_PAYEE -> true
            MandatePayeePolicy.LISTED_PAYEES -> listedPayeeIbans.any { normalizeMandateIban(it) == iban }
            MandatePayeePolicy.KNOWN_PAYEES -> known().any { normalizeMandateIban(it) == iban }
        }
    }

    fun effectiveExpiry(grantValidTo: OffsetDateTime?): OffsetDateTime? = when {
        expiresAt == null -> grantValidTo
        grantValidTo == null -> expiresAt
        else -> minOf(expiresAt, grantValidTo)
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
    fun requiresScaToBecome(next: McpSpendingMandate, trustedPayeeIbans: Set<String>?): Boolean =
        !isPointwiseNarrowedBy(next, trustedPayeeIbans)

    /**
     * True only when [next] is the same or stricter on every dimension in [NARROWING_DIMENSIONS].
     * [trustedPayeeIbans] is the party's ACTIVE trusted payees read at edit time, or null when that
     * lookup failed — which can only ever cost an SCA, never save one.
     */
    fun isPointwiseNarrowedBy(next: McpSpendingMandate, trustedPayeeIbans: Set<String>?): Boolean =
        next.grantId == grantId &&
            next.currency == currency &&
            notAbove(next.maxPerPayment, maxPerPayment) &&
            notAbove(next.maxPerPeriod, maxPerPeriod) &&
            next.period == period &&
            notLater(next.expiresAt, expiresAt) &&
            payeeSetShrinks(next, trustedPayeeIbans)

    /**
     * SET semantics, not an order: the allowed payees of ANY are everything, of KNOWN the party's
     * active trusted payees (which change over time), of LISTED the list. SCA-free only where the
     * new set is PROVABLY inside the old one:
     *  - from ANY: anything;
     *  - KNOWN -> KNOWN;
     *  - KNOWN -> LISTED only if every listed IBAN is currently a trusted payee (needs the lookup);
     *  - LISTED -> LISTED only as a subset;
     *  - LISTED -> KNOWN never (the trusted set may hold payees outside the list), nor -> ANY.
     */
    private fun payeeSetShrinks(next: McpSpendingMandate, trusted: Set<String>?): Boolean {
        val nextListed = next.listedPayeeIbans.mapTo(HashSet(), ::normalizeMandateIban)
        return when (payeePolicy) {
            MandatePayeePolicy.ANY_PAYEE -> true

            MandatePayeePolicy.KNOWN_PAYEES -> when (next.payeePolicy) {
                MandatePayeePolicy.KNOWN_PAYEES -> true

                MandatePayeePolicy.LISTED_PAYEES ->
                    trusted != null && trusted.mapTo(HashSet(), ::normalizeMandateIban).containsAll(nextListed)

                MandatePayeePolicy.ANY_PAYEE -> false
            }

            MandatePayeePolicy.LISTED_PAYEES ->
                next.payeePolicy == MandatePayeePolicy.LISTED_PAYEES &&
                    listedPayeeIbans.mapTo(HashSet(), ::normalizeMandateIban).containsAll(nextListed)
        }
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
    // ADR-0318: the currency's own scale via the fleet policy. Amounts are validated to at most two
    // decimals (CZK/EUR), so this never rounds and the canonical text is unchanged.
    val minorUnits = CurrencyCode.of(currency)
    fun amount(value: BigDecimal?): String =
        value?.let { RoundingPolicy.MONEY_SCALE.round(it, minorUnits).toPlainString() }.orEmpty()
    val form = buildString {
        append("openbank.mcp-spending-mandate.v1\n")
        append("grantId=").append(grantId).append('\n')
        append("currency=").append(currency).append('\n')
        append("maxPerPayment=").append(amount(maxPerPayment)).append('\n')
        append("maxPerPeriod=").append(amount(maxPerPeriod)).append('\n')
        append("periodSeconds=").append(period?.seconds?.toString().orEmpty()).append('\n')
        append("payeePolicy=").append(payeePolicy.name).append('\n')
        append("payees=").append(listedPayeeIbans.sorted().joinToString(",")).append('\n')
        append("expiresAt=").append(expiresAt?.toInstant()?.toString().orEmpty()).append('\n')
    }
    return proposalSha256(form)
}

const val MANDATE_SCA_REFERENCE_PREFIX = "mcp-mandate:"

/** Uppercase, no whitespace — applied to BOTH sides of every payee comparison. Never throws. */
internal fun normalizeMandateIban(raw: String): String = raw.filterNot(Char::isWhitespace).uppercase(Locale.ROOT)
