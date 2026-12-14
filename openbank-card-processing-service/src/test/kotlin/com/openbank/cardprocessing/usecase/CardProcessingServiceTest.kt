// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.cardprocessing.application.port.`in`.AuthorizationCommand
import com.openbank.cardprocessing.application.port.`in`.HoldExpiryRun
import com.openbank.cardprocessing.application.port.`in`.PresentmentCommand
import com.openbank.cardprocessing.application.port.out.CardAuthorizationRepository
import com.openbank.cardprocessing.application.port.out.CardIssuancePolicyPort
import com.openbank.cardprocessing.application.port.out.CardLookupPort
import com.openbank.cardprocessing.application.port.out.CardOwnership
import com.openbank.cardprocessing.application.port.out.CardProcessingMetricsPort
import com.openbank.cardprocessing.application.port.out.ClearingPostingRepository
import com.openbank.cardprocessing.application.port.out.DuplicateClearingException
import com.openbank.cardprocessing.application.port.out.FraudScore
import com.openbank.cardprocessing.application.port.out.FraudScoringOutcome
import com.openbank.cardprocessing.application.port.out.FraudScoringPort
import com.openbank.cardprocessing.application.port.out.IssuerDecision
import com.openbank.cardprocessing.application.port.out.LedgerPostingPort
import com.openbank.cardprocessing.application.port.out.PostingOutcome
import com.openbank.cardprocessing.application.port.out.PostingResult
import com.openbank.cardprocessing.application.port.out.RecordedClearing
import com.openbank.cardprocessing.application.port.out.StaleAuthorizationException
import com.openbank.cardprocessing.application.usecase.CardNotFoundException
import com.openbank.cardprocessing.application.usecase.CardProcessingService
import com.openbank.cardprocessing.application.usecase.ClearingLedgerPoster
import com.openbank.cardprocessing.domain.event.CardAuthorised
import com.openbank.cardprocessing.domain.event.CardDeclined
import com.openbank.cardprocessing.domain.model.AuthorizationStatus
import com.openbank.cardprocessing.domain.model.CardAuthorization
import com.openbank.cardprocessing.domain.model.CountedSpend
import com.openbank.cardprocessing.domain.model.PresentmentChannel
import com.openbank.cardprocessing.domain.model.PresentmentOutcome
import com.openbank.cardprocessing.domain.model.PresentmentRefusal
import com.openbank.cardprocessing.domain.model.SpendWindow
import com.openbank.cardprocessing.infrastructure.scheme.SimulatedSchemeAdapter
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The use case against mocked ports.
 *
 * What these tests are FOR, beyond coverage: the two facts that make this service worth existing
 * are that the spend figures handed to the issuer are measured here rather than supplied by the
 * caller, and that a ledger posting which did not happen can never read as one that did. Both are
 * asserted directly below.
 */
class CardProcessingServiceTest {

    private val now = Instant.parse("2026-09-05T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val cardId = UUID.randomUUID()
    private val accountId = UUID.randomUUID()
    private val partyId = UUID.randomUUID()

    private val repository = mockk<CardAuthorizationRepository>()
    private val cards = mockk<CardLookupPort>()
    private val issuer = mockk<CardIssuancePolicyPort>()
    private val ledger = mockk<LedgerPostingPort>()
    private val postings = mockk<ClearingPostingRepository>(relaxed = true)
    private val fraud = mockk<FraudScoringPort>()

    // The simulator, not a mock: the merchant lookup is a real collaborator on this path now, and a
    // mock would let the fail-open behaviour below pass without the port ever being consulted.
    private val merchants = SimulatedSchemeAdapter()
    private val metrics = mockk<CardProcessingMetricsPort>(relaxed = true)
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())

    private fun service() = CardProcessingService(
        repository = repository,
        cards = cards,
        issuerPolicy = issuer,
        poster = ClearingLedgerPoster(
            ledger,
            postings,
            metrics,
            clock,
            backoffSeconds = 60,
            backoffMaxSeconds = 3600,
            firstGraceSeconds = 60,
        ),
        fraud = fraud,
        merchants = merchants,
        metrics = metrics,
        mapper = mapper,
        clock = clock,
        holdExpiryDays = HOLD_DAYS,
    )

