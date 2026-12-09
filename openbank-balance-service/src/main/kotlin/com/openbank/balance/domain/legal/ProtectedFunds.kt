// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.domain.legal

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/**
 * One effective-dated value of a jurisdiction-pack parameter (ADR-0395 D6: every amount the law
 * fixes is a dated parameter, never a literal). [verified] mirrors the pack's own verification
 * state: an unverified period is never used to move money.
 */
data class EffectivePeriod(
    val validFrom: LocalDate,
    val validTo: LocalDate?,
    val value: BigDecimal,
    val verified: Boolean,
) {
    init {
        require(validTo == null || !validTo.isBefore(validFrom)) { "validTo precedes validFrom" }
    }

    fun covers(date: LocalDate): Boolean = !date.isBefore(validFrom) && (validTo == null || !date.isAfter(validTo))
}

/** No verified value exists at all: a configuration defect, not a date gap. */
class UnverifiedLegalParameterException(message: String) : RuntimeException(message)

/**
 * The protected amount and how it was derived. [provisional] is true when no VERIFIED period
 * covers [date] and the nearest verified value was applied instead: the debtor stays protected,
 * and the gap is flagged for a person to verify (it must never cost the debtor the protection).
 */
data class ProtectedAmount(val value: BigDecimal, val provisional: Boolean, val date: LocalDate)

/**
 * CZ o.s.r. §304b(1): the one-off unseizable amount is a multiple of the individual subsistence
 * minimum. Both factors are effective-dated pack parameters, read at the date the order was
 * delivered to the bank.
 */
class UnseizableAmountSchedule(
    private val multiple: List<EffectivePeriod>,
    private val subsistenceMinimum: List<EffectivePeriod>,
    val currency: String,
) {
    init {
        // Validated at load, so a malformed pack fails the boot instead of a request (500).
        require(multiple.all { it.value.signum() > 0 && it.value.stripTrailingZeros().scale() <= 0 }) {
            "the unseizable multiple must be a positive whole number"
        }
        require(subsistenceMinimum.all { it.value.signum() > 0 && it.value.stripTrailingZeros().scale() <= 2 }) {
            "the subsistence minimum must be a positive amount with at most 2 decimals"
        }
        listOf(multiple, subsistenceMinimum).forEach { periods ->
            periods.sortedBy { it.validFrom }.zipWithNext().forEach { (a, b) ->
                require(a.validTo != null && a.validTo.isBefore(b.validFrom)) { "overlapping parameter periods" }
            }
        }
    }

    fun amountOn(date: LocalDate): ProtectedAmount {
        val (m, mProvisional) = resolve(multiple, "unseizable multiple", date)
        val (s, sProvisional) = resolve(subsistenceMinimum, "subsistence minimum", date)
        return ProtectedAmount(m.multiply(s).setScale(2, RoundingMode.HALF_UP), mProvisional || sProvisional, date)
    }

    /**
     * The verified value covering [date]; otherwise the latest verified value that started before
     * it (or the earliest one), flagged provisional. An unverified period is never applied.
     */
    private fun resolve(periods: List<EffectivePeriod>, name: String, date: LocalDate): Pair<BigDecimal, Boolean> {
        val verified = periods.filter { it.verified }.sortedBy { it.validFrom }
        if (verified.isEmpty()) throw UnverifiedLegalParameterException("no verified $name is configured")
        verified.firstOrNull { it.covers(date) }?.let { return it.value to false }
        val nearest = verified.lastOrNull { !it.validFrom.isAfter(date) } ?: verified.first()
        return nearest.value to true
    }
}

/**
 * One set of proceedings competing for one attached pocket. The claim belongs to the proceedings,
 * not the account: one order may attach several accounts.
 */
data class RankedClaim(
    val proceedingsId: UUID,
    /** §309(2): the day the order was delivered to the bank decides its rank. */
    val deliveredOn: LocalDate,
    /** Claim still outstanding for the whole proceedings (claim minus every remittance already made). */
    val outstanding: BigDecimal,
)

/**
 * CZ o.s.r. §309(2): earlier delivery day ranks first; orders delivered the same day share pro rata.
 *
 * Shares must not depend on who asks first or how often. [entitlements] therefore allocates the
 * pocket's GROSS pool (what is seizable now PLUS everything already remitted from it to these
 * proceedings) over each proceedings' claim on the pocket, and subtracts what each already
 * received. Re-asking cannot grow a share: every remittance re-enters the pool it came from.
 */
object SeizurePriority {
    fun entitlements(seizableNow: BigDecimal, claims: List<PocketClaim>): Map<UUID, BigDecimal> {
        val pool = seizableNow.max(BigDecimal.ZERO) + claims.fold(BigDecimal.ZERO) { acc, c -> acc + c.receivedHere }
        val gross = allocate(pool, claims.map { RankedClaim(it.proceedingsId, it.deliveredOn, it.claimOnPocket) })
        // Never more than is seizable NOW: an entitlement earned against the gross pool can only be
        // paid from what is still on the pocket (and outside the protected amount).
        val now = seizableNow.max(BigDecimal.ZERO)
        return claims.associate { c ->
            c.proceedingsId to
                ((gross[c.proceedingsId] ?: BigDecimal.ZERO) - c.receivedHere).max(BigDecimal.ZERO).min(now)
        }
    }

