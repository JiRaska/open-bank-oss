// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.persistence.outbox

import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

class AbstractOutboxDispatcherTest {

    /** Minimal in-memory repository recording the dispatcher's bookkeeping calls. */
    private class FakeRepo(private val rows: List<OutboxEntry>) : OutboxRepository {
        val sent = mutableListOf<UUID>()
        val failed = mutableListOf<Pair<UUID, String>>()
        val requestedLimits = mutableListOf<Int>()
        override suspend fun listProcessable(limit: Int): List<OutboxEntry> {
            requestedLimits += limit
            return rows.take(limit)
        }
        override suspend fun markSent(eventId: UUID, sentAt: Instant) {
            sent += eventId
        }
        override suspend fun markFailed(eventId: UUID, error: String, failedAt: Instant): OutboxStatus {
            failed += eventId to error
            val entry = rows.first { it.eventId == eventId }
            return OutboxFailurePolicy.statusAfterFailure(entry.attemptCount + 1)
        }
    }

    /** Minimal publisher tracking calls. */
    private class FakePublisher : OutboxEventPublisher {
        val published = mutableListOf<OutboxEntry>()
        val publishErrors = mutableMapOf<UUID, Exception>()

        override suspend fun publish(entry: OutboxEntry) {
            publishErrors[entry.eventId]?.let { throw it }
            published += entry
        }
    }

    /** Concrete dispatcher for testing (no @Scheduled, @Bulkhead, etc. — those belong on real subclasses).
     * Exposes [dispatchScheduledBatch] as a testable entry point — protected in the base class,
     * accessible here because TestOutboxDispatcher is a subclass.
     *
     * `metrics` is now constructor-injected, matching every real subclass after #5128 finding 2 —
     * no plain unit test can leave it unset the way field injection previously allowed (a compile
     * error, not a runtime maybe). Defaults to a relaxed mock so tests that don't care about
     * metrics calls don't have to supply one. */
    private class TestOutboxDispatcher(
        override val outboxRepository: OutboxRepository,
        override val outboxEventPublisher: OutboxEventPublisher,
        service: String? = null,
        metrics: DomainMetrics = mockk(relaxed = true),
        override val dispatchBatchSize: Int = DEFAULT_BATCH_SIZE,
    ) : AbstractOutboxDispatcher(metrics) {
        override val service: String = service ?: super.service
        suspend fun runBatch() = dispatchScheduledBatch()
    }

    private fun entry(type: String, attemptCount: Int = 0) = OutboxEntry(
        eventId = UUID.randomUUID(),
        aggregateId = UUID.randomUUID(),
        eventType = type,
        payload = """{"t":"$type"}""",
        status = OutboxStatus.PENDING,
        attemptCount = attemptCount,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        sentAt = null,
        lastError = null,
    )

    @Test
    fun `dispatchScheduledBatch processes all entries and publishes them in order`() {
        val rows = listOf(entry("account.created"), entry("payment.sent"))
        val repo = FakeRepo(rows)
        val publisher = FakePublisher()
        val dispatcher = TestOutboxDispatcher(repo, publisher)

        runBlocking {
            dispatcher.runBatch()
        }

        // dispatcher passes the whole entry to publisher
        assertThat(publisher.published).containsExactlyElementsOf(rows)
        // repo marks sent after successful publish
        assertThat(repo.sent).containsExactly(rows[0].eventId, rows[1].eventId)
        assertThat(repo.failed).isEmpty()
    }

    @Test
    fun `dispatchScheduledBatch forwards a service-specific claim limit`() {
        val rows = (1..300).map { entry("clearing.item.$it") }
        val repo = FakeRepo(rows)
        val dispatcher = TestOutboxDispatcher(
            repo,
            FakePublisher(),
            dispatchBatchSize = 250,
        )

        runBlocking { dispatcher.runBatch() }

        assertThat(repo.requestedLimits).containsExactly(250)
        assertThat(repo.sent).hasSize(250)
    }

