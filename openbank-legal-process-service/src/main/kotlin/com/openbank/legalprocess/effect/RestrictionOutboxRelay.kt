// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.util.concurrent.atomic.AtomicReference

/**
 * Relays confirmed restriction revisions from `legal_restriction_outbox` (ADR-0397 D2):
 * - LEDGER: PUT /api/v1/ledger/restrictions/{id} as `openbank-legal-process`. APPLY and DUPLICATE
 *   are delivered; STALE is delivered and counted (the ledger already holds a newer revision); a 409
 *   CONFLICT or any other 4xx is terminal (failed, alerted, never retried blindly); 5xx and I/O
 *   retry with backoff. Without the identity credential nothing is attempted: fail closed.
 * - TOPIC: openbank.restriction.snapshots, broker ack required; any failure retries.
 *
 * Plain blocking method on purpose (JDBC + blocking HTTP, same as ReplyScheduler): the row is leased
 * in its own short transaction and no connection is held across the network call. Delivery is
 * at-least-once; both receivers are idempotent per (restrictionId, revision) via RevisionGuard.
 */
@ApplicationScoped
class RestrictionOutboxRelay internal constructor(
    private val store: PostgresRestrictionEffectStore,
    private val identity: LedgerRestrictionIdentity,
    @RestClient private val ledger: LedgerRestrictionClient,
    private val publisher: RestrictionSnapshotPublisher,
    private val registry: MeterRegistry,
    domainMetrics: DomainMetrics,
    @ConfigProperty(name = "legal.restriction.relay.enabled", defaultValue = "true") private val enabled: Boolean,
) {
    private val backlog = AtomicReference<Map<OutboxTarget, Pair<Long, Double>>>(emptyMap())
    private val failedTotal = AtomicReference(0L)

    // ADR-0237: a relay that stops ticking leaves confirmed legal effects unprojected; the fleet
    // WorkflowLivenessStale rule sees it through this heartbeat (seeded at registration).
    private val liveness = domainMetrics.registerWorkflowLiveness("legal-restriction-relay", RELAY_INTERVAL)

    init {
        OutboxTarget.entries.forEach { target ->
            Gauge.builder(PENDING, backlog) { it.get()[target]?.first?.toDouble() ?: 0.0 }
                .tag("target", target.name.lowercase())
                .description("Confirmed legal restriction revisions not yet delivered to this target")
                .register(registry)
            Gauge.builder(OLDEST_AGE, backlog) { it.get()[target]?.second ?: 0.0 }
                .tag("target", target.name.lowercase())
                .description("Age in seconds of the oldest undelivered confirmed revision for this target")
                .register(registry)
        }
        Gauge.builder(FAILED, failedTotal) { it.get().toDouble() }
            .description("Restriction outbox rows the receiver refused terminally (operator action needed)")
            .register(registry)
    }

    @Scheduled(
        identity = "legal-restriction-outbox-relay",
        every = "\${legal.restriction.relay.every:5s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun tick() {
        if (enabled) {
            if (identity.configured) relayLedger()
            relayTopic()
        }
        refreshGauges()
        liveness.recordSuccess()
    }

    fun refreshGauges() {
        backlog.set(store.backlog())
        failedTotal.set(store.failedCount())
    }

    @Suppress("TooGenericExceptionCaught", "MagicNumber")
    internal fun relayLedger() {
        store.claim(OutboxTarget.LEDGER, BATCH, LEASE_SECONDS).forEach { row ->
            try {
                val response = ledger.apply(row.restrictionId, MAPPER.readTree(row.payload))
                val outcome = response.outcome ?: "UNKNOWN"
                store.delivered(row.id, outcome)
                registry.counter(DELIVERED, "target", "ledger", "outcome", outcome.lowercase()).increment()
            } catch (e: WebApplicationException) {
                val status = e.response?.status ?: 0
                if (status in 400..499 && status != 408 && status != 429) {
                    store.failed(row.id, "HTTP_$status")
                    registry.counter(DELIVERED, "target", "ledger", "outcome", "refused").increment()
                    LOG.errorf(
                        "Ledger refused restriction %s revision %d with HTTP %d; terminal",
                        row.restrictionId,
                        row.revision,
                        status,
                    )
                } else {
                    retry(row, "HTTP_$status")
                }
            } catch (e: Exception) {
                retry(row, e.javaClass.simpleName)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun relayTopic() {
        store.claim(OutboxTarget.TOPIC, BATCH, LEASE_SECONDS).forEach { row ->
            try {
                publisher.publish(row.restrictionId, row.payload, SEND_TIMEOUT_SECONDS)
                store.delivered(row.id, "ACKED")
                registry.counter(DELIVERED, "target", "topic", "outcome", "acked").increment()
            } catch (e: Exception) {
                // observed-by: the outbox row stays undelivered (retry with backoff), so
                // LegalRestrictionEffectPending fires on its age. Nothing is acked away.
                retry(row, e.javaClass.simpleName)
            }
        }
    }

    private fun retry(row: OutboxDelivery, failure: String) {
        val backoff = (
            BASE_BACKOFF_SECONDS shl (row.attempt - 1).coerceIn(
                0,
                MAX_SHIFT,
            )
            ).coerceAtMost(MAX_BACKOFF_SECONDS)
        store.retry(row.id, failure, backoff)
        registry.counter(RETRIED, "target", row.target.name.lowercase()).increment()
        LOG.warnf(
            "Restriction %s revision %d to %s failed (%s), attempt %d; retry in %ds",
            row.restrictionId,
            row.revision,
            row.target,
            failure,
            row.attempt,
            backoff,
        )
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(RestrictionOutboxRelay::class.java)
        val MAPPER = jacksonObjectMapper()
        val RELAY_INTERVAL: java.time.Duration = java.time.Duration.ofSeconds(5)
        const val BATCH = 20
        const val LEASE_SECONDS = 60L
        const val SEND_TIMEOUT_SECONDS = 10L
        const val BASE_BACKOFF_SECONDS = 5L
        const val MAX_BACKOFF_SECONDS = 900L
        const val MAX_SHIFT = 8
        const val PENDING = "openbank.legal.process.restriction.outbox.pending"
        const val OLDEST_AGE = "openbank.legal.process.restriction.outbox.oldest.age.seconds"
        const val FAILED = "openbank.legal.process.restriction.outbox.failed"
        const val DELIVERED = "openbank.legal.process.restriction.outbox.delivered"
        const val RETRIED = "openbank.legal.process.restriction.outbox.retried"
    }
}
