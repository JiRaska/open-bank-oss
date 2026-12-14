// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.GetBalanceQuery
import com.openbank.balance.application.port.`in`.PlaceHoldCommand
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.LegalProceedingsRepository
import com.openbank.balance.application.port.out.PermitRequest
import com.openbank.balance.application.port.out.PocketLegalState
import com.openbank.balance.application.port.out.ProceedingsOutcome
import com.openbank.balance.application.port.out.ProceedingsSnapshot
import com.openbank.balance.application.port.out.ProvisionalParameterAlarm
import com.openbank.balance.application.port.out.ReserveResult
import com.openbank.balance.domain.legal.UnseizableAmountSchedule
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
    data class Permitted(val reservationRef: UUID, val fromAllowance: BigDecimal, val expiresAt: Instant) :
        LegalDebitOutcome

    data class Refused(val reason: String) : LegalDebitOutcome
}

/**
 * Balance's half of legal enforcement (#17949: Balance owns amounts; ADR-0397 D2): it decides
 * how much may leave an attached pocket and asks the ledger for a single-use permit for exactly that
 * posting. The ledger never does the arithmetic; this service never posts.
 *
 * Order of effects, each idempotent by transactionId: (1) under the debtor's lock, decide and record
 * RESERVING; (2) place the balance hold (referenceId = transactionId, released by the ledger
 * projection when the posting books) -> HELD; (3) request the permit -> PERMITTED. Only the call
 * that reserved a record and saw its first refusal voids it; PERMITTED is final except through the
 * operator release (maker-checker, ledger-confirmed expired and unconsumed).
 */
