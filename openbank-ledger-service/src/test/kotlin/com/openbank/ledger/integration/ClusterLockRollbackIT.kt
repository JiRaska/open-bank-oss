// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.FxRevaluationResult
import com.openbank.ledger.application.port.`in`.FxRevaluationUseCase
import com.openbank.ledger.application.port.`in`.RevalueFxCommand
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.domain.model.TieOutRunRecord
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.testing.containers.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A job that fails after a write under the cluster lock must leave no committed write behind.
 * Driven through the real cron: a direct call would supply the Vert.x context the scheduler does not.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(ClusterLockRollbackIT.FailingFxProfile::class)
class ClusterLockRollbackIT {

    class FailingFxProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.ledger.fx-revaluation.cron" to "*/2 * * * * ?",
            "openbank.ledger.tieout.cron" to "0 0 5 29 2 ?",
            "openbank.ledger.accounting-day.cron" to "0 0 5 29 2 ?",
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(FailAfterWriteUseCase::class.java)
    }

    /** Persists a row through a real repository (a nested transaction), then fails while [failing] is set. */
    @Alternative
    @ApplicationScoped
    class FailAfterWriteUseCase(private val runs: TieOutRunRepository) : FxRevaluationUseCase {
        override suspend fun revalue(command: RevalueFxCommand): FxRevaluationResult {
            runs.save(
                TieOutRunRecord(
                    id = Ids.newId(),
                    asOf = LocalDate.parse(MARKER_DATE),
                    runAt = Instant.now(),
                    status = TieOutRunStatus.OK,
                    accountsChecked = 1,
                    breaks = 0,
                    errors = 0,
                ),
            )
            writes.incrementAndGet()
            check(!failing.get()) { "failure after the write" }
            return FxRevaluationResult(command.date, posted = false, journalId = null, movements = emptyMap())
        }

        companion object {
            val failing = AtomicBoolean(true)
            val writes = AtomicInteger(0)
        }
    }

    @Inject
    lateinit var runs: TieOutRunRepository

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `a job that fails after a write commits nothing and records no success`() {
        // Ticks never overlap (SKIP), so a second write means the first tick's transaction has ended.
        assertThat(await { FailAfterWriteUseCase.writes.get() >= 2 }).describedAs("two failing ticks ran").isTrue()
        assertThat(markerRow()).describedAs("row committed by a failed tick").isNull()
        assertThat(successRecorded()).isEqualTo(0.0)

        // Positive control: the same path commits and records success once nothing fails.
        FailAfterWriteUseCase.failing.set(false)
        assertThat(await { markerRow() != null && successRecorded() == 1.0 }).isTrue()
    }

    private fun markerRow(): TieOutRunRecord? = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { runs.findLatestFor(LocalDate.parse(MARKER_DATE)) }
    }

    private fun successRecorded(): Double? = registry
        .find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "ledger-fx-revaluation")
        .gauge()
        ?.value()

    private fun await(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + BUDGET_NANOS
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        return ready()
    }

    private companion object {
        const val MARKER_DATE = "2001-01-01"
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_INTERVAL_MILLIS = 100L
    }
}