    private fun command(amount: Long = 25_000, key: String = "idem-1") = AuthorizationCommand(
        cardId = cardId,
        amountMinorUnits = amount,
        currencyCode = "CZK",
        channel = PresentmentChannel.ONLINE,
        mcc = "5812",
        merchantName = "Restaurace",
        merchantCountry = "CZ",
        networkReference = "acq-42",
        idempotencyKey = key,
    )

    private fun stubOwnership() {
        coEvery { cards.lookup(cardId) } returns CardOwnership(accountId, partyId, "CZK")
    }

    @Test
    fun `an approved authorisation is held, published and scored in shadow`(): Unit = runBlocking {
        stubOwnership()
        coEvery { repository.findByIdempotencyKey(any()) } returns null
        coEvery { repository.countSpend(cardId, any(), any()) } returns CountedSpend(0, 0, 0)
        coEvery { issuer.decide(any(), any(), any(), any(), any(), any()) } returns
            IssuerDecision(approved = true, reason = null, category = "RESTAURANTS")
        coEvery { fraud.score(any()) } returns FraudScore(FraudScoringOutcome.SCORED, 0.1, "ALLOW")
        // ONE stub capturing both slots. Two `coEvery` blocks on the same call replace each other,
        // and the earlier slot then reads "Value not yet captured" — a test failure that looks like
        // a production defect and is not one.
        val saved = slot<CardAuthorization>()
        val event = slot<OutboxMessage>()
        coEvery { repository.save(capture(saved), capture(event), any()) } answers { firstArg() }

        val result = service().authorize(command())

        assertThat(result.status).isEqualTo(AuthorizationStatus.APPROVED)
        assertThat(result.declineReason).isNull()
        assertThat(result.heldAmountMinorUnits).isEqualTo(25_000)
        assertThat(result.expiresAt).isEqualTo(now.plusSeconds(HOLD_DAYS * SECONDS_PER_DAY))
        assertThat(event.captured.eventType).isEqualTo(CardAuthorised.EVENT_TYPE)
        // createdAt comes from the injected clock, not the OutboxMessage default: the dispatcher
        // claims rows in created_at order, so a row stamped off a different clock sorts wrongly.
        assertThat(event.captured.createdAt).isEqualTo(now)
        assertThat(saved.captured.category).isEqualTo("RESTAURANTS")
        coVerify(exactly = 1) { fraud.score(any()) }
        Unit
    }

    @Test
    fun `the spend figures handed to the issuer are the ones this service measured`(): Unit = runBlocking {
        stubOwnership()
        coEvery { repository.findByIdempotencyKey(any()) } returns null
        val measured = CountedSpend(
            todayMinorUnits = 40_000,
            thisMonthMinorUnits = 900_000,
            thisMonthInCategoryMinorUnits = 12_000,
        )
        coEvery { repository.countSpend(cardId, any(), any()) } returns measured
        val handed = slot<CountedSpend>()
        coEvery { issuer.decide(any(), any(), any(), any(), any(), capture(handed)) } returns
            IssuerDecision(approved = true, reason = null, category = CardProcessingService.UNMAPPED_CATEGORY)
        coEvery { fraud.score(any()) } returns FraudScore(FraudScoringOutcome.SKIPPED_DISABLED, null, null)
        coEvery { repository.save(any(), any(), any()) } answers { firstArg() }

        service().authorize(command())

        // The defect the service exists to close: before it, the issuer endpoint took these three
        // numbers from whoever called it, and nobody called it.
        assertThat(handed.captured).isEqualTo(measured)
        Unit
    }

    @Test
    fun `a decline is recorded with the issuer's own reason, not a re-worded one`(): Unit = runBlocking {
        stubOwnership()
        coEvery { repository.findByIdempotencyKey(any()) } returns null
        coEvery { repository.countSpend(cardId, any(), any()) } returns CountedSpend(0, 0, 0)
        coEvery { issuer.decide(any(), any(), any(), any(), any(), any()) } returns
            IssuerDecision(approved = false, reason = "ABROAD_DISABLED", category = "TRAVEL")
        coEvery { fraud.score(any()) } returns FraudScore(FraudScoringOutcome.SKIPPED_DISABLED, null, null)
        val event = slot<OutboxMessage>()
        coEvery { repository.save(any(), capture(event), any()) } answers { firstArg() }

        val result = service().authorize(command())

        assertThat(result.status).isEqualTo(AuthorizationStatus.DECLINED)
        assertThat(result.declineReason).isEqualTo("ABROAD_DISABLED")
        assertThat(result.heldAmountMinorUnits).isZero()
        assertThat(event.captured.eventType).isEqualTo(CardDeclined.EVENT_TYPE)
        Unit
    }

