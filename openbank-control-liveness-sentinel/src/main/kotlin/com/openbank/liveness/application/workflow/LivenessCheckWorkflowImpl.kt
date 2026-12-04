// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.workflow

import com.openbank.liveness.domain.model.ControlMechanism
import com.openbank.liveness.domain.model.FindingSeverity
import com.openbank.liveness.domain.model.FindingStatus
import com.openbank.liveness.domain.model.LivenessFinding
import com.openbank.liveness.domain.model.LivenessRunReport
import com.openbank.liveness.domain.model.RunTrigger
import io.temporal.activity.ActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.workflow.Workflow
import org.slf4j.Logger
import java.time.Duration

@Suppress("MagicNumber")
class LivenessCheckWorkflowImpl : LivenessCheckWorkflow {

    private val collectOptions = ActivityOptions.newBuilder()
        .setStartToCloseTimeout(Duration.ofMinutes(5))
        .build()

    private val diagnoseOptions = ActivityOptions.newBuilder()
        .setStartToCloseTimeout(Duration.ofMinutes(10))
        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
        .build()

    // Bounded retries: a failed query is retried a few times, then the mechanism is INCONCLUSIVE.
    // The default (unbounded) policy would retry a dead Prometheus forever and the run would never
    // report at all.
    private val signalOptions = ActivityOptions.newBuilder()
        .setStartToCloseTimeout(Duration.ofMinutes(5))
        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
        .build()

    private val collect = Workflow.newActivityStub(CollectSignalsActivity::class.java, signalOptions)
    private val outcomeRecorder = Workflow.newActivityStub(RecordRunOutcomeActivity::class.java, signalOptions)
    private val log: Logger = Workflow.getLogger(LivenessCheckWorkflowImpl::class.java)
    private val detect = Workflow.newActivityStub(DetectFindingsActivity::class.java, collectOptions)
    private val diagnosePropose = Workflow.newActivityStub(DiagnoseAndProposeActivity::class.java, diagnoseOptions)

    override fun runCheck(trigger: RunTrigger): LivenessRunReport {
        val runId = Workflow.randomUUID().toString()
        val startedAt = java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis())

        val allFindings = mutableListOf<LivenessFinding>()
        val inconclusive = mutableListOf<ControlMechanism>()
        fun check(mechanism: ControlMechanism, signals: () -> Map<String, Double>) {
            val collected = try {
                signals()
            } catch (failure: ActivityFailure) {
                log.warn("Signals for {} could not be collected; mechanism is INCONCLUSIVE", mechanism, failure)
                inconclusive += mechanism
                return
            }
            allFindings += detect.detect(mechanism, collected)
        }
        check(ControlMechanism.M3_WORKFLOW_WATCHDOG) { collect.collectWatchdogHeartbeats() }
        check(ControlMechanism.M1_EVENT_CONSUMER_LIVENESS) { collect.collectEventConsumerReport() }
        check(ControlMechanism.M2_LINEAGE_VS_CODE) { collect.collectLineageAuditReport() }
        check(ControlMechanism.M4_RECONCILIATION_DRIFT_SLA) { collect.collectReconciliationDriftWindows() }

        val diagnosed = allFindings.map { finding ->
            val withDiagnosis = diagnosePropose.diagnose(finding, emptyMap())
            if (withDiagnosis.severity == FindingSeverity.CRITICAL) {
                diagnosePropose.propose(withDiagnosis)
            } else {
                withDiagnosis
            }
        }

        val completedAt = java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis())

        val report = LivenessRunReport(
            runId = runId,
            startedAt = startedAt,
            completedAt = completedAt,
            findingsDetected = diagnosed,
            findingsProposed = diagnosed.count { it.status == FindingStatus.PROPOSED },
            tokensUsed = 0,
            trigger = trigger,
            inconclusiveMechanisms = inconclusive,
        )
        // Versioned so a run whose history predates this activity replays deterministically
        // (pre-deploy histories never scheduled it). Accepted risk: during a rolling deploy an OLD
        // worker can pick up a NEW-version run and fail to find the activity; Temporal retries the
        // task until a new worker takes it, so the cost is a delayed heartbeat, not a wrong one.
        if (Workflow.getVersion(RECORD_OUTCOME_CHANGE, Workflow.DEFAULT_VERSION, 1) == 1) {
            outcomeRecorder.recordOutcome(report.outcome())
        }
        return report
    }

    private companion object {
        const val RECORD_OUTCOME_CHANGE = "record-run-outcome"
    }
}
