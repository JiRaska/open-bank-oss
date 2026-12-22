// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.elevation

import com.openbank.libs.observability.DomainMetrics
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration

internal enum class AdminElevationVerificationOutcome { HEALTHY, INTEGRITY_FAILURE, UNAVAILABLE }

/** Continuously checks the complete local chain against audit-service's durable external watermark. */
@ApplicationScoped
internal class AdminElevationAnchorVerifier(
    private val store: PostgresAdminElevationStore,
    private val evidence: AdminElevationAnchorEvidenceMetrics,
    domainMetrics: DomainMetrics,
) {
    private val liveness = domainMetrics.registerWorkflowLiveness(
        "legal-admin-elevation-anchor-verifier",
        Duration.ofMinutes(VERIFIER_INTERVAL_MINUTES),
    )

    @Scheduled(
        identity = "legal-admin-elevation-anchor-verifier",
        every = "\${legal.admin-elevation.verifier.every:5m}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun scheduled() {
        verify()
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun verify(): AdminElevationVerificationOutcome {
        var lag = UNKNOWN_LAG
        val outcome = try {
            val inspection = store.inspectAnchor()
            lag = inspection.externalSeq?.let { inspection.localSeq - it } ?: UNKNOWN_LAG
            if (inspection.brokenAt == null) {
                AdminElevationVerificationOutcome.HEALTHY
            } else {
                AdminElevationVerificationOutcome.INTEGRITY_FAILURE
            }
        } catch (_: Exception) {
            AdminElevationVerificationOutcome.UNAVAILABLE
        }
        evidence.verification(outcome, lag)
        if (outcome == AdminElevationVerificationOutcome.HEALTHY) liveness.recordSuccess()
        return outcome
    }

    private companion object {
        const val UNKNOWN_LAG = -1L
        const val VERIFIER_INTERVAL_MINUTES = 5L
    }
}
