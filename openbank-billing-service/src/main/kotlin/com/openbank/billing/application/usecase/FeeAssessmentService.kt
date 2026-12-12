// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.usecase

import com.openbank.billing.application.port.out.AccountBilling
import com.openbank.billing.application.port.out.AccountContextPort
import com.openbank.billing.application.port.out.AccountRevisionPinPort
import com.openbank.billing.application.port.out.AccountingClassSource
import com.openbank.billing.application.port.out.ProductRevisionPort
import com.openbank.billing.application.port.out.RevisionTerms
import com.openbank.billing.application.port.out.RevisionTermsUnreadableException
import com.openbank.billing.domain.AssessedFee
import com.openbank.billing.domain.BillableFee
import com.openbank.billing.domain.BillingAssessment
import com.openbank.billing.domain.FeeIncomeCurrencies
import com.openbank.billing.domain.ProductShadowInput
import com.openbank.billing.domain.ShadowLegacyFee
import com.openbank.libs.product.FeeContext
import com.openbank.libs.product.WaiveReason
import com.openbank.libs.product.WaiverEvaluator
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import java.math.BigDecimal

/**
 * Assesses an account's product fees for a billing cycle (ADR-0143 phase 2). Pure orchestration
 * over the shared [WaiverEvaluator] (ADR-0138): resolve the account context, read the fees of the
 * account's PINNED catalog revision (ADR-0341), and decide per fee whether it is charged or waived
 * -- **fail-closed**: a non-waivable fee is always charged, a satisfied waiver waives, and anything
 * the engine cannot evaluate is charged with the reason recorded. If the account context, its
 * revision or its accounting class cannot be resolved, the whole assessment is **skipped** rather
 * than charged on absent inputs.
 *
 * The terms come from the revision the account is pinned to, never from "the product as currently
 * published": a re-published product changes nothing for an account until it is explicitly re-pinned.
 *
 * This phase posts nothing: it produces [AssessedFee]s and their balanced
 * [com.openbank.billing.domain.FeeJournalCommand]s (idempotently keyed).
 */
