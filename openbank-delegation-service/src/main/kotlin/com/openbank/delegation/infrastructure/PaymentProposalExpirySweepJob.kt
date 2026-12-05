// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.ExpireOneOutcome
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.logging.Log
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * ADR-0383 D6: persist EXPIRED for PENDING payment proposals whose lifetime has passed.
 *
 * Without it EXPIRED existed only on read ([com.openbank.delegation.domain.model.PaymentProposal.effectiveStatus])
 * and on the next create by the same party, so a proposal nobody touched again never produced its
 * `PaymentProposalExpired` event or its `expired` funnel count: consumers of the lifecycle topic and
 * the funnel both under-reported exactly the proposals customers ignored.
 *
 * Bounded per tick ([batchParties] parties x [batchRowsPerParty] rows), ONE short transaction per
 * row, and safe on any number of replicas: each row is taken under the party's TRIED advisory lock
 * (the one a create holds) and read `FOR UPDATE SKIP LOCKED`, so replicas divide the work and
 * nothing ever waits. Idempotent: only PENDING rows past expiry move, through the aggregate.
 *
 * Poison isolation: a row that fails (a malformed legacy row, a guard trigger) rolls back alone,
 * the party's other rows still expire, and the row is PARKED in [parked] for [PARK_TTL] so it can
 * neither be retried every minute nor keep its party at the head of every batch. Parking is
 * per pod and bounded ([MAX_PARKED]); the gauge `openbank.delegation.payment_proposal.expiry.parked`
 * makes a row that keeps failing visible (alert `DelegationProposalExpiryRowsParked`), since after
 * its first failure it no longer shows up as a failed unit.
 *
 * `suspend fun` (rules.yaml: scheduled_methods): a plain @Scheduled method has no Vert.x context
 * and every reactive Panache call under it fails. Proven by PaymentProposalExpirySweepIT driving the
 * REAL scheduler, never by calling this method directly.
 */
@Startup
@ApplicationScoped
@Suppress("TooGenericExceptionCaught") // one row's failure must not stop the others; it is counted and parked
class PaymentProposalExpirySweepJob(
    private val proposals: PaymentProposalRepository,
    private val clock: Clock,
    domainMetrics: DomainMetrics,
    registry: MeterRegistry,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.expiry-batch-parties", defaultValue = "100")
    private val batchParties: Int,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.expiry-batch-rows-per-party", defaultValue = "50")
    private val batchRowsPerParty: Int,
) {
    private val liveness: WorkflowLivenessRecorder =
        domainMetrics.registerWorkflowLiveness(WORKFLOW, EXPECTED_INTERVAL)

    /** Proposal id -> when it last failed. Read and written only by the (non-concurrent) sweep. */
    private val parked = ConcurrentHashMap<UUID, Instant>()

    init {
        require(batchParties in 1..MAX_BATCH && batchRowsPerParty in 1..MAX_BATCH) {
            "proposal expiry batch sizes must be within 1..$MAX_BATCH"
        }
        Gauge.builder(PARKED_METRIC, parked) { it.size.toDouble() }
            .description("Payment proposals this pod's expiry sweep could not expire and has parked")
            .register(registry)
    }

    @Scheduled(
        cron = "{openbank.delegation.payment-proposals.expiry-cron}",
        identity = WORKFLOW,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        val now = OffsetDateTime.now(clock)
        unparkExpired(now.toInstant())
        val skip = parked.keys.toSet()
        val parties = try {
            proposals.findPartiesWithDueExpiry(now, batchParties, skip)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.errorf(e, "payment-proposal.expiry.sweep FAILED to list due parties")
            liveness.recordRun(succeeded = 0, failedByReason = mapOf(REASON_QUERY to 1))
            return
        }
        val tally = Tally()
        for (party in parties) sweepParty(party, now, skip, tally)
        liveness.recordRun(
            succeeded = tally.expired,
            failedByReason = if (tally.failed > 0) mapOf(REASON_ROW to tally.failed) else emptyMap(),
        )
        if (tally.expired > 0 || tally.busy > 0 || tally.failed > 0) {
            Log.infof(
                "payment-proposal.expiry.sweep expired=%d busyParties=%d failedRows=%d parked=%d",
                tally.expired,
                tally.busy,
                tally.failed,
                parked.size,
            )
        }
    }

    private suspend fun sweepParty(party: UUID, now: OffsetDateTime, skip: Set<UUID>, tally: Tally) {
        val ids = try {
            proposals.findDueIdsForParty(party, now, batchRowsPerParty, skip)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            tally.failed++
            Log.errorf("payment-proposal.expiry.sweep could not list a party's rows: %s", e.javaClass.name)
            return
        }
        for (id in ids) {
            try {
                when (proposals.expireOne(party, id, now)) {
                    is ExpireOneOutcome.Expired -> tally.expired++

                    ExpireOneOutcome.PartyBusy -> {
                        tally.busy++
                        return
                    }

                    ExpireOneOutcome.NotDue -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tally.failed++
                park(id, now.toInstant())
                // The exception class only: a message could carry row content.
                Log.errorf("payment-proposal.expiry.sweep parked proposal %s: %s", id, e.javaClass.name)
            }
        }
    }

    private fun park(id: UUID, at: Instant) {
        if (parked.size < MAX_PARKED || parked.containsKey(id)) parked[id] = at
    }

    /** A parked row is retried after [PARK_TTL]: a fixed row (or a deployed fix) then expires normally. */
    private fun unparkExpired(now: Instant) {
        parked.entries.removeIf { (_, at) -> Duration.between(at, now) >= PARK_TTL }
    }

    private class Tally {
        var expired = 0
        var busy = 0
        var failed = 0
    }

    private companion object {
        const val WORKFLOW = "payment-proposal-expiry-sweep"
        const val REASON_QUERY = "due_query_failed"
        const val REASON_ROW = "row_expiry_failed"
        const val PARKED_METRIC = "openbank.delegation.payment_proposal.expiry.parked"
        const val MAX_BATCH = 1000
        const val MAX_PARKED = 1000
        val PARK_TTL: Duration = Duration.ofHours(1)
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}