    @Test
    fun `dispatchScheduledBatch rejects unsafe claim limits before reading the repository`() {
        for (unsafeLimit in listOf(0, AbstractOutboxDispatcher.MAX_BATCH_SIZE + 1)) {
            val repo = FakeRepo(listOf(entry("clearing.item.cleared")))
            val dispatcher = TestOutboxDispatcher(
                repo,
                FakePublisher(),
                dispatchBatchSize = unsafeLimit,
            )

            val error = org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
                runBlocking { dispatcher.runBatch() }
            }

            assertThat(error.message).isEqualTo("outbox dispatch batch size must be between 1 and 1000")
            assertThat(repo.requestedLimits).isEmpty()
        }
    }

    @Test
    fun `marks entry failed when publish throws, does not mark sent`() {
        val row = entry("payment.failed")
        val repo = FakeRepo(listOf(row))
        val publisher = FakePublisher()
        val dispatcher = TestOutboxDispatcher(repo, publisher)

        // Inject a failure for this entry
        publisher.publishErrors[row.eventId] = IllegalStateException("kafka timeout")

        runBlocking {
            dispatcher.runBatch()
        }

        assertThat(publisher.published).isEmpty()
        assertThat(repo.sent).isEmpty()
        assertThat(repo.failed).hasSize(1)
        assertThat(repo.failed.single().first).isEqualTo(row.eventId)
        assertThat(repo.failed.single().second).isEqualTo("kafka timeout")
    }

    @Test
    fun `publishWithResilience can be overridden by concrete subclasses for CDI resilience annotations`() {
        val row = entry("account.updated")
        val repo = FakeRepo(listOf(row))
        val publisher = FakePublisher()

        // Concrete subclass that overrides publishWithResilience to track calls
        val publishCalls = mutableListOf<OutboxEntry>()
        class CustomDispatcher(
            override val outboxRepository: OutboxRepository,
            override val outboxEventPublisher: OutboxEventPublisher,
        ) : AbstractOutboxDispatcher(mockk(relaxed = true)) {
            override suspend fun publishWithResilience(entry: OutboxEntry) {
                publishCalls += entry
                super.publishWithResilience(entry)
            }
            suspend fun runBatch() = dispatchScheduledBatch()
        }

        val dispatcher = CustomDispatcher(repo, publisher)

        runBlocking {
            dispatcher.runBatch()
        }

        // custom override was called
        assertThat(publishCalls).containsExactly(row)
        // and it delegated to publisher
        assertThat(publisher.published).containsExactly(row)
        assertThat(repo.sent).containsExactly(row.eventId)
    }

    // ── #5049: outboxDispatched/outboxDead must actually fire, the right number of times ──

    @Test
    fun `with the default relaxed-mock metrics (plain unit-test construction), dispatch does not crash`() {
        // Every per-service *OutboxDispatcherTest in the fleet constructs its dispatcher directly,
        // with no CDI container. Before #5128 finding 2, `metrics` was field-injected and stayed
        // null in that path; after switching to constructor injection, a plain unit test MUST pass
        // a `metrics` value (there is no null path any more) — TestOutboxDispatcher defaults it to
        // a relaxed mock precisely so those ~34 fleet tests keep compiling and passing unchanged.
        val row = entry("a.created")
        val repo = FakeRepo(listOf(row))
        val publisher = FakePublisher()
        val dispatcher = TestOutboxDispatcher(repo, publisher)

        runBlocking { dispatcher.runBatch() }

        assertThat(repo.sent).containsExactly(row.eventId)
    }

    @Test
    fun `dispatchScheduledBatch fires outboxDispatched once per successfully published row`() {
        val rows = listOf(entry("account.created"), entry("payment.sent"))
        val repo = FakeRepo(rows)
        val publisher = FakePublisher()
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val dispatcher = TestOutboxDispatcher(repo, publisher, service = "widget", metrics = metrics)

        runBlocking { dispatcher.runBatch() }

        // Falsifying assertion: a no-op wiring (metrics never called) or a wiring that fires once
        // per BATCH instead of once per ROW both fail this — it must be exactly 2, tagged with
        // each row's own eventType as the event_type label (#5128 finding 1), not a
        // shared/hardcoded one.
        verify(exactly = 1) { metrics.outboxDispatched("widget", "account.created") }
        verify(exactly = 1) { metrics.outboxDispatched("widget", "payment.sent") }
        verify(exactly = 0) { metrics.outboxDead(any()) }
    }

    @Test
    fun `dispatchScheduledBatch fires outboxDead only for rows that actually reach DEAD`() {
        val retrying = entry("retrying", attemptCount = 1)
        val dying = entry("dying", attemptCount = OutboxFailurePolicy.DEFAULT_MAX_ATTEMPTS - 1)
        val repo = FakeRepo(listOf(retrying, dying))
        val publisher = FakePublisher()
        publisher.publishErrors[retrying.eventId] = IllegalStateException("still failing")
        publisher.publishErrors[dying.eventId] = IllegalStateException("still failing")
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val dispatcher = TestOutboxDispatcher(repo, publisher, service = "widget", metrics = metrics)

        runBlocking { dispatcher.runBatch() }

        // Falsifying assertion: a wiring that fires outboxDead for every FAILURE (not just the
        // terminal one) would call this twice; a wiring that never distinguishes DEAD at all
        // would call it zero times either way. Exactly 1 is the only wiring that agrees with
        // OutboxFailurePolicy's own threshold.
        verify(exactly = 1) { metrics.outboxDead("widget") }
        verify(exactly = 0) { metrics.outboxDispatched(any(), any()) }
    }

    @Test
    fun `fenced acknowledgements count only committed dispatches and terminal failures`() {
        val accepted = OutboxClaim(entry("accepted"), UUID.randomUUID())
        val staleSuccess = OutboxClaim(entry("stale-success"), UUID.randomUUID())
        val terminal = OutboxClaim(entry("terminal"), UUID.randomUUID())
        val staleFailure = OutboxClaim(entry("stale-failure"), UUID.randomUUID())
        val repo = mockk<ClaimFencedOutboxRepositoryV2>()
        coEvery { repo.claimWithTokens(any(), any()) } returnsMany listOf(
            listOf(accepted, staleSuccess, terminal, staleFailure),
            emptyList(),
        )
        coEvery { repo.markClaimsSent(listOf(accepted, staleSuccess), any()) } returns setOf(accepted.entry.eventId)
        coEvery { repo.markClaimFailed(terminal, any(), any()) } returns OutboxStatus.DEAD
        coEvery { repo.markClaimFailed(staleFailure, any(), any()) } returns null
        val publisher = FakePublisher()
        publisher.publishErrors[terminal.entry.eventId] = IllegalStateException("publish failed")
        publisher.publishErrors[staleFailure.entry.eventId] = IllegalStateException("publish failed")
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val dispatcher = TestOutboxDispatcher(repo, publisher, service = "widget", metrics = metrics)

        runBlocking { dispatcher.runBatch() }

        verify(exactly = 1) { metrics.outboxDispatched("widget", "accepted") }
        verify(exactly = 0) { metrics.outboxDispatched("widget", "stale-success") }
        verify(exactly = 1) { metrics.outboxDead("widget") }
    }

    @Test
    fun `an unnamed dispatcher's service getter returns the derived name, not an empty string`() {
        // Distinct from the two `deriveServiceName` tests below, which call the static helper
        // directly: this one goes through the real `service` property getter on a live instance
        // that never overrides it, so it also kills a mutant that replaces `getService`'s (or its
        // lazy-delegate lambda's) return value with "" — a class of mutant the static-helper-only
        // tests cannot see because they never read the property at all.
        class WidgetOutboxDispatcher(
            override val outboxRepository: OutboxRepository,
            override val outboxEventPublisher: OutboxEventPublisher,
        ) : AbstractOutboxDispatcher(mockk(relaxed = true)) {
            fun exposedService(): String = service
        }

        val dispatcher = WidgetOutboxDispatcher(FakeRepo(emptyList()), FakePublisher())

        assertThat(dispatcher.exposedService()).isEqualTo("widget")
    }

    @Test
    fun `service defaults to a kebab-case derivation of the concrete class name`() {
        assertThat(AbstractOutboxDispatcher.deriveServiceName("PartyOutboxDispatcher")).isEqualTo("party")
        assertThat(AbstractOutboxDispatcher.deriveServiceName("SepaPaymentOutboxDispatcher"))
            .isEqualTo("sepa-payment")
        assertThat(AbstractOutboxDispatcher.deriveServiceName("StandingOrderOutboxDispatcher"))
            .isEqualTo("standing-order")
    }

    // Issue #5143: `this::class.java.simpleName`, read from a method inherited from THIS abstract
    // class, is Quarkus Arc's generated bean subclass name at runtime, not the developer's class.
    // Reproduces the exact string observed live in production on the first real dispatch after
    // this mechanism deployed: openbank_outbox_dispatched_total{service=
    // "ledger-outbox-dispatcher_-subclass"} where the sibling openbank_outbox_backlog gauge (whose
    // `service` is `abstract`, not derived) correctly read "ledger" on the same dispatcher, same
    // pod, same moment. A plain unit-test instantiation (`class Foo(...) : AbstractOutboxDispatcher()`,
    // as every other case in this file uses) never goes through Arc, so it cannot catch this class
    // of bug -- this test supplies the exact runtime-observed string directly instead.
    @Test
    fun `strips a Quarkus Arc-generated bean subclass suffix before deriving the service name`() {
        assertThat(AbstractOutboxDispatcher.deriveServiceName("LedgerOutboxDispatcher_Subclass"))
            .isEqualTo("ledger")
        assertThat(AbstractOutboxDispatcher.deriveServiceName("PartyOutboxDispatcher_ClientProxy"))
            .isEqualTo("party")
    }

    // ── ADR-0327 D5/D10: the v2 repository takes the drain path ───────────────

    /** Minimal [OutboxRepositoryV2]: unbounded rows, one head per aggregate per claim, counts claims. */
    private class FakeRepoV2(initial: List<OutboxEntry>) : OutboxRepositoryV2 {
        val rows = initial.associateBy { it.eventId }.toMutableMap()
        var claims = 0
        val sentBatches = mutableListOf<List<UUID>>()
        val failed = mutableListOf<Pair<UUID, String>>()
        override suspend fun listProcessable(limit: Int): List<OutboxEntry> = claimProcessable(limit)
        override suspend fun claimProcessable(limit: Int, staleAfter: Duration): List<OutboxEntry> {
            claims++
            val heads = rows.values.filter {
                it.status == OutboxStatus.PENDING
            }.distinctBy { it.aggregateId }.take(limit)
            heads.forEach { rows[it.eventId] = it.copy(status = OutboxStatus.DISPATCHING) }
            return heads
        }
        override suspend fun markSent(eventId: UUID, sentAt: Instant) = markSentBatch(listOf(eventId), sentAt)
        override suspend fun markSentBatch(eventIds: Collection<UUID>, sentAt: Instant) {
            sentBatches += eventIds.toList()
            eventIds.forEach { rows[it] = rows.getValue(it).copy(status = OutboxStatus.SENT) }
        }
        override suspend fun markFailed(eventId: UUID, error: String, failedAt: Instant): OutboxStatus {
            failed += eventId to error
            return OutboxStatus.FAILED
        }
        override suspend fun oldestProcessableAge(now: Instant): Duration? = null
        override suspend fun purgeSent(olderThan: Duration, batch: Int, now: Instant): Int = 0
        override suspend fun purgeDead(olderThan: Duration, batch: Int, now: Instant): Int = 0
    }

    @Test
    fun `a v2 repository drains in one tick with one markSentBatch per claim and a recorded claim timer`() {
        val rows = (1..60).map { entry("v2.$it") }
        val repo = FakeRepoV2(rows)
        val reg = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk {
                every { isResolvable } returns true
                every { get() } returns reg
            }
        }
        val dispatcher = TestOutboxDispatcher(repo, FakePublisher(), service = "ledger", metrics = metrics)

        runBlocking { dispatcher.runBatch() }

        assertThat(
            repo.claims,
        ).describedAs("25 + 25 + 10 (short, but it dispatched) + 0 (confirms drained) in ONE tick").isEqualTo(4)
        assertThat(repo.sentBatches).hasSize(3)
        assertThat(repo.rows.values.map { it.status }).containsOnly(OutboxStatus.SENT)
        val timer = reg.find(DomainMetrics.OUTBOX_CLAIM).tag("service", "ledger").timer()
        assertThat(timer).isNotNull
        assertThat(timer!!.count()).isEqualTo(4)
        assertThat(
            reg.find("openbank.outbox.dispatched").tag("service", "ledger").counters().sumOf {
                it.count()
            },
        ).isEqualTo(60.0)
    }

    @Test
    fun `a v1 repository keeps today's one-batch-per-tick behaviour`() {
        val rows = (1..60).map { entry("v1.$it") }
        val repo = FakeRepo(rows)
        val dispatcher = TestOutboxDispatcher(repo, FakePublisher())

        runBlocking { dispatcher.runBatch() }

        assertThat(
            repo.requestedLimits,
        ).describedAs(
            "exactly one claim per tick on the v1 path",
        ).containsExactly(AbstractOutboxDispatcher.DEFAULT_BATCH_SIZE)
        assertThat(repo.sent).hasSize(AbstractOutboxDispatcher.DEFAULT_BATCH_SIZE)
    }

    /** Starts a tick whose publish waits for the broker, lets [whileWaiting] look, then delivers [answer]. */
    private fun dispatchWithBrokerAnswer(
        repo: OutboxRepository,
        answer: Result<Unit>,
        whileWaiting: () -> Unit,
    ): Unit = runBlocking {
        val broker = CompletableDeferred<Unit>()
        val publisher = object : OutboxEventPublisher {
            override suspend fun publish(entry: OutboxEntry) = broker.await()
        }
        val tick = async(start = CoroutineStart.UNDISPATCHED) { TestOutboxDispatcher(repo, publisher).runBatch() }
        yield()
        assertThat(tick.isCompleted).isFalse()
        whileWaiting()
        answer.fold({ broker.complete(Unit) }, { broker.completeExceptionally(it) })
        tick.await()
    }

    @Test
    fun `a row is acknowledged only after the broker has answered`() {
        val row = entry("payment.sent")
        val v1 = FakeRepo(listOf(row))
        dispatchWithBrokerAnswer(v1, Result.success(Unit)) { assertThat(v1.sent).isEmpty() }
        assertThat(v1.sent).containsExactly(row.eventId)

        val v2 = FakeRepoV2(listOf(row))
        dispatchWithBrokerAnswer(v2, Result.success(Unit)) { assertThat(v2.sentBatches).isEmpty() }
        assertThat(v2.sentBatches).containsExactly(listOf(row.eventId))
    }

    @Test
    fun `a broker that refuses after a wait leaves the row failed, never sent`() {
        val row = entry("payment.sent")
        val refused = Result.failure<Unit>(IllegalStateException("broker refused"))
        val v1 = FakeRepo(listOf(row))
        dispatchWithBrokerAnswer(v1, refused) { assertThat(v1.failed).isEmpty() }
        assertThat(v1.sent).isEmpty()
        assertThat(v1.failed).containsExactly(row.eventId to "broker refused")

        val v2 = FakeRepoV2(listOf(row))
        dispatchWithBrokerAnswer(v2, refused) { assertThat(v2.failed).isEmpty() }
        assertThat(v2.sentBatches).isEmpty()
        assertThat(v2.failed).containsExactly(row.eventId to "broker refused")
    }

    @Test
    fun `the drain budget is 80 percent of the poll interval`() {
        val dispatcher = TestOutboxDispatcher(FakeRepo(emptyList()), FakePublisher())
        assertThat(dispatcher.drainBudget()).isEqualTo(Duration.ofMillis(4_000))
    }
}