@ApplicationScoped
class FeeAssessmentService @jakarta.inject.Inject constructor(
    private val accounts: AccountContextPort,
    private val revisions: ProductRevisionPort,
    private val pins: AccountRevisionPinPort,
    private val meters: MeterRegistry,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    /**
     * Which path decides the charge (ADR-0352 §9). [ProductIrFeeDecision.LegacyDecides] by default: the
     * waiver engine below decides and the IR is only shadowed.
     */
    private val irDecision: ProductIrFeeDecision = ProductIrFeeDecision.LegacyDecides,
) {

    suspend fun assess(
        cycleId: String,
        accountId: String,
        currency: String,
        scheduledCadence: String? = null,
    ): BillingAssessment {
        // Fail-closed (#13226): a currency the ledger has no fee-income account for would only ever 422 at
        // the ledger and wedge its outbox row. Refuse it here, counted by reason -- never a zero charge.
        if (!FeeIncomeCurrencies.isMapped(currency)) {
            return skipped(cycleId, accountId, currency, "FEE_INCOME_CURRENCY_UNMAPPED")
        }
        val billing = accounts.resolve(accountId, currency)
            ?: return skipped(cycleId, accountId, currency, "ACCOUNT_CONTEXT_UNRESOLVED")

        // Fail-closed, same as the account-context branch above: a catalog or pin-store fault must be a
        // visible, explicit skip -- not a silent "zero fees" that looks identical to a product that
        // genuinely has none. The REASON says which part failed, because the remedies differ: the catalog
        // being down, the pin store (our own database) failing, and a revision whose embedded document is
        // unreadable (retrying never fixes it) must not all read PRODUCT_CATALOG_UNREACHABLE. A cancelled
        // coroutine is never a skip: it propagates.
        val pinned = when (val pin = resolvePin(accountId, billing)) {
            is Pin.Skip -> return skipped(cycleId, accountId, currency, pin.reason)
            is Pin.Found -> pin.revisionId
        }
        val terms: RevisionTerms = attempt { revisions.terms(pinned, currency) }.getOrElse {
            val reason = if (it is RevisionTermsUnreadableException) {
                "LEGACY_DOCUMENT_UNREADABLE"
            } else {
                "PRODUCT_CATALOG_UNREACHABLE"
            }
            log.warn("Revision terms unavailable; assessment skipped")
            return skipped(cycleId, accountId, currency, reason)
        }
        // A fee with no accounting class has no ledger account to land in; charging it anyway would
        // mean guessing one (ADR-0341 D3).
        val accountingClass = terms.accountingClass
        if (accountingClass == null || terms.accountingClassSource == AccountingClassSource.NONE) {
            return skipped(cycleId, accountId, currency, "ACCOUNTING_CLASS_UNRESOLVED")
        }
        if (terms.noFeeIdentityComponents > 0) {
            // AMOUNT components with no fee identity are not fees (a minimum balance, a limit). Counted per
            // assessment so a v2 product whose fees are ALL unidentified shows up, not as a zero bill alone.
            meters.counter("openbank.billing.assessment.no_fee_identity").increment()
        }
        // A product that declares fees but yields none we can charge in this currency (only other
        // currencies, or only components billing cannot price) must NOT come out as a clean zero-fee
        // assessment: that reads exactly like a product with no fees and silently under-charges.
        if (terms.feeBearing && terms.fees.isEmpty()) {
            return skipped(cycleId, accountId, currency, "FEE_COMPONENT_UNRESOLVED")
        }
        if (terms.droppedFeeComponents > 0) {
            // This assessment charges less than the product declares; a persistent gap must be visible to
            // an alert, which a once-per-revision counter (the revision is cached) cannot give.
            meters.counter("openbank.billing.assessment.dropped_components").increment()
            log.warn("Assessment has dropped fee components")
        }
        val assessed = terms.fees.map { fee ->
            assessOne(cycleId, accountId, currency, fee, billing.context, terms.revisionId, accountingClass)
        }
        val assessment = BillingAssessment(
            cycleId = cycleId,
            accountId = accountId,
            currency = currency,
            skipped = false,
            skipReason = null,
            assessedFees = assessed,
        )
        val shadow = shadowInput(assessment, billing, terms, scheduledCadence)
        // The shadow input keeps the waiver engine's decision even under the IR switch, so the
        // asynchronous comparator goes on measuring agreement until the legacy path is deleted.
        // A skipped assessment carries no shadow input (it decided nothing), as the domain contract says.
        return decideWithIr(assessment, shadow).let { if (it.skipped) it else it.copy(shadowInput = shadow) }
    }

    /**
     * `decision-mode: ir` (ADR-0352 §9): the IR's charges; legacy only in shadow mode. A refusal is never a
     * legacy charge, and splits by whether repeating the run can change it:
     * - TRANSIENT (verifier or catalog unavailable, a resolution fault) and a manual post with no cadence
     *   (no schedule fired, so the IR cannot say which charges apply) THROW: nothing is persisted, the
     *   cycle counts the account as failed and the next run decides it again. Persisting them would
     *   replay the skip for the same (cycle, account, currency) and withhold the fee for the cycle.
     * - PERSISTENT (unknown fact, unmapped fee, failed verification, evaluation error) is a persisted,
     *   counted skip, exactly like a legacy skip: repeating the run cannot change it, so it must not hold
     *   day-close; the reason tells the operator what to fix.
     */
    private suspend fun decideWithIr(assessment: BillingAssessment, shadow: ProductShadowInput): BillingAssessment =
        when (val ir = irDecision.decide(shadow)) {
            null -> assessment
            // Deny by default: only a refusal fixed by the revision's own content may become a persisted
            // skip; every other refusal (verification, catalog, evaluation, input) throws and is retried.
            is IrFeeOutcome.Refused -> if (mustRetry(ir, shadow)) {
                refuse(ir.reason)
            } else {
                if (ir.reason == IR_FACT_UNSUPPORTED) {
                    // Alertable on its own: the product reads a fact billing never supplies, so EVERY account
                    // on it is withheld until a read port exists; corrected manually, never by a rerun.
                    meters.counter(IR_FACT_UNSUPPORTED_METRIC).increment()
                }
                skipped(assessment.cycleId, assessment.accountId, assessment.currency, ir.reason)
            }
            is IrFeeOutcome.Decided -> irDecided(assessment, ir)
        }

    private fun refuse(reason: String): Nothing {
        meters.counter("openbank.billing.assessment.ir_refused", "reason", reason).increment()
        throw ProductIrFeeRefusedException(reason)
    }

    /**
     * The legacy assessment with every charge replaced by the IR's. The fee identity, name, revision and
     * accounting class come from the catalog terms; only the amount and the waiver are the IR's.
     */
    private fun irDecided(assessment: BillingAssessment, ir: IrFeeOutcome.Decided): BillingAssessment {
        // A zero on a fee the catalog says cannot be waived is a disagreement, not a decision: a persistent
        // refusal, so a counted skip.
        if (assessment.assessedFees.any {
                ir.charges.getValue(it.feeId).signum() == 0 &&
                    it.reason == WaiveReason.NOT_WAIVABLE
            }
        ) {
            return skipped(assessment.cycleId, assessment.accountId, assessment.currency, "PRODUCT_IR_NONWAIVABLE_ZERO")
        }
        val decided = assessment.copy(
            assessedFees = assessment.assessedFees.map { fee ->
                val charged = ir.charges.getValue(fee.feeId)
                val waived = charged.signum() == 0 && fee.reason != WaiveReason.NOT_WAIVABLE
                fee.copy(
                    chargedAmount = charged,
                    waived = waived,
                    reason = when {
                        waived -> WaiveReason.WAIVED_BY_CONDITION
                        fee.reason == WaiveReason.WAIVED_BY_CONDITION -> WaiveReason.CONDITION_NOT_MET
                        else -> fee.reason
                    },
                )
            },
        )
        meters.counter("openbank.billing.assessment.ir_decided", "product", ir.productCode).increment()
        return decided
    }

    private fun shadowInput(
        assessment: BillingAssessment,
        billing: AccountBilling,
        terms: com.openbank.billing.application.port.out.RevisionTerms,
        scheduledCadence: String?,
    ) = ProductShadowInput(
        cycleId = assessment.cycleId,
        accountId = assessment.accountId,
        currency = assessment.currency,
        productRevisionId = terms.revisionId,
        expectedRevision = terms.shadowRevision,
        balance = billing.context.balance,
        monthlyTurnover = billing.context.monthlyTurnover,
        aggregatePocketBalance = billing.context.aggregatePocketBalance,
        segment = billing.context.segment,
        legacyFees = assessment.assessedFees.map { ShadowLegacyFee(it.feeId, it.chargedAmount, it.waived) },
        evaluatedAt = clock.instant(),
        evaluationZone = clock.zone.id,
        openedAt = billing.openedAt,
        scheduledCadence = scheduledCadence,
        balanceUnavailable = billing.balanceUnavailable,
        pinnedWithoutIr = terms.revisionWithoutIr && terms.shadowRevision == null,
    )

    private sealed interface Pin {
        data class Found(val revisionId: String) : Pin
        data class Skip(val reason: String) : Pin
    }

    /**
     * Runs [block]; any failure other than cancellation comes back as a value so the caller can map it to
     * a reason. A cancelled coroutine is rethrown: it is never a skip.
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** The account's pinned revision, pinning it as of the account's opening on first sight. */
    private suspend fun resolvePin(accountId: String, billing: AccountBilling): Pin {
        val existing = attempt { pins.find(accountId) }.getOrElse {
            log.warn("Revision pin store read failed; assessment skipped")
            return Pin.Skip("REVISION_PIN_STORE_UNAVAILABLE")
        }
        if (existing != null) return Pin.Found(existing)
        // The terms an account is billed under are the ones in force when it was OPENED, not the ones in
        // force the first time billing looks at it (ADR-0341 D1).
        val openedAt = billing.openedAt ?: return Pin.Skip("ACCOUNT_OPENING_UNKNOWN")
        val published = attempt { revisions.publishedRevisionIdFor(billing.productId, openedAt) }.getOrElse {
            log.warn("Catalog revision lookup failed; assessment skipped")
            return Pin.Skip("PRODUCT_CATALOG_UNREACHABLE")
        } ?: return Pin.Skip("PRODUCT_REVISION_UNRESOLVED")
        return attempt { pins.pinIfAbsent(accountId, published) }.fold(
            onSuccess = { Pin.Found(it) },
            onFailure = {
                log.warn("Revision pin store write failed; assessment skipped")
                Pin.Skip("REVISION_PIN_STORE_UNAVAILABLE")
            },
        )
    }

    private val log = org.jboss.logging.Logger.getLogger(FeeAssessmentService::class.java)

    /** Every skip is COUNTED by reason: a skip is a fee not charged, and must never be invisible. */
    private fun skipped(cycleId: String, accountId: String, currency: String, reason: String): BillingAssessment {
        meters.counter("openbank.billing.assessment.skipped", "reason", reason).increment()
        return BillingAssessment(
            cycleId = cycleId,
            accountId = accountId,
            currency = currency,
            skipped = true,
            skipReason = reason,
            assessedFees = emptyList(),
        )
    }

    @Suppress("LongParameterList")
    private fun assessOne(
        cycleId: String,
        accountId: String,
        currency: String,
        fee: BillableFee,
        context: FeeContext,
        revisionId: String,
        accountingClass: String,
    ): AssessedFee {
        val reason = if (!fee.waivable) {
            WaiveReason.NOT_WAIVABLE
        } else {
            WaiverEvaluator.evaluate(fee.waiveCondition, context)
        }
        val waived = reason == WaiveReason.WAIVED_BY_CONDITION
        return AssessedFee(
            cycleId = cycleId,
            accountId = accountId,
            feeId = fee.feeId,
            name = fee.name,
            currency = currency,
            chargedAmount = if (waived) BigDecimal.ZERO else fee.amount,
            waived = waived,
            reason = reason,
            productRevisionId = revisionId,
            accountingClass = accountingClass,
        )
    }
}

