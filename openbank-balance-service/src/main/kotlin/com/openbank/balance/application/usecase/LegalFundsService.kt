// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.GetBalanceQuery
import com.openbank.balance.application.port.`in`.PlaceHoldCommand
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.AttachmentState
import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.PermitRequest
import com.openbank.balance.application.port.out.PocketLegalState
import com.openbank.balance.application.port.out.ProceedingsOutcome
import com.openbank.balance.application.port.out.ProceedingsSnapshot
import com.openbank.balance.application.port.out.ReserveResult
import com.openbank.balance.domain.legal.DebtorWithdrawal
import com.openbank.balance.domain.legal.RankedClaim
import com.openbank.balance.domain.legal.RemittanceDate
import com.openbank.balance.domain.legal.SeizableFunds
import com.openbank.balance.domain.legal.SeizurePriority
import com.openbank.balance.domain.legal.UnseizableAmountSchedule
import com.openbank.balance.domain.model.Balance
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.money.Money
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class LegalFundsSettings(val permitTtlSeconds: Long, val holdTtlSeconds: Long, val expiryGraceSeconds: Long = 3600)

/** A debit from an attached pocket, with the exact ledger posting it is for. */
data class LegalDebitCommand(
    val accountId: UUID,
    val currency: String,
    val amount: BigDecimal,
    val transactionId: UUID,
    /** The authenticated principal (never a body field). */
    val actor: String,
    val posting: Map<String, Any?>,
    /** Set for a creditor remittance; null for the debtor's own withdrawal. */
    val proceedingsId: UUID? = null,
)

sealed interface LegalDebitOutcome {
    /** The ledger holds a permit for this posting; post it before [expiresAt]. */
    data class Permitted(val reservationRef: UUID, val fromAllowance: BigDecimal, val expiresAt: Instant) : LegalDebitOutcome

    data class Refused(val reason: String) : LegalDebitOutcome
}

/**
 * Balance's half of legal enforcement (ADR-0395 "Balance owns amounts", ADR-0397 D2): it decides
 * how much may leave an attached pocket and asks the ledger for a single-use permit for exactly that
 * posting. The ledger never does the arithmetic; this service never posts.
 *
 * Order of effects, each idempotent by transactionId: (1) under the debtor's lock, decide and record
 * RESERVING; (2) place the balance hold (referenceId = transactionId, released by the ledger
 * projection when the posting books); (3) request the permit. A refusal at (2) or (3) voids the
 * record, so nothing authorised is ever counted twice nor lost: between (1) and (2) the amount is
 * counted as RESERVING, after (2) through the hold.
 */
