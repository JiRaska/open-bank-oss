// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.port.out

import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.liveness.domain.model.LivenessFinding
import java.time.Instant

/**
 * The outcome of one vector query. A failed query is its OWN value, never an empty map: an empty
 * vector is a legitimate answer ("no series match", i.e. nothing stale) and a failure is the
 * absence of any answer. Sharing one representation made a sentinel that could not reach
 * Prometheus report every run as clean -- the control that exists to find dead controls was
 * itself dead and reading as healthy.
 */
sealed interface VectorQueryResult {
    data class Ok(val values: Map<String, Double>) : VectorQueryResult

    data class Failed(val promql: String, val cause: Throwable) : VectorQueryResult
}

/** Every series the sentinel queries. One list, so the failure counter can be pre-registered at 0. */
object SignalSeries {
    const val EVENT_CONSUMER_PRODUCER_ONLY = "openbank_event_consumer_liveness_producer_only"
    const val LINEAGE_UNVERIFIED_EDGE = "openbank_lineage_audit_unverified_edge"
    const val RECONCILIATION_DRIFT_RUNS = "openbank_reconciliation_consecutive_drift_runs"

    val ALL: List<String> = listOf(
        WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SERIES,
        WorkflowLivenessMetrics.EXPECTED_INTERVAL_SERIES,
        WorkflowLivenessMetrics.SUCCESS_RECORDED_SERIES,
        EVENT_CONSUMER_PRODUCER_ONLY,
        LINEAGE_UNVERIFIED_EDGE,
        RECONCILIATION_DRIFT_RUNS,
    )
}

interface PrometheusQueryPort {
    suspend fun queryInstant(promql: String): Double?
    suspend fun queryVector(promql: String): VectorQueryResult
    suspend fun queryRange(promql: String, start: Instant, end: Instant, step: String): List<Pair<Instant, Double>>
}

/** Reads rules.yaml advisory allowlists (ADR-0160 mechanisms 1/2) so a known, tracked exception
 * is not re-reported as a new regression. */
interface GovernanceReadPort {
    suspend fun eventConsumerAllowlist(): Set<String>
    suspend fun lineageAllowlist(): Set<String>
}

interface LlmDiagnosisPort {
    suspend fun diagnose(finding: LivenessFinding, contextMetrics: Map<String, Double>): String
    suspend fun proposeFixDiff(finding: LivenessFinding, diagnosis: String): String?
}

interface GitHubProposalPort {
    suspend fun openProposalPr(finding: LivenessFinding, fixDiff: String): String
    suspend fun openTicket(finding: LivenessFinding, diagnosis: String): String
}

interface FindingRepository {
    suspend fun save(finding: LivenessFinding): LivenessFinding
    suspend fun findActive(): List<LivenessFinding>
    suspend fun findById(id: String): LivenessFinding?
    suspend fun update(finding: LivenessFinding): LivenessFinding
}
