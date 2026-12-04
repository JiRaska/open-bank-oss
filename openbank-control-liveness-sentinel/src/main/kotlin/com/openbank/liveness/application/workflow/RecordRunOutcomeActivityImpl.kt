// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.workflow

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.liveness.domain.model.RunOutcome
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Owns the sentinel's own heartbeat (`liveness-sentinel-check`) and advances it only when a run
 * actually LOOKED.
 *
 * The heartbeat used to advance when the scheduler dispatched the workflow, i.e. before anything
 * was collected. A run whose every Prometheus query failed therefore still recorded a success, and
 * `LivenessSentinelHeartbeatAbsent` / `WorkflowLivenessStale` -- the only things watching the
 * watcher -- saw a healthy sentinel. An INCONCLUSIVE run now records nothing, so a sentinel that
 * cannot see goes stale exactly like any other dead control.
 */
@Startup
@ApplicationScoped
class RecordRunOutcomeActivityImpl : RecordRunOutcomeActivity {

    @Inject
    lateinit var metrics: DomainMetrics

    @Inject
    lateinit var registry: MeterRegistry

    private var liveness: WorkflowLivenessRecorder? = null
    private var outcomes: Map<RunOutcome, Counter> = emptyMap()

    private val log = Logger.getLogger(RecordRunOutcomeActivityImpl::class.java)

    @PostConstruct
    fun registerHeartbeat() {
        // Registered at boot so the series LivenessSentinelHeartbeatAbsent needs exists before the
        // first run. Daily cadence.
        liveness = metrics.registerWorkflowLiveness(HEARTBEAT_WORKFLOW, Duration.ofDays(1))
        // Every outcome pre-registered at 0, so an alert on increase(...{outcome="inconclusive"})
        // sees the FIRST inconclusive run rather than only the second.
        outcomes = RunOutcome.entries.associateWith { outcome ->
            Counter.builder(RUN_OUTCOME)
                .description("Completed control-liveness sentinel runs, by outcome")
                .tag(OUTCOME_TAG, outcome.name.lowercase())
                .register(registry)
        }
    }

    override fun recordOutcome(outcome: RunOutcome) {
        outcomes[outcome]?.increment()
        if (outcome.conclusive) {
            liveness?.recordSuccess()
        } else {
            log.warnf("Liveness check ended %s: not recording a sentinel success", outcome)
        }
    }

    companion object {
        const val HEARTBEAT_WORKFLOW = "liveness-sentinel-check"

        /** Exported as `openbank_sentinel_run_outcome_total{outcome=clean|findings|inconclusive}`. */
        const val RUN_OUTCOME = "openbank.sentinel.run.outcome"
        const val OUTCOME_TAG = "outcome"
    }
}