class LegalFundsService(
    private val repo: LegalFundsRepository,
    private val ledger: LedgerPermitPort,
    private val balances: BalanceUseCase,
    private val schedule: UnseizableAmountSchedule,
    private val settings: LegalFundsSettings,
    private val clock: Clock,
    private val accountingClock: AccountingClock = AccountingClock.bank(clock),
) {
    suspend fun applyProceedings(snapshot: ProceedingsSnapshot): ProceedingsOutcome {
        require(snapshot.revision > 0) { "revision must be positive" }
        require(snapshot.claimAmount.signum() > 0) { "claimAmount must be positive" }
        require(snapshot.accountIds.isNotEmpty()) { "at least one attached account is required" }
        // Foreign-currency pockets need a conversion rule the pack does not state yet.
        require(snapshot.currency == schedule.currency) { "only ${schedule.currency} proceedings are supported" }
        return repo.applyProceedings(snapshot) { deliveredOn -> schedule.amountOn(deliveredOn) }
    }

    suspend fun authorize(cmd: LegalDebitCommand): LegalDebitOutcome {
        require(cmd.amount.signum() > 0) { "amount must be positive" }
        val posting = LegalPosting.parse(cmd.posting, cmd.accountId, cmd.currency, cmd.amount, cmd.transactionId)
        val reserved = reserveWithRetry(cmd, posting) ?: return LegalDebitOutcome.Refused("the balance kept changing; retry")
        val disbursement = when (reserved) {
            is ReserveResult.Refused -> return LegalDebitOutcome.Refused(reserved.reason)
            is ReserveResult.Stale -> return LegalDebitOutcome.Refused("the balance kept changing; retry")
            is ReserveResult.Replayed -> reserved.disbursement
            is ReserveResult.Reserved -> reserved.disbursement
        }
        if (!sameRequest(disbursement, cmd, posting)) {
            return LegalDebitOutcome.Refused("transactionId was already used for a different debit")
        }
        if (disbursement.status == DisbursementStatus.VOID) {
            return LegalDebitOutcome.Refused("this transaction was refused before; use a new transactionId")
        }
        // Only a disbursement reserved by THIS call, whose first permit request the ledger
        // definitively refused, may be voided: no permit can exist for it. A replay never voids.
        val fresh = reserved is ReserveResult.Reserved
        return hold(disbursement, fresh)?.let { refused -> LegalDebitOutcome.Refused(refused) }
            ?: permit(disbursement, cmd.posting, fresh)
    }

    /** A replay must match EVERY stored fact, not only the amount: pocket, kind, posting, actor. */
    private fun sameRequest(d: Disbursement, cmd: LegalDebitCommand, posting: LegalPosting): Boolean =
        d.accountId == cmd.accountId && d.currency == cmd.currency && d.amount.compareTo(cmd.amount) == 0 &&
            d.proceedingsId == cmd.proceedingsId &&
            d.kind == (if (cmd.proceedingsId == null) DisbursementKind.DEBTOR else DisbursementKind.REMITTANCE) &&
            d.postingSha256 == posting.sha256 && d.actor == cmd.actor

    /**
     * Disbursements whose permit window (plus a grace for the booking event) ended while their
     * hold was never released by a booking. Fail closed: they are REPORTED for an operator, never
     * released here, because Balance cannot tell "expired unused" from "booked, event delayed"
     * and releasing the latter would pay the protected amount twice.
     */
    suspend fun overdueUnbooked(): List<Disbursement> =
        repo.overdueUnbooked(Instant.now(clock).minusSeconds(settings.expiryGraceSeconds), settings.permitTtlSeconds)

    private suspend fun void(d: Disbursement) {
        balances.listHolds(d.accountId).filter { it.referenceId == d.transactionId.toString() }
            .forEach { balances.releaseHold(ReleaseHoldCommand(it.id)) }
        repo.advance(d.transactionId, DisbursementStatus.VOID)
    }

    private suspend fun reserveWithRetry(cmd: LegalDebitCommand, posting: LegalPosting): ReserveResult? {
        repeat(MAX_ATTEMPTS) {
            val pocket = balances.getBalance(GetBalanceQuery(cmd.accountId, cmd.currency))
            val selection = selectionFor(cmd)
            val today = accountingClock.today()
            val result = repo.reserve(
                cmd.accountId,
                cmd.currency,
                cmd.transactionId,
                pocket.version,
                selection,
                decide = { state -> decide(cmd, posting, pocket, state, today) },
                refusal = { state -> refusal(cmd, posting, pocket, state, today) },
            )
            if (result !is ReserveResult.Stale) return result
        }
        return null
    }

    /** s.304b(1) sentence 2: candidates for the allowance account, only while none is chosen. */
    private suspend fun selectionFor(cmd: LegalDebitCommand): Map<UUID, BigDecimal> {
        val candidates = repo.allowanceFor(cmd.accountId, cmd.currency) ?: return emptyMap()
        if (candidates.allowance.accountId != null) return emptyMap()
        return candidates.accounts.associateWith { account ->
            runCatching { balances.getBalance(GetBalanceQuery(account, cmd.currency)).effectiveBooked() }
                .getOrDefault(BigDecimal.ZERO)
        }
    }

    private fun decide(cmd: LegalDebitCommand, posting: LegalPosting, pocket: Balance, state: PocketLegalState, today: java.time.LocalDate): Disbursement? {
        if (state.attachments.isEmpty()) return null
        val protectedHere = protectedRemaining(state)
        return if (cmd.proceedingsId == null) {
            val plan = DebtorWithdrawal.plan(
                cmd.amount,
                pocket.effectiveAvailable(),
                state.reserving,
                state.attachments.fold(BigDecimal.ZERO) { acc, a -> acc + a.outstanding },
                protectedHere,
            ) ?: return null
            disbursement(cmd, posting, DisbursementKind.DEBTOR, plan.fromAllowance, state.allowance?.id.takeIf { plan.fromAllowance.signum() > 0 })
        } else {
            val target = state.attachments.firstOrNull { it.proceedingsId == cmd.proceedingsId } ?: return null
            if (!creditsOnlyCreditor(posting, cmd, target)) return null
            val payableFrom = RemittanceDate.earliest(target.legalForceNoticeOn, target.claimDueOn) ?: return null
            if (today.isBefore(payableFrom)) return null
            val share = allocation(pocket, state, protectedHere)[target.proceedingsId] ?: BigDecimal.ZERO
            if (cmd.amount > share) return null
            disbursement(cmd, posting, DisbursementKind.REMITTANCE, BigDecimal.ZERO, null)
        }
    }

    private fun refusal(cmd: LegalDebitCommand, posting: LegalPosting, pocket: Balance, state: PocketLegalState, today: java.time.LocalDate): String {
        if (state.attachments.isEmpty()) return "the pocket is not attached by any active proceedings"
        if (cmd.proceedingsId == null) return "the amount exceeds the protected amount and the unattached excess"
        val target = state.attachments.firstOrNull { it.proceedingsId == cmd.proceedingsId }
            ?: return "the proceedings do not attach this pocket"
        if (!creditsOnlyCreditor(posting, cmd, target)) {
            return "a remittance must credit exactly the amount to the creditor account recorded on the proceedings"
        }
        val payableFrom = RemittanceDate.earliest(target.legalForceNoticeOn, target.claimDueOn)
            ?: return "no notice of legal force has arrived (s.307(2))"
        if (today.isBefore(payableFrom)) return "remittance is not due before $payableFrom (s.307(2))"
        val share = allocation(pocket, state, protectedRemaining(state))[target.proceedingsId] ?: BigDecimal.ZERO
        return "the amount exceeds this proceedings' share ${share.toPlainString()} (s.309(2))"
    }

    /** A remittance credits the full amount to the recorded creditor account and nothing else. */
    private fun creditsOnlyCreditor(posting: LegalPosting, cmd: LegalDebitCommand, target: AttachmentState): Boolean {
        val creditor = target.creditorAccountId ?: return false
        val legs = posting.legs.filter { it.subAccountId != cmd.accountId }
        return legs.size == 1 && legs[0].subAccountId == creditor && legs[0].side == "CREDIT" &&
            legs[0].amount.compareTo(cmd.amount) == 0
    }

    private fun protectedRemaining(state: PocketLegalState): BigDecimal =
        state.allowance?.takeIf { it.accountId == state.accountId }?.remaining ?: BigDecimal.ZERO

    private fun allocation(pocket: Balance, state: PocketLegalState, protectedHere: BigDecimal): Map<UUID, BigDecimal> =
        SeizurePriority.allocate(
            SeizableFunds.of(pocket.effectiveAvailable(), state.reserving, protectedHere),
            state.attachments.map(::attached),
        )

    private fun attached(a: AttachmentState) = RankedClaim(a.proceedingsId, a.deliveredOn, a.outstanding)

    private fun disbursement(cmd: LegalDebitCommand, posting: LegalPosting, kind: DisbursementKind, fromAllowance: BigDecimal, allowanceId: UUID?) =
        Disbursement(
            transactionId = cmd.transactionId,
            kind = kind,
            accountId = cmd.accountId,
            currency = cmd.currency,
            amount = cmd.amount,
            allowanceId = allowanceId,
            fromAllowance = fromAllowance,
            proceedingsId = cmd.proceedingsId,
            reservationRef = UUID.randomUUID(),
            status = DisbursementStatus.RESERVING,
            postingSha256 = posting.sha256,
            postingCanonical = posting.canonical,
            actor = cmd.actor,
        )

    /** Null on success; the refusal reason otherwise (the record is voided). */
    private suspend fun hold(d: Disbursement, fresh: Boolean): String? {
        if (d.status != DisbursementStatus.RESERVING) return null
        return try {
            balances.placeHold(
                PlaceHoldCommand(
                    accountId = d.accountId,
                    amount = Money.of(d.amount, d.currency),
                    reason = if (d.kind == DisbursementKind.DEBTOR) HOLD_DEBTOR else HOLD_REMITTANCE,
                    referenceId = d.transactionId.toString(),
                    ttlSeconds = settings.holdTtlSeconds,
                ),
            )
            repo.advance(d.transactionId, DisbursementStatus.HELD)
            null
        } catch (e: InsufficientFundsException) {
            // No hold, so no permit was ever requested for it: safe to void, but only by its reserver.
            if (fresh) repo.advance(d.transactionId, DisbursementStatus.VOID)
            e.message ?: "insufficient funds"
        }
    }

    /** Built ONLY from the stored disbursement; [posting] is the one whose digest it stores. */
    private suspend fun permit(d: Disbursement, posting: Map<String, Any?>, fresh: Boolean): LegalDebitOutcome {
        val expiresAt = Instant.now(clock).plusSeconds(settings.permitTtlSeconds)
        val revision = ledger.accountRevision(d.accountId)
            ?: return permitted(d, expiresAt) // not enrolled: no fence, the hold alone carries it
        val issued = ledger.issue(
            PermitRequest(
                accountId = d.accountId,
                currency = d.currency,
                amount = d.amount,
                transactionId = d.transactionId,
                accountRevision = revision,
                verificationRef = d.allowanceId ?: d.proceedingsId ?: d.reservationRef,
                actorPartyId = UUID.nameUUIDFromBytes("principal:${d.actor}".toByteArray()),
                reservationRef = d.reservationRef,
                expiresAt = expiresAt,
                posting = posting,
            ),
        )
        if (!issued) {
            // The ledger's issue is idempotent (an identical permit answers 200), so a 409 on the
            // FIRST request of a disbursement this call reserved means no permit exists: release.
            // Anything else (a replay, an already PERMITTED record) keeps its hold: fail closed.
            if (fresh && d.status == DisbursementStatus.RESERVING) void(d)
            return LegalDebitOutcome.Refused("the ledger refused the permit; the restriction may have changed")
        }
        return permitted(d, expiresAt)
    }

    private suspend fun permitted(d: Disbursement, expiresAt: Instant): LegalDebitOutcome {
        if (d.status != DisbursementStatus.PERMITTED) repo.advance(d.transactionId, DisbursementStatus.PERMITTED, expiresAt)
        return LegalDebitOutcome.Permitted(d.reservationRef, d.fromAllowance, expiresAt)
    }

    companion object {
        const val HOLD_DEBTOR = "LEGAL_PROTECTED_WITHDRAWAL"
        const val HOLD_REMITTANCE = "LEGAL_REMITTANCE"
        private const val MAX_ATTEMPTS = 3
    }
}