    /**
     * Splits [seizable] over [attachments] of ONE pocket. Each pro rata share is rounded DOWN to
     * the cent, so the sum never exceeds [seizable]; an undistributed cent stays on the account.
     */
    fun allocate(seizable: BigDecimal, attachments: List<RankedClaim>): Map<UUID, BigDecimal> {
        require(attachments.map { it.proceedingsId }.toSet().size == attachments.size) { "one row per proceedings" }
        var remaining = seizable.max(BigDecimal.ZERO)
        val result = linkedMapOf<UUID, BigDecimal>()
        attachments.filter {
            it.outstanding.signum() > 0
        }.groupBy { it.deliveredOn }.toSortedMap().values.forEach { rank ->
            val claimed = rank.fold(BigDecimal.ZERO) { acc, a -> acc + a.outstanding }
            if (remaining >= claimed) {
                rank.forEach { result[it.proceedingsId] = it.outstanding }
                remaining -= claimed
            } else {
                rank.forEach {
                    result[it.proceedingsId] = remaining.multiply(it.outstanding).divide(claimed, 2, RoundingMode.DOWN)
                }
                remaining = BigDecimal.ZERO
            }
        }
        attachments.forEach { result.putIfAbsent(it.proceedingsId, BigDecimal.ZERO) }
        return result
    }
}

/** One proceedings' claim on one pocket and what it already received from that pocket. */
data class PocketClaim(
    val proceedingsId: UUID,
    val deliveredOn: LocalDate,
    val claimOnPocket: BigDecimal,
    val receivedHere: BigDecimal,
)

/** CZ o.s.r. §307(2): the bank remits the day after the notice of legal force arrives, or after maturity. */
object RemittanceDate {
    fun earliest(legalForceNoticeOn: LocalDate?, claimDueOn: LocalDate?): LocalDate? =
        legalForceNoticeOn?.let { notice -> maxOf(notice, claimDueOn ?: notice).plusDays(1) }
}

/**
 * CZ o.s.r. §304b(1) sentence 2: with several attached accounts at one bank the amount is paid only
 * from the account with the highest balance. Ties resolve to the lowest account id so the choice is
 * reproducible (an open legal question, recorded in the threat model).
 */
object ProtectedAccountSelection {
    fun select(balances: Map<UUID, BigDecimal>): UUID {
        require(balances.isNotEmpty()) { "no attached account to pay the protected amount from" }
        return balances.entries.sortedWith(
            compareByDescending<Map.Entry<UUID, BigDecimal>> {
                it.value
            }.thenBy { it.key },
        )
            .first().key
    }
}

/**
 * The one-off protected amount for one debtor. §304b(2): overlapping proceedings share ONE
 * allowance; a new allowance arises only once every proceedings it covered has ended.
 */
data class ProtectedAllowance(
    val id: UUID,
    val debtorPartyId: UUID,
    val currency: String,
    val amount: BigDecimal,
    /** Chosen on first use (§304b(1) sentence 2); null until then. */
    val accountId: UUID?,
    /** Σ debtor withdrawals authorised against it, including ones not yet booked. */
    val drawn: BigDecimal,
) {
    init {
        require(amount.signum() > 0) { "protected amount must be positive" }
        require(drawn.signum() >= 0 && drawn <= amount) { "drawn must stay within the protected amount" }
    }

    val remaining: BigDecimal get() = amount - drawn

    fun canDraw(value: BigDecimal): Boolean = value.signum() > 0 && value <= remaining
}

/**
 * What may leave an attached pocket. [effectiveAvailable] already excludes active holds (pending
 * debtor withdrawals and remittances, ADR-0039 cover holds); [reserving] is authorisations whose
 * hold is not placed yet; [protectedRemaining] is never seizable on the allowance account.
 */
object SeizableFunds {
    fun of(effectiveAvailable: BigDecimal, reserving: BigDecimal, protectedRemaining: BigDecimal): BigDecimal =
        (effectiveAvailable - reserving - protectedRemaining).max(BigDecimal.ZERO)
}

/**
 * A debtor withdrawal from an attached pocket. The order attaches only up to the outstanding claims
 * (o.s.r. §303), so funds above them stay free; below that line only the protected allowance is
 * payable. The free excess is spent first and does not consume the one-off allowance.
 */
data class DebtorWithdrawal(val fromExcess: BigDecimal, val fromAllowance: BigDecimal) {
    companion object {
        /** Null when [amount] exceeds what the debtor may take. */
        fun plan(
            amount: BigDecimal,
            effectiveAvailable: BigDecimal,
            reserving: BigDecimal,
            outstandingClaims: BigDecimal,
            allowanceRemaining: BigDecimal,
        ): DebtorWithdrawal? {
            if (amount.signum() <= 0) return null
            val spendable = (effectiveAvailable - reserving).max(BigDecimal.ZERO)
            val protectedPart = allowanceRemaining.min(spendable)
            val excess = (spendable - protectedPart - outstandingClaims).max(BigDecimal.ZERO)
            val fromExcess = amount.min(excess)
            val fromAllowance = amount - fromExcess
            return if (fromAllowance <= protectedPart) DebtorWithdrawal(fromExcess, fromAllowance) else null
        }
    }
}
