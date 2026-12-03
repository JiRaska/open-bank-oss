// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.scheduler

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.statement.application.usecase.UnbackedCheckResult
import com.openbank.statement.application.usecase.UnbackedPostingCheck
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Daily sweep for postings that reached a customer pocket with no customer-facing transaction
 * (#17802). Exposes, per pocket currency, the count found by the LAST completed sweep:
 *  - `openbank_statement_unbacked_postings{currency}` (gauge; held between sweeps, reset on the next)
 *  - `openbank_statement_unbacked_check_pocket_errors` (gauge; pockets whose reads failed last sweep;
 *    absent until the first sweep after a start)
 *
 * Gauges, not counters: the condition is a standing state of the data ("these postings exist"), and
 * a counter over a window would forget an orphan that is still there. Per-pocket detail (account,
 * journal, transaction) goes to the WARN log only - an account id is not a metric label.
 *
 * `suspend fun`, never `runBlocking`: a plain `@Scheduled` method carries no Vert.x context.
 */
@ApplicationScoped
class UnbackedPostingCheckScheduler(
    private val check: UnbackedPostingCheck,
    private val registry: MeterRegistry,
    private val domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.statement.unbacked-posting-check.enabled", defaultValue = "true")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.statement.unbacked-posting-check.lookback-days", defaultValue = "35")
    private val lookbackDays: Long,
) {
    private val byCurrency = ConcurrentHashMap<String, AtomicLong>()
    private val pocketErrors = AtomicLong(0)
    private val errorsGaugeRegistered = AtomicBoolean(false)
    private var liveness: WorkflowLivenessRecorder? = null
    internal var clock: Clock = Clock.system(BANK_ZONE)

    @Suppress("UNUSED_PARAMETER")
    fun onStart(@Observes event: StartupEvent) {
        if (enabled) liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        cron = "{openbank.statement.unbacked-posting-check.cron}",
        timeZone = "Europe/Prague",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        if (!enabled) return
        val today = LocalDate.now(clock)
        // Postings stop GRACE_DAYS short of yesterday, transactions run to today: a transaction that
        // completes a day or two after its journal posted is not reported as missing.
        val result = check.run(
            from = today.minusDays(lookbackDays),
            to = today.minusDays(1 + GRACE_DAYS),
            transactionsTo = today,
        ).awaitSuspending()
        publish(result)
        if (isCompleteRun(result)) liveness?.recordSuccess()
    }

    /**
     * A sweep is a success only if it read at least one pocket and every pocket it tried was read.
     * Recording success for an all-unreadable or empty sweep would let the liveness alert stay quiet
     * while the control checks nothing (the zero-output class of #17811).
     */
    internal fun isCompleteRun(result: UnbackedCheckResult): Boolean =
        result.pocketsChecked > 0 && result.pocketErrors == 0

    internal fun publish(result: UnbackedCheckResult) {
        val counts = result.unbacked.groupingBy { currencyLabel(it.currency) }.eachCount()
        // Every currency seen this sweep, plus every one published before, so a gauge returns to 0
        // when its orphans are resolved instead of holding a stale count. Labels are ISO-shaped
        // codes or "invalid", so a malformed upstream value cannot mint unbounded series.
        (result.currencies.map(::currencyLabel) + byCurrency.keys + counts.keys).toSet().forEach { ccy ->
            gaugeFor(ccy).set((counts[ccy] ?: 0).toLong())
        }
        pocketErrors.set(result.pocketErrors.toLong())
        registerErrorsGaugeOnce()
    }

    /**
     * Registered by the first completed sweep, NOT at boot: a gauge born at boot reads 0 on a restarted
     * pod, which the alert would take as "no unreadable pockets" and so mask the previous pod's 1. Until a
     * sweep has run the series is absent, and the alert's last_over_time carries the old value across.
     */
    private fun registerErrorsGaugeOnce() {
        if (errorsGaugeRegistered.compareAndSet(false, true)) {
            Gauge.builder(ERRORS_METRIC, pocketErrors) { it.get().toDouble() }.register(registry)
        }
    }

    private fun gaugeFor(currency: String): AtomicLong = byCurrency.computeIfAbsent(currencyLabel(currency)) { ccy ->
        AtomicLong(0).also { holder ->
            Gauge.builder(UNBACKED_METRIC, holder) { it.get().toDouble() }.tag("currency", ccy).register(registry)
        }
    }

    private companion object {
        const val UNBACKED_METRIC = "openbank_statement_unbacked_postings"
        const val ERRORS_METRIC = "openbank_statement_unbacked_check_pocket_errors"
        const val WORKFLOW_NAME = "statement-unbacked-posting-check"
        val EXPECTED_INTERVAL: Duration = Duration.ofDays(1)
        val BANK_ZONE: ZoneId = ZoneId.of("Europe/Prague")
        const val GRACE_DAYS = 2L
        const val INVALID_CURRENCY = "invalid"

        /** The metric label: a canonical ISO 4217 code (libs-domain validator), else "invalid" (bounded). */
        fun currencyLabel(currency: String): String =
            if (CurrencyCode.isCanonical(currency)) currency else INVALID_CURRENCY
    }
}
