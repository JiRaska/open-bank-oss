// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.workflow

import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.liveness.application.port.out.PrometheusQueryPort
import com.openbank.liveness.application.port.out.SignalSeries
import com.openbank.liveness.application.port.out.VectorQueryResult
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jboss.logging.Logger

@ApplicationScoped
open class CollectSignalsActivityImpl(private val prometheusQuery: PrometheusQueryPort) : CollectSignalsActivity {

    private val log = Logger.getLogger(CollectSignalsActivityImpl::class.java)

    // ADR-0160 mechanism 3: one WorkflowLivenessWatchdog gauge per opted-in @Scheduled job,
    // labelled by job name, plus a companion gauge publishing that job's own declared expected
    // interval (also labelled by job name). Joined here into a single "<job>|<intervalSeconds>"
    // composite key -> ageSeconds map, so DetectFindingsActivityImpl never has to guess an
    // interval or make a second Prometheus round-trip of its own. A job with an age gauge but no
    // matching interval gauge is dropped rather than guessed at.
    //
    // The key carries a third field, the has-ever-succeeded flag, because the age gauge is seeded
    // at registration (ADR-0237): on a fresh pod "has never succeeded" and "succeeded a second ago"
    // are the same small age, and the flag is the only thing that separates them. It changes no
    // verdict — a job that never ran crosses its threshold once its grace elapses, exactly like one
    // that stopped — only what the finding says, which is this agent's whole job. A job whose flag
    // is missing (an older pod still emitting two gauges) is treated as having succeeded, so a
    // rolling upgrade cannot manufacture never-succeeded findings.
    override fun collectWatchdogHeartbeats(): Map<String, Double> = runOnVertxContext {
        log.debug("Collecting WorkflowLivenessWatchdog heartbeat gauges")
        // Series names come from WorkflowLivenessMetrics — the same constants DomainMetrics
        // registers the gauges under. They used to be literals here, and they were WRONG: this
        // queried `openbank_workflow_liveness_*` while the producer emits `openbank_workflow_*`,
        // so both queries returned an empty vector and mechanism 3 reported "no stale heartbeats"
        // unconditionally — the exact vacuous-green shape the mechanism exists to catch.
        val ages = vector(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SERIES)
        val intervals = vector(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SERIES)
        val succeeded = vector(WorkflowLivenessMetrics.SUCCESS_RECORDED_SERIES)
        ages.mapNotNull { (job, age) ->
            val interval = intervals[job] ?: return@mapNotNull null
            val everSucceeded = succeeded[job] ?: 1.0
            "$job|$interval|$everSucceeded" to age
        }.toMap()
    }

    // ADR-0160 mechanism 1: check-event-consumer-liveness.sh publishes a gauge per producer-only
    // topic found in the fleet's mp.messaging declarations (1 = producer with zero consumers).
    override fun collectEventConsumerReport(): Map<String, Double> = runOnVertxContext {
        log.debug("Collecting event-consumer-liveness report")
        vector(SignalSeries.EVENT_CONSUMER_PRODUCER_ONLY)
    }

    // ADR-0160 mechanism 2: the lineage-vs-code audit publishes a gauge per governance.yaml
    // lineage edge it could not verify against code (1 = unverified edge).
    override fun collectLineageAuditReport(): Map<String, Double> = runOnVertxContext {
        log.debug("Collecting lineage-vs-code audit report")
        vector(SignalSeries.LINEAGE_UNVERIFIED_EDGE)
    }

    // ADR-0160 mechanism 4: consecutive drift-window counter per reconciliation control.
    override fun collectReconciliationDriftWindows(): Map<String, Double> = runOnVertxContext {
        log.debug("Collecting reconciliation drift-SLA windows")
        vector(SignalSeries.RECONCILIATION_DRIFT_RUNS)
    }

    // A failed query THROWS out of the activity rather than becoming an empty signal map. The
    // workflow turns that failure into an INCONCLUSIVE mechanism; an empty map would read as "no
    // stale controls", the exact vacuous green this agent exists to catch in other services.
    private suspend fun vector(promql: String): Map<String, Double> =
        when (val result = prometheusQuery.queryVector(promql)) {
            is VectorQueryResult.Ok -> result.values
            is VectorQueryResult.Failed -> throw SignalQueryFailedException(promql, result.cause)
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    protected open fun <T> runOnVertxContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}

/** A signal query that produced no answer. Never caught inside the activity: see [vector]. */
class SignalQueryFailedException(promql: String, cause: Throwable) :
    RuntimeException("Prometheus query '$promql' failed: ${cause.javaClass.name}", cause)
