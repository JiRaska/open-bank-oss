// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.approval

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the shipped operator reconciliation query
 * (`db/reconciliation/approval-claims-without-status-change.sql`, read-only over the payments
 * schema) on a schedule and publishes what it finds as the
 * `openbank.domestic.approval.unreconciled.claims` gauge, with workflow liveness for the run
 * itself. Each row is a consumed four-eyes claim with no status change behind it: a crash between
 * the two transactions, or a handler refusal, spent the approval without an effect.
 *
 * Same build-time gate as [ApprovalRetention]: the bean exists only in the `postgres`
 * approval-store variant; the default (Redis) image does not carry it.
 *
 * MUST stay a `suspend fun`: a plain `@Scheduled` method carries no Vert.x context, so reactive
 * Panache throws `HR000068` and the job silently does nothing (#2148, #2187).
 * `ApprovalReconciliationSchedulerIT` drives the real cron for that reason.
 *
 * `openbank.domestic.approval-reconciliation.enabled` switches it off. When disabled, neither the
 * findings gauge nor liveness is registered at all: an absent heartbeat is the honest signal for a
 * job that is not meant to run, and a gauge frozen at 0 would report "nothing unreconciled" that
 * nothing checks (the `OperatorApprovalPurgeScheduler` shape, KQ-20).
 */
@ApplicationScoped
@Startup
@IfBuildProperty(name = "openbank.approval.store", stringValue = "postgres", enableIfMissing = false)
class ApprovalClaimReconciliation(
    metrics: DomainMetrics,
    meterRegistry: MeterRegistry,
    @ConfigProperty(name = ENABLED_KEY, defaultValue = "true")
    private val enabled: Boolean,
) {

    private val log: Logger = Logger.getLogger(ApprovalClaimReconciliation::class.java)

    private val findings = AtomicInteger(0)

    private val liveness: WorkflowLivenessRecorder?

    init {
        if (enabled) {
            Gauge.builder(FINDINGS_GAUGE, findings) { it.get().toDouble() }
                .description("Consumed four-eyes approval claims with no status change behind them")
                .strongReference(true)
                .register(meterRegistry)
            liveness = metrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
        } else {
            log.warnf("domestic-payment approval-claim reconciliation is DISABLED (%s=false)", ENABLED_KEY)
            liveness = null
        }
    }

    @Scheduled(
        cron = "\${openbank.domestic.approval-reconciliation.cron:0 */5 * * * ?}",
        identity = WORKFLOW_NAME,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun reconcile() {
        if (!enabled) return
        // Loaded per tick on purpose: a packaging fault must fail the RUN (visible as liveness
        // going stale), never the bean's construction, which would take every injection point
        // down with it (KQ-14).
        val sql = checkNotNull(javaClass.getResource(RECONCILIATION_QUERY)) {
            "classpath resource $RECONCILIATION_QUERY is missing from the build"
        }.readText()
        val unreconciled = Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Array<Any?>>(sql).resultList
            }
        }.awaitSuspending()
        findings.set(unreconciled.size)
        liveness?.recordSuccess()
    }

    private companion object {
        const val WORKFLOW_NAME = "domestic-approval-reconciliation"
        const val FINDINGS_GAUGE = "openbank.domestic.approval.unreconciled.claims"
        const val ENABLED_KEY = "openbank.domestic.approval-reconciliation.enabled"
        const val RECONCILIATION_QUERY = "/db/reconciliation/approval-claims-without-status-change.sql"

        // Matches the default cron. An operator who widens the cron widens this with it.
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