    @Test
    fun `a repeated idempotency key returns the first authorisation and takes no second hold`(): Unit = runBlocking {
        val existing = mockk<CardAuthorization>()
        coEvery { repository.findByIdempotencyKey("idem-1") } returns existing

        val result = service().authorize(command())

        assertThat(result).isSameAs(existing)
        coVerify(exactly = 0) { issuer.decide(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { repository.save(any(), any(), any()) }
        Unit
    }

    @Test
    fun `an unknown card is a 404-shaped failure, not an approval`(): Unit = runBlocking {
        coEvery { repository.findByIdempotencyKey(any()) } returns null
        coEvery { cards.lookup(cardId) } returns null

        assertThatThrownBy { runBlocking { service().authorize(command()) } }
            .isInstanceOf(CardNotFoundException::class.java)
        Unit
    }

    @Test
    fun `a failed ledger posting is reported as FAILED and never as a success`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        stubFreshClearing()
        coEvery { ledger.postClearedSpend(any(), any(), any()) } returns
            PostingResult(PostingOutcome.FAILED, null, "connection refused")
        val recorded = slot<PostingOutcome>()
        coEvery { metrics.ledgerPosting(capture(recorded)) } returns Unit

        val outcome = service().clear(PresentmentCommand(approved.id, 10_000, "CZK", "clr-1"))

        // The clearing still stands — the acquirer asserted it, and refusing to record it because
        // the ledger is unreachable would lose the fact. FAILED is what makes the gap visible.
        assertThat(outcome).isInstanceOf(PresentmentOutcome.Accepted::class.java)
        assertThat(recorded.captured).isEqualTo(PostingOutcome.FAILED)
        Unit
    }

    @Test
    fun `a disabled ledger adapter is counted as SKIPPED_DISABLED, not as POSTED`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        stubFreshClearing()
        coEvery { ledger.postClearedSpend(any(), any(), any()) } returns
            PostingResult(PostingOutcome.SKIPPED_DISABLED, null, "disabled")
        val recorded = slot<PostingOutcome>()
        coEvery { metrics.ledgerPosting(capture(recorded)) } returns Unit

        service().clear(PresentmentCommand(approved.id, 10_000, "CZK", "clr-2"))

        // The whole reason PostingOutcome is an enum: a skip counted as a success is how the push
        // fan-out reported deliveries that never left the process (#4348).
        assertThat(recorded.captured).isEqualTo(PostingOutcome.SKIPPED_DISABLED)
        Unit
    }

    @Test
    fun `clearing an unknown authorisation refuses instead of throwing`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        coEvery { repository.findClearing(id, any()) } returns null
        coEvery { repository.findById(id) } returns null

        val outcome = service().clear(PresentmentCommand(id, 1_000, "CZK", "clr-3"))

