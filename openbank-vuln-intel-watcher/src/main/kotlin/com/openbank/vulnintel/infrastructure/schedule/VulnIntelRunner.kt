// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.schedule

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.domain.VulnIntelRunResult
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.quarkus.vertx.ConsumeEvent
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jboss.logging.Logger
import java.time.Duration

/**
 * The daily sweep (charter `schedule.daily: 06:00 UTC`; the cron is set in the gitops Deployment).
 *
 * `suspend fun` on purpose: a plain `@Scheduled` method carries no Vert.x context and the reactive
 * state store would abort silently (rules.yaml scheduled_methods). `@Startup` so the liveness gauge
 * exists from boot.
 *
 * Liveness (ADR-0237) is recorded ONLY for a run that saw a non-empty inventory and, when it had
 * candidates, read at least one advisory. A BLIND run (Prometheus down, trivy-operator absent,
 * broker refusing everything) is counted `outcome="blind"` and earns nothing: a blind watcher must
 * not be indistinguishable from a quiet one.
 */
@Startup
@ApplicationScoped
class VulnIntelRunner {
    @Inject
    lateinit var service: VulnIntelRunService

    @Inject
    lateinit var domainMetrics: DomainMetrics

    @Inject
    lateinit var registry: MeterRegistry

    private val log = Logger.getLogger(VulnIntelRunner::class.java)
    private val mutex = Mutex()
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun registerLiveness() {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)
    }

    @Scheduled(
        cron = "{openbank.vuln-intel-watcher.check-cron}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun scheduled() {
        runOnce("scheduled")
    }

    suspend fun runOnce(trigger: String): VulnIntelRunResult = mutex.withLock {
        val r = service.run()
        record(r)
        log.infof(
            "vuln-intel run (%s): series=%d candidates=%d fetched=%d unverified=%d relevant=%d filed=%d " +
                "commented=%d deferred=%d tokens=%d skipped=%s blind=%s",
            trigger, r.inventorySeries, r.candidates, r.advisoriesFetched, r.advisoriesUnverified, r.relevant,
            r.issuesFiled, r.issuesCommented, r.deferred, r.tokensUsed, r.skippedReason ?: "-", r.blindReason ?: "-",
        )
        r
    }

    @Suppress("UNUSED_PARAMETER")
    @ConsumeEvent("llm-gateway.kill")
    fun onKill(event: String) {
        service.killed = true
        log.warn("kill switch received — vuln-intel-watcher will not run until restarted")
    }

    private fun record(r: VulnIntelRunResult) {
        val outcome = when {
            r.skippedReason != null -> "skipped"
            r.livenessEarned -> "success"
            else -> "blind"
        }
        registry.counter("openbank_vuln_intel_runs_total", "outcome", outcome).increment()
        registry.counter("openbank_vuln_intel_advisories_total", "outcome", "fetched")
            .increment(r.advisoriesFetched.toDouble())
        registry.counter("openbank_vuln_intel_advisories_total", "outcome", "unverified")
            .increment(r.advisoriesUnverified.toDouble())
        registry.counter("openbank_vuln_intel_relevant_total").increment(r.relevant.toDouble())
        registry.counter("openbank_vuln_intel_issues_total", "action", "filed").increment(r.issuesFiled.toDouble())
        registry.counter("openbank_vuln_intel_issues_total", "action", "commented")
            .increment(r.issuesCommented.toDouble())
        registry.counter("openbank_vuln_intel_findings_deferred_total").increment(r.deferred.toDouble())
        registry.counter("openbank_vuln_intel_llm_tokens_total").increment(r.tokensUsed.toDouble())
        // Skipped runs observed nothing and record nothing. A blind run is DEGRADED (never healthy);
        // only a run that saw the inventory is Succeeded / NothingToDo, which marks liveness.
        val workflowOutcome = when {
            r.skippedReason != null -> null
            !r.livenessEarned -> WorkflowOutcome.Degraded
            r.candidates == 0 -> WorkflowOutcome.NothingToDo
            else -> WorkflowOutcome.Succeeded(r.advisoriesFetched)
        }
        workflowOutcome?.let { liveness?.recordRun(it) }
    }

    companion object {
        const val WORKFLOW = "vuln-intel-watch"
        val EXPECTED_INTERVAL: Duration = Duration.ofDays(1)
    }
}
