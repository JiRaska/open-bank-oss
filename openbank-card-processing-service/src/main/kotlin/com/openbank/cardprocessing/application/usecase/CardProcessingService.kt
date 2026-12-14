// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.cardprocessing.application.port.`in`.AuthorizationCommand
import com.openbank.cardprocessing.application.port.`in`.CardProcessingUseCase
import com.openbank.cardprocessing.application.port.`in`.HoldExpiryRun
import com.openbank.cardprocessing.application.port.`in`.PresentmentCommand
import com.openbank.cardprocessing.application.port.out.CardAuthorizationRepository
import com.openbank.cardprocessing.application.port.out.CardIssuancePolicyPort
import com.openbank.cardprocessing.application.port.out.CardLookupPort
import com.openbank.cardprocessing.application.port.out.CardOwnership
import com.openbank.cardprocessing.application.port.out.CardProcessingMetricsPort
import com.openbank.cardprocessing.application.port.out.DuplicateClearingException
import com.openbank.cardprocessing.application.port.out.FraudScoringPort
import com.openbank.cardprocessing.application.port.out.IssuerDecision
import com.openbank.cardprocessing.application.port.out.LedgerPostingPort
import com.openbank.cardprocessing.application.port.out.PostingStatus
import com.openbank.cardprocessing.application.port.out.RecordedClearing
import com.openbank.cardprocessing.application.port.out.StaleAuthorizationException
import com.openbank.cardprocessing.domain.event.CardAuthorised
import com.openbank.cardprocessing.domain.event.CardCleared
import com.openbank.cardprocessing.domain.event.CardDeclined
import com.openbank.cardprocessing.domain.event.CardHoldReleased
import com.openbank.cardprocessing.domain.event.CardProcessingEvent
import com.openbank.cardprocessing.domain.model.AuthorizationStatus
import com.openbank.cardprocessing.domain.model.CardAuthorization
import com.openbank.cardprocessing.domain.model.CountedSpend
import com.openbank.cardprocessing.domain.model.PresentmentOutcome
import com.openbank.cardprocessing.domain.model.PresentmentRefusal
import com.openbank.cardprocessing.domain.model.SpendWindow
import com.openbank.cardprocessing.domain.policy.AuthorizationLifecycle
import com.openbank.libs.domain.cards.scheme.MerchantDataPort
import com.openbank.libs.domain.cards.scheme.MerchantDescriptor
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.RequestFingerprint
import com.openbank.libs.persistence.outbox.OutboxMessage
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The card money path: decide, hold, clear, release.
 *
 * ## What this service is for
 *
 * Card-issuance has owned a complete authorisation decision since ADR-0194 D3 and **nothing had
 * ever called it** — measured on `origin/main` 2026-09-05, `POST /cards/{id}/authorizations` had no
 * caller anywhere in the fleet, and `openbank.cards.events` reached campaign-service and
 * audit-service but never the ledger. So a customer's card controls were enforced by a function
 * with no input, and card spend could not reach the books at all. This class is the caller, and the
 * path to the ledger.
 *
 * ## Where each decision lives
 *
 * - **Whether to approve** is card-issuance's, via [CardIssuancePolicyPort]. Not re-implemented
 *   here: two copies of a control diverge and the customer sees the wrong one.
 * - **How much has been spent** is this service's, via [CardAuthorizationRepository.countSpend].
 *   The issuer endpoint takes the spend figures as arguments, so before this service they were
 *   whatever the caller said — which is not a limit.
 * - **Whether money moves** is the ledger's, via [LedgerPostingPort], and only on a clearing. An
 *   authorisation holds; it does not post.
 */
