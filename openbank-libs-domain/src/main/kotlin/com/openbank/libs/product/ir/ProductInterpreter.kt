// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// One function per action of the closed instruction set; the rule loop skips non-matching rules and stops
// at the first Reject, which is the ADR-0352 §2 semantics.
@file:Suppress("TooManyFunctions", "LoopWithTooManyJumpStatements")

package com.openbank.libs.product.ir

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The pure interpreter (ADR-0352 §3): `evaluate(revision, state, event, clock)` is a function of
 * its arguments and nothing else. Zero I/O, no clock but [ProductClock], no randomness, no
 * logging, no metrics. The same class runs in the production consumer, in simulation, in the CI
 * golden runner and behind Studio. Arithmetic is delegated to [ProductArithmetic]
 * (`openbank-libs-finance`); nothing here multiplies, scales or rounds.
 *
 * Runtime holds of the §2 limits: more than [IrLimits.MAX_INSTRUCTIONS_PER_EVALUATION]
 * instructions, or a `Post` that is not balanced per currency, throws [ProductEvaluationException]
 * instead of returning — a defect in the interpreter or the revision, never a ledger error to find
 * later.
 */
class ProductInterpreter(private val arithmetic: ProductArithmetic) {

    fun evaluate(
        revision: ProductRevisionIr,
        state: ProductState,
        event: ProductEvent,
        clock: ProductClock,
    ): List<Instruction> {
        val run = Run(revision, state, event, clock.today())
        val rules = revision.hooks[event.hook].orEmpty()
        for (rule in rules) {
            if (event.hook == Hook.SCHEDULED && rule.trigger != event.tag) continue
            val gate = rule.whenPredicate
            if (gate != null && !PredicateEvaluator.test(gate, state, event.posting, run.today)) continue
            run.apply(rule)
            if (run.rejected) break
        }
        // A rejected posting does not happen, so nothing an earlier rule computed for it may be
        // posted either: the result of a rejected evaluation is the Reject alone.
        return if (run.rejected) run.finish().filterIsInstance<Instruction.Reject>() else run.finish()
    }

