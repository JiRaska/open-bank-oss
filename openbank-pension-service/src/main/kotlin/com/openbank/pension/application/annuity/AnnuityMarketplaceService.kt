// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.application.annuity

import com.openbank.pension.application.exit.AnnuityPaymentUnresolvedException
import com.openbank.pension.application.exit.AnnuityPlacement
import com.openbank.pension.application.exit.AnnuityPlacementPort
import com.openbank.pension.application.exit.AnnuityStepPendingException
import com.openbank.pension.application.exit.ExitForbiddenException
import com.openbank.pension.application.exit.ExitNotFoundException
import com.openbank.pension.application.exit.InstructionStatus
import com.openbank.pension.application.exit.PaymentInstruction
import com.openbank.pension.application.exit.PaymentInstructionRepository
import com.openbank.pension.application.exit.PaymentOrder
import com.openbank.pension.application.exit.PayoutPaymentPort
import com.openbank.pension.application.exit.PayoutRequestRepository
import com.openbank.pension.application.exit.ScaOperation
import com.openbank.pension.application.exit.ScaVerificationPort
import com.openbank.pension.application.port.`in`.Caller
import com.openbank.pension.application.port.`in`.PensionContractUseCase
import com.openbank.pension.application.port.out.AnnuityQuoteOutcome
import com.openbank.pension.application.port.out.FundAdministrationPort
import com.openbank.pension.application.port.out.PensionMetrics
import com.openbank.pension.domain.annuity.AnnuityCompensation
import com.openbank.pension.domain.annuity.AnnuityOffer
import com.openbank.pension.domain.annuity.AnnuityPackRules
import com.openbank.pension.domain.annuity.AnnuityProviderStatus
import com.openbank.pension.domain.annuity.AnnuityPurchase
import com.openbank.pension.domain.annuity.AnnuityPurchaseStatus
import com.openbank.pension.domain.annuity.AnnuityType
import com.openbank.pension.domain.annuity.ApprovedPartner
import com.openbank.pension.domain.annuity.PartnerQuoteFailure
import com.openbank.pension.domain.annuity.RefusedPremiumDestination
import com.openbank.pension.domain.exit.AnnuityPolicy
import com.openbank.pension.domain.exit.PayoutRequest
import com.openbank.pension.domain.exit.PayoutStatus
import com.openbank.pension.domain.model.PayoutForm
import com.openbank.pension.domain.model.PensionContract
import com.openbank.pension.domain.pack.JurisdictionPackRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.util.UUID

/** Persistence the marketplace uses; grouped so the constructor stays inside the fleet bound. */
data class AnnuityStores(
    val purchases: AnnuityPurchaseRepository,
    val providers: AnnuityProviderRepository,
    val payouts: PayoutRequestRepository,
    val instructions: PaymentInstructionRepository,
)

/** The outbound systems the marketplace touches. */
data class AnnuityRails(
    val adapters: AnnuityAdapterCatalog,
    val sca: ScaVerificationPort,
    val payments: PayoutPaymentPort,
    val fund: FundAdministrationPort,
)

/** The participant's wishes for the quote round; null = everything the pack and the partner allow. */
data class AnnuityPreferences(
    val types: Set<AnnuityType>? = null,
    val guaranteeMonths: Int? = null,
    val termMonths: Int? = null,
    val jointLifeBirthDate: LocalDate? = null,
    val survivorShare: BigDecimal? = null,
)

/**
 * The generic annuity lifecycle (#12383): ask every eligible partner IN PARALLEL (bounded by
 * [quoteTimeout], partial results allowed and shown), present the normalised offers in one
 * disclosed, partner-neutral order, take the participant's SCA-signed selection, then — from the
 * payout workflow — apply, send the single premium, and follow the policy to issue or compensate.
 */