        assertThat(outcome).isInstanceOf(PresentmentOutcome.Refused::class.java)
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        Unit
    }

    @Test
    fun `the expiry sweep releases only the holds it could release`(): Unit = runBlocking {
        val due = authorization(AuthorizationStatus.APPROVED, expiresAt = now.minusSeconds(60))
        val notDue = authorization(AuthorizationStatus.APPROVED, expiresAt = now.plusSeconds(60))
        coEvery { repository.findExpiredHolds(now, 100) } returns listOf(due, notDue)
        coEvery { repository.save(any(), any(), any()) } answers { firstArg() }

        val released = service().releaseExpiredHoldsWithOutcome(100)

        // The row that is not actually due is refused by the policy, so the count is 1 — the guard
        // against a scheduler releasing funds an acquirer may still present against.
        assertThat(released).isEqualTo(HoldExpiryRun(released = 1))
        Unit
    }

    @Test
    fun `an expiry failure retains a release committed earlier in the sweep`(): Unit = runBlocking {
        val first = authorization(AuthorizationStatus.APPROVED, expiresAt = now.minusSeconds(60))
        val second = authorization(AuthorizationStatus.APPROVED, expiresAt = now.minusSeconds(30))
        val failure = IllegalStateException("release failed")
        coEvery { repository.findExpiredHolds(now, 100) } returns listOf(first, second)
        coEvery { repository.save(match { it.id == first.id }, any(), any()) } answers { firstArg() }
        coEvery { repository.save(match { it.id == second.id }, any(), any()) } throws failure

        val run = service().releaseExpiredHoldsWithOutcome(100)

        assertThat(run).isEqualTo(HoldExpiryRun(released = 1, failure = failure))
    }

    @Test
    fun `a reversal publishes the amount that was actually released`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        val event = slot<OutboxMessage>()
        coEvery { repository.save(any(), capture(event), any()) } answers { firstArg() }

        val outcome = service().reverse(approved.id)

        assertThat(outcome).isInstanceOf(PresentmentOutcome.Accepted::class.java)
        // The released amount is read BEFORE the transition, while the hold still exists. Reading
        // it after would publish zero every time, and a client showing "0 returned" is worse than
        // showing nothing.
        assertThat(event.captured.payload).contains("\"releasedAmountMinorUnits\":10000")
        assertThat(event.captured.payload).contains("\"releaseKind\":\"REVERSAL\"")
        Unit
    }

    private fun stubFreshClearing() {
        coEvery { repository.findClearing(any(), any()) } returns null
        coEvery { repository.saveClearing(any(), any(), any()) } answers { firstArg() }
    }

    private fun recorded(authorizationId: UUID, key: String, fingerprintOf: PresentmentCommand): RecordedClearing {
        // Captured from a real first application, so the test never re-implements the fingerprint.
        val captured = slot<RecordedClearing>()
        val authorization = authorization(AuthorizationStatus.APPROVED).copy(id = authorizationId)
        val repo = mockk<CardAuthorizationRepository>()
        coEvery { repo.findClearing(any(), any()) } returns null
        coEvery { repo.findById(authorizationId) } returns authorization
        coEvery { repo.saveClearing(any(), any(), capture(captured)) } answers { firstArg() }
        val quietLedger = mockk<LedgerPostingPort>()
        coEvery { quietLedger.postClearedSpend(any(), any(), any()) } returns
            PostingResult(PostingOutcome.POSTED, null, null)
        runBlocking {
            val quietMetrics = mockk<CardProcessingMetricsPort>(relaxed = true)
            val poster = ClearingLedgerPoster(quietLedger, postings, quietMetrics, clock, 60, 3600, 60)
            CardProcessingService(
                repo, cards, issuer, poster, fraud, merchants, quietMetrics, mapper, clock, HOLD_DAYS,
            ).clear(fingerprintOf.copy(authorizationId = authorizationId, idempotencyKey = key))
        }
        return captured.captured
    }

    @Test
    fun `a first clearing records its key and fingerprint with the presentment`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        coEvery { repository.findClearing(approved.id, "clr-new") } returns null
        val captured = slot<RecordedClearing>()
        coEvery { repository.saveClearing(any(), any(), capture(captured)) } answers { firstArg() }
        coEvery { ledger.postClearedSpend(any(), any(), any()) } returns
            PostingResult(PostingOutcome.POSTED, null, null)

        service().clear(PresentmentCommand(approved.id, 4_000, "czk", "clr-new"))

        assertThat(captured.captured.authorizationId).isEqualTo(approved.id)
        assertThat(captured.captured.idempotencyKey).isEqualTo("clr-new")
        assertThat(captured.captured.amountMinorUnits).isEqualTo(4_000)
        assertThat(captured.captured.currencyCode).isEqualTo("CZK")
        assertThat(captured.captured.requestFingerprint).hasSize(SHA256_HEX_LENGTH)
        Unit
    }

    @Test
    fun `a repeated clearing key replays and applies nothing a second time`(): Unit = runBlocking {
        val partially = authorization(AuthorizationStatus.PARTIALLY_CLEARED).copy(clearedAmountMinorUnits = 4_000)
        val first = recorded(partially.id, "clr-dup", PresentmentCommand(partially.id, 4_000, "CZK", "clr-dup"))
        coEvery { repository.findClearing(partially.id, "clr-dup") } returns first
        coEvery { repository.findById(partially.id) } returns partially

        // Lower case on the retry: the domain compares currency case-insensitively, so this is the
        // same request and must replay, not be refused as a key reuse.
        val outcome = service().clear(PresentmentCommand(partially.id, 4_000, "czk", "clr-dup"))

        assertThat(outcome).isEqualTo(PresentmentOutcome.Accepted(partially))
        coVerify(exactly = 0) { repository.saveClearing(any(), any(), any()) }
        coVerify(exactly = 0) { repository.save(any(), any(), any()) }
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        Unit
    }

    @Test
    fun `the same clearing key with a different amount is a key reuse, never a replay`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.PARTIALLY_CLEARED).copy(clearedAmountMinorUnits = 4_000)
        val first = recorded(approved.id, "clr-reuse", PresentmentCommand(approved.id, 4_000, "CZK", "clr-reuse"))
        coEvery { repository.findClearing(approved.id, "clr-reuse") } returns first

        assertThatThrownBy {
            runBlocking { service().clear(PresentmentCommand(approved.id, 5_000, "CZK", "clr-reuse")) }
        }.isInstanceOf(IdempotencyKeyReusedException::class.java)
        coVerify(exactly = 0) { repository.saveClearing(any(), any(), any()) }
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        Unit
    }

    @Test
    fun `losing the race to a concurrent duplicate replays the winner and posts nothing`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        val winner = recorded(approved.id, "clr-race", PresentmentCommand(approved.id, 3_000, "CZK", "clr-race"))
        val afterWinner = approved.copy(status = AuthorizationStatus.PARTIALLY_CLEARED, clearedAmountMinorUnits = 3_000)
        // First lookup misses (the race), the lookup after the constraint violation finds the winner.
        coEvery { repository.findClearing(approved.id, "clr-race") } returnsMany listOf(null, winner)
        coEvery { repository.findById(approved.id) } returnsMany listOf(approved, afterWinner)
        coEvery { repository.saveClearing(any(), any(), any()) } throws
            DuplicateClearingException(IllegalStateException("23505"))

        val outcome = service().clear(PresentmentCommand(approved.id, 3_000, "CZK", "clr-race"))

        assertThat(outcome).isEqualTo(PresentmentOutcome.Accepted(afterWinner))
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        coVerify(exactly = 0) { metrics.presentmentApplied(any()) }
        Unit
    }

    @Test
    fun `losing a concurrent clearing race re-evaluates against the real remaining hold`(): Unit = runBlocking {
        val stale = authorization(AuthorizationStatus.APPROVED)
        // Another key cleared 8 000 of the 10 000 between our read and our write.
        val moved = stale.copy(
            status = AuthorizationStatus.PARTIALLY_CLEARED,
            clearedAmountMinorUnits = 8_000,
            version = 1,
        )
        coEvery { repository.findClearing(stale.id, "clr-late") } returns null
        coEvery { repository.findById(stale.id) } returnsMany listOf(stale, moved)
        coEvery { repository.saveClearing(any(), any(), any()) } throws StaleAuthorizationException()

        val outcome = service().clear(PresentmentCommand(stale.id, 5_000, "CZK", "clr-late"))

        // 5 000 no longer fits the 2 000 left: refused, never applied past the authorised amount.
        assertThat(outcome).isEqualTo(
            PresentmentOutcome.Refused(PresentmentRefusal.EXCEEDS_AUTHORIZED_AMOUNT),
        )
        coVerify(exactly = 1) { repository.saveClearing(any(), any(), any()) }
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        coVerify(exactly = 1) { metrics.clearingConflict() }
        Unit
    }

    @Test
    fun `losing the race twice answers retry-later instead of guessing`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findClearing(approved.id, "clr-busy") } returns null
        coEvery { repository.findById(approved.id) } returns approved
        coEvery { repository.saveClearing(any(), any(), any()) } throws StaleAuthorizationException()

        assertThatThrownBy {
            runBlocking { service().clear(PresentmentCommand(approved.id, 1_000, "CZK", "clr-busy")) }
        }.isInstanceOf(IdempotencyRequestInProgressException::class.java)
        coVerify(exactly = 2) { repository.saveClearing(any(), any(), any()) }
        coVerify(exactly = 0) { ledger.postClearedSpend(any(), any(), any()) }
        Unit
    }

    @Test
    fun `a reversal that loses a race to a clearing releases only what is still held`(): Unit = runBlocking {
        val stale = authorization(AuthorizationStatus.APPROVED)
        val cleared = stale.copy(
            status = AuthorizationStatus.PARTIALLY_CLEARED,
            clearedAmountMinorUnits = 4_000,
            version = 1,
        )
        coEvery { repository.findById(stale.id) } returnsMany listOf(stale, cleared)
        val events = mutableListOf<OutboxMessage>()
        coEvery { repository.save(any(), capture(events), any()) } throws StaleAuthorizationException() andThenAnswer
            { firstArg() }

        val outcome = service().reverse(stale.id)

        assertThat(outcome).isInstanceOf(PresentmentOutcome.Accepted::class.java)
        assertThat((outcome as PresentmentOutcome.Accepted).authorization.clearedAmountMinorUnits).isEqualTo(4_000)
        // The re-evaluated release is the 6 000 still held, not the stale snapshot's 10 000.
        assertThat(events.last().payload).contains("\"releasedAmountMinorUnits\":6000")
        coVerify(exactly = 1) { metrics.clearingConflict() }
        Unit
    }

    @Test
    fun `a reversal that loses twice answers retry-later, never a 500`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        coEvery { repository.save(any(), any(), any()) } throws StaleAuthorizationException()

        assertThatThrownBy { runBlocking { service().reverse(approved.id) } }
            .isInstanceOf(IdempotencyRequestInProgressException::class.java)
        Unit
    }

    @Test
    fun `an expiry that keeps losing is deferred for the next sweep`(): Unit = runBlocking {
        val due = authorization(AuthorizationStatus.APPROVED, expiresAt = now.minusSeconds(1))
        coEvery { repository.findExpiredHolds(any(), any()) } returns listOf(due)
        coEvery { repository.findById(due.id) } returns due
        coEvery { repository.save(any(), any(), any()) } throws StaleAuthorizationException()

        assertThat(service().releaseExpiredHoldsWithOutcome(10)).isEqualTo(HoldExpiryRun(deferred = 1))
        coVerify(exactly = 2) { repository.save(any(), any(), any()) }
        Unit
    }

    @Test
    fun `a refused presentment records nothing, so its retry is evaluated afresh`(): Unit = runBlocking {
        val approved = authorization(AuthorizationStatus.APPROVED)
        coEvery { repository.findById(approved.id) } returns approved
        coEvery { repository.findClearing(approved.id, "clr-over") } returns null

        val outcome = service().clear(PresentmentCommand(approved.id, 99_999, "CZK", "clr-over"))

        assertThat(outcome).isInstanceOf(PresentmentOutcome.Refused::class.java)
        coVerify(exactly = 0) { repository.saveClearing(any(), any(), any()) }
        Unit
    }

    private fun authorization(status: AuthorizationStatus, expiresAt: Instant = now.plusSeconds(3600)) =
        CardAuthorization(
            id = UUID.randomUUID(),
            cardId = cardId,
            accountId = accountId,
            partyId = partyId,
            amountMinorUnits = 10_000,
            currencyCode = "CZK",
            channel = PresentmentChannel.ONLINE,
            mcc = "5812",
            merchantName = "Restaurace",
            merchantCountry = "CZ",
            status = status,
            category = "RESTAURANTS",
            declineReason = null,
            clearedAmountMinorUnits = 0,
            networkReference = "acq-42",
            authorizedAt = now.minusSeconds(120),
            expiresAt = expiresAt,
            updatedAt = now.minusSeconds(120),
        )

    @Test
    fun `the spend window is the accounting day, not UTC midnight`() {
        // Pinned because it is the kind of thing a later refactor "simplifies" into
        // Instant.truncatedTo(DAYS), which is right in Prague only in winter.
        val window = SpendWindow.resolve(clock)

        assertThat(window.now).isEqualTo(now)
        assertThat(window.dayStart).isBefore(now)
        assertThat(window.monthStart).isBeforeOrEqualTo(window.dayStart)
    }

    private companion object {
        const val HOLD_DAYS = 7L
        const val SECONDS_PER_DAY = 24 * 3600L
        const val SHA256_HEX_LENGTH = 64
    }
}
