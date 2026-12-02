// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.logging.Log
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/**
 * ADR-0383 D6: persist EXPIRED for PENDING payment proposals whose lifetime has passed.
 *
 * Without it EXPIRED existed only on read ([com.openbank.delegation.domain.model.PaymentProposal.effectiveStatus])
 * and on the next create by the same party, so a proposal nobody touched again never produced its
 * `PaymentProposalExpired` event or its `expired` funnel count: consumers of the lifecycle topic and
 * the funnel both under-reported exactly the proposals customers ignored.
 *
 * Bounded per tick ([batchParties] parties x [batchRowsPerParty] rows), one short transaction per
 * party, and safe on any number of replicas: each party is taken under a TRIED advisory lock (the
 * one a create holds) and rows are read `FOR UPDATE SKIP LOCKED`, so replicas divide the work and
 * nothing ever waits. Idempotent: only PENDING rows past expiry move, through the aggregate.
 *
 * `suspend fun` (rules.yaml: scheduled_methods): a plain @Scheduled method has no Vert.x context
 * and every reactive Panache call under it fails. Proven by PaymentProposalExpirySweepIT driving the
 * REAL scheduler, never by calling this method directly.
 */
@Startup
@ApplicationScoped
@Suppress("TooGenericExceptionCaught") // one party's failure must not stop the others, and is counted
class PaymentProposalExpirySweepJob(
    private val proposals: PaymentProposalRepository,
    private val clock: Clock,
    domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.expiry-batch-parties", defaultValue = "100")
    private val batchParties: Int,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.expiry-batch-rows-per-party", defaultValue = "50")
    private val batchRowsPerParty: Int,
) {
    private val liveness: WorkflowLivenessRecorder =
        domainMetrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)

    init {
        require(batchParties in 1..MAX_BATCH && batchRowsPerParty in 1..MAX_BATCH) {
            "proposal expiry batch sizes must be within 1..$MAX_BATCH"
        }
    }

    @Scheduled(
        cron = "{openbank.delegation.payment-proposals.expiry-cron}",
        identity = WORKFLOW,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        val now = OffsetDateTime.now(clock)
        val parties = try {
            proposals.findPartiesWithDueExpiry(now, batchParties)
        } catch (e: Exception) {
            Log.errorf(e, "payment-proposal.expiry.sweep FAILED to list due parties")
            liveness.recordRun(succeeded = 0, failedByReason = mapOf(REASON_QUERY to 1))
            return
        }
        var expired = 0
        var busy = 0
        var failed = 0
        for (party in parties) {
            try {
                val done = proposals.expireDueForParty(party, now, batchRowsPerParty)
                if (done == null) busy++ else expired += done.size
            } catch (e: Exception) {
                failed++
                // The exception class only: a message could carry row content.
                Log.errorf("payment-proposal.expiry.sweep party failed: %s", e.javaClass.name)
            }
        }
        liveness.recordRun(
            succeeded = expired,
            failedByReason = if (failed > 0) mapOf(REASON_PARTY to failed) else emptyMap(),
        )
        if (expired > 0 || busy > 0 || failed > 0) {
            Log.infof(
                "payment-proposal.expiry.sweep expired=%d busyParties=%d failedParties=%d",
                expired,
                busy,
                failed,
            )
        }
    }

    private companion object {
        const val WORKFLOW = "payment-proposal-expiry-sweep"
        const val REASON_QUERY = "due_query_failed"
        const val REASON_PARTY = "party_expiry_failed"
        const val MAX_BATCH = 1000
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}
