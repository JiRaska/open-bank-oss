// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionMismatchException
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The verdict kinds of the `ir` decision path, each its own value: an opening the IR could not decide
 * ([REFUSED]) or that its revision does not govern ([NO_ONOPEN_RULES]) never shares a value with [ALLOWED].
 */
enum class IrOpeningVerdict { ALLOWED, NO_ONOPEN_RULES, REJECTED, REFUSED }

/** Why the IR could not decide an opening. [retry]: transient, the same request may succeed later (503). */
enum class IrOpeningRefusal(val retry: Boolean) {
    VERIFICATION_DISABLED(false),
    NO_IR(false),
    REVISION_UNAVAILABLE(true),
    REVISION_NOT_FOUND(false),
    VERIFICATION_FAILED(false),
    PIN_MISMATCH(false),
    VERIFIER_UNAVAILABLE(true),
    FACT_UNSUPPORTED(false),
    IR_EVALUATION_FAILED(false),
    RESOLUTION_FAILED(true),
    ;

    val code: String get() = "PRODUCT_IR_$name"
}

/** What the product IR decided for one opening, or why it could not decide it. */
sealed interface IrOpeningOutcome {
    val verdict: IrOpeningVerdict

    /** Every `onOpen` rule ran and none rejected: the opening proceeds. */
    data class Allowed(val productCode: String, val ruleIds: List<String>) : IrOpeningOutcome {
        override val verdict get() = IrOpeningVerdict.ALLOWED
    }

    /** The signed revision has no `onOpen` rule: it does not govern openings. Counted apart from [Allowed]. */
    data class NoOnOpenRules(val productCode: String) : IrOpeningOutcome {
        override val verdict get() = IrOpeningVerdict.NO_ONOPEN_RULES
    }

    /** Rule [ruleId] rejected the opening. */
    data class Rejected(val ruleId: String, val reasonCode: String?) : IrOpeningOutcome {
        override val verdict get() = IrOpeningVerdict.REJECTED
    }

    /** The IR could not decide; the opening is refused, never decided by the legacy path. */
    data class Refused(val reason: IrOpeningRefusal) : IrOpeningOutcome {
        override val verdict get() = IrOpeningVerdict.REFUSED
    }
}

/**
 * Which path decides an account opening (ADR-0352 §9). [LegacyDecides] (`decision-mode: shadow`, the
 * default) returns null: `AccountService.openAccount` decides and the IR is only compared asynchronously.
 */
fun interface ProductIrOpeningDecision {
    suspend fun decide(opening: ShadowLegacyOpening): IrOpeningOutcome?

    companion object {
        val LegacyDecides = ProductIrOpeningDecision { null }
    }
}

/**
 * `decision-mode: ir`: the signature-verified `onOpen` hook of the revision being pinned decides the
 * opening, before anything is written. Same trust path and mapping as the shadow
 * ([ProductShadowService], [OpeningShadowComparator]), but fail-closed: no verifier, no IR, an
 * unverifiable or mismatched copy, a fact the opening state does not carry, or an evaluation fault each
 * refuse the opening with its own [IrOpeningRefusal]. There is no fallback to the legacy decision.
 */
