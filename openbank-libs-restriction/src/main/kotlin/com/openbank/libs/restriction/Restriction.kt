// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.restriction

import com.openbank.libs.domain.money.CurrencyCode
import java.math.BigDecimal
import java.util.UUID

/** Who imposed the restriction. One type for all of them; the source never changes the arithmetic. */
enum class RestrictionSource { LEGAL, FRAUD, AML, OPERATOR, PARTY_STANDING }

/**
 * Desired state of ONE restriction.
 * - PENDING: a restriction exists but its terms are not projected yet. A non-legal PENDING blocks
 *   its scope (scoped fail-closed). A LEGAL PENDING maps to the posting permit like any LEGAL
 *   restriction, and the issuer refuses permits while it is pending; while the ledger's legal
 *   enforcement flag is off it therefore blocks nothing (see LedgerRestrictionPolicy).
 * - HOLD: the terms in [Restriction.amount] apply.
 * - RELEASE: durable tombstone. Retained so an old HOLD cannot resurrect it.
 */
enum class RestrictionDisposition { PENDING, HOLD, RELEASE }

/**
 * Whether the customer may learn of the restriction (the legal-orders ADR (#17943) D2). RESTRICTED must never reach a
 * customer surface or a broadly read topic. AML restrictions are always RESTRICTED.
 */
enum class TippingOffClass { NONE, RESTRICTED }

/** What the restriction covers. */
sealed interface RestrictionScope {
    data class Party(val partyId: UUID) : RestrictionScope

    /** Every currency pocket of one account, including pockets opened later. */
    data class Account(val accountId: UUID) : RestrictionScope

    /** One currency pocket of one account. */
    data class Pocket(val accountId: UUID, val currency: CurrencyCode) : RestrictionScope
}

/** How much is blocked. */
sealed interface RestrictionAmount {
    data object Full : RestrictionAmount

    /**
     * Value-equal, not scale-equal: `1000.00` and `1000.0000` are the same amount. A snapshot read
     * back from storage at another scale must compare DUPLICATE, never CONFLICT.
     */
    class Limited(value: BigDecimal, val currency: CurrencyCode) : RestrictionAmount {
        val value: BigDecimal = value.stripTrailingZeros()