    private inner class Run(
        val revision: ProductRevisionIr,
        val state: ProductState,
        val event: ProductEvent,
        val today: LocalDate,
    ) {
        private val out = ArrayList<Instruction>()
        var rejected = false
            private set
        private val currency = CurrencyCode.of(state.currency)

        /**
         * IR v2 running state: the deposit balance and accrued interest AS OF the instructions this
         * evaluation has already emitted, so a second fee, or a capitalisation after an accrual in the same
         * hook, sees what the first one did. Only v2 reads them; v1 reads the snapshot, as it always has.
         */
        private val v2: Boolean = revision.irVersion >= IrVersion.V2

        // Held in one object created only for v2, so a v1 evaluation carries a single null reference
        // and allocates nothing for state it never reads (ProductInterpreterBench allocation baseline).
        private val running: Running? = if (v2) Running(initialRunBalance(), state.accruedInterest) else null
        private val v2State: Running get() = checkNotNull(running) { "running state is IR v2 only" }
        private val startBalance: BigDecimal get() = v2State.start
        private var runBalance: BigDecimal
            get() = v2State.balance
            set(value) {
                v2State.balance = value
            }
        private var runAccrued: BigDecimal
            get() = v2State.accrued
            set(value) {
                v2State.accrued = value
            }

        init {
            // A v2 fee floor is a bare amount in the revision's currency; evaluating it against an account in
            // another currency would compare unlike amounts. v1 keeps its behaviour and is not checked here.
            if (revision.irVersion >= IrVersion.V2 && state.currency != revision.currency) {
                throw ProductEvaluationException(
                    "state currency ${state.currency} differs from revision currency ${revision.currency}",
                )
            }
        }

        /**
         * The v2 running balance starts where the deposit stands for THIS hook. `postPosting` (and every
         * other hook) receives a state that already includes the customer posting — `ProductReplay` and
         * the golden runner apply it between `prePosting` and `postPosting` — so it starts at
         * `state.balance`. `prePosting` is asked BEFORE the posting happens, and anything it posts lands
         * after the posting if it is accepted, so it starts at the projected balance, exactly what the
         * `PROJECTED_BALANCE` predicate reads.
         */
        private fun initialRunBalance(): BigDecimal {
            val posting = event.posting
            if (revision.irVersion < IrVersion.V2 || event.hook != Hook.PRE_POSTING || posting == null) {
                return state.balance
            }
            val signed = if (posting.direction == PostingDirection.CREDIT) posting.amount else posting.amount.negate()
            return state.balance + signed
        }

        /**
         * Balance an accrual is computed on. v1: the snapshot. v2: the snapshot plus whatever THIS evaluation
         * has already posted to the deposit (so CAPITALISE then ACCRUE compounds), but never the pending
         * customer posting of a `prePosting`: interest accrues on money the account holds, not on a posting
         * that may still be rejected.
         */
        private val accrualBalance: BigDecimal
            get() = if (v2) state.balance + (runBalance - startBalance) else state.balance

        private inner class Running(val start: BigDecimal, var accrued: BigDecimal) {
            var balance: BigDecimal = start

            /** End of the current term; a roll-over in this evaluation moves it. Null is the first term. */
            var maturesOn: LocalDate? = state.maturesOn
        }

        fun finish(): List<Instruction> = out.toList()

        private fun emit(i: Instruction) {
            if (i is Instruction.Post && !i.isBalancedPerCurrency()) {
                throw ProductEvaluationException("rule ${i.ruleId} produced an unbalanced Post: ${i.lines}")
            }
            if (out.size >= IrLimits.MAX_INSTRUCTIONS_PER_EVALUATION) {
                throw ProductEvaluationException(
                    "evaluation of ${event.hook} exceeded ${IrLimits.MAX_INSTRUCTIONS_PER_EVALUATION} instructions",
                )
            }
            out += i
            // v1 never reads the running state, so it does not pay for keeping it (allocation baseline).
            if (v2 && i is Instruction.Post) {
                for (l in i.lines) {
                    val signed = if (l.direction == PostingDirection.CREDIT) l.amount else l.amount.negate()
                    when (l.accountingClass) {
                        AccountingClass.CUSTOMER_DEPOSIT -> runBalance += signed
                        AccountingClass.ACCRUED_INTEREST_PAYABLE -> runAccrued += signed
                        else -> Unit
                    }
                }
            }
        }

        private fun post(ruleId: String, narrative: String, vararg lines: PostingLine) =
            post(ruleId, narrative, lines.toList())

        private fun post(ruleId: String, narrative: String, lines: List<PostingLine>) {
            emit(Instruction.Post(ruleId, revision.revisionHash, revision.irVersion, lines, narrative))
        }

        private fun line(cls: AccountingClass, dir: PostingDirection, amount: BigDecimal) =
            PostingLine(cls, dir, amount, state.currency)

        fun apply(rule: HookRule) {
            when (val a = rule.action) {
                is Action.Schedule -> schedule(rule.ruleId, a)
                Action.AccrueInterest -> accrue()
                // A capitalisation on onClose is the account's last one: the IR v2 residue rule applies.
                Action.CapitaliseInterest -> capitalise(rule.ruleId, final = event.hook == Hook.ON_CLOSE)
                is Action.ChargeFee -> chargeFee(rule.ruleId, a.feeRuleId)
                is Action.Reject -> {
                    emit(Instruction.Reject(rule.ruleId, revision.revisionHash, revision.irVersion, a.reasonCode))
                    rejected = true
                }
                is Action.Notify -> emit(
                    Instruction.Notify(
                        rule.ruleId,
                        revision.revisionHash,
                        revision.irVersion,
                        a.templateId,
                        a.variables,
                    ),
                )
                is Action.Reprice -> emit(
                    Instruction.Reprice(rule.ruleId, revision.revisionHash, revision.irVersion, a.parameter, a.value),
                )
                Action.Mature -> mature(rule.ruleId)
                Action.EarlyWithdrawalPenalty -> earlyWithdrawal(rule.ruleId)
                Action.AllocateRepayment -> allocateRepayment(rule.ruleId)
            }
        }

        private fun schedule(ruleId: String, a: Action.Schedule) {
            val at = if (a.cadence == Cadence.AT_MATURITY) maturityDate() else null
            emit(Instruction.Schedule(ruleId, revision.revisionHash, revision.irVersion, a.hook, a.tag, a.cadence, at))
        }

        /** v1 always measures from [ProductState.openedOn], so it knows the first term only; its semantics are frozen. */
        private fun maturityDate(): LocalDate = running?.maturesOn
            ?: state.openedOn.plusMonths(revision.termDeposit!!.termMonths.toLong())

        private fun accrue() {
            val terms = revision.interest ?: return
            val base = when (terms.rateType) {
                RateType.FIXED -> arithmetic.dailyAccrual(
                    accrualBalance,
                    state.parameters[PARAM_RATE] ?: terms.rate!!,
                    terms.dayCount,
                    today,
                    terms.accrualRounding,
                )
                RateType.TIERED -> arithmetic.tieredDailyAccrual(
                    accrualBalance,
                    terms.tiers,
                    terms.dayCount,
                    today,
                    terms.accrualRounding,
                )
            }
            if (base.signum() > 0) accrualPost(terms.ruleId, base, "interest accrual")
            val bonus = terms.bonus ?: return
            if (!PredicateEvaluator.test(bonus.predicate, state, event.posting, today)) return
            val extra = arithmetic.dailyAccrual(
                accrualBalance,
                state.parameters[PARAM_BONUS_RATE] ?: bonus.rate,
                terms.dayCount,
                today,
                terms.accrualRounding,
            )
            if (extra.signum() > 0) accrualPost(bonus.ruleId, extra, "bonus interest accrual")
        }

        private fun accrualPost(ruleId: String, amount: BigDecimal, narrative: String) = post(
            ruleId,
            narrative,
            line(AccountingClass.INTEREST_EXPENSE, PostingDirection.DEBIT, amount),
            line(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.CREDIT, amount),
        )

        /**
         * Posts the accrued interest into the deposit; returns the posted amount (0 when nothing to post).
         * Under IR v2, `capitalisationRounding: DOWN` truncates instead of rounding, and on a [final]
         * capitalisation `finalResidue: WRITE_OFF` writes the unposted residue off against interest
         * expense so accrued interest ends at exactly zero. Under v1 neither applies, whatever the model holds.
         */
        private fun capitalise(ruleId: String, final: Boolean): BigDecimal {
            val terms = revision.interest ?: return BigDecimal.ZERO
            val accrued = if (v2) runAccrued else state.accruedInterest
            val rounded = if (v2 && terms.capitalisationRounding == CapitalisationRounding.DOWN) {
                arithmetic.capitaliseTruncated(accrued, currency)
            } else {
                arithmetic.capitalise(accrued, currency, terms.postingRounding)
            }
            val posted = if (rounded.signum() > 0) rounded else BigDecimal.ZERO
            if (posted.signum() > 0) {
                post(
                    ruleId,
                    "interest capitalisation",
                    line(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.DEBIT, posted),
                    line(AccountingClass.CUSTOMER_DEPOSIT, PostingDirection.CREDIT, posted),
                )
            }
            if (final && v2 && terms.finalResidue == FinalResidue.WRITE_OFF) writeOffResidue(ruleId, accrued - posted)
            return posted
        }

        /**
         * IR v2 residue sweep: [residue] = accrued − posted. Positive (interest accrued but not posted)
         * releases the liability back to expense; negative (a HALF_UP capitalisation posted more than
         * accrued) books the overpaid part as expense. Either way `ACCRUED_INTEREST_PAYABLE` nets to zero.
         */
        private fun writeOffResidue(ruleId: String, residue: BigDecimal) {
            when (residue.signum()) {
                1 -> post(
                    ruleId,
                    "interest residue write-off",
                    line(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.DEBIT, residue),
                    line(AccountingClass.INTEREST_EXPENSE, PostingDirection.CREDIT, residue),
                )
                -1 -> post(
                    ruleId,
                    "interest residue write-off",
                    line(AccountingClass.INTEREST_EXPENSE, PostingDirection.DEBIT, residue.negate()),
                    line(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.CREDIT, residue.negate()),
                )
                else -> Unit
            }
        }

        private fun chargeFee(ruleId: String, feeRuleId: String) {
            val fee = revision.fees.first { it.ruleId == feeRuleId }
            val waiver = fee.waiver
            if (waiver != null && PredicateEvaluator.test(waiver, state, event.posting, today)) return
            if (fee.amount.signum() <= 0) return
            val floor = fee.floor?.takeIf { v2 }
            val charged = if (floor == null) {
                fee.amount
            } else {
                fee.amount.min((runBalance - floor).max(BigDecimal.ZERO))
            }
            if (charged.signum() > 0) {
                post(
                    ruleId,
                    "fee ${fee.feeCode}",
                    line(AccountingClass.CUSTOMER_DEPOSIT, PostingDirection.DEBIT, charged),
                    line(fee.accountingClass, PostingDirection.CREDIT, charged),
                )
            }
            // v1 (or no floor) charges the whole fee: nothing uncollected, and no subtraction allocated for it.
            val uncollected = if (floor == null) BigDecimal.ZERO else fee.amount - charged
            if (uncollected.signum() > 0) {
                // IR v2 bounded fee: the part the floor kept back is reported, never dropped silently.
                emit(
                    Instruction.Notify(
                        ruleId,
                        revision.revisionHash,
                        revision.irVersion,
                        FEE_UNCOLLECTED_TEMPLATE,
                        mapOf(
                            "feeCode" to fee.feeCode,
                            // Scale-free spelling: two authorings of one amount (2 / 2.00) share a hash,
                            // so they must also share these bytes.
                            "charged" to charged.stripTrailingZeros().toPlainString(),
                            "uncollected" to uncollected.stripTrailingZeros().toPlainString(),
                        ),
                    ),
                )
            }
        }

        private fun mature(ruleId: String) {
            val term = revision.termDeposit ?: return
            // A roll-over keeps the deposit running, so only CAPITALISE and PAY_OUT are a final capitalisation.
            val posted = capitalise(ruleId, final = term.maturityAction != MaturityAction.ROLL_OVER)
            when (term.maturityAction) {
                MaturityAction.CAPITALISE -> Unit
                MaturityAction.PAY_OUT -> {
                    // v2: the running balance already holds the capitalisation (and anything earlier in this hook).
                    val total = if (v2) runBalance else state.balance + posted
                    if (total.signum() > 0) {
                        post(
                            ruleId,
                            "maturity pay-out",
                            line(AccountingClass.CUSTOMER_DEPOSIT, PostingDirection.DEBIT, total),
                            line(AccountingClass.SETTLEMENT, PostingDirection.CREDIT, total),
                        )
                    }
                }
                MaturityAction.ROLL_OVER -> {
                    val nextMaturity = today.plusMonths(term.termMonths.toLong())
                    running?.maturesOn = nextMaturity
                    emit(
                        Instruction.Schedule(
                            ruleId,
                            revision.revisionHash,
                            revision.irVersion,
                            Hook.SCHEDULED,
                            event.tag ?: "",
                            Cadence.AT_MATURITY,
                            nextMaturity,
                        ),
                    )
                }
            }
        }

        private fun reject(ruleId: String, reasonCode: String) {
            emit(Instruction.Reject(ruleId, revision.revisionHash, revision.irVersion, reasonCode))
            rejected = true
        }

        /**
         * IR v2 (#20317): one balanced `Post` that settles the due components in the revision's order.
         * Only an incoming posting is a repayment. An amount beyond what is due is rejected, never parked
         * on a component it does not belong to.
         */
        private fun allocateRepayment(ruleId: String) {
            val terms = revision.repayment ?: return
            val posting = event.posting?.takeIf { it.direction == PostingDirection.CREDIT } ?: return
            // Without balances the split is unknowable; returning nothing would accept an unallocated repayment.
            val due = state.loanDue ?: throw ProductEvaluationException("rule $ruleId needs the loan's due balances")
            if (posting.amount.signum() <= 0) {
                throw ProductEvaluationException("rule $ruleId: a repayment must be positive, got ${posting.amount}")
            }
            var left = posting.amount
            val lines = ArrayList<PostingLine>()
            for (component in terms.allocationOrder) {
                val settled = left.min(due.of(component))
                if (settled.signum() <= 0) continue
                lines += line(component.accountingClass, PostingDirection.CREDIT, settled)
                left -= settled
            }
            if (left.signum() > 0) {
                reject(ruleId, REPAYMENT_EXCEEDS_DUE)
                return
            }
            lines.add(0, line(AccountingClass.SETTLEMENT, PostingDirection.DEBIT, posting.amount))
            post(ruleId, "loan repayment", lines)
        }

        private fun earlyWithdrawal(ruleId: String) {
            val term = revision.termDeposit ?: return
            val penalty = term.earlyWithdrawal ?: return
            val posting = event.posting ?: return
            // Any outflow before maturity is an early withdrawal, whatever its kind (withdrawal,
            // transfer out, card payment): keying on one kind would let another kind bypass it.
            if (posting.direction != PostingDirection.DEBIT || !today.isBefore(maturityDate())) return
            val postingRounding = revision.interest?.postingRounding ?: RoundingPolicy.LEDGER_POSTING
            when (penalty.kind) {
                PenaltyKind.RATE -> {
                    val amount = arithmetic.penaltyByRate(posting.amount, penalty.rate!!, currency, postingRounding)
                    // The penalty is charged to the deposit too, so a withdrawal that leaves less than
                    // the penalty would overdraw it. Refuse it rather than cap the penalty: a cap would
                    // let a full withdrawal before maturity escape the penalty entirely.
                    // v2: the running balance is already the projected one (posting applied) and includes
                    // anything posted earlier in this evaluation; v1 keeps its snapshot expression.
                    val left = if (v2) runBalance - amount else state.balance - posting.amount - amount
                    if (left.signum() < 0) {
                        reject(ruleId, INSUFFICIENT_FUNDS)
                        return
                    }
                    if (amount.signum() > 0) {
                        post(
                            ruleId,
                            "early-withdrawal penalty",
                            line(AccountingClass.CUSTOMER_DEPOSIT, PostingDirection.DEBIT, amount),
                            line(AccountingClass.PENALTY_INCOME, PostingDirection.CREDIT, amount),
                        )
                    }
                }
                PenaltyKind.FORFEITED_INTEREST_FRACTION -> {
                    val amount = arithmetic.forfeitedInterest(
                        if (v2) runAccrued else state.accruedInterest,
                        penalty.fraction!!,
                        currency,
                        postingRounding,
                    )
                    if (amount.signum() > 0) {
                        post(
                            ruleId,
                            "forfeited accrued interest",
                            line(AccountingClass.ACCRUED_INTEREST_PAYABLE, PostingDirection.DEBIT, amount),
                            line(AccountingClass.INTEREST_EXPENSE, PostingDirection.CREDIT, amount),
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val PARAM_RATE = "interest.rate"
        const val PARAM_BONUS_RATE = "interest.bonus.rate"

        /** `Notify` template an IR v2 bounded fee emits for the part its floor kept back (#14210). */
        const val FEE_UNCOLLECTED_TEMPLATE = "product.fee.uncollected"

        /** `Reject` reason of a repayment larger than the due components its allocation order lists. */
        const val REPAYMENT_EXCEEDS_DUE = "REPAYMENT_EXCEEDS_DUE"
        private const val INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS"
    }
}