@ApplicationScoped
@Suppress(
    // One collaborator per hexagonal port (ADR-0002). Collapsing them into a facade would hide
    // which ports this use case depends on, which is the thing the layering exists to show.
    "LongParameterList",
    // The count is inflated by small, named private steps (decide/ask/record/eventFor). Splitting
    // the class instead would put one flow across two files for a metric, and a reader following
    // "authorise -> hold -> clear -> release" would have to follow it across both.
    "TooManyFunctions",
)
class CardProcessingService(
    private val repository: CardAuthorizationRepository,
    private val cards: CardLookupPort,
    private val issuerPolicy: CardIssuancePolicyPort,
    private val poster: ClearingLedgerPoster,
    private val fraud: FraudScoringPort,
    private val merchants: MerchantDataPort,
    private val metrics: CardProcessingMetricsPort,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.card-processing.hold-expiry-days", defaultValue = "7")
    private val holdExpiryDays: Long,
) : CardProcessingUseCase {

    private val log = Logger.getLogger(CardProcessingService::class.java)

    override suspend fun authorize(command: AuthorizationCommand): CardAuthorization {
        repository.findByIdempotencyKey(command.idempotencyKey)?.let { return it }

        val ownership = cards.lookup(command.cardId) ?: throw CardNotFoundException(command.cardId)
        require(command.amountMinorUnits > 0) { "amount must be positive" }
        require(command.currencyCode.equals(ownership.currencyCode, ignoreCase = true)) {
            "authorisation currency ${command.currencyCode} does not match the card's ${ownership.currencyCode}"
        }

        val decision = decide(command)
        val authorization = record(command, ownership, decision, resolveMerchantName(command))
        val saved = repository.save(
            authorization,
            outboxMessage(authorization.id, eventTypeFor(authorization), eventFor(authorization)),
            command.idempotencyKey,
        )
        metrics.authorizationDecided(decision.approved, authorization.declineReason)
        // Shadow only (ADR-0084): the score is recorded and changes nothing. Its failure must not
        // fail an authorisation that has already been decided and committed.
        metrics.fraudScoring(fraud.score(saved).outcome)
        return saved
    }

    /**
     * Measures the spend and asks card-issuance.
     *
     * The two-pass shape is deliberate and is about the CATEGORY. Asking for the counted spend
     * needs one, and the only honest value before the decision is the unmapped bucket — the
     * category is card-issuance's judgement of the MCC, not ours to guess. So the first pass counts
     * against `UNMAPPED`, the decision returns the real category, and a second pass counts against
     * it. Where the two counts agree (the common case, and always when the issuer judged it
     * unmapped) the second decision call is skipped, so an ordinary authorisation costs one query
     * and one call.
     */
    private suspend fun decide(command: AuthorizationCommand): IssuerDecision {
        // Resolved once, then used for every counter — a daily and a monthly figure taken a few
        // milliseconds apart can straddle a day boundary and describe two different worlds.
        val window = SpendWindow.resolve(clock)
        val provisional = repository.countSpend(command.cardId, window, UNMAPPED_CATEGORY)
        val first = ask(command, provisional)
        if (first.category == UNMAPPED_CATEGORY) return first

        val counted = repository.countSpend(command.cardId, window, first.category)
        return if (counted == provisional) first else ask(command, counted)
    }

    private suspend fun ask(command: AuthorizationCommand, counted: CountedSpend): IssuerDecision = issuerPolicy.decide(
        cardId = command.cardId,
        amountMinorUnits = command.amountMinorUnits,
        channel = command.channel,
        mcc = command.mcc,
        countryCode = command.merchantCountry,
        counted = counted,
    )

    /**
     * Asks the configured card network what the acquirer's descriptor actually names (ADR-0283 D1).
     *
     * **Fails open, on purpose.** A merchant name is what the customer reads on a statement, not a
     * control: if the network cannot answer, the raw descriptor is kept and the authorisation
     * proceeds unchanged. The opposite choice would let a third-party lookup decline a card
     * transaction, which is the reverse of the issuer call's fail-CLOSED and for the reverse reason
     * — that one authorises, this one only labels.
     *
     * Nothing is called when the acquirer sent no descriptor: there is nothing to resolve, and a
     * lookup on an empty string is a request that can only fail.
     */
    private suspend fun resolveMerchantName(command: AuthorizationCommand): String? {
        val descriptor = command.merchantName?.takeIf { it.isNotBlank() } ?: return null
        val resolved = merchants.identify(
            MerchantDescriptor(
                descriptor = descriptor,
                mcc = command.mcc,
                countryCode = command.merchantCountry,
            ),
        )
        return resolved.valueOrNull()?.name ?: descriptor
    }

    private fun record(
        command: AuthorizationCommand,
        ownership: CardOwnership,
        decision: IssuerDecision,
        merchantName: String?,
    ): CardAuthorization {
        val now = Instant.now(clock)
        return CardAuthorization(
            // UUIDv7 (ADR-0106): this is a durable, indexed primary key, and a time-ordered id keeps
            // inserts local in the index instead of scattering them. `Ids.randomId()` is the other
            // half of that contract and is for values that must NOT carry a creation time.
            id = Ids.newId(),
            cardId = command.cardId,
            accountId = ownership.accountId,
            partyId = ownership.partyId,
            amountMinorUnits = command.amountMinorUnits,
            currencyCode = command.currencyCode.uppercase(),
            channel = command.channel,
            mcc = command.mcc,
            merchantName = merchantName,
            merchantCountry = command.merchantCountry,
            status = if (decision.approved) AuthorizationStatus.APPROVED else AuthorizationStatus.DECLINED,
            category = decision.category,
            declineReason = decision.reason.takeUnless { decision.approved },
            clearedAmountMinorUnits = 0,
            networkReference = command.networkReference,
            authorizedAt = now,
            expiresAt = now.plus(Duration.ofDays(holdExpiryDays)),
            updatedAt = now,
        )
    }

    private fun eventTypeFor(a: CardAuthorization): String =
        if (a.status == AuthorizationStatus.APPROVED) CardAuthorised.EVENT_TYPE else CardDeclined.EVENT_TYPE

    private fun eventFor(a: CardAuthorization): CardProcessingEvent = if (a.status == AuthorizationStatus.APPROVED) {
        CardAuthorised(
            authorizationId = a.id,
            cardId = a.cardId,
            accountId = a.accountId,
            partyId = a.partyId,
            amountMinorUnits = a.amountMinorUnits,
            currencyCode = a.currencyCode,
            channel = a.channel,
            mcc = a.mcc,
            category = a.category,
            merchantName = a.merchantName,
            merchantCountry = a.merchantCountry,
            expiresAt = a.expiresAt,
            occurredAt = a.authorizedAt,
        )
    } else {
        CardDeclined(
            authorizationId = a.id,
            cardId = a.cardId,
            accountId = a.accountId,
            partyId = a.partyId,
            amountMinorUnits = a.amountMinorUnits,
            currencyCode = a.currencyCode,
            channel = a.channel,
            reason = a.declineReason ?: DECLINE_REASON_UNSTATED,
            category = a.category,
            occurredAt = a.authorizedAt,
        )
    }

    /**
     * Applies a clearing presentment **once per clearing key**.
     *
     * The acquirer retries, and a network can deliver one presentment twice. Before this guard the
     * key was carried but never looked up, so a repeat that still fitted inside the remaining hold
     * was applied again: a second hold decrement and a second debit of the cardholder, with only
     * the ledger posting (keyed `card-clearing:<key>`) deduplicated downstream.
     *
     * - Same key, same amount and currency: the first result is replayed — nothing is re-applied,
     *   no second event, no second ledger posting.
     * - Same key, different body: [IdempotencyKeyReusedException], which libs-runtime maps to
     *   409 `IDEMPOTENCY_KEY_REUSED` — the fleet's answer, the same as every other rail.
     * - Two concurrent duplicates: both miss the lookup, and the database decides. The UNIQUE
     *   constraint on `(authorization_id, idempotency_key)` lets exactly one commit; the loser's
     *   transaction rolls back whole and it replays the winner.
     *
     * A REFUSED presentment records nothing, so a retry is evaluated afresh — refusing is not
     * applying, and there is nothing to deduplicate.
     *
     * Concurrent clearings under DIFFERENT keys on one authorisation are the other race: both read
     * the same cleared amount. The write carries the version it was computed from, so the loser
     * gets [StaleAuthorizationException] with nothing written, and is re-evaluated once against the
     * real remaining hold — where it is applied, replayed, or refused (e.g. exceeds the hold). If it
     * loses again it answers 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS` (retry later). Either way it is
     * never applied past the authorised amount, and every caller gets a definite answer.
     */
    override suspend fun clear(command: PresentmentCommand): PresentmentOutcome {
        repeat(WRITE_ATTEMPTS) {
            try {
                return clearOnce(command)
            } catch (_: StaleAuthorizationException) {
                metrics.clearingConflict()
            }
        }
        throw IdempotencyRequestInProgressException()
    }

    private suspend fun clearOnce(command: PresentmentCommand): PresentmentOutcome {
        val fingerprint = clearingFingerprint(command)
        repository.findClearing(command.authorizationId, command.idempotencyKey)?.let {
            return replayClearing(it, fingerprint)
        }
        val existing = repository.findById(command.authorizationId)
            ?: return PresentmentOutcome.Refused(PresentmentRefusal.NOT_HOLDING_FUNDS)
        val outcome = AuthorizationLifecycle.clear(existing, command.amountMinorUnits, command.currencyCode, clock)
        if (outcome !is PresentmentOutcome.Accepted) return outcome

        val cleared = outcome.authorization
        val fullyCleared = cleared.status == AuthorizationStatus.CLEARED
        val event = CardCleared(
            authorizationId = cleared.id,
            cardId = cleared.cardId,
            accountId = cleared.accountId,
            clearedAmountMinorUnits = command.amountMinorUnits,
            cumulativeClearedMinorUnits = cleared.clearedAmountMinorUnits,
            currencyCode = cleared.currencyCode,
            fullyCleared = fullyCleared,
            category = cleared.category,
            occurredAt = Instant.now(clock),
        )
        val appliedAt = Instant.now(clock)
        val claimToken = Ids.randomId()
        // Written PENDING in the SAME transaction as the clearing: a crash between the commit and the
        // first posting attempt leaves a row the re-driver finds (V5, #13228). The first backoff gives
        // the inline attempt below room to finish before the re-driver can claim the row.
        val clearing = RecordedClearing(
            id = Ids.newId(),
            authorizationId = cleared.id,
            idempotencyKey = command.idempotencyKey,
            requestFingerprint = fingerprint,
            amountMinorUnits = command.amountMinorUnits,
            currencyCode = command.currencyCode.uppercase(),
            appliedAt = appliedAt,
            postingStatus = PostingStatus.PENDING,
            postingNextAttemptAt = poster.firstAttemptAt(appliedAt),
            // The inline attempt below owns this claim; a re-driver claim replaces it, which is what makes
            // a slow inline attempt unable to overwrite the newer result.
            postingClaimToken = claimToken,
        )
        val saved = try {
            repository.saveClearing(cleared, outboxMessage(cleared.id, CardCleared.EVENT_TYPE, event), clearing)
        } catch (e: DuplicateClearingException) {
            // Lost the race to a concurrent duplicate: our transaction rolled back whole, so the
            // winner's row is the only one, and it is what this caller gets.
            val winner = repository.findClearing(command.authorizationId, command.idempotencyKey) ?: throw e
            return replayClearing(winner, fingerprint)
        }
        metrics.presentmentApplied(fullyCleared)

        // Deliberately AFTER the commit, and not rolled back on failure: the clearing is a fact the
        // acquirer has already asserted, and refusing to record it because the ledger is briefly
        // unreachable would lose it. A FAILED or UNKNOWN posting is a finding, not a silent success,
        // and it is RE-DRIVEN (LedgerPostingRedriver) from the state recorded on the clearing row.
        // A replay of this clearing deliberately posts nothing; the re-driver is separate.
        poster.post(saved, clearing, claimToken)
        return PresentmentOutcome.Accepted(saved)
    }

    private suspend fun replayClearing(recorded: RecordedClearing, fingerprint: String): PresentmentOutcome {
        if (recorded.requestFingerprint != fingerprint) throw IdempotencyKeyReusedException()
        // The current state of the authorisation, exactly as an authorisation replay answers: the
        // presentment is already part of it, and nothing about it is applied a second time.
        val current = repository.findById(recorded.authorizationId)
            ?: return PresentmentOutcome.Refused(PresentmentRefusal.NOT_HOLDING_FUNDS)
        return PresentmentOutcome.Accepted(current)
    }

    /**
     * The libs [RequestFingerprint] over what makes two presentments the same request: the
     * authorisation (in the path), the amount and the currency. Currency is upper-cased because the
     * domain compares it case-insensitively, so `czk` and `CZK` are one request, not a key reuse.
     */
    private fun clearingFingerprint(command: PresentmentCommand): String = RequestFingerprint.of(
        "POST",
        "/api/v1/card-authorizations/${command.authorizationId}/clearing",
        "${command.amountMinorUnits}|${command.currencyCode.uppercase()}",
    )

    /**
     * Releases the remaining hold. Shares the clearing's optimistic lock: a reversal computed from
     * a snapshot a concurrent clearing has moved on is re-read and re-evaluated once (so it releases
     * what is ACTUALLY still held, or is refused if the clearing finished it), then answers 409
     * `IDEMPOTENCY_REQUEST_IN_PROGRESS`. Never a 500, never an overwrite of the clearing.
     */
    override suspend fun reverse(authorizationId: UUID): PresentmentOutcome {
        repeat(WRITE_ATTEMPTS) {
            val existing = repository.findById(authorizationId)
                ?: return PresentmentOutcome.Refused(PresentmentRefusal.NOT_HOLDING_FUNDS)
            try {
                return releaseHold(existing, RELEASE_KIND_REVERSAL) { AuthorizationLifecycle.reverse(it, clock) }
            } catch (_: StaleAuthorizationException) {
                metrics.clearingConflict()
            }
        }
        throw IdempotencyRequestInProgressException()
    }

    override suspend fun findById(id: UUID): CardAuthorization? = repository.findById(id)

    override suspend fun findByCard(cardId: UUID, limit: Int): List<CardAuthorization> =
        repository.findByCardId(cardId, limit)

    @Suppress("TooGenericExceptionCaught") // Preserve committed releases before propagating a failed sweep.
    override suspend fun releaseExpiredHoldsWithOutcome(limit: Int): HoldExpiryRun {
        var released = 0
        var deferred = 0
        try {
            val due = repository.findExpiredHolds(Instant.now(clock), limit)
            for (authorization in due) {
                when (expireOne(authorization)) {
                    HoldExpiryOutcome.RELEASED -> released++
                    HoldExpiryOutcome.DEFERRED -> deferred++
                    HoldExpiryOutcome.NO_WORK -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return HoldExpiryRun(released, deferred, failure)
        }
        return HoldExpiryRun(released, deferred)
    }

    private enum class HoldExpiryOutcome { RELEASED, DEFERRED, NO_WORK }

    /**
     * One expiry, under the same optimistic lock as clearing: a hold a concurrent clearing touched
     * is re-read and re-evaluated once (it may now be fully cleared and have nothing to expire);
     * losing twice SKIPS it — the next sweep picks it up — rather than failing the whole sweep.
     */
    private suspend fun expireOne(snapshot: CardAuthorization): HoldExpiryOutcome {
        var current: CardAuthorization? = snapshot
        repeat(WRITE_ATTEMPTS) {
            val authorization = current ?: return HoldExpiryOutcome.NO_WORK
            try {
                val result = releaseHold(authorization, RELEASE_KIND_EXPIRY) {
                    AuthorizationLifecycle.expire(it, clock)
                }
                return when (result) {
                    is PresentmentOutcome.Accepted -> HoldExpiryOutcome.RELEASED
                    is PresentmentOutcome.Refused -> HoldExpiryOutcome.NO_WORK
                }
            } catch (_: StaleAuthorizationException) {
                metrics.clearingConflict()
                current = repository.findById(snapshot.id)
            }
        }
        log.warnf(
            "hold expiry for authorization %s lost two concurrent-write races; left for the next sweep",
            snapshot.id,
        )
        return HoldExpiryOutcome.DEFERRED
    }

    private suspend fun releaseHold(
        authorization: CardAuthorization,
        kind: String,
        transition: (CardAuthorization) -> PresentmentOutcome,
    ): PresentmentOutcome {
        val releasedAmount = authorization.heldAmountMinorUnits
        val outcome = transition(authorization)
        if (outcome !is PresentmentOutcome.Accepted) return outcome
        val released = outcome.authorization
        val event = CardHoldReleased(
            authorizationId = released.id,
            cardId = released.cardId,
            accountId = released.accountId,
            releasedAmountMinorUnits = releasedAmount,
            currencyCode = released.currencyCode,
            releaseKind = kind,
            occurredAt = Instant.now(clock),
        )
        val saved = repository.save(
            released,
            outboxMessage(released.id, CardHoldReleased.EVENT_TYPE, event),
            "$kind:${released.id}",
        )
        metrics.holdReleased(kind)
        return PresentmentOutcome.Accepted(saved)
    }

    /**
     * `createdAt` is passed from the injected clock, never left to the default. The default is
     * `Instant.now()`, correct in production and wrong under a fixed test clock — and the dispatcher
     * claims rows in `created_at` order, so a row stamped from a different clock than its neighbours
     * sorts unpredictably (#3272 is the same field, one severity worse).
     */
    private fun outboxMessage(aggregateId: UUID, eventType: String, event: CardProcessingEvent): OutboxMessage =
        OutboxMessage(
            // eventId is left to OutboxMessage's own default, like every other service here: it is a
            // dedup identity carried as the ce-id header, and minting it at this call site would put
            // a second opinion about that identity in one more place.
            aggregateId = aggregateId,
            eventType = eventType,
            payload = mapper.writeValueAsString(event),
            createdAt = Instant.now(clock),
        )

    companion object {
        const val RELEASE_KIND_REVERSAL = "REVERSAL"
        const val RELEASE_KIND_EXPIRY = "EXPIRY"

        /** The first try plus one re-evaluation after losing a concurrent-write race. */
        private const val WRITE_ATTEMPTS = 2

        /** Card-issuance's own name for an MCC it has no category for. */
        const val UNMAPPED_CATEGORY = "UNMAPPED"

        /**
         * A decline the issuer refused without naming a reason. It should not happen; recording it
         * as an explicit value beats writing `null` into a field the customer's screen renders.
         */
        const val DECLINE_REASON_UNSTATED = "UNSTATED"
    }
}

class CardNotFoundException(val cardId: UUID) : RuntimeException("card $cardId is not known to card-issuance")

// Caller-supplied text (the acquirer's idempotency key, a downstream error detail) must not be able to
// forge log lines: CR/LF are replaced before it reaches the formatter.
internal fun String.forLog(): String = replace('\r', '_').replace('\n', '_')