class IrOpeningDecider(
    private val copies: RevisionIrCopyPort,
    private val catalog: CatalogRevisionIrPort,
    private val verifier: IrSignatureVerifierPort?,
    /** [OpeningShadowComparator.compare] in production; a function so a test can hand in any rule set. */
    private val compare: (ProductRevisionIr, ShadowLegacyOpening) -> List<OpeningShadowResult>,
    private val meters: MeterRegistry? = null,
) : ProductIrOpeningDecision {
    private val inFlight = ConcurrentHashMap<RevisionIdentity, SignedRevisionCopy>()
    private val loader = verifier?.let { PinnedRevisionLoader({ pin -> inFlight[pin] }, it, meters) }
    private val log = Logger.getLogger(IrOpeningDecider::class.java)

    override suspend fun decide(opening: ShadowLegacyOpening): IrOpeningOutcome {
        val outcome = try {
            decideInner(opening)
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            log.warn("product IR opening decision failed; opening refused", e)
            IrOpeningOutcome.Refused(IrOpeningRefusal.RESOLUTION_FAILED)
        }
        meters?.let { recordDecision(it, outcome) }
        return outcome
    }

    @Suppress("ReturnCount")
    private suspend fun decideInner(opening: ShadowLegacyOpening): IrOpeningOutcome {
        if (opening.pin.irRevisionHash == null) return refused(IrOpeningRefusal.NO_IR)
        val loader = loader ?: return refused(IrOpeningRefusal.VERIFICATION_DISABLED)
        val revisionId = opening.pin.revisionId.toString()
        val stored = when (val fetched = fetchCopy(revisionId)) {
            is StoredRevisionIr -> fetched
            else -> return fetched as IrOpeningOutcome
        }
        if (!stored.hasIr) return refused(IrOpeningRefusal.PIN_MISMATCH)
        val (pin, copy) = pinFor(stored, opening.pin) ?: return refused(IrOpeningRefusal.PIN_MISMATCH)
        seedStoredCutover(verifier, copies, pin, stored)
        val revision: ProductRevisionIr = try {
            loadVerified(loader, inFlight, pin, copy)
        } catch (e: PinnedRevisionUnavailableException) {
            return refused(
                if (e.outcome == RevisionLoadOutcome.VERIFIER_UNAVAILABLE) {
                    IrOpeningRefusal.VERIFIER_UNAVAILABLE
                } else {
                    IrOpeningRefusal.VERIFICATION_FAILED
                },
            )
        }
        val results = evaluate(revision, opening) ?: return refused(IrOpeningRefusal.IR_EVALUATION_FAILED)
        if (results.any { it is OpeningShadowResult.Unmapped }) return refused(IrOpeningRefusal.FACT_UNSUPPORTED)
        if (copies.store(stored) != stored) return refused(IrOpeningRefusal.VERIFICATION_FAILED)
        return verdict(revision.productCode, results)
    }

    /** The comparator's results, or null for an evaluation fault (logged). */
    private fun evaluate(revision: ProductRevisionIr, opening: ShadowLegacyOpening): List<OpeningShadowResult>? = try {
        compare(revision, opening)
    } catch (e: CancellationException) {
        throw e
    } catch (
        @Suppress("TooGenericExceptionCaught") e: RuntimeException,
    ) {
        log.warnf("product IR opening: onOpen of %s not evaluable: %s", revision.productCode, e.message)
        null
    }

    private fun verdict(productCode: String, results: List<OpeningShadowResult>): IrOpeningOutcome {
        val compared = results.filterIsInstance<OpeningShadowResult.Compared>()
        val rejected = compared.firstOrNull { it.diverged }
        return when {
            rejected != null -> IrOpeningOutcome.Rejected(rejected.ruleId, rejected.reasonCode)
            compared.isEmpty() -> IrOpeningOutcome.NoOnOpenRules(productCode)
            else -> IrOpeningOutcome.Allowed(productCode, compared.map { it.ruleId })
        }
    }

    /** The local copy, else the catalog's; a catalog outcome that ends the decision is returned as a refusal. */
    private suspend fun fetchCopy(revisionId: String): Any = try {
        copies.find(revisionId) ?: catalog.fetch(revisionId)
    } catch (e: CatalogRevisionMismatchException) {
        log.warnf("product IR opening: %s", e.message)
        refused(IrOpeningRefusal.VERIFICATION_FAILED)
    } catch (e: CatalogRevisionNotFoundException) {
        log.warnf("product IR opening: %s", e.message)
        refused(IrOpeningRefusal.REVISION_NOT_FOUND)
    } catch (e: CatalogRevisionUnavailableException) {
        log.warnf("product IR opening: revision %s unavailable (%s)", revisionId, e.message)
        refused(IrOpeningRefusal.REVISION_UNAVAILABLE)
    }

    private fun refused(reason: IrOpeningRefusal) = IrOpeningOutcome.Refused(reason)

    companion object {
        /** One series per verdict, registered at 0 on boot ([registerOpeningDecisionMetrics]). */
        const val DECISIONS = "openbank_product_ir_opening_decision_total"

        /** One series per refusal reason, registered at 0 on boot. */
        const val REFUSED = "openbank_product_ir_opening_refused_total"
        const val CONSUMER = "account"
    }
}

