// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.DelegationExpiryWatch
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.usecase.McpJktRefHasher
import com.openbank.delegation.domain.event.DelegationExpired
import com.openbank.delegation.domain.event.McpClientGrantExpired
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.logging.Log
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Hourly sweep transitioning ACTIVE grants past validTo to EXPIRED, enqueueing a
 * DelegationExpired outbox entry per grant — product-service projections (ADR-0232 D3)
 * must hear the expiry, not just compute it, so their enforcement rows close too.
 * Status flip + outbox enqueue share one transaction (DelegationRepository.markExpired).
 */
@Suppress("TooGenericExceptionCaught") // a sweep must survive one bad grant, and log why
@ApplicationScoped
class DelegationExpirationJob {

    @Inject
    lateinit var delegationRepo: DelegationRepository

    @Inject
    lateinit var clock: Clock

    @Inject
    lateinit var domainMetrics: DomainMetrics

    /** ADR-0384 D2: keys the `jktRef` of an MCP grant's expiry event; nullable for hand-built jobs. */
    @Inject
    lateinit var jktRefs: McpJktRefHasher

    /** Nullable so a hand-built job (unit tests) runs without it; the gauge then stays NaN. */
    @field:Inject
    var expiryWatch: DelegationExpiryWatch? = null

    /** Nullable so a hand-built job (unit tests) runs without a registry. */
    @field:Inject
    var meterRegistry: MeterRegistry? = null

    private var liveness: WorkflowLivenessRecorder? = null
    private var itemFailures: Counter? = null

    /** Last observed count of PARTY grants ACTIVE past validTo + one sweep interval; -1 = not measured yet. */
    private val overdueActive = AtomicLong(-1)

    /** Registers the boot-seeded ADR-0237 heartbeat before the first hourly sweep. */
    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
        meterRegistry?.let { registry ->
            itemFailures = Counter.builder("openbank.delegation.expiration.item.failures")
                .description("Grants the expiry sweep could not expire; the rest of the batch still ran")
                .register(registry)
            Gauge.builder("openbank.delegation.expiration.overdue.active.party", overdueActive) { v ->
                v.get().takeIf { it >= 0 }?.toDouble() ?: Double.NaN
            }.description("PARTY grants still ACTIVE more than one sweep interval past validTo").register(registry)
        }
    }

    /**
     * `suspend fun` — the fleet convention (rules.yaml: scheduled_methods), and here it is load
     * bearing. Quarkus invokes a PLAIN @Scheduled method on a bare executor thread with NO Vert.x
     * context, so every reactive Panache call underneath throws HR000068
     * ("No current Vertx context found"). This method used to be plain and to bridge with
     * `.subscribe().with(onFailure = Log.errorf)`, which swallowed exactly that into one ERROR
     * line per hour: the sweep had never expired a grant, and nothing downstream could tell,
     * because a grant past `validTo` still reads as expired to anyone who computes it — only the
     * projections that need the EVENT stay open. Same defect class as #2148/#2187, in the Mutiny
     * shape the runBlocking guard does not match.
     *
     * `awaitSuspending()` inside a suspend scheduled method runs on a context Quarkus does supply.
     */
    @Scheduled(cron = "{openbank.delegation.expiration.cron}", identity = "delegation-expiration-sweep")
    suspend fun sweepExpiredGrants() {
        val threshold = OffsetDateTime.now(clock)
        val failures = AtomicInteger()
        val count = try {
            buildSweepPipeline(threshold, failures).awaitSuspending()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            Log.errorf(e, "delegation.expiration.sweep FAILED threshold=%s", threshold)
            return
        }
        liveness?.recordRun(succeeded = count, failedByReason = mapOf("grant_expiry_failed" to failures.get()))
        if (count > 0 || failures.get() > 0) {
            Log.infof("delegation.expiration.sweep expired=%d failed=%d threshold=%s", count, failures.get(), threshold)
        }
        recordOverdue(threshold)
    }

    @Suppress("SwallowedException") // the gauge goes NaN; the sweep result above already stands
    private suspend fun recordOverdue(threshold: OffsetDateTime) {
        overdueActive.set(
            try {
                expiryWatch?.countOverdueActivePartyGrants(threshold.minus(EXPECTED_INTERVAL))?.awaitSuspending() ?: -1L
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.warnf("delegation.expiration.overdue count failed: %s", e.javaClass.simpleName)
                -1L
            },
        )
    }

    companion object {
        private const val WORKFLOW_NAME = "delegation-expiration-sweep"
        private val EXPECTED_INTERVAL: Duration = Duration.ofHours(1)
    }

    /**
     * Each grant is expired in isolation: a grant that fails (a mapping error, a lost revision
     * race, a database fault) is counted and logged, and the rest of the batch still expires.
     *
     * Before this, one expiring MCP_CLIENT grant failed the WHOLE batch: the sweep built a
     * `DelegationExpired` for it, whose ADR-0383 D3 dormancy guard throws for a non-PARTY grantee,
     * and that exception aborted the stream — so every PARTY grant queued behind it stayed ACTIVE
     * past `validTo`, every hour, with one ERROR line to show for it.
     */
    internal fun buildSweepPipeline(threshold: OffsetDateTime, failures: AtomicInteger = AtomicInteger()): Uni<Int> =
        delegationRepo.findExpiredActive(threshold)
            .flatMap { expired ->
                if (expired.isEmpty()) return@flatMap Uni.createFrom().item(0)
                Multi.createFrom().iterable(expired)
                    .onItem().transformToUniAndConcatenate { grant -> expireOne(grant, threshold, failures) }
                    .collect().asList()
                    .map { results -> results.sum() }
            }

    private fun expireOne(grant: DelegationGrant, threshold: OffsetDateTime, failures: AtomicInteger): Uni<Int> =
        Uni.createFrom().deferred {
            delegationRepo.markExpired(grant.id, grant.lifecycleRevision, threshold, expiryEvent(grant, threshold))
        }
            .map { transitioned -> if (transitioned) 1 else 0 }
            // observed-by: nothing is acked or lost here. The grant stays ACTIVE and the next hourly
            // run retries it; meanwhile the failure is counted (item.failures), and the run records
            // no liveness success, so WorkflowLivenessStale fires while the row keeps failing.
            .onFailure { it !is CancellationException }.recoverWithItem { e ->
                failures.incrementAndGet()
                itemFailures?.increment()
                Log.errorf(e, "delegation.expiration.sweep grant=%s FAILED; continuing with the batch", grant.id)
                0
            }

    /**
     * An MCP_CLIENT grant expires onto its own topic as [McpClientGrantExpired] (ADR-0384 D2) and
     * never as `DelegationExpired`: the shared topic's consumers model PARTY grantees only.
     */
    internal fun expiryEvent(grant: DelegationGrant, threshold: OffsetDateTime): DomainEvent? =
        if (grant.granteeType == DelegationGranteeType.MCP_CLIENT) {
            McpClientGrantExpired(
                jktRefs.factsOf(grant),
                threshold.toInstant(),
            )
        } else if (grant.granteeType != DelegationGranteeType.PARTY) {
            null
        } else {
            DelegationExpired(
                aggregateId = grant.id,
                lifecycleRevision = Math.addExact(grant.lifecycleRevision, 1),
                grantorPartyId = grant.grantorPartyId,
                granteePartyId = grant.granteePartyId,
                granteeType = grant.granteeType,
                granteeClientId = grant.granteeClientId,
                resourceType = grant.resourceType,
                resourceId = grant.resourceId,
                occurredAt = threshold.toInstant(),
            )
        }
}
