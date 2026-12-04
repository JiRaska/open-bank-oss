// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * `openbank_delegation_audit_chain_dead_links`: hash-linked audit envelopes the lifecycle outbox
 * gave up on (status DEAD). The links ride the existing outbox, whose retries are bounded, so a
 * DEAD link is a HOLE in the evidence audit-service holds — the record still exists here, but the
 * trail is missing a `seq`. It is alerted critical on any value above zero and redriven by the
 * `DelegationAuditChainLinkDead` runbook step (reset to PENDING; the payload is unchanged, so the
 * hash still verifies, and audit-service deduplicates on the event id).
 *
 * No labels: the count is the whole signal. Registered at boot, so a cold pod reads 0, not absent.
 */
@Startup
@ApplicationScoped
class DelegationAuditChainHealth(private val registry: MeterRegistry, private val domainMetrics: DomainMetrics) {
    private val deadLinks = AtomicLong()
    private val headSeq = AtomicLong()
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        Gauge.builder(METRIC, deadLinks) { it.get().toDouble() }.register(registry)
        // The producer's chain position; audit-service exports what it ingested, and the lag alert compares them.
        Gauge.builder(HEAD_METRIC, headSeq) { it.get().toDouble() }.register(registry)
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-audit-chain-dead-links",
    )
    suspend fun refresh() {
        val (count, head) = Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(DEAD_SQL)
                    .setParameter("chain", DelegationAuditChainWriter.AGGREGATE_ID)
                    .singleResult
                    .flatMap { dead ->
                        s.createNativeQuery<Any>(HEAD_SQL)
                            .setParameter("producer", DelegationAuditChainWriter.PRODUCER)
                            .resultList
                            .map { rows -> dead to rows.firstOrNull() }
                    }
            }
        }.awaitSuspending()
        deadLinks.set((count as Number).toLong())
        headSeq.set((head as? Number)?.toLong() ?: 0L)
        liveness?.recordSuccess()
    }

    companion object {
        const val METRIC = "openbank.delegation.audit_chain.dead_links"
        const val HEAD_METRIC = "openbank.delegation.audit_chain.head_seq"
        private const val WORKFLOW_NAME = "delegation-audit-chain-dead-links"
        private val EXPECTED_INTERVAL: Duration = Duration.ofSeconds(30)

        // Every link of this producer's chain shares one aggregate id, so no event-type list can drift.
        private const val DEAD_SQL =
            "SELECT count(*) FROM delegation_outbox WHERE aggregate_id = :chain AND status = 'DEAD'"
        private const val HEAD_SQL = "SELECT seq FROM delegation_audit_chain_head WHERE producer = :producer"
    }
}