@Suppress("TooManyFunctions") // one function per lifecycle step
class AnnuityMarketplaceService(
    private val contracts: PensionContractUseCase,
    private val stores: AnnuityStores,
    private val rails: AnnuityRails,
    private val packs: JurisdictionPackRegistry,
    private val clock: Clock,
    private val quoteTimeout: Duration,
    private val metrics: PensionMetrics = PensionMetrics.NONE,
) : AnnuityPlacementPort {

    private val log = Logger.getLogger(AnnuityMarketplaceService::class.java)

    // ---- participant: quote, compare, select ----

    suspend fun requestOffers(
        caller: Caller,
        contractId: UUID,
        payoutId: UUID,
        preferences: AnnuityPreferences,
    ): AnnuityPurchase {
        caller.requireParticipant()
        val contract = contracts.get(caller, contractId)
        val payout = annuityPayout(contractId, payoutId)
        check(payout.status == PayoutStatus.QUOTED) {
            "offers are requested for a QUOTED annuity payout, was ${payout.status}"
        }
        val rules = packRules(contract)
        val wanted = (preferences.types ?: rules.permittedTypes).intersect(rules.permittedTypes)
        require(wanted.isNotEmpty()) { "none of the requested annuity types is permitted by the pack" }
        val premium = payout.quote.netAmount
        val currency = payout.quote.currency
        val today = LocalDate.now(clock)
        val jurisdiction = packs.pinnedFor(contract).jurisdiction
        // ONLY the approved, live version of each partner is ever asked (four-eyes): a pending
        // proposal is invisible here.
        val eligible = stores.providers.list(AnnuityProviderStatus.ACTIVE)
            .filter { it.eligible(jurisdiction, currency, premium, today) }
            .mapNotNull { it.live(today) }
            .filter { it.terms.supportedTypes.any(wanted::contains) }
        val request = AnnuityQuoteRequest(
            requestId = payoutId.toString(),
            premium = premium,
            currency = currency,
            jurisdiction = jurisdiction,
            birthDate = contract.participantBirthDate,
            startDate = today.plusMonths(1).withDayOfMonth(1),
            types = wanted,
            guaranteeMonths = preferences.guaranteeMonths,
            termMonths = preferences.termMonths,
            jointLifeBirthDate = preferences.jointLifeBirthDate,
            survivorShare = preferences.survivorShare,
        )
        val (offers, failures) = quoteAll(eligible, request, rules)
        eligible.forEach { metrics.annuityQuote(it.partnerId, quoteOutcome(it.partnerId, offers, failures)) }
        val now = clock.instant()
        val existing = stores.purchases.findById(payoutId)
        val purchase = existing?.reoffer(offers, failures, now)
            ?: AnnuityPurchase.offered(
                payoutId,
                contractId,
                contract.participantPartyId,
                premium,
                currency,
                offers,
                failures,
                now,
            )
        return stores.purchases.save(purchase)
    }

    suspend fun get(caller: Caller, contractId: UUID, payoutId: UUID): AnnuityPurchase {
        contracts.get(caller, contractId)
        return load(contractId, payoutId)
    }

    /** The SCA challenge must be signed over [AnnuityPurchase.selectionHash] of exactly this offer. */
    suspend fun select(
        caller: Caller,
        contractId: UUID,
        payoutId: UUID,
        partnerId: String,
        offerId: String,
        scaChallengeId: String,
    ): AnnuityPurchase {
        caller.requireParticipant()
        val contract = contracts.get(caller, contractId)
        val payout = annuityPayout(contractId, payoutId)
        check(payout.status == PayoutStatus.QUOTED) { "the payout is ${payout.status}; the selection is closed" }
        val purchase = load(contractId, payoutId)
        // A replay of the same signed selection is answered as-is (the challenge is single-use).
        val sameSelection = purchase.selectedPartnerId == partnerId && purchase.selectedOfferId == offerId
        if (purchase.status == AnnuityPurchaseStatus.SELECTED &&
            sameSelection &&
            purchase.scaChallengeId == scaChallengeId
        ) {
            return purchase
        }
        val selected = purchase.select(partnerId, offerId, scaChallengeId, clock.instant())
        if (!rails.sca.verify(
                contract.participantPartyId,
                scaChallengeId,
                requireNotNull(selected.selectionHash),
                ScaOperation.ANNUITY_SELECTION,
            )
        ) {
            throw ExitForbiddenException("strong customer authentication failed for this offer")
        }
        return stores.purchases.save(selected).also { metrics.annuitySelected(partnerId) }
    }

    /** Cancel an issued policy inside the partner's cooling-off period; SCA over [AnnuityPurchase.cancellationHash]. */
    suspend fun cancel(caller: Caller, contractId: UUID, payoutId: UUID, scaChallengeId: String): AnnuityPurchase {
        caller.requireParticipant()
        val contract = contracts.get(caller, contractId)
        val purchase = load(contractId, payoutId)
        if (purchase.status == AnnuityPurchaseStatus.CANCELLED) return purchase
        // Fail fast on state before spending the participant's challenge.
        purchase.cancelInCoolingOff(LocalDate.now(clock), clock.instant())
        if (!rails.sca.verify(
                contract.participantPartyId,
                scaChallengeId,
                purchase.cancellationHash(),
                ScaOperation.ANNUITY_CANCELLATION,
            )
        ) {
            throw ExitForbiddenException("strong customer authentication failed for this cancellation")
        }
        val partner = snapshot(purchase)
        val answer = adapterOf(partner).cancel(
            partner,
            requireNotNull(purchase.applicationRef),
            PartnerCancellationReason.COOLING_OFF,
            key(purchase.id, "cancel"),
        )
        check(answer.state == PartnerPolicyState.CANCELLED) {
            "the partner did not accept the cancellation: ${answer.reason}"
        }
        val cancelled = stores.purchases.save(purchase.cancelInCoolingOff(LocalDate.now(clock), clock.instant()))
        return if (answer.refundRef != null) refundCancelledToClient(cancelled, contract) else cancelled
    }

    // ---- operator ----

    suspend fun list(status: AnnuityPurchaseStatus?, limit: Int): List<AnnuityPurchase> =
        stores.purchases.list(status, limit.coerceIn(1, MAX_LIST))

    /**
     * Status sync (operator, or a retry): asks the partner where an in-flight purchase or a
     * cancelled policy's refund stands and applies the answer. The payout workflow, if still
     * running, picks the result up on its next attempt.
     */
    suspend fun sync(purchaseId: UUID): AnnuityPurchase {
        val purchase =
            stores.purchases.findById(purchaseId)
                ?: throw ExitNotFoundException("annuity purchase $purchaseId not found")
        val contract = contracts.get(Caller.STAFF, purchase.contractId)
        return when (purchase.status) {
            // The payout workflow may already have exhausted its attempts. place() resumes from
            // the stored status only once the payout is IN_PAYMENT, and repeats the same keys (#19368).
            AnnuityPurchaseStatus.SELECTED, AnnuityPurchaseStatus.APPLIED -> resumePlacement(purchase, contract)
            AnnuityPurchaseStatus.PREMIUM_SENT -> followPolicy(purchase, snapshot(purchase))
            AnnuityPurchaseStatus.CANCELLED ->
                if (purchase.compensation == AnnuityCompensation.NONE) {
                    val partner = snapshot(purchase)
                    val status = adapterOf(partner).status(partner, requireNotNull(purchase.applicationRef))
                    if (status.refundRef != null) refundCancelledToClient(purchase, contract) else purchase
                } else {
                    purchase
                }
            else -> purchase
        }
    }

    private suspend fun resumePlacement(purchase: AnnuityPurchase, contract: PensionContract): AnnuityPurchase {
        val payout = stores.payouts.findById(purchase.id)
            ?: throw ExitNotFoundException("payout ${purchase.id} not found")
        return try {
            place(payout, contract)
            requireNotNull(stores.purchases.findById(purchase.id))
        } catch (pending: AnnuityStepPendingException) {
            // The partner has not decided, or the payout is not in payment yet. The purchase stays
            // where place() left it.
            stores.purchases.findById(purchase.id) ?: throw pending
        }
    }

    /**
     * Whether the operator sync may restart the payout workflow. A QUOTED payout has not been
     * confirmed: starting it remits withholding before the participant confirmed. CONFIRMED and
     * IN_PAYMENT are the states the payout workflow itself is allowed to run.
     */
    suspend fun payoutWorkflowMayRestart(purchaseId: UUID): Boolean {
        val status = stores.payouts.findById(purchaseId)?.status
        return status == PayoutStatus.CONFIRMED || status == PayoutStatus.IN_PAYMENT
    }

    // ---- exit slice: binding selection and placement ----

    override suspend fun requireBindingSelection(payoutId: UUID, premium: BigDecimal) {
        val purchase = stores.purchases.findById(payoutId)
            ?: error("request annuity offers and select one before confirming")
        val offer = purchase.requireBindingSelection(premium, clock.instant())
        checkNotNull(livePinned(offer)) {
            "the selected partner is no longer active under the terms it quoted; request new offers"
        }
    }

    override suspend fun place(payout: PayoutRequest, contract: PensionContract): AnnuityPlacement {
        // The premium is the payout. Selection is allowed while the payout is still QUOTED, so
        // placement before IN_PAYMENT would apply and pay before the funds are redeemed.
        if (payout.status != PayoutStatus.IN_PAYMENT) {
            throw AnnuityStepPendingException(
                "annuity purchase ${payout.id} is placed only while the payout is IN_PAYMENT, was ${payout.status}",
            )
        }
        var purchase =
            requireNotNull(stores.purchases.findById(payout.id)) { "payout ${payout.id} has no annuity selection" }
        if (purchase.status == AnnuityPurchaseStatus.SELECTED) purchase = apply(purchase, contract)
        if (purchase.status == AnnuityPurchaseStatus.APPLIED) purchase = sendPremium(purchase)
        // From here the money has left: the pinned snapshot is used whatever the registry says now.
        if (purchase.status == AnnuityPurchaseStatus.PREMIUM_SENT) purchase = followPolicy(purchase, snapshot(purchase))
        return when (purchase.status) {
            AnnuityPurchaseStatus.ACTIVE -> AnnuityPlacement.Issued(
                AnnuityPolicy(
                    policyRef = requireNotNull(purchase.policyRef),
                    insurerRef = requireNotNull(purchase.selectedPartnerId),
                    monthlyAmount = requireNotNull(purchase.policyMonthlyAmount),
                ),
            )
            AnnuityPurchaseStatus.FAILED -> compensate(purchase, payout, contract)
            else -> throw AnnuityStepPendingException("annuity purchase ${purchase.id} is ${purchase.status}")
        }
    }

    // ---- steps ----

    /** Application first: a partner that refuses up front never receives a premium. */
    private suspend fun apply(purchase: AnnuityPurchase, contract: PensionContract): AnnuityPurchase {
        val offer = requireNotNull(purchase.selectedOffer)
        // Re-validated at EXECUTION: the exact approved version the offer was quoted and signed
        // under must still be the live one, and the partner enabled. Otherwise refused — nothing
        // was sent, and the participant re-quotes.
        val provider = livePinned(offer)
        val adapter = provider?.let { rails.adapters.adapterFor(it.terms.adapter) }
        if (provider == null || adapter == null) {
            return stores.purchases.save(
                purchase.fail(
                    "stale quote: the partner is not active under the quoted terms; request new offers",
                    clock.instant(),
                ),
            )
        }
        val answer = adapter.purchase(
            provider,
            AnnuityApplication(
                requestId = purchase.id.toString(),
                offerId = offer.offerId,
                premium = purchase.premium,
                currency = purchase.currency,
                holderReference = contract.participantPartyId.toString(),
                birthDate = contract.participantBirthDate,
                premiumReference = premiumReference(purchase),
                idempotencyKey = key(purchase.id, "apply"),
            ),
        )
        val next = when (answer.state) {
            PartnerPolicyState.REFUSED, PartnerPolicyState.CANCELLED ->
                purchase.fail(
                    "refused by ${provider.partnerId}: ${answer.reason ?: "no reason given"}",
                    clock.instant(),
                )
            else -> purchase.markApplied(answer.applicationRef, provider, clock.instant())
        }
        return stores.purchases.save(next)
    }

    /**
     * The single premium leaves through the payout payment rail, or is refused: the instruction row
     * decides, once and for every attempt (#19354). [claim] writes it as PENDING or as REFUSED under one
     * unique key and answers the row that won, so overlapping attempts act on the same decision:
     * - REFUSED: nobody pays. The application is cancelled at the partner, premium not sent → no policy;
     * - PENDING: an attempt pays. Another attempt may already have, so the same key is sent again even
     *   when the partner is no longer live: the rail answers with the payment it has, or makes it now
     *   to the approved snapshot the instruction was recorded under;
     * - with a reference: the premium left, and [send] answers from the row without a call.
     */
    private suspend fun sendPremium(purchase: AnnuityPurchase): AnnuityPurchase {
        val provider = snapshot(purchase)
        val order = PaymentOrder(
            key(purchase.id, "premium"),
            purchase.contractId,
            provider.terms.legalName,
            provider.terms.premiumIban,
            purchase.premium,
            purchase.currency,
            premiumReference(purchase),
        )
        val claimed = untilRecorded(order.idempotencyKey) {
            claim(order, "ANNUITY_PREMIUM", premiumRefusal(purchase, order))
        }
        if (claimed.status == InstructionStatus.REFUSED) return cancelUnpaid(purchase, provider, claimed)
        return untilRecorded(order.idempotencyKey) {
            stores.purchases.save(purchase.markPremiumSent(send(order, claimed), clock.instant()))
        }
    }

    /**
     * Last gate before money moves: still the same approved, live version (a disable or an approved
     * edit since the application cancels it), and an order the rail can take. A payout account that is not
     * configured throws here, so nothing is claimed and the next attempt decides afresh.
     */
    private suspend fun premiumRefusal(purchase: AnnuityPurchase, order: PaymentOrder): String? =
        if (livePinned(requireNotNull(purchase.selectedOffer)) == null) {
            "partner no longer active under the quoted terms"
        } else {
            rails.payments.refusal(order)
        }

    private suspend fun cancelUnpaid(
        purchase: AnnuityPurchase,
        provider: ApprovedPartner,
        refused: PaymentInstruction,
    ): AnnuityPurchase = retriedAs({
        AnnuityStepPendingException("cancelling ${purchase.applicationRef} did not complete: ${it.message}", it)
    }) {
        val reason = "premium not sent: ${refused.refusalReason}"
        log.warnf("annuity %s: %s; cancelling the application", purchase.id, reason)
        adapterOf(provider).cancel(
            provider,
            requireNotNull(purchase.applicationRef),
            PartnerCancellationReason.PREMIUM_NOT_SENT,
            key(purchase.id, "cancel-unpaid"),
        )
        stores.purchases.save(purchase.fail(reason, clock.instant()))
    }

    /** Runs a payment AND the writes that record it: a failure leaves the outcome open, never refused. */
    private suspend fun <T> untilRecorded(key: String, block: suspend () -> T): T = retriedAs({
        AnnuityPaymentUnresolvedException("the outcome of payment $key is not recorded: ${it.message}", it)
    }, block)

    /**
     * The workflow never retries an IllegalStateException or IllegalArgumentException. Where ending it
     * would strand money, both surface as [failure], a type it does retry.
     */
    private suspend fun <T> retriedAs(failure: (RuntimeException) -> RuntimeException, block: suspend () -> T): T =
        try {
            block()
        } catch (e: IllegalStateException) {
            throw surfaced(e, failure)
        } catch (e: IllegalArgumentException) {
            throw surfaced(e, failure)
        }

    /** A cancellation is an IllegalStateException on the JVM, but not a failure to translate. */
    private fun surfaced(e: RuntimeException, failure: (RuntimeException) -> RuntimeException): RuntimeException =
        if (e is CancellationException) e else failure(e)

    /** Policy issued → ACTIVE. Refused → FAILED once the partner has RETURNED the premium; until then, pending. */
    private suspend fun followPolicy(purchase: AnnuityPurchase, provider: ApprovedPartner): AnnuityPurchase {
        val answer = adapterOf(provider).status(provider, requireNotNull(purchase.applicationRef))
        val now = clock.instant()
        return when (answer.state) {
            PartnerPolicyState.ACTIVE -> stores.purchases.save(
                purchase.markActive(
                    requireNotNull(answer.policyRef) { "an ACTIVE policy states its policyRef" },
                    answer.monthlyAmount ?: requireNotNull(purchase.selectedOffer).monthlyAmount,
                    answer.issuedOn ?: LocalDate.now(clock),
                    provider.terms.coolingOffDays,
                    now,
                ),
            )
            PartnerPolicyState.REFUSED, PartnerPolicyState.CANCELLED ->
                if (answer.refundRef == null) {
                    throw AnnuityStepPendingException("policy refused by ${provider.partnerId}; premium refund pending")
                } else {
                    stores.purchases.save(purchase.fail("refused by ${provider.partnerId}: ${answer.reason}", now))
                }
            else -> purchase
        }
    }

    /** The money of a failed purchase goes where the PACK says: back into the contract, or to the client. */
    private suspend fun compensate(
        purchase: AnnuityPurchase,
        payout: PayoutRequest,
        contract: PensionContract,
    ): AnnuityPlacement {
        when (purchase.compensation) {
            AnnuityCompensation.RETURNED_TO_CLIENT -> return AnnuityPlacement.ReturnedToClient(
                requireNotNull(purchase.compensationRef),
            )
            AnnuityCompensation.RETURNED_TO_CONTRACT -> return AnnuityPlacement.ReturnedToContract
            AnnuityCompensation.NONE -> Unit
        }
        val destination = packs.pinnedFor(contract).exit?.annuity?.refusedPremiumDestination
            ?: RefusedPremiumDestination.CONTRACT
        return when (destination) {
            RefusedPremiumDestination.CLIENT -> {
                val iban = requireNotNull(payout.payoutIban) { "the payout has no signed account" }
                val refunded = refundToClient(purchase, contract, iban, "refund-client", "ANNUITY_REFUND")
                AnnuityPlacement.ReturnedToClient(requireNotNull(refunded.compensationRef))
            }
            RefusedPremiumDestination.CONTRACT -> {
                val order = rails.fund.subscribe(
                    purchase.contractId,
                    purchase.premium,
                    purchase.currency,
                    key(purchase.id, "resubscribe"),
                )
                stores.purchases.save(
                    purchase.markCompensated(AnnuityCompensation.RETURNED_TO_CONTRACT, order, clock.instant()),
                )
                AnnuityPlacement.ReturnedToContract
            }
        }
    }

    /** A cooling-off refund always goes to the client: the contract is already paid out. */
    private suspend fun refundCancelledToClient(purchase: AnnuityPurchase, contract: PensionContract): AnnuityPurchase {
        val payout = requireNotNull(stores.payouts.findById(purchase.id)) { "payout ${purchase.id} vanished" }
        val iban = requireNotNull(payout.payoutIban)
        return refundToClient(purchase, contract, iban, "refund-cooling-off", "ANNUITY_COOLING_OFF_REFUND")
    }

    private suspend fun refundToClient(
        purchase: AnnuityPurchase,
        contract: PensionContract,
        iban: String,
        step: String,
        purpose: String,
    ): AnnuityPurchase = untilRecorded(key(purchase.id, step)) {
        val order = PaymentOrder(
            key(purchase.id, step),
            purchase.contractId,
            contract.participantPartyId.toString(),
            iban,
            purchase.premium,
            purchase.currency,
            "PENSION ANNUITY REFUND ${purchase.contractId}",
        )
        val ref = pay(order, purpose)
        stores.purchases.save(
            purchase.markCompensated(AnnuityCompensation.RETURNED_TO_CLIENT, ref, clock.instant()),
        )
    }

    // ---- quoting ----

    /** A partner that answered but whose offers all failed validation is not a FAILED partner. */
    private fun quoteOutcome(
        partnerId: String,
        offers: List<AnnuityOffer>,
        failures: List<PartnerQuoteFailure>,
    ): AnnuityQuoteOutcome {
        val answered = failures.filter { it.partnerId == partnerId }
            .all { it.reason == NO_OFFER || it.reason.endsWith(NOT_MATCHING) }
        return when {
            offers.any { it.partnerId == partnerId } -> AnnuityQuoteOutcome.OFFERED
            answered -> AnnuityQuoteOutcome.NO_VALID_OFFER
            else -> AnnuityQuoteOutcome.FAILED
        }
    }

    private suspend fun quoteAll(
        providers: List<ApprovedPartner>,
        request: AnnuityQuoteRequest,
        rules: AnnuityPackRules,
    ): Pair<List<AnnuityOffer>, List<PartnerQuoteFailure>> = coroutineScope {
        val answers = providers.map { provider ->
            async {
                provider to
                    quoteOne(provider, request.copy(types = request.types.intersect(provider.terms.supportedTypes)))
            }
        }.awaitAll()
        val minValid = clock.instant().plus(Duration.ofHours(rules.quoteValidityMinHours.toLong()))
        val offers = mutableListOf<AnnuityOffer>()
        val failures = mutableListOf<PartnerQuoteFailure>()
        for ((provider, result) in answers) {
            result.fold(
                onSuccess = { received ->
                    val (valid, invalid) = received.partition { offerFits(it, provider, request, minValid) }
                    offers +=
                        valid.map {
                            it.copy(partnerName = provider.terms.legalName, providerVersion = provider.versionNo)
                        }
                    if (invalid.isNotEmpty()) {
                        failures +=
                            PartnerQuoteFailure(
                                provider.partnerId,
                                "${invalid.size} offer(s) $NOT_MATCHING",
                            )
                    }
                    if (received.isEmpty()) failures += PartnerQuoteFailure(provider.partnerId, NO_OFFER)
                },
                onFailure = {
                    failures += PartnerQuoteFailure(provider.partnerId, it.message ?: it.javaClass.simpleName)
                },
            )
        }
        present(offers) to failures.sortedBy { it.partnerId }
    }

    private suspend fun quoteOne(provider: ApprovedPartner, request: AnnuityQuoteRequest): Result<List<AnnuityOffer>> {
        val adapter = rails.adapters.adapterFor(provider.terms.adapter)
            ?: return Result.failure(
                IllegalStateException("adapter '${provider.terms.adapter}' is not available in this build"),
            )
        return try {
            withTimeoutOrNull(quoteTimeout.toMillis()) { Result.success(adapter.quote(provider, request)) }
                ?: Result.failure(IllegalStateException("timed out after ${quoteTimeout.toMillis()} ms"))
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // One partner's failure is reported next to the others' offers, never fatal to the round.
            log.warnf("annuity quote from %s failed: %s", provider.partnerId, e.toString())
            Result.failure(IllegalStateException("partner unavailable"))
        }
    }

    /**
     * NORMALISATION is enforced here, not trusted from the adapter: an offer must answer THIS
     * request (partner, premium, currency, a requested type) and stay valid long enough to choose.
     */
    private fun offerFits(
        offer: AnnuityOffer,
        provider: ApprovedPartner,
        request: AnnuityQuoteRequest,
        minValid: java.time.Instant,
    ) = offer.partnerId == provider.partnerId &&
        offer.premium.compareTo(request.premium) == 0 &&
        offer.currency == request.currency &&
        offer.type in request.types &&
        !offer.validUntil.isBefore(minValid)

    // ---- helpers ----

    private suspend fun annuityPayout(contractId: UUID, payoutId: UUID): PayoutRequest {
        val payout = stores.payouts.findById(payoutId)?.takeIf { it.contractId == contractId }
            ?: throw ExitNotFoundException("payout $payoutId not found")
        require(payout.form == PayoutForm.ANNUITY) { "annuity offers apply to an ANNUITY payout, was ${payout.form}" }
        return payout
    }

    private fun packRules(contract: PensionContract): AnnuityPackRules =
        checkNotNull(packs.pinnedFor(contract).exit?.annuity) { "the pack states no annuity rules" }

    private suspend fun load(contractId: UUID, payoutId: UUID): AnnuityPurchase =
        stores.purchases.findById(payoutId)?.takeIf { it.contractId == contractId }
            ?: throw ExitNotFoundException("no annuity offers for payout $payoutId")

    /** The partner's live approved version, only if it is the very version [offer] was quoted under. */
    private suspend fun livePinned(offer: AnnuityOffer): ApprovedPartner? =
        stores.providers.find(offer.partnerId)?.live(LocalDate.now(clock))?.takeIf {
            it.versionNo ==
                offer.providerVersion
        }

    /** The version the application was made under; every step after it uses this, never the registry. */
    private fun snapshot(purchase: AnnuityPurchase): ApprovedPartner =
        checkNotNull(purchase.partner) { "purchase ${purchase.id} has no application snapshot" }

    private fun adapterOf(provider: ApprovedPartner): AnnuityProviderAdapter =
        checkNotNull(rails.adapters.adapterFor(provider.terms.adapter)) {
            "adapter '${provider.terms.adapter}' is not available in this build"
        }

    private suspend fun pay(order: PaymentOrder, purpose: String): String = send(order, claim(order, purpose))

    /** The stored decision for this key: the one written now, or the one that was there first. */
    private suspend fun claim(order: PaymentOrder, purpose: String, refusal: String? = null): PaymentInstruction =
        stores.instructions.recordIfAbsent(
            PaymentInstruction(
                order.idempotencyKey,
                order.contractId,
                purpose,
                order.amount,
                order.currency,
                order.creditorIban,
                if (refusal == null) InstructionStatus.PENDING else InstructionStatus.REFUSED,
                refusalReason = refusal,
            ),
        )

    private suspend fun send(order: PaymentOrder, stored: PaymentInstruction): String {
        stored.paymentRef?.let { return it }
        val key = order.idempotencyKey
        check(stored.status != InstructionStatus.REFUSED) { "instruction $key is refused and is never sent" }
        check(stored.amount.compareTo(order.amount) == 0) { "instruction $key exists with a different amount" }
        val ref = rails.payments.pay(order)
        stores.instructions.markSent(key, ref)
        return ref
    }

    companion object {
        const val MAX_LIST = 200
        private const val NO_OFFER = "no offer"
        private const val NOT_MATCHING = "did not match the request"

        fun key(purchaseId: UUID, step: String) = "pension-annuity-$purchaseId-$step"

        fun premiumReference(purchase: AnnuityPurchase) = "PENSION ANNUITY ${purchase.id}"

        /**
         * The ONE presentation order, disclosed to the participant (no steering): grouped by
         * annuity type, then the highest monthly amount first, then partner id as a neutral
         * tie-break. No offer is marked recommended, and no partner attribute other than the
         * offer's own figures influences the order.
         */
        fun present(offers: List<AnnuityOffer>): List<AnnuityOffer> = offers.sortedWith(
            compareBy<AnnuityOffer> { it.type.ordinal }
                .thenByDescending { it.monthlyAmount }
                .thenBy { it.partnerId }
                .thenBy { it.offerId },
        )

        const val PRESENTATION_ORDER = "annuityType, then monthlyAmount descending, then partnerId"
    }
}
