// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.out.AttachmentState
import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.PocketLegalState
import com.openbank.balance.domain.legal.DebtorWithdrawal
import com.openbank.balance.domain.legal.PocketClaim
import com.openbank.balance.domain.legal.RemittanceDate
import com.openbank.balance.domain.legal.SeizableFunds
import com.openbank.balance.domain.legal.SeizurePriority
import com.openbank.libs.domain.identifiers.Ids
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The decision about one legal debit, made under the debtor's lock from [PocketLegalState]. */
sealed interface LegalDebitDecision {
    data class Allowed(val kind: DisbursementKind, val fromAllowance: BigDecimal, val allowanceId: UUID?) :
        LegalDebitDecision

    data class Refused(val reason: String) : LegalDebitDecision
}

/** Pure decision rules (CZ o.s.r. ss.303, 304b, 307, 309); no I/O. */
object LegalDebitPolicy {
    fun decide(
        cmd: LegalDebitCommand,
        posting: LegalPosting,
        effectiveAvailable: BigDecimal,
        state: PocketLegalState,
        today: LocalDate,
    ): LegalDebitDecision {
        if (state.attachments.isEmpty()) return refused("the pocket is not attached by any active proceedings")
        val protectedHere = protectedRemaining(state)
        if (cmd.proceedingsId == null) {
            val plan = DebtorWithdrawal.plan(
                cmd.amount,
                effectiveAvailable,
                state.reserving,
                state.attachments.fold(BigDecimal.ZERO) { acc, a -> acc + a.outstanding },
                protectedHere,
            ) ?: return refused("the amount exceeds the protected amount and the unattached excess")
            val allowanceId = state.allowance?.id.takeIf { plan.fromAllowance.signum() > 0 }
            return LegalDebitDecision.Allowed(DisbursementKind.DEBTOR, plan.fromAllowance, allowanceId)
        }
        val target = state.attachments.firstOrNull { it.proceedingsId == cmd.proceedingsId }
            ?: return refused("the proceedings do not attach this pocket")
        if (!creditsOnlyCreditor(posting, cmd, target)) {
            return refused(
                "a remittance must credit exactly the amount to the creditor account recorded on the proceedings",
            )
        }
        val payableFrom = RemittanceDate.earliest(target.legalForceNoticeOn, target.claimDueOn)
            ?: return refused("no notice of legal force has arrived (s.307(2))")
        if (today.isBefore(payableFrom)) return refused("remittance is not due before $payableFrom (s.307(2))")
        val seizable = SeizableFunds.of(effectiveAvailable, state.reserving, protectedHere)
        val share = SeizurePriority.entitlements(seizable, state.attachments.map(::claim))[target.proceedingsId]
            ?: BigDecimal.ZERO
        if (cmd.amount >
            share
        ) {
            return refused("the amount exceeds this proceedings' share ${share.toPlainString()} (s.309(2))")
        }
        return LegalDebitDecision.Allowed(DisbursementKind.REMITTANCE, BigDecimal.ZERO, null)
    }

    /** A replay must match EVERY stored fact, not only the amount: pocket, kind, posting, actor. */
    fun sameRequest(d: Disbursement, cmd: LegalDebitCommand, posting: LegalPosting): Boolean =
        d.accountId == cmd.accountId &&
            d.currency == cmd.currency &&
            d.amount.compareTo(cmd.amount) == 0 &&
            d.proceedingsId == cmd.proceedingsId &&
            d.kind == (if (cmd.proceedingsId == null) DisbursementKind.DEBTOR else DisbursementKind.REMITTANCE) &&
            d.postingSha256 == posting.sha256 &&
            d.actor == cmd.actor

    fun disbursement(cmd: LegalDebitCommand, posting: LegalPosting, allowed: LegalDebitDecision.Allowed) = Disbursement(
        transactionId = cmd.transactionId,
        kind = allowed.kind,
        accountId = cmd.accountId,
        currency = cmd.currency,
        amount = cmd.amount,
        allowanceId = allowed.allowanceId,
        fromAllowance = allowed.fromAllowance,
        proceedingsId = cmd.proceedingsId,
        reservationRef = Ids.newId(),
        status = DisbursementStatus.RESERVING,
        postingSha256 = posting.sha256,
        postingCanonical = posting.canonical,
        actor = cmd.actor,
    )

    private fun refused(reason: String) = LegalDebitDecision.Refused(reason)

    private fun claim(a: AttachmentState) = PocketClaim(a.proceedingsId, a.deliveredOn, a.claimOnPocket, a.remittedHere)

    /** A remittance credits the full amount to the recorded creditor account and nothing else. */
    private fun creditsOnlyCreditor(posting: LegalPosting, cmd: LegalDebitCommand, target: AttachmentState): Boolean {
        val creditor = target.creditorAccountId ?: return false
        val legs = posting.legs.filter { it.subAccountId != cmd.accountId }
        return legs.size == 1 &&
            legs[0].subAccountId == creditor &&
            legs[0].side == "CREDIT" &&
            legs[0].amount.compareTo(cmd.amount) == 0
    }

    private fun protectedRemaining(state: PocketLegalState): BigDecimal =
        state.allowance?.takeIf { it.accountId == state.accountId }?.remaining ?: BigDecimal.ZERO
}