private fun decisionCounter(meters: MeterRegistry, verdict: IrOpeningVerdict) =
    Counter.builder(IrOpeningDecider.DECISIONS).tag("consumer", IrOpeningDecider.CONSUMER)
        .tag("outcome", verdict.name).register(meters)

private fun refusalCounter(meters: MeterRegistry, reason: IrOpeningRefusal) =
    Counter.builder(IrOpeningDecider.REFUSED).tag("consumer", IrOpeningDecider.CONSUMER)
        .tag("reason", reason.name).register(meters)

private fun recordDecision(meters: MeterRegistry, outcome: IrOpeningOutcome) {
    decisionCounter(meters, outcome.verdict).increment()
    if (outcome is IrOpeningOutcome.Refused) refusalCounter(meters, outcome.reason).increment()
}

/** Every decision and refusal series at 0, so `increase()` sees the first event after a pod start. */
fun registerOpeningDecisionMetrics(meters: MeterRegistry) {
    IrOpeningVerdict.entries.forEach { decisionCounter(meters, it) }
    IrOpeningRefusal.entries.forEach { refusalCounter(meters, it) }
}

/** The exception that refuses the opening for this verdict; null when the opening may proceed. */
fun IrOpeningOutcome.refusal(): RuntimeException? = when (this) {
    is IrOpeningOutcome.Allowed, is IrOpeningOutcome.NoOnOpenRules -> null
    is IrOpeningOutcome.Rejected -> ProductIrOpeningRejectedException(ruleId, reasonCode)
    is IrOpeningOutcome.Refused -> ProductIrOpeningRefusedException(reason)
}

/** The wire codes of the `ir` decision path, rendered by libs-runtime's DomainExceptionMapper (#526). */
enum class ProductIrOpeningErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    PRODUCT_IR_REJECTED(ErrorCategory.RULE_VIOLATION, "The product's opening rules refused this opening"),
    PRODUCT_IR_UNDECIDABLE(ErrorCategory.RULE_VIOLATION, "The product's opening rules cannot decide this opening"),
    PRODUCT_IR_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "The product's opening rules are temporarily unavailable"),
    ;

    override val code: String get() = name
}

/** The IR rejected the opening (rule [ruleId]); nothing was written. 422; the body names no rule. */
class ProductIrOpeningRejectedException(val ruleId: String, val reasonCode: String?) :
    RuleViolation(
        clientMessage = "The product's opening rules refused this account opening",
        errorCode = ProductIrOpeningErrorCode.PRODUCT_IR_REJECTED,
        internalDetail = "product IR onOpen rule $ruleId rejected the opening${reasonCode?.let { " ($it)" }.orEmpty()}",
    )

/**
 * The IR could not decide the opening; nothing was written. A transient [reason] is 503 with Retry-After
 * (`PRODUCT_IR_UNAVAILABLE`), a deterministic one 422 (`PRODUCT_IR_UNDECIDABLE`); the reason is logged.
 */
class ProductIrOpeningRefusedException(val reason: IrOpeningRefusal) :
    DomainException(
        category = if (reason.retry) ErrorCategory.UNAVAILABLE else ErrorCategory.RULE_VIOLATION,
        errorCode = if (reason.retry) {
            ProductIrOpeningErrorCode.PRODUCT_IR_UNAVAILABLE
        } else {
            ProductIrOpeningErrorCode.PRODUCT_IR_UNDECIDABLE
        },
        clientMessage = "The product's opening rules could not be evaluated; the account was not opened",
        retryAfter = if (reason.retry) RETRY_AFTER else null,
        internalDetail = "product IR could not decide the opening: ${reason.code}",
    )

private const val RETRY_AFTER_SECONDS = 30L
private val RETRY_AFTER: Duration = Duration.ofSeconds(RETRY_AFTER_SECONDS)
