// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.domain.error.RateLimitExceeded
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.productcatalog.domain.catalog.ProductRevision
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The per-replica capacity cap of the repricing backtest: two permits, refused beyond, returned on failure. */
class RevisionBacktestServiceTest {

    private val offeringId = UUID.randomUUID()
    private val ir = ProductIrParser.parse(
        checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
            .readBytes()
            .toString(Charsets.UTF_8),
    )
    private val catalog = mockk<GenericCatalogService>().also { c ->
        val revision = mockk<ProductRevision>(relaxed = true)
        every { revision.offeringId } returns offeringId
        coEvery { c.findRevision(any()) } returns revision
        coEvery { c.findPublished(offeringId, any()) } returns revision
        every { c.parseBehaviour(any()) } returns ir
    }
    private val clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC)
    private val service = RevisionBacktestService(catalog, clock, FinanceProductArithmetic, ReplayPermits())

    private val command = BacktestCommand(
        offeringId = offeringId,
        revisionId = UUID.randomUUID(),
        baselineRevisionId = null,
        from = LocalDate.parse("2026-01-01"),
        to = LocalDate.parse("2026-01-31"),
        materialityThreshold = null,
        portfolioJson = """{"zone":"UTC","accounts":[{"id":"a1",""" +
            """"state":{"currency":"EUR","balance":"10.00","openedOn":"2026-01-01"},"steps":[]}]}""",
    )

    @Test
    fun `a third concurrent backtest is refused while two hold the permits, and admitted once one frees`(): Unit =
        runBlocking {
            val entered = CountDownLatch(RevisionBacktestService.MAX_CONCURRENT)
            val release = CountDownLatch(1)
            service.engine = RevisionBacktestService.Engine { _, _, _, _, _ ->
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "test latch never released" }
                "held"
            }
            val held = List(RevisionBacktestService.MAX_CONCURRENT) {
                async(Dispatchers.Default) { service.backtest(command) }
            }
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue()
            assertThat(service.availablePermits).isZero()

            assertThatThrownBy { runBlocking { service.backtest(command) } }
                .isInstanceOf(BacktestBusyException::class.java)

            release.countDown()
            assertThat(withTimeout(30_000) { held.map { it.await() } }).containsOnly("held")
            assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
        }

    @Test
    fun `a backtest that fails gives its permit back`(): Unit = runBlocking {
        service.engine = RevisionBacktestService.Engine { _, _, _, _, _ -> error("replay defect") }
        repeat(RevisionBacktestService.MAX_CONCURRENT + 1) {
            assertThatThrownBy { runBlocking { service.backtest(command) } }.hasMessage("replay defect")
        }
        assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)

        // A malformed portfolio fails inside the permit too, and still returns it.
        assertThatThrownBy { runBlocking { service.backtest(command.copy(portfolioJson = "{")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)

        val done = CompletableDeferred<String>()
        service.engine = RevisionBacktestService.Engine { _, _, _, _, _ -> "ok".also { done.complete(it) } }
        assertThat(service.backtest(command)).isEqualTo("ok")
        assertThat(done.isCompleted).isTrue()
    }

    private val explainCommand = ExplainCommand(
        offeringId = offeringId,
        revisionId = UUID.randomUUID(),
        accountId = "a1",
        from = command.from,
        to = command.to,
        portfolioJson = command.portfolioJson,
    )

    @Test
    fun `explain shares the cap - a third concurrent replay is refused and admitted once a permit frees`(): Unit =
        runBlocking {
            val entered = CountDownLatch(RevisionBacktestService.MAX_CONCURRENT)
            val release = CountDownLatch(1)
            service.explainEngine = RevisionBacktestService.ExplainEngine { _, _, _, _ ->
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "test latch never released" }
            }
            val held = List(RevisionBacktestService.MAX_CONCURRENT) {
                async(Dispatchers.Default) { service.explain(explainCommand) }
            }
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue()
            assertThat(service.availablePermits).isZero()
            // Explain and backtest draw on the same permits: neither gets in.
            assertThatThrownBy { runBlocking { service.explain(explainCommand) } }
                .isInstanceOf(BacktestBusyException::class.java)
            assertThatThrownBy { runBlocking { service.backtest(command) } }
                .isInstanceOf(BacktestBusyException::class.java)

            release.countDown()
            withTimeout(30_000) { held.forEach { it.await() } }
            assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
        }

    @Test
    fun `an explain whose replay fails gives its permit back`(): Unit = runBlocking {
        service.explainEngine = RevisionBacktestService.ExplainEngine { _, _, _, _ -> error("replay defect") }
        repeat(RevisionBacktestService.MAX_CONCURRENT + 1) {
            assertThatThrownBy { runBlocking { service.explain(explainCommand) } }.hasMessage("replay defect")
        }
        assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
        // An unknown account is refused inside the permit, and still returns it.
        assertThatThrownBy { runBlocking { service.explain(explainCommand.copy(accountId = "nope")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(service.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
    }

    @Test
    fun `capacity exhaustion is the shared rate-limited domain error with a five-second Retry-After`() {
        val e = BacktestBusyException()
        assertThat(e).isInstanceOf(RateLimitExceeded::class.java)
        assertThat(e.isConsistent).isTrue()
        assertThat(e.retryAfter).isEqualTo(Duration.ofSeconds(5))
        assertThat(e.legacyError).isEqualTo("TOO_MANY_REQUESTS")
    }
}