/**
 * IR refusals fixed by the account's pinned state alone (the pin never changes): an unmapped fee, a pinned
 * revision with no IR (product not migrated), an input the pinned assessment cannot supply. A rerun cannot
 * change them, so they are persisted counted skips that do not hold day-close. Integrity, availability and
 * evaluation failures are deliberately absent: they throw and are retried.
 */
internal val PERSISTENT_IR_REFUSALS: Set<String> =
    setOf("PRODUCT_IR_RULE_UNMAPPED", "PRODUCT_IR_NO_IR", "PRODUCT_IR_INPUT_UNKNOWN", IR_FACT_UNSUPPORTED)

/** A refusal throws (unpersisted, retried) unless the revision itself fixes it and a schedule fired. */
private fun mustRetry(ir: IrFeeOutcome.Refused, shadow: ProductShadowInput): Boolean =
    ir.retry || ir.reason !in PERSISTENT_IR_REFUSALS || shadow.manualPost()

private fun ProductShadowInput.manualPost(): Boolean = scheduledCadence == null && scheduledTrigger == null

/**
 * Counted per PRODUCT_IR_FACT_UNSUPPORTED skip. Registered at 0 at boot by `BillingIrMetricsRegistration`:
 * a counter first created by its own increment has no zero sample, so `increase()` reads the first skip
 * after a pod start as 0 and the alert on it stays silent.
 */
const val IR_FACT_UNSUPPORTED_METRIC = "openbank.billing.assessment.ir_fact_unsupported"
