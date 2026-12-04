// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.workflow

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.temporal.TemporalClientProducer
import com.openbank.libs.temporal.TemporalConfig
import com.openbank.liveness.domain.model.ControlMechanism
import com.openbank.liveness.domain.model.LivenessFinding
import com.openbank.liveness.domain.model.LivenessRunReport
import com.openbank.liveness.domain.model.RunOutcome
import com.openbank.liveness.domain.model.RunTrigger
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import jakarta.enterprise.inject.Instance
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The run-level contract the vacuous-green defect broke: a run whose signal queries fail must end
 * INCONCLUSIVE -- never CLEAN -- and must not advance the sentinel's own heartbeat. Driven through
 * the real workflow on Temporal's test environment, with the real [RecordRunOutcomeActivityImpl]
 * writing to a real meter registry, so the assertion is on the gauge the alerts read.
 */
class LivenessCheckWorkflowOutcomeTest {

    private class FakeCollect(private val failWatchdog: Boolean) : CollectSignalsActivity {
        val watchdogAttempts = AtomicInteger()
        override fun collectWatchdogHeartbeats(): Map<String, Double> {
            watchdogAttempts.incrementAndGet()
            if (failWatchdog) throw SignalQueryFailedException("q", IllegalStateException())
            return emptyMap()
        }
        override fun collectEventConsumerReport(): Map<String, Double> = emptyMap()
        override fun collectLineageAuditReport(): Map<String, Double> = emptyMap()
        override fun collectReconciliationDriftWindows(): Map<String, Double> = emptyMap()
    }

    private class NoFindings : DetectFindingsActivity {
        override fun detect(mechanism: ControlMechanism, signals: Map<String, Double>): List<LivenessFinding> =
            emptyList()
    }

    private class Unused : DiagnoseAndProposeActivity {
        override fun diagnose(finding: LivenessFinding, contextMetrics: Map<String, Double>) = finding
        override fun propose(finding: LivenessFinding) = finding
    }

    private fun recorder(registry: MeterRegistry): RecordRunOutcomeActivityImpl {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        return RecordRunOutcomeActivityImpl().also {
            it.metrics = DomainMetrics().apply { registryInstance = instance }
            it.registry = registry
            it.registerHeartbeat()
        }
    }

    private fun gauge(registry: MeterRegistry, name: String): Double = registry.find(name)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, RecordRunOutcomeActivityImpl.HEARTBEAT_WORKFLOW)
        .gauge()!!.value()

    private fun outcomeCount(registry: MeterRegistry, outcome: String): Double =
        registry.find(RecordRunOutcomeActivityImpl.RUN_OUTCOME)
            .tag(RecordRunOutcomeActivityImpl.OUTCOME_TAG, outcome).counter()!!.count()

    private fun run(collect: CollectSignalsActivity, registry: MeterRegistry): LivenessRunReport {
        val config = mockk<TemporalConfig>()
        every { config.namespace() } returns "UnitTest"
        val clientOptions = TemporalClientProducer(config, SimpleMeterRegistry()).workflowClientOptions()
        val env = TestWorkflowEnvironment.newInstance(
            TestEnvironmentOptions.newBuilder().setWorkflowClientOptions(clientOptions).build(),
        )
        try {
            val queue = "liveness-outcome-${UUID.randomUUID()}"
            val worker = env.newWorker(queue)
            worker.registerWorkflowImplementationTypes(LivenessCheckWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(collect, NoFindings(), Unused(), recorder(registry))
            env.start()
            return env.workflowClient
                .newWorkflowStub(
                    LivenessCheckWorkflow::class.java,
                    WorkflowOptions.newBuilder().setTaskQueue(queue).build(),
                )
                .runCheck(RunTrigger.SCHEDULED)
        } finally {
            env.close()
        }
    }

    @Test
    fun `a run whose watchdog queries fail is INCONCLUSIVE and records no sentinel success`() {
        val registry = SimpleMeterRegistry()
        val collect = FakeCollect(failWatchdog = true)

        val report = run(collect, registry)

        assertThat(report.outcome()).isEqualTo(RunOutcome.INCONCLUSIVE)
        assertThat(report.inconclusiveMechanisms).containsExactly(ControlMechanism.M3_WORKFLOW_WATCHDOG)
        assertThat(report.findingsDetected).isEmpty()
        // Retried, but bounded: a dead Prometheus must still let the run finish and report.
        assertThat(collect.watchdogAttempts.get()).isEqualTo(3)
        assertThat(gauge(registry, WorkflowLivenessMetrics.SUCCESS_RECORDED)).isEqualTo(0.0)
        assertThat(outcomeCount(registry, "inconclusive")).isEqualTo(1.0)
        assertThat(outcomeCount(registry, "clean")).isEqualTo(0.0)
    }

    @Test
    fun `a run that collected everything and found nothing is CLEAN and advances the heartbeat now`() {
        val registry = SimpleMeterRegistry()

        val report = run(FakeCollect(failWatchdog = false), registry)

        assertThat(report.outcome()).isEqualTo(RunOutcome.CLEAN)
        assertThat(report.inconclusiveMechanisms).isEmpty()
        assertThat(gauge(registry, WorkflowLivenessMetrics.SUCCESS_RECORDED)).isEqualTo(1.0)
        // Recency, not presence: the age gauge must read "just now".
        assertThat(gauge(registry, WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)).isBetween(0.0, 60.0)
        assertThat(outcomeCount(registry, "clean")).isEqualTo(1.0)
        assertThat(outcomeCount(registry, "inconclusive")).isEqualTo(0.0)
    }
}