        init {
            require(this.value.signum() > 0) { "Restricted amount must be positive" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Limited && value.compareTo(other.value) == 0 && currency == other.currency)

        override fun hashCode(): Int = 31 * value.hashCode() + currency.hashCode()

        override fun toString(): String = "Limited(value=${value.toPlainString()}, currency=$currency)"
    }
}

@JvmInline
value class RestrictionReasonCode(val value: String) {
    init {
        require(PATTERN.matches(value)) { "Reason code must match ${PATTERN.pattern}" }
    }

    private companion object {
        val PATTERN = Regex("[A-Z][A-Z0-9_]{0,63}")
    }
}

/**
 * Kind of legal order behind a LEGAL restriction (the legal-orders ADR (#17943) D1). INFO_REQUEST is absent on purpose:
 * it produces a disclosure, never a restriction.
 */
enum class LegalKind { ENFORCEMENT, INSOLVENCY, ESTATE, CRIMINAL_SEIZURE }

/**
 * What a higher revision may never move: the restriction, its source, legal kind and scope.
 * [legalKind] is present exactly when [source] is LEGAL.
 */
data class RestrictionIdentity(
    val restrictionId: UUID,
    val source: RestrictionSource,
    val scope: RestrictionScope,
    val legalKind: LegalKind? = null,
) {
    init {
        require((source == RestrictionSource.LEGAL) == (legalKind != null)) {
            "legalKind is required for a LEGAL restriction and forbidden for any other source"
        }
    }
}

/**
 * Complete snapshot of one restriction (hold/release pair by [disposition]), versioned by [revision].
 * [amount] and [protectedAmount] are mirrored for display and gating only: Balance owns the
 * arithmetic (the legal-orders ADR (#17943) D2). Only source, scope, extent FULL vs LIMITED and disposition decide here.
 */
data class Restriction(
    override val identity: RestrictionIdentity,
    override val revision: Long,
    val disposition: RestrictionDisposition,
    val amount: RestrictionAmount?,
    val protectedAmount: RestrictionAmount.Limited?,
    val tippingOff: TippingOffClass,
    val contentSha256: String,
    /**
     * Opaque reference to a Party representation (the insolvency ADR (#17938) D3). Party owns who may act on the
     * account; this type never names a person or holder.
     */
    val representationRef: UUID? = null,
    /**
     * Held by the source service only. Projections and readers (ledger included) carry null:
     * the reason is resolvable only through the owner's audited lookup (the legal-orders ADR (#17943) need-to-know).
     */
    val reasonCode: RestrictionReasonCode? = null,
) : Revisioned<RestrictionIdentity> {
    init {
        require(revision > 0) { "Restriction revision must be positive" }
        require(SHA256.matches(contentSha256)) { "Restriction content digest must be lowercase SHA-256" }
        val mustWithhold = identity.source == RestrictionSource.AML || identity.legalKind == LegalKind.CRIMINAL_SEIZURE
        require(!mustWithhold || tippingOff == TippingOffClass.RESTRICTED) {
            "AML and criminal-seizure restrictions are always tipping-off RESTRICTED"
        }
        when (disposition) {
            RestrictionDisposition.HOLD -> require(amount != null) { "A HOLD must state its amount" }
            RestrictionDisposition.PENDING, RestrictionDisposition.RELEASE ->
                require(amount == null && protectedAmount == null) { "$disposition carries no terms" }
        }
        val pocketCurrency = (identity.scope as? RestrictionScope.Pocket)?.currency
        listOfNotNull(amount as? RestrictionAmount.Limited, protectedAmount).forEach {
            require(pocketCurrency == it.currency) { "An amount requires a pocket scope in the same currency" }
        }
    }

    val restrictionId: UUID get() = identity.restrictionId

    /** True while it blocks anything: PENDING and HOLD do, a RELEASE tombstone does not. */
    val active: Boolean get() = disposition != RestrictionDisposition.RELEASE

    /** Does it reach the given account pocket? A party scope cannot be resolved here and never matches. */
    fun covers(accountId: UUID, currency: CurrencyCode): Boolean = when (val s = identity.scope) {
        is RestrictionScope.Party -> false
        is RestrictionScope.Account -> s.accountId == accountId
        is RestrictionScope.Pocket -> s.accountId == accountId && s.currency == currency
    }

    private companion object {
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}

/** What the ledger posting fence does with one debit on one pocket. */
enum class LedgerDebitRule {
    /** No restriction the ledger enforces covers the pocket. */
    FREE,

    /** A LEGAL restriction covers it: the the legal-process ADR (#17949) posting permit is the fence for every debit. */
    PERMIT_REQUIRED,

    /** A non-legal FULL hold, or a non-legal restriction whose terms are not projected yet (PENDING). */
    REFUSED,
}

/**
 * Which restrictions the ledger enforces (the legal-orders ADR (#17943) D2, "Readers"). Deliberately NO amount
 * arithmetic: available / blocked / protected amounts are Balance's (ADR-0039, the legal-process ADR (#17949) D2), so a
 * non-legal LIMITED hold is enforced as a Balance encumbrance and is FREE here.
 *
 * Stricter wins: REFUSED beats PERMIT_REQUIRED, so a permit can never lift an operator, fraud, AML
 * or party-standing FULL block. A PENDING restriction already covers its scope, so blocking it is
 * the scoped fail-closed the ADR asks for; nothing outside an enrolled scope is affected.
 */
object LedgerRestrictionPolicy {
    fun rule(accountId: UUID, currency: CurrencyCode, restrictions: Collection<Restriction>): LedgerDebitRule {
        val applicable = restrictions.filter { it.active && it.covers(accountId, currency) }
        val (legal, other) = applicable.partition { it.identity.source == RestrictionSource.LEGAL }
        return when {
            other.any { it.disposition == RestrictionDisposition.PENDING || it.amount == RestrictionAmount.Full } ->
                LedgerDebitRule.REFUSED
            legal.isNotEmpty() -> LedgerDebitRule.PERMIT_REQUIRED
            else -> LedgerDebitRule.FREE
        }
    }
}