class LegalFundsService(
    private val proceedings: LegalProceedingsRepository,
    private val repo: LegalFundsRepository,
    private val ledger: LedgerPermitPort,
    private val balances: BalanceUseCase,
    private val schedule: UnseizableAmountSchedule,
    private val settings: LegalFundsSettings,
    private val clock: Clock,
    private val alarm: ProvisionalParameterAlarm = ProvisionalParameterAlarm { _, _, _ -> },
    private val accountingClock: AccountingClock = AccountingClock.bank(clock),
) {
    suspend fun applyProceedings(snapshot: ProceedingsSnapshot): ProceedingsOutcome {
        require(snapshot.revision > 0) { "revision must be positive" }
        require(snapshot.claimAmount.signum() > 0) { "claimAmount must be positive" }
        require(snapshot.accountIds.isNotEmpty()) { "at least one attached account is required" }
        // Foreign-currency pockets need a conversion rule the pack does not state yet.
        require(snapshot.currency == schedule.currency) { "only ${schedule.currency} proceedings are supported" }
        return proceedings.applyProceedings(snapshot) { deliveredOn ->
            schedule.amountOn(deliveredOn).also {
                if (it.provisional) alarm.raise(snapshot.debtorPartyId, deliveredOn, it.value)
            }
        }
    }

    /**
     * Settles provisional allowances once the pack has a VERIFIED value for their date: raised to
     * the verified amount, never lowered below what was already protected. Returns how many
     * allowances are STILL provisional (the gauge the alert reads).
     */
    suspend fun settleProvisional(): Int = settleProvisionalBatch().remaining

    internal suspend fun settleProvisionalBatch(): ProvisionalSettlement {
        var remaining = 0
        var settled = 0
        proceedings.openProvisional().forEach { (id, date, current) ->
            val resolved = schedule.amountOn(date)
            if (resolved.provisional) {
                remaining++
            } else if (proceedings.settleProvisional(id, resolved.value.max(current))) {
                settled++
            }
        }
        return ProvisionalSettlement(remaining = remaining, settled = settled)
    }

    internal data class ProvisionalSettlement(val remaining: Int, val settled: Int)

    suspend fun authorize(cmd: LegalDebitCommand): LegalDebitOutcome {
        require(cmd.amount.signum() > 0) { "amount must be positive" }
        val posting = LegalPosting.parse(cmd.posting, cmd.accountId, cmd.currency, cmd.amount, cmd.transactionId)
        val reserved = reserveWithRetry(cmd, posting)
        val disbursement = when (reserved) {
            null, is ReserveResult.Stale -> return LegalDebitOutcome.Refused("the balance kept changing; retry")
            is ReserveResult.Refused -> return LegalDebitOutcome.Refused(reserved.reason)
            is ReserveResult.Replayed -> reserved.disbursement
            is ReserveResult.Reserved -> reserved.disbursement
        }
        if (!LegalDebitPolicy.sameRequest(disbursement, cmd, posting)) {
            return LegalDebitOutcome.Refused("transactionId was already used for a different debit")
        }
        if (disbursement.status == DisbursementStatus.VOID) {
            return LegalDebitOutcome.Refused("this transaction was refused before; use a new transactionId")
        }
        // Only the call that reserved the record (and so makes its first permit request) may void
        // it. A replay never voids, whatever state it reads.
        val fresh = reserved is ReserveResult.Reserved
        return hold(disbursement, fresh)?.let { LegalDebitOutcome.Refused(it) }
            ?: permit(disbursement, cmd.posting, fresh)
    }

    /**
     * Disbursements whose permit window (plus a grace for the booking event) ended while their
     * hold was never released by a booking. Reported only: Balance cannot tell "expired unused"
     * from "booked, event delayed"; an operator releases through [LegalDisbursementReleaseService].
     */
    suspend fun overdueUnbooked(): List<Disbursement> =
        repo.overdueUnbooked(Instant.now(clock).minusSeconds(settings.expiryGraceSeconds), settings.permitTtlSeconds)

    private suspend fun reserveWithRetry(cmd: LegalDebitCommand, posting: LegalPosting): ReserveResult? {
        repeat(MAX_ATTEMPTS) {
            val pocket = balances.getBalance(GetBalanceQuery(cmd.accountId, cmd.currency))
            val selection = selectionFor(cmd, proceedings, balances)
            val today = accountingClock.today()
            val decide = { state: PocketLegalState ->
                LegalDebitPolicy.decide(cmd, posting, pocket.effectiveAvailable(), state, today)
            }
            val result = repo.reserve(
                cmd.accountId,
                cmd.currency,
                cmd.transactionId,
                pocket.version,
                selection,
                decide = { state ->
                    (decide(state) as? LegalDebitDecision.Allowed)?.let {
                        LegalDebitPolicy.disbursement(cmd, posting, it)
                    }
                },
                refusal = { state -> (decide(state) as? LegalDebitDecision.Refused)?.reason ?: "refused" },
            )
            if (result !is ReserveResult.Stale) return result
        }
        return null
    }

    /** Null on success; the refusal reason otherwise. */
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
            // No hold, so no permit was ever requested for it; still, only its reserver voids it.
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
            // FIRST request of a record this call reserved means no permit exists: release. A
            // replay keeps everything held (fail closed).
            if (fresh && d.status == DisbursementStatus.RESERVING) release(d)
            return LegalDebitOutcome.Refused("the ledger refused the permit; the restriction may have changed")
        }
        return permitted(d, expiresAt)
    }

    private suspend fun release(d: Disbursement) {
        balances.listHolds(d.accountId).filter { it.referenceId == d.transactionId.toString() }
            .forEach { balances.releaseHold(ReleaseHoldCommand(it.id, legalWorkflow = true)) }
        repo.advance(d.transactionId, DisbursementStatus.VOID)
    }

    private suspend fun permitted(d: Disbursement, expiresAt: Instant): LegalDebitOutcome {
        if (d.status !=
            DisbursementStatus.PERMITTED
        ) {
            repo.advance(d.transactionId, DisbursementStatus.PERMITTED, expiresAt)
        }
        return LegalDebitOutcome.Permitted(d.reservationRef, d.fromAllowance, expiresAt)
    }

    companion object {
        const val HOLD_DEBTOR = "LEGAL_PROTECTED_WITHDRAWAL"
        const val HOLD_REMITTANCE = "LEGAL_REMITTANCE"
        val LEGAL_HOLD_REASONS = setOf(HOLD_DEBTOR, HOLD_REMITTANCE)
        private const val MAX_ATTEMPTS = 3
    }
}

/** s.304b(1) sentence 2: candidates for the allowance account, only while none is chosen. */
private suspend fun selectionFor(
    cmd: LegalDebitCommand,
    proceedings: LegalProceedingsRepository,
    balances: BalanceUseCase,
): Map<UUID, BigDecimal> {
    val candidates = proceedings.allowanceFor(cmd.accountId, cmd.currency) ?: return emptyMap()
    if (candidates.allowance.accountId != null) return emptyMap()
    return candidates.accounts.associateWith { account ->
        runCatching { balances.getBalance(GetBalanceQuery(account, cmd.currency)).effectiveBooked() }
            .getOrDefault(BigDecimal.ZERO)
    }
}
